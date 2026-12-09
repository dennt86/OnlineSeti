package main

import (
 "context"
 "io"
 "net"
 "net/netip"
 "testing"
 "time"
)

func TestOnlineSetiSocksCapacityAndCancellation(t *testing.T) {
 listener, err := net.Listen("tcp4", "127.0.0.1:0")
 if err != nil { t.Fatal(err) }
 ctx, cancel := context.WithCancel(context.Background())
 defer cancel()
 server := &socks5Server{access: proxyAccessPolicy{listenIP: netip.MustParseAddr("127.0.0.1")}}
 done := make(chan error, 1)
 go func() { done <- server.serveListener(ctx, listener, 96) }()
 clients := make([]net.Conn, 0, 97)
 defer func() { for _, client := range clients { client.Close() } }()
 // Keep more than the old limit open, with completed SOCKS negotiation.
 for i := 0; i < 96; i++ {
  client, err := net.DialTimeout("tcp4", listener.Addr().String(), time.Second)
  if err != nil { t.Fatal(err) }
  clients = append(clients, client)
  client.SetDeadline(time.Now().Add(5*time.Second))
  client.Write([]byte{5, 1, 0})
  reply := make([]byte, 2)
  if _, err := io.ReadFull(client, reply); err != nil || reply[1] != 0 { t.Fatalf("client %d: %v, %v", i, reply, err) }
 }
 queued, err := net.DialTimeout("tcp4", listener.Addr().String(), time.Second)
 if err != nil { t.Fatal(err) }
 clients = append(clients, queued)
 queued.Write([]byte{5, 1, 0})
 queued.SetReadDeadline(time.Now().Add(100*time.Millisecond))
 reply := make([]byte, 2)
 _, err = io.ReadFull(queued, reply)
 if e, ok := err.(net.Error); !ok || !e.Timeout() { t.Fatalf("full proxy reset waiting client: %v", err) }
 clients[0].Close()
 queued.SetReadDeadline(time.Now().Add(5*time.Second))
 if _, err := io.ReadFull(queued, reply); err != nil || reply[1] != 0 { t.Fatalf("waiting client did not resume: %v %v", reply, err) }
 cancel()
 select {
 case err := <-done: if err != nil { t.Fatal(err) }
 case <-time.After(5*time.Second): t.Fatal("full proxy did not shut down")
 }
}

// Exercise the exact entry point used by main.go, with password authentication.
func TestOnlineSetiUnifiedCapacityAndCancellation(t *testing.T) {
 for _, mode := range []string{"socks5", "auto"} {
  t.Run(mode, func(t *testing.T) {
   reserved, err := net.Listen("tcp4", "127.0.0.1:0")
   if err != nil { t.Fatal(err) }
   address := reserved.Addr().String()
   reserved.Close()
   ctx, cancel := context.WithCancel(context.Background())
   defer cancel()
   done := make(chan error, 1)
   ready := make(chan struct{})
   go func() { done <- runUnifiedProxyServer(ctx, mode, []string{address}, nil, true, "u", "p", false, "", func([]string) { close(ready) }) }()
   select { case <-ready: case err := <-done: t.Fatal(err); case <-time.After(5*time.Second): t.Fatal("startup timed out") }
   clients := []net.Conn{}
   defer func() { for _, c := range clients { c.Close() } }()
   connect := func() net.Conn {
    c, err := net.DialTimeout("tcp4", address, time.Second)
    if err != nil { t.Fatal(err) }
    clients = append(clients, c)
    c.SetDeadline(time.Now().Add(5*time.Second))
    if _, err := c.Write([]byte{5,1,2}); err != nil { t.Fatal(err) }
    return c
   }
   auth := func(c net.Conn) {
    reply := make([]byte,2)
    if _, err := io.ReadFull(c,reply); err != nil || reply[1]!=2 { t.Fatalf("greeting at client %d: %v %v",len(clients),reply,err) }
    c.Write([]byte{1,1,'u',1,'p'})
    if _, err := io.ReadFull(c,reply); err != nil || reply[1]!=0 { t.Fatalf("auth: %v %v",reply,err) }
   }
   // A fixed expectation catches accidental reversion to the old 64-client limit.
   for i:=0; i<512; i++ { auth(connect()) }
   queued := connect()
   queued.SetReadDeadline(time.Now().Add(100*time.Millisecond))
   _, err = queued.Read(make([]byte,2))
   if e, ok := err.(net.Error); !ok || !e.Timeout() { t.Fatalf("overflow was reset: %v",err) }
   clients[0].Close()
   queued.SetReadDeadline(time.Now().Add(5*time.Second))
   auth(queued)
   // Stop while another client waits for capacity, not just while Accept blocks.
   waiting := connect()
   waiting.SetReadDeadline(time.Now().Add(100*time.Millisecond))
   _, err = waiting.Read(make([]byte,2))
   if e, ok := err.(net.Error); !ok || !e.Timeout() { t.Fatalf("expected bounded wait: %v",err) }
   cancel()
   select { case err := <-done: if err != nil { t.Fatal(err) }; case <-time.After(5*time.Second): t.Fatal("shutdown blocked") }
  })
 }
}
