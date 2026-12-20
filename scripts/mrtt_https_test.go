package main

import (
	"crypto/sha256"
	"encoding/base64"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"syscall"
	"testing"
)

func TestMRTTCallsDiagnostic(t *testing.T) {
	for _, kind := range []string{"reset", "dns", "timeout", "unreachable", "other"} {
		message := onlineSetiCallsDiagnostic(fmt.Errorf("private Calls messages.getCallToken: request failed [%s]", kind))
		if !strings.Contains(message, "VK") || strings.Contains(message, "private") || strings.Contains(message, "хеш") || (kind == "reset") != strings.Contains(message, "сброшено") {
			t.Fatal(kind)
		}
	}
	if onlineSetiCallsDiagnostic(fmt.Errorf("Calls auth: provider refused")) != "" {
		t.Fatal("provider refusal classified as network failure")
	}
}

func TestMRTTOnlineSetiRequestFailure(t *testing.T) {
	for err, expected := range map[error]string{
		fmt.Errorf("sensitive: %w", syscall.ECONNRESET): "reset",
		&net.DNSError{Name: "sensitive.invalid"}:        "dns",
		syscall.ENETUNREACH:                             "unreachable",
		syscall.ETIMEDOUT:                               "timeout",
		fmt.Errorf("sensitive"):                         "other",
	} {
		if got := onlineSetiRequestFailure(err); got != expected {
			t.Errorf("got %s, expected %s", got, expected)
		}
	}
}

func TestMRTTOnlineSetiHTTPS(t *testing.T) {
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusNoContent) }))
	defer srv.Close()
	digest := sha256.Sum256(srv.Certificate().Raw)
	t.Setenv("MRTT_BINDING_DNS_DOMAIN", "")
	t.Setenv("MRTT_BINDING_DNS_KEY", "")
	t.Setenv("MRTT_BINDING_URL", srv.URL+"/api/turn-binding")
	for _, provider := range []string{"vk", "max"} {
		t.Setenv("MRTT_BINDING_PROVIDER", provider)
		for _, correct := range []bool{true, false} {
			pin := digest
			if !correct {
				pin[0] ^= 1
			}
			t.Setenv("MRTT_BINDING_PIN", "sha256/"+base64.StdEncoding.EncodeToString(pin[:]))
			t.Setenv("MRTT_BINDING_GRANT", base64.RawURLEncoding.EncodeToString(make([]byte, 32)))
			b, err := loadTurnBinding("192.0.2.1:46000", nil)
			if err != nil || b == nil || b.dns != nil {
				t.Fatalf("%s binding: %v", provider, err)
			}
			resp, err := b.client.Get(b.endpoint)
			if resp != nil {
				resp.Body.Close()
			}
			if correct && (err != nil || resp.StatusCode != http.StatusNoContent) {
				t.Fatalf("%s valid pin failed: %v", provider, err)
			}
			if !correct && err == nil {
				t.Fatalf("%s accepted wrong pin", provider)
			}
		}
	}
}
