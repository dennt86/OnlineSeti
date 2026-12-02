package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"testing"
	"time"
)

func TestHandleTurnCredsStdinLineCachesPrivateAccountCredentials(t *testing.T) {
	const hash = "AbCdEf0123456789_-"
	accountTurnMu.Lock()
	delete(accountTurnCache, hash)
	accountTurnMu.Unlock()
	drainTurnCredsResult()

	payload, err := json.Marshal(turnCredsPayload{
		User: "turn-user", Pass: "turn-secret", URLs: []string{"turn:relay.example:3478?transport=udp"},
	})
	if err != nil {
		t.Fatal(err)
	}
	handleTurnCredsStdinLine("TURN_CREDS|" + hash + "|" + base64.StdEncoding.EncodeToString(payload))

	got := <-TurnCredsResultChan
	if got.Link != hash || got.User != "turn-user" || got.Pass != "turn-secret" || len(got.URLs) != 1 || got.URLs[0] != "relay.example:3478" {
		t.Fatalf("TURN credentials = %#v", got)
	}
	user, pass, urls, ok := getCachedAccountTurnCreds(hash)
	if !ok || user != "turn-user" || pass != "turn-secret" || len(urls) != 1 || urls[0] != "relay.example:3478" {
		t.Fatalf("cached account credentials = %q, %q, %#v, %v", user, pass, urls, ok)
	}

	accountTurnMu.Lock()
	delete(accountTurnCache, hash)
	accountTurnMu.Unlock()
}

func TestFetchVkCredsUsesLinkedAccountTURNCache(t *testing.T) {
	const hash = "0123456789abcdef0123456789abcdef"
	accountTurnMu.Lock()
	accountTurnCache[hash] = cachedAccountTurnCreds{
		payload:   turnCredsPayload{User: "turn-user", Pass: "turn-secret", URLs: []string{"relay.example:3478"}},
		expiresAt: time.Now().Add(time.Minute),
	}
	accountTurnMu.Unlock()
	defer func() {
		accountTurnMu.Lock()
		delete(accountTurnCache, hash)
		accountTurnMu.Unlock()
		setVkAuthMode("anonymous")
	}()

	setVkAuthMode("account")
	got, err := fetchVkCreds(context.Background(), hash, 7)
	if err != nil {
		t.Fatal(err)
	}
	if got.Provider != "account-webview" || got.Username != "turn-user" || got.Password != "turn-secret" ||
		len(got.ServerAddrs) != 1 || got.ServerAddrs[0] != "relay.example:3478" {
		t.Fatalf("account TURN credentials = %#v", got)
	}
}

func TestValidAccountCallHash(t *testing.T) {
	for _, hash := range []string{"AbCdEf0123456789_-", "0123456789abcdef0123456789abcdef"} {
		if !validAccountCallHash(hash) {
			t.Errorf("valid hash rejected: %q", hash)
		}
	}
	for _, hash := range []string{"short", "0123456789abcdef/other", "0123456789abcdef|other", string(make([]byte, 513))} {
		if validAccountCallHash(hash) {
			t.Errorf("invalid hash accepted: %q", hash)
		}
	}
}
