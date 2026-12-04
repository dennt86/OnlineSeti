package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	fhttp "github.com/bogdanfinn/fhttp"
	tlsclient "github.com/bogdanfinn/tls-client"
	"github.com/bogdanfinn/tls-client/profiles"
	"github.com/google/uuid"
)

const (
	wdttAutoJsClientID = "6287487"
	wdttAutoJsVersion = "5.285"
	wdttAutoJsOKKey = "CGMMEJLGDIHBABABA"
	wdttAutoJsMaxCredentials = 15
)

var wdttAutoJsOwnerState atomic.Pointer[wdttAutoJsOwner]

func setWdttAutoJsOwner(owner *wdttAutoJsOwner) { wdttAutoJsOwnerState.Store(owner) }

type wdttAutoJsOwner struct {
	client tlsclient.HttpClient
	profile Profile
	token string
	apiURL string
	sessionKey string
	conversationID string
	closeOnce sync.Once
}

type wdttAutoJsSession struct {
	apiURL string
	sessionKey string
}

// startWdttAutoJs creates one owner call for this tunnel lifetime. Each worker
// group then opens its own Calls session and fetches independent TURN credentials.
func startWdttAutoJs(ctx context.Context, token, fingerprint string) (*wdttAutoJsOwner, error) {
	token = strings.TrimSpace(token)
	if token == "" {
		return nil, errors.New("VK account token is missing; relink the VK account")
	}
	profile := getRandomProfile()
	if strings.TrimSpace(fingerprint) != "" {
		SetActiveFingerprint(fingerprint)
		profile = getRandomProfile()
	}
	client, err := tlsclient.NewHttpClient(tlsclient.NewNoopLogger(),
		tlsclient.WithTimeoutSeconds(20), tlsclient.WithClientProfile(profiles.Chrome_146))
	if err != nil {
		return nil, fmt.Errorf("initialize VK Calls client: %w", err)
	}
	owner := &wdttAutoJsOwner{client: client, profile: profile, token: token}
	session, err := owner.openSession(ctx, uuid.NewString())
	if err != nil {
		return nil, fmt.Errorf("open VK Calls owner session: %w", err)
	}
	owner.apiURL, owner.sessionKey = session.apiURL, session.sessionKey
	info, err := owner.post(ctx, owner.apiURL, url.Values{
		"method": {"system.getInfo"}, "format": {"JSON"},
		"application_key": {wdttAutoJsOKKey}, "session_key": {owner.sessionKey},
	})
	if err != nil { return nil, fmt.Errorf("verify VK Calls session: %w", err) }
	if _, ok := info["serverTime"]; !ok { return nil, errors.New("VK Calls session response has no server time") }
	owner.conversationID = uuid.NewString()
	payload, _ := json.Marshal(map[string]any{
		"is_video": true, "with_join_link": true, "join_by_link": true,
		"community_user_id": 0, "caller_app_id": 6287487,
	})
	call, err := owner.post(ctx, owner.apiURL, url.Values{
		"conversationId": {owner.conversationID}, "isVideo": {"true"}, "protocolVersion": {"5"},
		"createJoinLink": {"true"}, "payload": {string(payload)}, "onlyAdminCanShareMovie": {"false"},
		"externalIds": {""}, "method": {"vchat.startConversation"}, "format": {"JSON"},
		"application_key": {wdttAutoJsOKKey}, "session_key": {owner.sessionKey},
	})
	if err != nil { return nil, fmt.Errorf("create VK owner call: %w", err) }
	if _, err = requiredAutoJsString(call, "join_link"); err != nil { return nil, err }
	log.Printf("[VK JS] Звонок VK создан")
	log.Printf("[VK JS] Владелец удерживает звонок до отключения")
	return owner, nil
}

func (owner *wdttAutoJsOwner) credentials(ctx context.Context, credentialID int) (fetchedTurnCredentials, error) {
	if credentialID < 1 || credentialID > wdttAutoJsMaxCredentials {
		return fetchedTurnCredentials{}, fmt.Errorf("VK Auto JS credential group %d exceeds supported range", credentialID)
	}
	session, err := owner.openSession(ctx, uuid.NewString())
	if err != nil { return fetchedTurnCredentials{}, fmt.Errorf("open independent VK Calls session: %w", err) }
	params, err := owner.post(ctx, session.apiURL, url.Values{
		"conversationId": {owner.conversationID}, "method": {"vchat.getConversationParams"},
		"format": {"JSON"}, "application_key": {wdttAutoJsOKKey}, "session_key": {session.sessionKey},
	})
	if err != nil { return fetchedTurnCredentials{}, fmt.Errorf("get VK TURN parameters: %w", err) }
	turn, ok := params["turn_server"].(map[string]any)
	if !ok { return fetchedTurnCredentials{}, errors.New("VK Calls response has no TURN server") }
	username, err := requiredAutoJsString(turn, "username"); if err != nil { return fetchedTurnCredentials{}, err }
	password, err := requiredAutoJsString(turn, "credential"); if err != nil { return fetchedTurnCredentials{}, err }
	rawURLs, ok := turn["urls"].([]any)
	if !ok || len(rawURLs) == 0 || len(rawURLs) > 16 { return fetchedTurnCredentials{}, errors.New("VK Calls returned invalid TURN URLs") }
	urls := make([]string, 0, len(rawURLs))
	for _, value := range rawURLs {
		address, ok := value.(string); if !ok { continue }
		urls = append(urls, address)
	}
	addresses := turnURLsToAddresses(urls)
	if len(addresses) == 0 { return fetchedTurnCredentials{}, errors.New("VK Calls returned no usable TURN URLs") }
	lifetime := 9 * time.Minute
	if seconds, ok := turn["lifetime"].(float64); ok && seconds > 0 { lifetime = time.Duration(seconds) * time.Second }
	log.Printf("[VK JS] Креды аккаунта %d/%d готовы", credentialID, wdttAutoJsMaxCredentials)
	return fetchedTurnCredentials{Username: username, Password: password, ServerAddrs: addresses,
		Lifetime: lifetime, Provider: "account-auto-js"}, nil
}

func (owner *wdttAutoJsOwner) openSession(ctx context.Context, deviceID string) (wdttAutoJsSession, error) {
	response, err := owner.post(ctx,
		"https://api.vk.ru/method/messages.getCallToken?v="+wdttAutoJsVersion+"&client_id="+wdttAutoJsClientID,
		url.Values{"env": {"production"}, "access_token": {owner.token}})
	if err != nil { return wdttAutoJsSession{}, fmt.Errorf("get VK Calls token: %w", err) }
	data, ok := response["response"].(map[string]any)
	if !ok { return wdttAutoJsSession{}, errors.New("VK Calls token response is invalid") }
	callToken, err := requiredAutoJsString(data, "token"); if err != nil { return wdttAutoJsSession{}, err }
	apiURL := "https://calls.okcdn.ru/fb.do"
	if value, ok := data["api_base_url"].(string); ok && strings.TrimSpace(value) != "" { apiURL = value }
	apiURL, err = validatedWdttAutoJsAPIURL(apiURL)
	if err != nil {
		return wdttAutoJsSession{}, err
	}
	sessionData, _ := json.Marshal(map[string]any{
		"auth_token": callToken, "version": 3, "device_id": deviceID, "client_version": "1.0.1",
	})
	login, err := owner.post(ctx, apiURL, url.Values{
		"session_data": {string(sessionData)}, "device_id": {deviceID}, "verification_supported": {"true"},
		"verification_supported_v": {"1"}, "client": {"test"}, "gen_token": {"true"},
		"method": {"auth.anonymLogin"}, "format": {"JSON"}, "application_key": {wdttAutoJsOKKey},
	})
	if err != nil { return wdttAutoJsSession{}, fmt.Errorf("VK Calls login: %w", err) }
	sessionKey, err := requiredAutoJsString(login, "session_key")
	if err != nil { return wdttAutoJsSession{}, err }
	return wdttAutoJsSession{apiURL: apiURL, sessionKey: sessionKey}, nil
}

func validatedWdttAutoJsAPIURL(value string) (string, error) {
	parsed, err := url.Parse(value)
	if err != nil {
		return "", errors.New("VK Calls returned an untrusted API address")
	}
	host := strings.ToLower(parsed.Hostname())
	allowedHost := host == "api.ok.ru" || host == "okcdn.ru" || strings.HasSuffix(host, ".okcdn.ru")
	allowedPath := parsed.Path == "" || parsed.Path == "/" || parsed.Path == "/fb.do"
	if parsed.Scheme != "https" || !allowedHost || !allowedPath || parsed.User != nil ||
		parsed.Port() != "" || parsed.RawQuery != "" || parsed.Fragment != "" {
		return "", errors.New("VK Calls returned an untrusted API address")
	}
	// VK may return the Calls API origin without its endpoint path. Match the
	// validated CSQTT flow and always post to the supported fb.do endpoint.
	parsed.Path = "/fb.do"
	parsed.RawPath = ""
	return parsed.String(), nil
}

func (owner *wdttAutoJsOwner) post(ctx context.Context, endpoint string, fields url.Values) (map[string]any, error) {
	req, err := fhttp.NewRequestWithContext(ctx, fhttp.MethodPost, endpoint, strings.NewReader(fields.Encode()))
	if err != nil { return nil, err }
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Accept", "*/*")
	req.Header.Set("Origin", "https://vk.ru")
	req.Header.Set("Referer", "https://vk.ru/")
	// VK API and OK Calls are different sites. Match the browser request
	// metadata used by CSQTT so calls.okcdn.ru does not receive a same-site
	// declaration for a request originating from vk.ru.
	secFetchSite := "cross-site"
	if parsed, parseErr := url.Parse(endpoint); parseErr == nil {
		host := strings.ToLower(parsed.Hostname())
		if host == "vk.ru" || strings.HasSuffix(host, ".vk.ru") {
			secFetchSite = "same-site"
		}
	}
	req.Header.Set("Sec-Fetch-Site", secFetchSite)
	req.Header.Set("Sec-Fetch-Mode", "cors")
	req.Header.Set("Sec-Fetch-Dest", "empty")
	req.Header.Set("Priority", "u=1, i")
	applyBrowserProfileFhttp(req, owner.profile)
	response, err := owner.client.Do(req)
	if err != nil { return nil, err }
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 { return nil, fmt.Errorf("HTTP %d", response.StatusCode) }
	var result map[string]any
	if err = json.NewDecoder(response.Body).Decode(&result); err != nil {
		parsed, _ := url.Parse(endpoint)
		return nil, fmt.Errorf("decode VK Calls %s response from %s%s (HTTP %d, %s): %w",
			fields.Get("method"), parsed.Hostname(), parsed.EscapedPath(), response.StatusCode,
			response.Header.Get("Content-Type"), err)
	}
	if apiErr, ok := result["error"].(map[string]any); ok {
		return nil, fmt.Errorf("VK Calls API error %v: %s", apiErr["error_code"], safeAutoJsText(apiErr["error_msg"]))
	}
	return result, nil
}

func (owner *wdttAutoJsOwner) close() {
	owner.closeOnce.Do(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 7*time.Second)
		defer cancel()
		_, err := owner.post(ctx, owner.apiURL, url.Values{
			"conversationId": {owner.conversationID}, "reason": {"HUNGUP"},
			"method": {"vchat.hangupConversation"}, "format": {"JSON"},
			"application_key": {wdttAutoJsOKKey}, "session_key": {owner.sessionKey},
		})
		if err != nil { log.Printf("[VK JS] Владелец не смог завершить звонок: %s", safeAutoJsText(err.Error())) }
		log.Printf("[VK JS] Владелец вышел из звонка")
	})
}

func requiredAutoJsString(value map[string]any, key string) (string, error) {
	result, ok := value[key].(string)
	if !ok || strings.TrimSpace(result) == "" { return "", fmt.Errorf("VK Calls response has no %s", key) }
	return result, nil
}

func safeAutoJsText(value any) string {
	text := strings.NewReplacer("\n", " ", "\r", " ", "|", "/").Replace(fmt.Sprint(value))
	if len(text) > 180 { return text[:180] }
	return text
}
