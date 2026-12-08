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
