"""Check gh release view output before modifying an existing draft."""
import json
import re
import sys


def check_draft(record, tag, commit=None):
    if not isinstance(record, dict) or record.get("isDraft") is not True:
        raise ValueError("Expected an unpublished draft")
    if not tag or record.get("tagName") != tag:
        raise ValueError("Unexpected draft tag")
    if commit is not None:
        if not re.fullmatch(r"[a-f0-9]{40}", commit) or record.get("targetCommitish") != commit:
            raise ValueError("Draft target must match this workflow commit")


if __name__ == "__main__":
    try:
        check_draft(json.load(sys.stdin), *sys.argv[1:])
    except ValueError as exc:
        sys.exit(str(exc))
