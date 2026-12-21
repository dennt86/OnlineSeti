package main

import (
	"testing"
	"time"
)

func TestLivenessEarlyRetryRecoversBeforeDeadline(t *testing.T) {
	s := newSim(t)
	s.l.notePong(s.now)
	s.run(10*time.Second, false, false)
	if dead := s.run(7*time.Second, false, true); dead != 0 {
		t.Fatalf("unnecessary reconnect at %v", dead)
	}
	if s.keepalivesBetween(10*time.Second, 13*time.Second) != 1 || s.keepalivesBetween(13*time.Second, 17*time.Second) != 1 {
		t.Fatalf("unexpected cadence %v", s.sent)
	}
}

// Only the third packet gets a reply, two seconds after transmission.
// The original 5/10/15 schedule would receive that reply after teardown.
func TestLivenessDelayedThirdReply(t *testing.T) {
	s := newSim(t)
	s.l.notePong(s.now)
	var reply time.Time
	for i := 1; i <= 16; i++ {
		s.now = s.now.Add(time.Second)
		if s.now.Equal(reply) {
			s.l.notePong(s.now)
		}
		st := s.p.step(s.now, false)
		if st.dead {
			t.Fatalf("closed before delayed reply at %v", reply)
		}
		if st.sendKeepalive && i > 10 && reply.IsZero() {
			reply = s.now.Add(2 * time.Second)
		}
	}
	if reply.IsZero() || s.l.lastRx.Load() != reply.UnixMilli() {
		t.Fatal("did not receive third reply")
	}
}

func TestLivenessEarlyRetryDoesNotHideOutage(t *testing.T) {
	s := newSim(t)
	s.l.notePong(s.now)
	if dead := s.run(30*time.Second, false, false); dead != 16*time.Second {
		t.Fatalf("dead timer changed: %v", dead)
	}
	if len(s.sent) != 3 || s.sent[2] != 12*time.Second {
		t.Fatalf("unexpected retries %v", s.sent)
	}
}

func TestLivenessNoEarlyRetryOnLegacyOrActiveLink(t *testing.T) {
	s := newSim(t)
	s.run(30*time.Second, false, false)
	if len(s.sent) != 6 {
		t.Fatalf("legacy cadence %v", s.sent)
	}
	s = newSim(t)
	s.l.notePong(s.now)
	s.run(9*time.Second, false, false)
	s.l.noteRx(s.now)
	s.run(5*time.Second, false, false)
	if len(s.sent) != 2 {
		t.Fatalf("received data should suppress retry %v", s.sent)
	}
}

// A real pong arrives between ticks. At the second missed probe the
// measured silence is still just under ten seconds.
func TestLivenessRetryAfterFractionalRTT(t *testing.T) {
	s := newSim(t)
	s.l.notePong(s.now)
	s.run(5*time.Second, false, false)
	s.l.notePong(s.now.Add(200 * time.Millisecond))
	s.run(13*time.Second, false, false)
	if s.keepalivesBetween(16*time.Second, 18*time.Second) != 1 {
		t.Fatalf("expected one early retry after delayed pong, got %v", s.sent)
	}
	// The retry takes another 2 seconds to come back. No later probe
	// should be needed to save the stream.
	if dead := s.run(2*time.Second, false, false); dead != 0 {
		t.Fatalf("closed before retry response at %v", dead)
	}
	s.l.notePong(s.now)
	if dead := s.run(4*time.Second, false, false); dead != 0 {
		t.Fatalf("ignored retry response at %v", dead)
	}
}

func TestLivenessFractionalRTTStillExpires(t *testing.T) {
	s := newSim(t)
	s.l.notePong(s.now)
	s.run(5*time.Second, false, false)
	s.l.notePong(s.now.Add(200 * time.Millisecond))
	if dead := s.run(25*time.Second, false, false); dead != 21*time.Second {
		t.Fatalf("retry changed the timeout: %v", dead)
	}
}
