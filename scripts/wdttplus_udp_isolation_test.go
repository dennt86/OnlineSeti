package main

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"testing"
	"time"
)

// Both clients and the echo service are local test fixtures. The association
// declares its source port explicitly. A zero-port request has different semantics.
func TestOnlineSetiDeclaredUDPPortIsolation(t *testing.T) {
	echo := startUDPEchoServer(t)
	defer echo.Close()
	local := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)}
	listen := func() *net.UDPConn {
		c, err := net.ListenUDP("udp4", local)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		return c
	}
	allowed, other := listen(), listen()
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	control, err := net.DialTimeout("tcp4", l.Addr().String(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer control.Close()
	peer, err := l.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	server := &socks5Server{dialer: systemSocksDialer{}, udpEnabled: true, authEnabled: true, username: "u", password: "p"}
	done := make(chan error, 1)
	go func() { done <- server.serveClient(context.Background(), peer) }()
	control.SetDeadline(time.Now().Add(3 * time.Second))
	port := allowed.LocalAddr().(*net.UDPAddr).Port
	if _, err = control.Write([]byte{5, 1, 2, 1, 1, 'u', 1, 'p', 5, 3, 0, 1, 127, 0, 0, 1, byte(port >> 8), byte(port)}); err != nil {
		t.Fatal(err)
	}
	assertReadBytes(t, control, []byte{5, 2, 1, 0})
	var reply [10]byte
	if _, err = io.ReadFull(control, reply[:]); err != nil || reply[1] != 0 || !net.IP(reply[4:8]).IsLoopback() {
		t.Fatalf("associate: %v %v", reply, err)
	}
	relay := &net.UDPAddr{IP: net.IP(reply[4:8]), Port: int(binary.BigEndian.Uint16(reply[8:]))}
	for _, client := range []*net.UDPConn{other, allowed, other, allowed} {
		packet, err := buildSocksUDPDatagram(echo.LocalAddr().(*net.UDPAddr), []byte("echo"))
		if err != nil {
			t.Fatal(err)
		}
		if _, err = client.WriteToUDP(packet, relay); err != nil {
			t.Fatal(err)
		}
		wait := 2 * time.Second
		if client == other {
			wait = 200 * time.Millisecond
		}
		client.SetReadDeadline(time.Now().Add(wait))
		var buf [1024]byte
		n, _, err := client.ReadFromUDP(buf[:])
		if client == other {
			if e, ok := err.(net.Error); !ok || !e.Timeout() {
				t.Fatalf("unexpected result on unassociated port: %v", err)
			}
			continue
		}
		if err != nil {
			t.Fatal(err)
		}
		_, body, err := parseSocksUDPDatagram(buf[:n])
		if err != nil || string(body) != "echo" {
			t.Fatalf("echo failed: %v", err)
		}
	}
	control.Close()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("association did not stop")
	}
}
