"""Give an awake MRTT stream one early retry without extending its dead timer."""
from pathlib import Path
import sys

source = Path(sys.argv[1]) / "liveness.go"
code = source.read_text(encoding="utf-8")
anchor = "\t\tp.nextKeepalive = now.Add(interval)"
retry = '''        // OnlineSeti: a probe at 15s can lose the race with the dead timer.
        // Pull it forward only after two quiet intervals on a known pong server.
        // Keep the wake burst, sleep cadence and lastRx untouched.
        if !sleeping && !now.Before(p.wakeUntil) && p.l.pongSeen.Load() &&
            st.silent >= 2*keepaliveInterval && st.silent < 2*keepaliveInterval+livenessWakeProbe {
            interval = livenessWakeProbe
        }
'''.replace("    ", "\t")
if code.count(anchor) != 1:
    raise SystemExit("Unexpected MRTT keepalive scheduler")
if retry not in code:
    source.write_text(code.replace(anchor, retry + anchor), encoding="utf-8", newline="\n")
