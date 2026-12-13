"""Patch the pinned WDTT Plus client with the Android VK account bridge."""
from pathlib import Path
import sys

root = Path(sys.argv[1])
main = root / "main.go"
creds = root / "creds.go"

s = main.read_text(encoding="utf-8")
old = 'SocksPassword        string         `json:"socks_password,omitempty"`'
if 'VkAuth               string `json:"vk_auth,omitempty"`' not in s:
    assert s.count(old) == 1
    s = s.replace(old, old + '\n\tVkAuth               string `json:"vk_auth,omitempty"`')
if 'VkAccessToken        string `json:"vk_access_token,omitempty"`' not in s:
    marker = 'VkAuth               string `json:"vk_auth,omitempty"`'
    assert s.count(marker) == 1
    s = s.replace(marker, marker + '\n\tVkAccessToken        string `json:"vk_access_token,omitempty"`')
old = 'var vkCallsPreflightEnabled atomic.Bool'
if 'var vkAuthModeValue atomic.Value' not in s:
    assert s.count(old) == 1
    s = s.replace(old, old + '\nvar vkAuthModeValue atomic.Value')
old = 'vkCallsPreflightEnabled.Store(true)'
if 'vkAuthModeValue.Store("anonymous")' not in s:
    assert s.count(old) == 1
    s = s.replace(old, old + '\n\tvkAuthModeValue.Store("anonymous")')
old = 'func getCaptchaMode() string {'
assert s.count(old) == 1
auth_funcs = '''func setVkAuthMode(mode string) {
    mode = strings.ToLower(strings.TrimSpace(mode))
    if mode == "account" || mode == "auto_js" { vkAuthModeValue.Store(mode) } else { vkAuthModeValue.Store("anonymous") }
}
func getVkAuthMode() string { mode, _ := vkAuthModeValue.Load().(string); if mode == "account" || mode == "auto_js" { return mode }; return "anonymous" }

'''
start = s.find("func setVkAuthMode(mode string) {")
if start >= 0:
    end = s.index("func getCaptchaMode() string {", start)
    s = s[:start] + auth_funcs + s[end:]
else:
    s = s.replace(old, auth_funcs + old)
old = '\t\t\t*connPassword = startupSecrets.ConnectionPassword'
assert s.count(old) == 1
s = s.replace(old, old + ('' if 'setVkAuthMode(startupSecrets.VkAuth)' in s else '\n\t\t\tsetVkAuthMode(startupSecrets.VkAuth)'))
old = '\tif *connPassword == "" {'
assert s.count(old) == 1
# Start the account-owned call only for a real tunnel run, after config/hash checks.
insert = '''\tif getVkAuthMode() == "auto_js" {
        owner, ownerErr := startWdttAutoJs(ctx, startupSecrets.VkAccessToken, GetActiveFingerprint())
        if ownerErr != nil {
            // Auto JS cannot use synthetic group labels as ordinary VK join links. Exit this
            // member cleanly so AutoSelector can keep routing through healthy profiles.
            log.Fatalf("[VK JS] Не удалось создать звонок аккаунта: %v", ownerErr)
        } else {
            setWdttAutoJsOwner(owner)
            defer func() { setWdttAutoJsOwner(nil); owner.close() }()
        }
    }
'''
s = s.replace(old, old if 'startWdttAutoJs(ctx' in s else insert + old)
old = 'case strings.HasPrefix(line, "CAPTCHA_RESULT|"):'
assert s.count(old) == 1
s = s.replace(old, old if 'case strings.HasPrefix(line, "TURN_CREDS|"):' in s else '''case strings.HasPrefix(line, "TURN_CREDS|"):
                handleTurnCredsStdinLine(line)
            case strings.HasPrefix(line, "CAPTCHA_RESULT|"):''')
main.write_text(s, encoding="utf-8")

s = creds.read_text(encoding="utf-8")
old = 'func fetchVkCreds(ctx context.Context, link string, streamID int) (fetchedTurnCredentials, error) {\n'
assert s.count(old) == 1
s = s.replace(old, old if 'owner.credentials(ctx, streamID/100)' in s else old + '''\tif getVkAuthMode() == "auto_js" {
        owner := wdttAutoJsOwnerState.Load()
        if owner != nil {
            credentials, autoErr := owner.credentials(ctx, streamID/100)
            if autoErr == nil { return credentials, nil }
            return fetchedTurnCredentials{}, fmt.Errorf("VK Auto JS TURN credentials: %w", autoErr)
        }
        return fetchedTurnCredentials{}, errors.New("VK Auto JS owner session is unavailable")
    }
    if getVkAuthMode() == "account" {
        user, pass, addrs, err := fetchAccountVkCreds(ctx, link, streamID)
        if err != nil { return fetchedTurnCredentials{}, err }
        return fetchedTurnCredentials{Username:user, Password:pass, ServerAddrs:addrs, Lifetime:9*time.Minute, Provider:"account-webview"}, nil
    }
''')
creds.write_text(s, encoding="utf-8")

for name in ("wdttplus_vk_account.go", "wdttplus_auto_js.go"):
    source = Path(__file__).with_name(name)
    target_name = "autojs.go" if name == "wdttplus_auto_js.go" else "vk_account.go"
    target = root / target_name
    if not target.exists():
        target.write_text(source.read_text(encoding="utf-8"), encoding="utf-8")
