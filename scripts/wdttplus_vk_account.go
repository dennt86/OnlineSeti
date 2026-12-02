package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"strings"
	"sync"
	"time"
)

const accountTurnCredsLifetime = 9 * time.Minute

type turnCredsPayload struct {
	User string   `json:"u"`
	Pass string   `json:"p"`
	URLs []string `json:"urls"`
	Link string   `json:"-"`
}

type cachedAccountTurnCreds struct {
	payload   turnCredsPayload
	expiresAt time.Time
}

var (
	TurnCredsResultChan = make(chan turnCredsPayload, 1)
	accountTurnMu       sync.Mutex
	accountRequestMu    sync.Mutex
	accountTurnCache    = map[string]cachedAccountTurnCreds{}
)

func handleTurnCredsStdinLine(line string) {
	line = strings.TrimPrefix(line, "TURN_CREDS|")
	if strings.HasPrefix(line, "error:") {
		drainTurnCredsResult()
		TurnCredsResultChan <- turnCredsPayload{}
		return
	}
	parts := strings.SplitN(line, "|", 2)
	if len(parts) != 2 || !validAccountCallHash(parts[0]) {
		return
	}
	raw, err := base64.StdEncoding.DecodeString(parts[1])
	if err != nil {
		log.Printf("[VK Auth] Account TURN response rejected (invalid encoding)")
		return
	}
	var payload turnCredsPayload
	if err := json.Unmarshal(raw, &payload); err != nil || !validTurnCreds(payload) {
		log.Printf("[VK Auth] Account TURN response rejected (invalid payload)")
		return
	}
	payload.URLs = turnURLsToAddresses(payload.URLs)
	payload.Link = parts[0]
	accountTurnMu.Lock()
	accountTurnCache[parts[0]] = cachedAccountTurnCreds{payload: cloneTurnCreds(payload), expiresAt: time.Now().Add(accountTurnCredsLifetime)}
	accountTurnMu.Unlock()
	drainTurnCredsResult()
	TurnCredsResultChan <- payload
	log.Printf("[VK Auth] Account TURN credentials received (servers=%d)", len(payload.URLs))
}

func requestAccountTurnCreds(ctx context.Context, link string, streamID int) (string, string, []string, error) {
	if user, pass, urls, ok := getCachedAccountTurnCreds(link); ok {
		return user, pass, urls, nil
	}
	accountRequestMu.Lock()
	defer accountRequestMu.Unlock()
	if user, pass, urls, ok := getCachedAccountTurnCreds(link); ok {
		return user, pass, urls, nil
	}
	drainTurnCredsResult()
	fmt.Printf("VK_AUTH_REQUIRED|%s\n", link)
	log.Printf("[STREAM %d] [VK Auth] Waiting for account confirmation in the app", streamID)
	waitCtx, cancel := context.WithTimeout(ctx, 5*time.Minute)
	defer cancel()
	select {
	case payload := <-TurnCredsResultChan:
		if payload.Link != link || !validTurnCreds(payload) {
			return "", "", nil, fmt.Errorf("VK account confirmation was cancelled or returned no TURN credentials")
		}
		payload.URLs = turnURLsToAddresses(payload.URLs)
		accountTurnMu.Lock()
		accountTurnCache[link] = cachedAccountTurnCreds{payload: cloneTurnCreds(payload), expiresAt: time.Now().Add(accountTurnCredsLifetime)}
		accountTurnMu.Unlock()
		return payload.User, payload.Pass, cloneStringSlice(payload.URLs), nil
	case <-waitCtx.Done():
		return "", "", nil, fmt.Errorf("VK account confirmation timed out: %w", waitCtx.Err())
	}
}

func fetchAccountVkCreds(ctx context.Context, link string, streamID int) (string, string, []string, error) {
	return requestAccountTurnCreds(ctx, link, streamID)
}

func getCachedAccountTurnCreds(link string) (string, string, []string, bool) {
	accountTurnMu.Lock()
	defer accountTurnMu.Unlock()
	entry, ok := accountTurnCache[link]
	if !ok {
		return "", "", nil, false
	}
	if time.Now().After(entry.expiresAt) {
		delete(accountTurnCache, link)
		return "", "", nil, false
	}
	return entry.payload.User, entry.payload.Pass, cloneStringSlice(entry.payload.URLs), true
}

func drainTurnCredsResult() {
	select {
	case <-TurnCredsResultChan:
	default:
	}
}

func cloneTurnCreds(payload turnCredsPayload) turnCredsPayload {
	return turnCredsPayload{User: payload.User, Pass: payload.Pass, URLs: cloneStringSlice(payload.URLs), Link: payload.Link}
}

func turnURLsToAddresses(urls []string) []string {
	addresses := make([]string, 0, len(urls))
	for _, value := range urls {
		value = strings.TrimSpace(value)
		value = strings.Split(value, "?")[0]
		value = strings.TrimPrefix(strings.TrimPrefix(value, "turn:"), "turns:")
		if value != "" {
			addresses = append(addresses, value)
		}
	}
	return addresses
}

func validTurnCreds(payload turnCredsPayload) bool {
	if strings.TrimSpace(payload.User) == "" || strings.TrimSpace(payload.Pass) == "" || len(payload.URLs) == 0 || len(payload.URLs) > 16 {
		return false
	}
	for _, value := range payload.URLs {
		if strings.HasPrefix(value, "turn:") || strings.HasPrefix(value, "turns:") {
			continue
		}
		if _, _, err := net.SplitHostPort(value); err != nil {
			return false
		}
	}
	return true
}

func validAccountCallHash(value string) bool {
	if len(value) < 16 || len(value) > 512 {
		return false
	}
	for _, c := range value {
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-') {
			return false
		}
	}
	return true
}
