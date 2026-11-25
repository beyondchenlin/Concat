# SPDX-License-Identifier: AGPL-3.0-or-later
"""Exact exceptions for effective product locales and historical identity markers.

This is a static preflight, not runtime UI or installation acceptance.
Never generate or approve exceptions from the current candidate.
"""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import sys
from bkcut_locale_check import load_layer, read_effective, strict_json

LEGACY = re.compile(r"(?i)(?<![A-Za-z0-9])(?:Concat|BK[- ]?CAT)(?![A-Za-z0-9])")


def digest(value):
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def check(root, registry):
    if registry["schema"] != 1:
        raise ValueError("unsupported brand exception schema")
    exceptions = {}
    for item in registry["localeExceptions"]:
        slot = (item["language"], item["key"])
        if slot in exceptions or not item["reason"]:
            raise ValueError(f"duplicate or unjustified exception {slot}")
        exceptions[slot] = item
    directory = root / "src/crates/concat"
    layer = load_layer(directory / "product-locales/overlay.json")
    findings, used = [], set()
    for path in sorted((directory / "locales").glob("*.json")):
        for key, value in read_effective(path, layer).items():
            if not isinstance(value, str) or not LEGACY.search(value):
                continue
            slot = (path.stem, key)
            exception = exceptions.get(slot)
            if exception and digest(value) == exception["sha256"]:
                used.add(slot)
            else:
                findings.append({"language": path.stem, "key": key,
                                 "valueSha256": digest(value),
                                 "reason": "unreviewed legacy brand or changed exception"})
    for slot in sorted(set(exceptions) - used):
        findings.append({"language": slot[0], "key": slot[1],
                         "reason": "unused or changed exact exception"})
    for item in registry["requiredHistoricalMarkers"]:
        path = root / item["path"]
        # Exact full source line, unique occurrence. Keep old vault ABI intact.
        matches = sum(line.strip() == item["line"]
                      for line in path.read_text(encoding="utf-8").splitlines())
        if matches != 1:
            findings.append({"path": item["path"], "reason": "historical marker missing or changed",
                             "expectedOccurrences": 1, "actualOccurrences": matches})
    return {"scope": "effective locales and historical credential markers",
            "acceptedExceptions": len(used), "findings": findings,
            "sourceUiAcceptance": False, "installationAcceptance": False,
            "releaseApproved": False, "passed": not findings}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parent.parent)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    root = args.repo.resolve()
    result = check(root, strict_json(root / "scripts/bkcut-brand-exceptions.json"))
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        with args.out.open("x", encoding="utf-8") as out:
            json.dump(result, out, indent=2, ensure_ascii=False)
    print(json.dumps({k: v for k, v in result.items() if k != "findings"}, indent=2))
    print("findings:", len(result["findings"]))
    print(Counter(item.get("key", item.get("path")) for item in result["findings"]))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
