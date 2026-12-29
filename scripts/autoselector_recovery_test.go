package group

import (
 "context"
 "fmt"
 "net"
 "syscall"
 "testing"
 "time"
 "github.com/sagernet/sing-box/adapter"
 C "github.com/sagernet/sing-box/constant"
)

func TestLocalCloseDoesNotPenalizeOutbound(t *testing.T) {
 node := &recoveryTestOutbound{name: "wdtt"}
 h := newMemberHealth(node.name, 10, time.Minute)
 s := &AutoSelector{members: map[string]*memberHealth{node.name: h}, recentDialFails: make(map[string]time.Time)}
 for _, network := range []string{"tcp", "udp"} {
  for _, err := range []error{context.Canceled, &net.OpError{Op:"read", Net:network, Err:net.ErrClosed}} {
   s.noteDialResult(node, network, fmt.Errorf("dial: %w", err), time.Now())
  }
 }
 if h.dialFail != 0 || len(s.recentDialFails) != 0 { t.Fatal("local teardown counted as a peer failure") }
 for _, err := range []error{context.DeadlineExceeded, syscall.ECONNRESET, syscall.ECONNREFUSED} {
  if canceledLocalDial(fmt.Errorf("dial: %w", err)) { t.Fatalf("ignored real failure: %v", err) }
 }
}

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

func TestMobileLatencyGuard(t *testing.T) {
 now:=time.Unix(100000,0)
 var m mobileChoice
 vote:=func(offset int,a,b int,failed bool)bool{
  return m.prefer("other",time.Duration(a)*time.Millisecond,time.Duration(b)*time.Millisecond,failed,now.Add(time.Duration(offset)*time.Second))
 }
 if vote(-120,425,322,false) || vote(-105,400,399,false){t.Fatal("cold start displaced primary")}
 if vote(-60,400,298,false)||vote(-30,400,298,false)||!vote(0,400,298,false){t.Fatal("first switch must require sustained advantage")}
 for i:=15;i<=285;i+=15{ if vote(i,400,200,false){t.Fatal("changed in hold period")} }
 if vote(300,600,490,false)||vote(310,200,130,false){t.Fatal("one threshold insufficient")}
 if vote(320,400,250,false)||vote(350,400,250,false)||vote(365,400,390,false){t.Fatal("short burst")}
 if vote(380,320,240,false)||vote(410,320,240,false)||!vote(440,320,240,false){t.Fatal("sustained advantage ignored")}
 if !vote(445,0,500,true){t.Fatal("hold prevented failover")}
 if vote(450,0,0,true){t.Fatal("failed alternate selected")}
}

func TestMobileAdaptiveRoute(t *testing.T) {
 t0:=time.Now()
 s:=&AutoSelector{pinnedTag:"wdtt",pinnedFailoverFailures:5,cellularReserve:map[string]bool{"mrtt":true},mobile:mobileChoice{primary:"wdtt"},members:map[string]*memberHealth{},outbounds:map[string]adapter.Outbound{}}
 for _,name:=range []string{"wdtt","mrtt","regular"}{
  s.members[name]=newMemberHealth(name,10,time.Minute)
  s.outbounds[name]=&recoveryTestOutbound{name:name}
 }
 pair:=[]probeResult{{tag:"wdtt",value:400*time.Millisecond,at:t0},{tag:"mrtt",value:290*time.Millisecond,at:t0},{tag:"regular",value:time.Millisecond,at:t0}}
 for _,offset:=range []time.Duration{0,30*time.Second,60*time.Second} {
  at:=t0.Add(offset)
  for i:=range pair {pair[i].at=at}
  s.compareMobileLocked(pair,at)
  if offset<time.Minute && s.pinnedTag!="wdtt"{t.Fatal("changed before sustained advantage")}
 }
 t0=t0.Add(time.Minute)
 for _,net:=range []string{"tcp","udp"}{
  if s.pick(net,nil)!=s.outbounds["mrtt"]||s.pick(net,map[string]bool{"mrtt":true})!=nil {t.Fatal("bad dial priority",net)}
 }
 for i:=0;i<4;i++ {s.members["mrtt"].put(rttFailed,t0)}
 pair[1].value=rttFailed
 s.compareMobileLocked(pair,t0)
 if s.pinnedTag!="mrtt"{t.Fatal("early failover")}
 s.members["mrtt"].put(rttFailed,t0)
 s.suspended=true
 s.compareMobileLocked(pair,t0)
 if s.pinnedTag!="mrtt"{t.Fatal("outage changed selection")}
 s.suspended=false
 s.compareMobileLocked(pair,t0)
 if s.pick("tcp",nil)!=s.outbounds["wdtt"]{t.Fatal("failed to restore working mobile")}
 s.mobile.manual=true
 s.members["wdtt"].consecutiveProbeFailures=5
 pair[1].value=time.Millisecond
 s.compareMobileLocked(pair,t0)
 if s.pinnedTag!="wdtt"{t.Fatal("manual pin overridden")}
}

func TestMobileIndependentRoundDoesNotBreakComparison(t *testing.T) {
 now := time.Now()
 s := &AutoSelector{pinnedTag:"wdtt", pinnedFailoverFailures:5, cellularReserve:map[string]bool{"mrtt":true},
  mobile:mobileChoice{primary:"wdtt"}, members:map[string]*memberHealth{"wdtt":newMemberHealth("wdtt",10,time.Minute)}}
 for i:=0;i<=3;i++ {
  at:=now.Add(time.Duration(i)*20*time.Second)
  s.compareMobileLocked([]probeResult{{tag:"wdtt",value:500*time.Millisecond,at:at},{tag:"mrtt",value:300*time.Millisecond,at:at}},at)
  if i==3 {break}
  later:=at.Add(time.Second)
  s.compareMobileLocked([]probeResult{{tag:"regular",value:time.Millisecond,at:later}},later)
  if !s.mobile.checked.Equal(at) {t.Error("unrelated round postponed the mobile comparison")}
 }
 if s.pinnedTag!="mrtt" {t.Fatal("unrelated rounds erased sustained mobile advantage")}
}

func TestLateRoundCannotUndoNewerProbe(t *testing.T) {
 now:=time.Now()
 h:=newMemberHealth("mrtt",10,time.Minute)
 h.put(300*time.Millisecond,now)
 s:=&AutoSelector{members:map[string]*memberHealth{"mrtt":h}}
 s.commitRound([]probeResult{{tag:"mrtt",value:rttFailed,err:context.DeadlineExceeded,at:now.Add(-time.Second)}},now.Add(-6*time.Second))
 if h.probes!=1 || !h.lastProbe.Equal(now) || h.consecutiveProbeFailures!=0 || h.lastDialErr!="" {
  t.Fatal("late timeout overwrote newer success")
 }
}

func TestMobileStaleFilterPreservesURLTest(t *testing.T) {
 now:=time.Now()
 h:=newMemberHealth("mrtt",10,time.Minute)
 h.put(time.Millisecond,now)
 s:=&AutoSelector{members:map[string]*memberHealth{"mrtt":h}}
 batch:=[]probeResult{{tag:"mrtt",value:time.Millisecond,at:now.Add(-time.Second)},{tag:"wdtt",value:time.Millisecond,at:now}}
 fresh:=s.freshResultsLocked(batch,now)
 if len(fresh)!=1 || fresh[0].tag!="wdtt" || batch[0].tag!="mrtt" {t.Fatal("corrupted caller results")}
}

func TestHandoverIgnoresOldTrafficAndRounds(t *testing.T) {
 node:=&recoveryTestOutbound{name:"wdtt"}
 h:=newMemberHealth("wdtt",10,time.Minute)
 h.consecutiveProbeFailures=4
 s:=&AutoSelector{members:map[string]*memberHealth{"wdtt":h},mobile:mobileChoice{manual:true,challenger:"mrtt"}}
 now:=time.Now()
 old:=now.Add(-time.Second)
 s.markUplinkLocked(now)
 for _, err:=range []error{nil,syscall.ECONNREFUSED} {
  s.noteDialResult(node,"tcp",err,old)
  s.noteDialResult(node,"udp",err,old)
 }
 s.enterSuspended(now,old)
 batch:=[]probeResult{{tag:"wdtt",value:rttFailed,err:context.DeadlineExceeded,at:now}}
 s.commitRound(batch,old)
 if s.suspended || s.selectedFor("tcp")!=nil || h.probes!=0 || h.dialFail!=0 || h.consecutiveProbeFailures!=0 || !s.mobile.manual || s.mobile.challenger!="" {t.Fatal("old uplink influenced new route")}
 if len(s.freshResultsLocked(batch,now))!=1 {t.Fatal("ignored real timeout on new network")}
 for _, err:=range []error{context.Canceled,net.ErrClosed} {
  batch[0].err=fmt.Errorf("probe: %w",err)
  if len(s.freshResultsLocked(batch,now))!=0 {t.Fatal("local cancellation counted as failure")}
 }
}

func TestMobileAvoidsFasterButLossierReserve(t *testing.T) {
 now:=time.Now()
 a,b:=newMemberHealth("wdtt",10,time.Hour),newMemberHealth("mrtt",10,time.Hour)
 s:=&AutoSelector{pinnedTag:"wdtt",pinnedFailoverFailures:5,cellularReserve:map[string]bool{"mrtt":true},mobile:mobileChoice{primary:"wdtt"},members:map[string]*memberHealth{"wdtt":a,"mrtt":b}}
 b.put(rttFailed,now.Add(-time.Second))
 round:=func() {
  a.put(520*time.Millisecond,now)
  b.put(350*time.Millisecond,now)
  s.compareMobileLocked([]probeResult{{tag:"wdtt",value:520*time.Millisecond,at:now},{tag:"mrtt",value:350*time.Millisecond,at:now}},now)
  now=now.Add(20*time.Second)
 }
 for i:=0;i<5;i++ {round()}
 if s.pinnedTag!="wdtt" || s.mobile.challenger!="" {t.Fatal("latency displaced a more reliable route")}
 for i:=0;i<5;i++ {a.put(rttFailed,now)}
 s.compareMobileLocked([]probeResult{{tag:"wdtt",value:rttFailed,at:now},{tag:"mrtt",value:350*time.Millisecond,at:now}},now)
 if s.pinnedTag!="mrtt" {t.Fatal("reserve blocked during confirmed outage")}
}

func TestWifiStableAdvantage(t *testing.T) {
 for _,tc:=range []struct{ms,fail,jitter int;want bool}{{83,0,2,true},{84,0,2,true},{95,0,2,false},{83,1,2,false},{83,0,15,false}} {
  var v wifiVote
  now:=time.Now()
  mk:=func(tag string,ms int)*rankedNode{return &rankedNode{tag:tag,tier:tierHealthy,stats:memberStats{All:5,Average:time.Duration(ms)*time.Millisecond,Deviation:2*time.Millisecond}}}
  a,b:=mk("h",114),mk("v",tc.ms)
  b.stats.Fail=tc.fail;b.stats.Deviation=time.Duration(tc.jitter)*time.Millisecond
  h:=map[string]*memberHealth{"h":{lastProbe:now},"v":{lastProbe:now}}
  vote:=func(sec int,uplink time.Time) string{return v.choose("h",[]*rankedNode{b,a},h,now.Add(time.Duration(sec)*time.Second),uplink)}
  if vote(0,time.Time{})!="" || vote(60,time.Time{})!="" {t.Fatal("single pair or repeated result switched")}
  h["h"].lastProbe=now.Add(time.Minute)
  if vote(60,time.Time{})!="" {t.Fatal("watch-only switched")}
  h["v"].lastProbe=now.Add(time.Minute)
  if got:=vote(60,time.Time{}); (got=="v")!=tc.want {t.Fatalf("%v got %s",tc,got)}
  if tc.want {
   h["v"].consecutiveProbeFailures=1
   var fresh wifiVote
   fresh.choose("h",[]*rankedNode{b,a},h,now.Add(time.Minute),time.Time{})
   if fresh.candidate!="" {t.Fatal("failed latest probe counted")}
   h["v"].consecutiveProbeFailures=0
   if vote(61,time.Time{})!="" || v.candidate!="" {t.Fatal("hold-down")}
   v=wifiVote{};vote(60,time.Time{})
   h["h"].lastProbe=now.Add(120*time.Second);h["v"].lastProbe=h["h"].lastProbe
   if vote(120,now.Add(90*time.Second))!="" {t.Fatal("pre-handover vote reused")}
  }
 }
}

type wifiTestNetwork struct{ adapter.NetworkManager; kind C.InterfaceType }
func (n wifiTestNetwork) DefaultNetworkInterface()*adapter.NetworkInterface{return &adapter.NetworkInterface{Type:n.kind}}

func TestWifiSelectionEndToEnd(t *testing.T) {
 for _,tc:=range []struct{name string;adaptive,pin,cell bool;want string}{
  {"release",false,false,false,"h"},{"wifi",true,false,false,"v"},{"manual",true,true,false,"h"},{"lte",true,false,true,"h"},
 } {
  a,b:=&recoveryTestOutbound{name:"h"},&recoveryTestOutbound{name:"v"}
  nic:=wifiTestNetwork{kind:C.InterfaceTypeWIFI}
  if tc.cell {nic.kind=C.InterfaceTypeCellular}
  s:=&AutoSelector{wifiAdaptive:tc.adaptive,network:nic,tolerance:10*time.Second,outbounds:map[string]adapter.Outbound{"h":a,"v":b},members:map[string]*memberHealth{"h":{},"v":{}}}
  if tc.pin {s.pinnedTag="h"}
  s.selectedTCP.Swap(a);s.selectedUDP.Swap(a)
  h:=&rankedNode{tag:"h",tier:tierHealthy,stats:memberStats{All:5,Average:114*time.Millisecond}}
  v:=&rankedNode{tag:"v",tier:tierHealthy,stats:memberStats{All:5,Average:83*time.Millisecond}}
  byTag:=map[string]*rankedNode{"v":v,"h":h}
  start:=time.Now()
  for i:=0;i<2;i++ {
   now:=start.Add(time.Duration(i)*time.Minute)
   for _,m:=range s.members{m.lastProbe=now}
   s.updateSelectionLocked([]*rankedNode{v,h},byTag,now)
   for _,network:=range []string{"tcp","udp"}{
    want:=tc.want;if i==0{want="h"}
    if got:=s.pick(network,nil).Tag();got!=want{t.Fatalf("%s round %d %s got %s",tc.name,i,network,got)}
   }
  }
  h.tier=tierDead
  s.updateSelectionLocked([]*rankedNode{v},byTag,start.Add(61*time.Second))
  if s.selectedTCP.Load()!=b {t.Fatal("failed current should not block fallback")}
 }
}

func TestWifiSevenOrdinaryRoutes(t *testing.T) {
 now:=time.Now()
 nodes:=[]*rankedNode{}
 health:=map[string]*memberHealth{}
 for i,ms:=range []int{114,86,84,84,88,84,83} {
  tag:=fmt.Sprint(i)
  // 114 has the smallest jitter, so it remains in the qualified prefix.
  n:=&rankedNode{tag:tag,tier:tierHealthy,stats:memberStats{All:5,Average:time.Duration(ms)*time.Millisecond,Deviation:time.Millisecond}}
  if i==0 {n.stats.Deviation=0}
  nodes=append(nodes,n)
  health[tag]=&memberHealth{lastProbe:now}
 }
 sortNodes(nodes)
 pool:=applyBaselines(nodes,nil,3)
 if len(pool)!=3 || pool[0].tag!="0" {t.Fatal("unexpected baseline")}
 var v wifiVote
 if v.choose("0",pool,health,now,time.Time{})!="" {t.Fatal("instant switch")}
 for _,h:=range health{h.lastProbe=now.Add(time.Minute)}
 if got:=v.choose("0",pool,health,now.Add(time.Minute),time.Time{});got!="6" {t.Fatal("expected 83ms, got",got)}
 nodes[0].stats.Average=45*time.Millisecond
 for i:=2;i<=3;i++ {
  at:=now.Add(time.Duration(i)*time.Minute)
  for _,h:=range health{h.lastProbe=at}
  if v.choose("6",pool,health,at,time.Time{})!="" {t.Fatal("ping-pong")}
 }
}

func TestWifiBoundariesAndUnpairedRounds(t *testing.T) {
 start:=time.Now()
 for _,tc:=range []struct{name string; current,other int; gap string;want bool}{
  {"exact",100,80,"",true},{"only-relative",60,45,"",false},{"only-absolute",200,175,"",false},
  {"watch",114,83,"watch",true},{"bad-pair",114,83,"skew",false},{"handover",114,83,"handover",false},
 } {
  t.Run(tc.name,func(t *testing.T){
   node:=func(tag string,ms int)*rankedNode{return &rankedNode{tag:tag,tier:tierHealthy,stats:memberStats{All:4,Average:time.Duration(ms)*time.Millisecond}}}
   pool:=[]*rankedNode{node("a",tc.current),node("b",tc.other)}
   s:=&AutoSelector{members:map[string]*memberHealth{"a":{},"b":{}}}
   vote:=func(a,b,now int)string{
    at:=func(n int)time.Time{return start.Add(time.Duration(n)*time.Second)}
    s.members["a"].lastProbe=at(a);s.members["b"].lastProbe=at(b)
    return s.wifiVotes[0].choose("a",pool,s.members,at(now),s.uplinkChangedAt)
   }
   if vote(0,0,0)!=""{t.Fatal("instant switch")}
   switch tc.gap{
   case "skew": vote(10,50,50)
   case "watch": vote(50,0,50)
   case "handover": s.markUplinkLocked(start.Add(10*time.Second));s.markUplinkLocked(start.Add(30*time.Second))
   }
   if got:=vote(60,60,60); (got=="b")!=tc.want {t.Fatalf("unexpected choice %q",got)}
   if tc.gap=="skew" && vote(120,120,120)!="b" {t.Fatal("no recovery after fresh pairs")}
  })
 }
}

func TestWifiManualPinCancelsBothVotes(t *testing.T) {
 node:=&recoveryTestOutbound{name:"manual"}
 s:=&AutoSelector{outbounds:map[string]adapter.Outbound{"manual":node}}
 for i:=range s.wifiVotes{s.wifiVotes[i].candidate="old"}
 if !s.SelectOutbound("manual") || s.selectedTCP.Load()!=node || s.selectedUDP.Load()!=node || s.wifiVotes!=[2]wifiVote{} {t.Fatal("pin retained pending switch")}
}
