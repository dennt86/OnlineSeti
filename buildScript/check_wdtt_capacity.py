"""Reject APKs whose reachable WDTT proxy does not contain the capacity fix."""
from pathlib import Path
import sys
import zipfile

MARKER = b"onlineseti-unified-capacity-v2"

def check(path):
    with zipfile.ZipFile(path) as apk:
        libraries = [n for n in apk.namelist() if n.startswith("lib/") and n.endswith("/libwdttplus.so")]
        if not libraries:
            raise ValueError(f"{path}: missing WDTT native transport")
        for name in libraries:
            if MARKER not in apk.read(name):
                raise ValueError(f"{path}: {name} has no unified proxy capacity fix")
        print(f"Verified WDTT capacity fix: {path.name} ({len(libraries)} ABI)")

if __name__ == "__main__":
    paths = []
    for arg in sys.argv[1:]:
        path = Path(arg)
        # Gradle also emits instrumentation APKs, which contain tests only.
        # Explicit file arguments still receive the full strict check.
        if path.is_dir():
            paths.extend(
                apk for apk in path.rglob("*.apk")
                if "androidTest" not in apk.relative_to(path).parts
            )
        else:
            paths.append(path)
    if not paths:
        raise SystemExit("No APKs to verify")
    for path in paths:
        check(path)
