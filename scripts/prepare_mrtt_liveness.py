"""Give an awake MRTT stream one early retry without extending its dead timer."""
from pathlib import Path
import sys

source = Path(sys.argv[1]) / "liveness.go"
code = source.read_text(encoding="utf-8")
anchor = "\t\tp.nextKeepalive = now.Add(interval)"
retry = '''        // A pong normally arrives between ticks, so the second missed
        // probe may see 9.8s of silence instead of 10s. Aim for 12s
        // since last RX, keeping at least 2s between probes.
        retryAt := livenessTimeout - livenessWakeProbe - livenessTick
        if !sleeping && !now.Before(p.wakeUntil) && p.l.pongSeen.Load() &&
            st.silent >= 2*keepaliveInterval-livenessWakeProbe && st.silent < retryAt {
            interval = max(livenessWakeProbe, retryAt-st.silent)
        }
'''.replace("    ", "\t")
if code.count(anchor) != 1:
    raise SystemExit("Unexpected MRTT keepalive scheduler")
if retry not in code:
    source.write_text(code.replace(anchor, retry + anchor), encoding="utf-8", newline="\n")
