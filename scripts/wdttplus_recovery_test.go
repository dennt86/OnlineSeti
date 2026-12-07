package main

import (
 "errors"
 "testing"
 "time"
)

func TestOnlineSetiRecoveryResetsBudget(t *testing.T) {
 for _, command := range []string{"CONNECTION_ONLINE", "DEVICE_WAKE", "RESUME"} {
  a := newConnectionPolicy("", false)
  a.blocked = command == "CONNECTION_ONLINE"
  a.sleeping = !a.blocked
  a.paused = true
  a.failures = connectionAttemptBudget
  a.next = time.Now().Add(time.Hour)
  a.command(command)
  if a.paused || a.failures != 0 || !a.next.IsZero() { t.Fatalf("%s left recovery blocked", command) }
 }
}

func TestOnlineSetiEstablishedLossKeepsDiscoveryBudget(t *testing.T) {
 a := newConnectionPolicy("", false)
 p := connectionPath{endpoint: turnEndpoint{Transport: turnTransportUDP}}
 a.active = 18
 a.readyPaths[p.key()] = 18
 a.readyKinds[p.kind()] = 18
 for i := 0; i < 18; i++ {
  l := &connectionLease{a: a, path: p, ready: true, started: time.Now()}
  l.finish(errors.New("network disconnected"), false)
 }
 if a.failures != 0 { t.Fatalf("established losses consumed %d attempts", a.failures) }
}
