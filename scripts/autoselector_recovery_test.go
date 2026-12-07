package group

import (
 "testing"
 "time"
 "github.com/sagernet/sing-box/adapter"
)

type recoveryTestOutbound struct { adapter.Outbound; name string }
func (o *recoveryTestOutbound) Tag() string { return o.name }
func (o *recoveryTestOutbound) Network() []string { return []string{"tcp", "udp"} }

func TestRecoveryKeepsCurrentAndDoesNotTryReserve(t *testing.T) {
 for _, suspended := range []bool{true, false} {
  current := &recoveryTestOutbound{name: "current"}
  reserve := &recoveryTestOutbound{name: "reserve"}
  s := &AutoSelector{suspended: suspended, recoveryUntil: time.Now().Add(time.Minute), qualified: []string{"reserve"}, outbounds: map[string]adapter.Outbound{"reserve": reserve}}
  s.selectedTCP.Swap(current)
  if s.pick("tcp", map[string]bool{}) != current { t.Fatal("lost current during recovery") }
  if s.pick("tcp", map[string]bool{"current": true}) != nil { t.Fatal("tried reserve during recovery") }
  s.updateNetworkSelectionLocked("tcp", nil, nil, time.Now())
  if s.selectedTCP.Load() != current { t.Fatal("reranking changed current during recovery") }
 }
}

func TestPinnedReserveRequiresConsecutiveFailures(t *testing.T) {
 pin := &recoveryTestOutbound{name: "wdtt"}
 reserve := &recoveryTestOutbound{name: "reserve"}
 h := newMemberHealth("wdtt", 10, time.Minute)
 s := &AutoSelector{pinnedTag: "wdtt", pinnedFailoverFailures: 5, members: map[string]*memberHealth{"wdtt": h}, qualified: []string{"reserve"}, outbounds: map[string]adapter.Outbound{"wdtt": pin, "reserve": reserve}}
 for i := 0; i < 4; i++ { h.put(rttFailed, time.Now()) }
 if s.pick("tcp", map[string]bool{"wdtt": true}) != nil { t.Fatal("early reserve") }
 h.put(rttFailed, time.Now())
 if s.pick("tcp", map[string]bool{}) != reserve { t.Fatal("confirmed failure did not enable reserve") }
 h.put(time.Millisecond, time.Now())
 if s.pick("tcp", map[string]bool{}) != pin { t.Fatal("successful probe did not restore pin") }
}
