package group

import (
	"context"
	"errors"
	"net"
	"time"
)

// Local cancellation or closing a socket during handover says nothing about
// peer health. Keep counting remote resets, refusals and deadline failures.
func canceledLocalDial(err error) bool {
	return errors.Is(err, context.Canceled) || errors.Is(err, net.ErrClosed)
}

// All state is protected by AutoSelector.access. Only compare live samples from
// the same round. A restored average, a dial and an interface outage are not votes.
type mobileChoice struct {
	primary, automatic            string
	manual                        bool
	challenger                    string
	since, last, changed, checked time.Time
}

func (m *mobileChoice) reset() {
	m.challenger = ""
	m.since, m.last = time.Time{}, time.Time{}
}

func (m *mobileChoice) prefer(tag string, current, other time.Duration, failed bool, now time.Time) bool {
	if tag == "" || other <= 0 || other == rttFailed {
		m.reset()
		return false
	}
	if !failed && (current <= 0 || current == rttFailed) {
		m.reset()
		return false
	}
	// A cold start measures setup latency as well as network RTT. The first
	// successful round starts a streak, just like any subsequent round.
	if !failed {
		if current-other < 80*time.Millisecond || other > current*3/4 {
			m.reset()
			return false
		}
		if m.challenger != tag || now.Before(m.last) || now.Sub(m.last) > 40*time.Second {
			m.challenger, m.since = tag, now
		}
		m.last = now
		if now.Sub(m.since) < time.Minute || (!m.changed.IsZero() && now.Sub(m.changed) < 5*time.Minute) {
			return false
		}
	}
	m.reset()
	m.changed = now
	return true
}

func (s *AutoSelector) mobileBatch(now time.Time) []string {
	s.access.Lock()
	defer s.access.Unlock()
	m := &s.mobile
	if m.primary == "" || m.manual || s.suspended || now.Before(s.recoveryUntil) ||
		now.Sub(m.checked) < 12*time.Second {
		return nil
	}
	// Only the two mobile candidates need frequent comparisons. Leave the
	// full subscription sweep and its configured interval alone.
	for _, node := range s.ranked {
		if s.cellularReserve[node.tag] {
			return []string{s.pinnedTag, node.tag}
		}
	}
	return nil
}

func (s *AutoSelector) markUplinkLocked(now time.Time) {
	s.uplinkChangedAt = now
	s.wifiVotes = [2]wifiVote{}
	s.mobile.reset()
	s.mobile.checked = time.Time{}
	clear(s.recentDialFails)
	for _, h := range s.members {
		h.consecutiveProbeFailures = 0
	}
}

// Full sweeps, mobile comparisons and watch probes can overlap. A batch
// completes at its slowest member, not when each result was measured.
func (s *AutoSelector) freshResultsLocked(results []probeResult, started time.Time) []probeResult {
	if started.Before(s.uplinkChangedAt) {
		return nil
	}
	// URLTest also reads the original slice after commitRound.
	fresh := make([]probeResult, 0, len(results))
	for _, r := range results {
		if canceledLocalDial(r.err) {
			continue
		}
		if h := s.members[r.tag]; h != nil && !h.lastProbe.IsZero() && !r.at.After(h.lastProbe) {
			continue
		}
		fresh = append(fresh, r)
	}
	return fresh
}

func (s *AutoSelector) compareMobileLocked(results []probeResult, now time.Time) {
	m := &s.mobile
	if m.primary == "" || m.manual {
		return
	}
	if s.suspended || now.Before(s.recoveryUntil) {
		m.reset()
		return
	}
	pin := s.pinnedTag
	h := s.members[pin]
	if h == nil {
		return
	}
	// Only a paired round can advance the comparison clock. A failed
	// reserve probe still breaks the streak even when tested on its own.
	var sawPin, sawReserve bool
	for _, r := range results {
		if r.tag == pin {
			sawPin = true
		}
		if s.cellularReserve[r.tag] {
			sawReserve = true
			if r.tag == m.challenger && (r.err != nil || r.value == rttFailed) {
				m.reset()
			}
		}
	}
	if !sawPin || !sawReserve {
		return
	}
	failed := s.pinnedFailoverFailures > 0 && h.consecutiveProbeFailures >= s.pinnedFailoverFailures
	active := h.stats(now)
	var current, best time.Duration
	var candidate string
	for _, r := range results {
		if r.err != nil || r.value <= 0 || r.value == rttFailed || now.Sub(r.at) > 20*time.Second {
			continue
		}
		if r.tag == pin {
			current = r.value
			continue
		}
		if !s.cellularReserve[r.tag] || (s.maxRTT > 0 && r.value >= s.maxRTT) {
			continue
		}
		// Mobile probes run at different rates. Compare loss fractions over
		// their valid sample windows before trading reliability for latency.
		// Never block recovery from a confirmed failure of the current path.
		if reserve := s.members[r.tag]; !failed && reserve != nil && active.All > 0 {
			other := reserve.stats(now)
			if other.Fail*active.All > active.Fail*other.All {
				continue
			}
		}
		if candidate == "" || r.value < best {
			candidate, best = r.tag, r.value
		}
	}
	m.checked = now
	if m.prefer(candidate, current, best, failed, now) {
		// Rotate both roles under the same lock used by pick and selection.
		delete(s.cellularReserve, candidate)
		s.cellularReserve[pin] = true
		s.pinnedTag = candidate
	}
}

// Only distinct, recent measurements from both routes can advance a vote.
// A watch probe of the active route alone must never count as a new pair.
type wifiVote struct {
	current, candidate                string
	first, activeAt, otherAt, changed time.Time
}

func (v *wifiVote) choose(current string, pool []*rankedNode, health map[string]*memberHealth, now, uplink time.Time) string {
	reset := func() { *v = wifiVote{changed: v.changed} }
	if current != v.current || uplink.After(v.first) || now.Sub(v.otherAt) > 90*time.Second {
		reset()
	}
	var active, best *rankedNode
	for _, n := range pool {
		if n.tag == current {
			active = n
			break
		}
	}
	if active == nil || active.tier != tierHealthy || health[current] == nil || now.Sub(v.changed) < 3*time.Minute {
		reset()
		return ""
	}
	a := active.stats
	if health[current].consecutiveProbeFailures > 0 {
		reset()
		return ""
	}
	at := health[current].lastProbe
	if !at.After(uplink) || now.Sub(at) > 75*time.Second || a.All-a.Fail < 3 {
		reset()
		return ""
	}
	for _, n := range pool {
		h := health[n.tag]
		if n.tag == current || h == nil || h.consecutiveProbeFailures > 0 || n.tier != tierHealthy || !h.lastProbe.After(uplink) || now.Sub(h.lastProbe) > 75*time.Second {
			continue
		}
		b := n.stats
		if b.All-b.Fail < 3 || b.Average <= 0 || b.Fail*a.All > a.Fail*b.All || b.Deviation > a.Deviation+5*time.Millisecond {
			continue
		}
		if a.Average-b.Average < 20*time.Millisecond || b.Average*5 > a.Average*4 {
			continue
		}
		if best == nil || b.Average < best.stats.Average {
			best = n
		}
	}
	if best == nil {
		reset()
		return ""
	}
	bt := health[best.tag].lastProbe
	if at.Sub(bt) > 35*time.Second || bt.Sub(at) > 35*time.Second {
		// Invalidate an incomparable new pair. A watch-only tick between
		// full rounds must neither advance nor erase the existing streak.
		if at.After(v.activeAt) && bt.After(v.otherAt) {
			reset()
		}
		return ""
	}
	if best.tag != v.candidate {
		reset()
		v.current = current
		v.candidate = best.tag
		v.first = now
	}
	if !at.After(v.activeAt) || !bt.After(v.otherAt) {
		return ""
	}
	v.activeAt, v.otherAt = at, bt
	if now.Sub(v.first) < time.Minute {
		return ""
	}
	v.changed = now
	reset()
	return best.tag
}
