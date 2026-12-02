"""Add the Android account TURN bridge to the pinned WDTT Plus client source."""
from pathlib import Path
import sys

root = Path(sys.argv[1])
main = root / "main.go"
creds = root / "creds.go"

s = main.read_text(encoding="utf-8")
old = 'SocksPassword        string `json:"socks_password,omitempty"`'
assert s.count(old) == 1
s = s.replace(old, old + '\n\tVkAuth               string `json:"vk_auth,omitempty"`')
old = 'var vkCallsPreflightEnabled atomic.Bool'
assert s.count(old) == 1
s = s.replace(old, old + '\nvar vkAuthModeValue atomic.Value')
old = 'vkCallsPreflightEnabled.Store(true)'
assert s.count(old) == 1
s = s.replace(old, old + '\n\tvkAuthModeValue.Store("anonymous")')
old = 'func getCaptchaMode() string {'
assert s.count(old) == 1
s = s.replace(old, '''func setVkAuthMode(mode string) {
    if strings.EqualFold(strings.TrimSpace(mode), "account") {
        vkAuthModeValue.Store("account")
    } else {
        vkAuthModeValue.Store("anonymous")
    }
}

func getVkAuthMode() string {
    mode, _ := vkAuthModeValue.Load().(string)
    if mode == "account" { return mode }
    return "anonymous"
}

func getCaptchaMode() string {''')
old = 'case strings.HasPrefix(line, "CAPTCHA_RESULT|"):\n\t\t\t\tresult := parseCaptchaResultPayload(strings.TrimPrefix(line, "CAPTCHA_RESULT|"))'
assert s.count(old) == 1
s = s.replace(old, '''case strings.HasPrefix(line, "TURN_CREDS|"):
                handleTurnCredsStdinLine(line)
            case strings.HasPrefix(line, "CAPTCHA_RESULT|"):
\t\t\t\tresult := parseCaptchaResultPayload(strings.TrimPrefix(line, "CAPTCHA_RESULT|"))''')
old = '\t\t\t*connPassword = startupSecrets.ConnectionPassword'
assert s.count(old) == 1
s = s.replace(old, old + '\n\t\t\tsetVkAuthMode(startupSecrets.VkAuth)')
main.write_text(s, encoding="utf-8")

s = creds.read_text(encoding="utf-8")
old = 'func fetchVkCreds(ctx context.Context, link string, streamID int) (fetchedTurnCredentials, error) {\n'
assert s.count(old) == 1
s = s.replace(old, old + '''\tif getVkAuthMode() == "account" {
        user, pass, addrs, err := fetchAccountVkCreds(ctx, link, streamID)
        if err != nil { return fetchedTurnCredentials{}, err }
        return fetchedTurnCredentials{Username:user, Password:pass, ServerAddrs:addrs,
            Lifetime:9*time.Minute, Provider:"account-webview"}, nil
    }
''')
creds.write_text(s, encoding="utf-8")

account_source = Path(__file__).with_name("wdttplus_vk_account.go")
(root / "vk_account.go").write_text(account_source.read_text(encoding="utf-8"), encoding="utf-8")
