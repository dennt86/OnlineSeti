"""Backport bounded recovery fixes from TARVIS v21 to the pinned WDTT client."""
from pathlib import Path
import sys

path = Path(sys.argv[1]) / "connection_policy.go"
source = path.read_text(encoding="utf-8")
replacements = [
    ('case "CONNECTION_ONLINE":\n\t\ta.blocked = false',
     'case "CONNECTION_ONLINE":\n\t\tif a.blocked { a.failures = 0; a.paused = false; a.next = time.Time{} }\n\t\ta.blocked = false'),
    ('case "DEVICE_WAKE", "RESUME":\n\t\ta.sleeping = false',
     'case "DEVICE_WAKE", "RESUME":\n\t\ta.sleeping = false\n\t\ta.failures = 0\n\t\ta.paused = false\n\t\ta.next = time.Time{}'),
    ('a.active == 0 && !a.paused', 'a.active == 0 && a.pending == 0 && !a.paused'),
    ('\t\t\ta.failures++\n\t\t\tif a.readyPaths', '\t\t\tif !l.ready { a.failures++ }\n\t\t\tif a.readyPaths'),
    ('if a.failures >= connectionAttemptBudget {', 'if !l.ready && a.failures >= connectionAttemptBudget {'),
    ('\t\t} else {\n\t\t\ta.failures++\n\t\t\t// Authentication', '\t\t} else if !l.ready {\n\t\t\ta.failures++\n\t\t\t// Authentication'),
]
for old, new in replacements:
    if source.count(old) != 1:
        raise SystemExit(f"WDTT recovery source changed: {old!r}")
    source = source.replace(old, new, 1)
path.write_text(source, encoding="utf-8", newline="\n")
