"""Patch the unified proxy that main.go actually starts, not just legacy SOCKS."""
from pathlib import Path
import sys

root = Path(sys.argv[1])
assert "runUnifiedProxyServer(" in (root / "main.go").read_text(encoding="utf-8")
path = root / "proxy_server.go"
source = path.read_text(encoding="utf-8")
replacements = [
    ('\t"io"\n', '\t"io"\n\t"log"\n'),
    ('const proxyMaxClients = 64', 'const proxyMaxClients = 512'),
    ('\tclientSlots := make(chan struct{}, proxyMaxClients)',
     '\tlog.Printf("[PROXY] onlineseti-unified-capacity-v2 max_clients=%d overflow=wait", proxyMaxClients)\n\tclientSlots := make(chan struct{}, proxyMaxClients)'),
    ('\t\t\tdefer accepts.Done()\n', '\t\t\tdefer accepts.Done()\n\t\t\tvar lastBusyLog time.Time\n'),
    ('''\t\t\t\tdefault:
\t\t\t\t\t_ = client.Close()
\t\t\t\t\tcontinue
\t\t\t\t}
\t\t\t\tclients.Add(1)''', '''\t\t\t\tdefault:
\t\t\t\t\tif time.Since(lastBusyLog) >= 30*time.Second {
\t\t\t\t\t\tlog.Printf("[PROXY] capacity reached (%d); waiting for a free connection slot", proxyMaxClients)
\t\t\t\t\t\tlastBusyLog = time.Now()
\t\t\t\t\t}
\t\t\t\t\t// One bounded waiting client per listener; no reset/retry storm.
\t\t\t\t\tselect {
\t\t\t\t\tcase clientSlots <- struct{}{}:
\t\t\t\t\tcase <-serverCtx.Done():
\t\t\t\t\t\t_ = client.Close()
\t\t\t\t\t\treturn
\t\t\t\t\t}
\t\t\t\t}
\t\t\t\tclients.Add(1)'''),
]
for before, after in replacements:
    assert source.count(before) == 1, f"Unified proxy source changed: {before!r}"
    source = source.replace(before, after, 1)
path.write_text(source, encoding="utf-8", newline="\n")
