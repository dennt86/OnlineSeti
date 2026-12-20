"""Classify provider request errors without logging the URL, payload or raw exception."""
from pathlib import Path
import sys

source = Path(sys.argv[1]) / "turn_account.go"
text = source.read_text(encoding="utf-8")
before = 'return nil, fmt.Errorf("Calls %s: request failed", method)'
after = 'return nil, fmt.Errorf("Calls %s: request failed [%s]", method, onlineSetiRequestFailure(err))'
if before in text:
    if text.count(before) != 1 or text.count('import (') != 1:
        raise SystemExit("Unexpected MRTT provider source layout")
    text = text.replace(before, after).replace('import (', 'import (\n\t"syscall"')
    text += """
func onlineSetiRequestFailure(err error) string {
    var dns *net.DNSError
    var network net.Error
    switch {
    case errors.As(err, &dns):
        return "dns"
    case errors.Is(err, syscall.ECONNRESET):
        return "reset"
    case errors.Is(err, syscall.ENETUNREACH):
        return "unreachable"
    case errors.As(err, &network) && network.Timeout():
        return "timeout"
    default:
        return "other"
    }
}
"""
    source.write_text(text, encoding="utf-8", newline="\n")
elif after not in text:
    raise SystemExit("MRTT provider request error handler changed")

diag = source.with_name("netdiag.go")
code = diag.read_text(encoding="utf-8")
anchor = 'rep.step("turn", diagFail, "VK не выдал доступ к TURN: "+'
if 'func onlineSetiCallsDiagnostic(' not in code:
    if code.count(anchor) != 1:
        raise SystemExit("Unexpected MRTT network diagnostic layout")
    code = code.replace(anchor, '''if message := onlineSetiCallsDiagnostic(err); message != "" {
            rep.step("turn", diagFail, message)
            return diagVerdict{Code: "vk_network", Sev: "error", Title: "Нет связи с VK Звонками",
                Text: message, Facts: facts}
        }
        ''' + anchor)
    code += '''
func onlineSetiCallsDiagnostic(err error) string {
    if err == nil || !strings.Contains(err.Error(), "Calls ") || !strings.Contains(err.Error(), ": request failed [") {
        return ""
    }
    if strings.Contains(err.Error(), "request failed [reset]") {
        return "Соединение с VK Звонками сброшено. Повторите попытку в другой сети."
    }
    return "Не удалось связаться с VK Звонками. Проверьте подключение к интернету."
}
'''
    diag.write_text(code, encoding="utf-8", newline="\n")
