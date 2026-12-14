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

func TestCellularReservePrefersMRTTThenRegular(t *testing.T) {
 wdtt := &recoveryTestOutbound{name: "wdtt"}
 mrtt := &recoveryTestOutbound{name: "mrtt"}
 regular := &recoveryTestOutbound{name: "regular"}
 health := newMemberHealth("wdtt", 10, time.Minute)
 s := &AutoSelector{
  pinnedTag: "wdtt", pinnedFailoverFailures: 5,
  cellularReserve: map[string]bool{"mrtt": true},
  members: map[string]*memberHealth{"wdtt": health},
  outbounds: map[string]adapter.Outbound{"wdtt": wdtt, "mrtt": mrtt, "regular": regular},
 }
 slowerMRTT := &rankedNode{tag: "mrtt", tier: tierHealthy}
 fasterRegular := &rankedNode{tag: "regular", tier: tierHealthy}
 qualified := s.qualifyCellularReserves([]*rankedNode{fasterRegular}, []*rankedNode{fasterRegular, slowerMRTT})
 if len(qualified) != 2 || qualified[0] != slowerMRTT || qualified[1] != fasterRegular {
  t.Fatalf("cellular qualification lost the preferred reserve: %v", qualified)
 }
 s.qualified = []string{"mrtt", "regular"}
 for i := 0; i < 4; i++ { health.put(rttFailed, time.Now()) }
 if s.pick("tcp", map[string]bool{"wdtt": true}) != nil { t.Fatal("switched after a short failure") }
 health.put(rttFailed, time.Now())
 if s.pick("tcp", nil) != mrtt { t.Fatal("confirmed WDTT failure did not choose MRTT") }
 if s.pick("tcp", map[string]bool{"mrtt": true}) != regular { t.Fatal("MRTT failure did not choose the regular reserve") }
 s.qualified = []string{"regular"}
 if s.pick("tcp", nil) != regular { t.Fatal("unqualified MRTT blocked the regular reserve") }
 health.put(time.Millisecond, time.Now())
 if s.pick("tcp", nil) != wdtt { t.Fatal("WDTT did not return after recovery") }
}
