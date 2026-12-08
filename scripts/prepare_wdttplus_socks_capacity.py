"""Bound SOCKS clients without resetting every new connection at 64 active flows."""
from pathlib import Path
import sys

path = Path(sys.argv[1]) / "socks5_server.go"
source = path.read_text(encoding="utf-8")
assert source.count('\t"io"\n') == 1
source = source.replace('\t"io"\n', '\t"io"\n\t"log"\n', 1)
old = '\tvar clients sync.WaitGroup\n\tclientSlots := make(chan struct{}, 64)\n\tdefer clients.Wait()\n\tfor {\n\t\tclient, err := listener.Accept()'
new = '''\treturn server.serveListener(serverCtx, listener, 512)
}

// Reserve capacity before Accept: a busy proxy must apply backpressure rather
// than accept and reset connections, which looks like a dead tunnel to probes.
func (server *socks5Server) serveListener(ctx context.Context, listener net.Listener, capacity int) error {
\tserverCtx, cancel := context.WithCancel(ctx)
\tvar clients sync.WaitGroup
\tdefer func() { cancel(); _ = listener.Close(); clients.Wait() }()
\tstopListener := context.AfterFunc(serverCtx, func() { _ = listener.Close() })
\tdefer stopListener()
\tclientSlots := make(chan struct{}, capacity)
\tvar lastBusyLog time.Time
\tfor {
\t\tif len(clientSlots) == cap(clientSlots) && time.Since(lastBusyLog) >= 30*time.Second {
\t\t\tlog.Printf("[SOCKS] capacity reached (%d); waiting for a free connection slot", capacity)
\t\t\tlastBusyLog = time.Now()
\t\t}
\t\tselect {
\t\tcase clientSlots <- struct{}{}:
\t\tcase <-serverCtx.Done():
\t\t\treturn nil
\t\t}
\t\tclient, err := listener.Accept()'''
assert source.count(old) == 1, "SOCKS accept loop changed"
source = source.replace(old, new, 1)
old = '''\t\tselect {
\t\tcase clientSlots <- struct{}{}:
\t\tdefault:
\t\t\t_ = client.Close()
\t\t\tcontinue
\t\t}
\t\tclients.Add(1)'''
assert source.count(old) == 1, "SOCKS rejection block changed"
source = source.replace(old, '\t\tclients.Add(1)', 1)
path.write_text(source, encoding="utf-8", newline="\n")
