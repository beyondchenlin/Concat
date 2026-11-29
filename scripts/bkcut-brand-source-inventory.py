# SPDX-License-Identifier: AGPL-3.0-or-later
"""Inventory legacy brand occurrences in source and identity metadata.

Results are candidates for exact manual review, not an automatic waiver.
Unreviewed candidates must never be treated as release acceptance.
"""
import argparse
from bisect import bisect_right
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

BRAND = re.compile(r"(?i)(?<![A-Za-z0-9])(?:Concat|BK[- ]?CAT)(?![A-Za-z0-9])")
LITERAL = re.compile(r'"(?:[^"\\]|\\.)*"')
IDENTITY = {
    "assets/windows/concat.iss", "assets/windows/concat.wxs",
    "assets/windows/install-directory-guard.iss",
    "assets/linux/nfpm.yaml",
    "src/crates/concat/build.rs", "src/crates/concat-host/src/dirs.rs",
    "src/crates/concat-host/src/updates.rs", "src/crates/concat-agent/src/credentials.rs",
    "src/crates/concat-agent/src/credentials/windows.rs",
}



# These token starts are enough to find actual literal boundaries without
# treating comments, Rust lifetimes, or an escaped quotation as branding.
_RUST_TOKEN = re.compile(
    r'//|/\*|(?<![A-Za-z0-9_])(?:br|cr|r)(?P<hashes>#{0,255})"|'
    r'(?P<char>\x27(?:\\(?:u\{[0-9A-Fa-f_]+\}|x[0-9A-Fa-f]{2}|[^\r\n])|[^\\\x27\r\n])\x27)|"'
)


def rust_brand_lines(source):
    """Return one-based lines with a literal legacy-brand hit.

    This is an inventory of source spelling, not a Rust compiler or a
    validator of computed strings. A malformed unterminated token fails
    closed. Exact registry counts are still independently required.
    """
    starts = [0] + [m.end() for m in re.finditer("\n", source)]
    hits = set()
    cursor = 0
    while token := _RUST_TOKEN.search(source, cursor):
        start, cursor = token.start(), token.end()
        spelling = token.group()
        if spelling == "//":
            end = source.find("\n", cursor)
            cursor = len(source) if end < 0 else end + 1
            continue
        if spelling == "/*":
            depth = 1
            while depth:
                part = re.search(r"/\*|\*/", source[cursor:])
                if not part:
                    raise ValueError("unterminated Rust block comment")
                cursor += part.end()
                depth += 1 if part.group() == "/*" else -1
            continue
        if token.group("char") is not None:
            continue
        if token.group("hashes") is not None:
            closing = '"' + token.group("hashes")
            end = source.find(closing, cursor)
            if end < 0:
                raise ValueError("unterminated Rust raw string")
            content_start = cursor
            cursor = end + len(closing)
        else:
            content_start = cursor
            end = cursor
            while end < len(source):
                if source[end] == "\\":
                    end += 2
                elif source[end] == '"':
                    break
                else:
                    end += 1
            if end >= len(source):
                raise ValueError("unterminated Rust string")
            cursor = end + 1
        for match in BRAND.finditer(source, content_start, end):
            hits.add(bisect_right(starts, match.start()))
    return hits


def scope(path):
    suffix = Path(path).suffix
    if path in IDENTITY:
        return "identity"
    if path.startswith(".github/workflows/") and suffix in {".yml", ".yaml"}:
        return "release-workflow"
    if path.startswith("src/agent-runtime/src/") and suffix in {".ts", ".js", ".html"}:
        return "agent-runtime"
    if path.startswith("assets/") and suffix in {".plist", ".desktop", ".xml", ".json", ".yaml", ".yml"}:
        return "metadata"
    if path.startswith("src/crates/concat/ui/") and suffix == ".slint":
        return "desktop-ui"
    if path.startswith("src/crates/concat/src/") and suffix == ".rs":
        return "desktop-rust"
    if path.startswith(("android-native/", "src/crates/concat-android/")) and suffix in {
        ".kt", ".java", ".xml", ".kts", ".rs"
    }:
        return "android"
    if (suffix == ".rs" and re.fullmatch(r"src/crates/concat-[^/]+/src/.+\.rs", path)
            and not any(part in {"vendor", "third_party", "fixtures"} for part in Path(path).parts)):
        return "shared-rust"
    return None


def scan(root):
    # Read tracked paths only, never installed data, profiles or key stores.
    files = subprocess.check_output(["git", "-C", str(root), "ls-files", "-z"]).decode("utf-8").split("\0")
    rows = []
    for path in sorted(set(files) - {""}):
        category = scope(path)
        if not category:
            continue
        source = root / path
        if not source.is_file():
            rows.append({"scope": category, "path": path, "reason": "tracked source missing"})
            continue
        try:
            content = source.read_text(encoding="utf-8-sig")
            lines = content.splitlines()
            literal_hits = rust_brand_lines(content) if category in {"shared-rust", "desktop-rust"} else set()
        except (UnicodeError, ValueError):
            rows.append({"scope": category, "path": path, "reason": "unreadable or unlexable source"})
            continue
        if category in {"shared-rust", "desktop-rust"}:
            lines = content.split("\n")
        for number, line in enumerate(lines, 1):
            context = line.strip()
            previous_line_rule = (
                category != "shared-rust"
                and not context.startswith(("//", "/*", "*", ";", "<!--", "-->", "# "))
                and (category not in {"desktop-rust", "desktop-ui"} or LITERAL.search(context))
                and BRAND.search(context)
            )
            if number in literal_hits or previous_line_rule:
                rows.append({"scope": category, "path": path, "line": number, "context": context,
                             "contextSha256": hashlib.sha256(context.encode()).hexdigest(),
                             "reason": "candidate; not release-approved"})
    return rows


def evaluate(rows, registry):
    """Compare exact tracked contexts. Only individually justified approved
    exceptions count as accepted; pending contexts remain release blockers."""
    actual = Counter((row["path"], row.get("contextSha256", "")) for row in rows)
    expected = {}
    for entry in registry["contexts"]:
        key = (entry["path"], entry["contextSha256"])
        if (not re.fullmatch(r"[0-9a-f]{64}", key[1]) or not key[0] or key in expected
                or not entry.get("reason") or entry["status"] not in {"approved_compat", "pending", "deferred_identity"}):
            raise ValueError(f"invalid source review entry: {key}")
        if entry["count"] <= 0:
            raise ValueError(f"invalid source review count: {key}")
        if entry["status"] == "deferred_identity":
            if entry.get("requiredGate") not in {"G3I", "G4"}:
                raise ValueError(f"invalid deferred identity gate: {key}")
        elif "requiredGate" in entry:
            raise ValueError(f"non-deferred entry carries a deferred gate: {key}")
        expected[key] = entry
    unmatched = []
    pending = []
    deferred = []
    approved = 0
    for key, count in actual.items():
        item = expected.get(key)
        if item is None or item["count"] != count:
            unmatched.append({"path": key[0], "contextSha256": key[1], "count": count,
                              "reason": "new, changed or duplicate occurrence"})
        elif item["status"] == "pending":
            pending.append(item)
        elif item["status"] == "deferred_identity":
            deferred.append(item)
        else:
            approved += count
    for key in expected.keys() - actual.keys():
        unmatched.append({"path": key[0], "contextSha256": key[1],
                          "reason": "stale reviewed occurrence"})
    return {"approvedOccurrences": approved, "pendingContexts": pending,
            "deferredIdentityContexts": deferred,
            "deferredIdentityCount": len(deferred),
            "unmatchedContexts": unmatched, "inventoryMatched": not unmatched,
            # Review completeness is not release permission, nor a substitute
            # for verifying the isolated runtime and release guards.
            "allContextsDispositioned": not pending and not unmatched,
            "sourceGatePassed": not pending and not unmatched and not deferred}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parent.parent)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--registry", type=Path)
    parser.add_argument("--strict", action="store_true", help="fail on pending, unmatched or deferred formal identity contexts")
    args = parser.parse_args()
    rows = scan(args.repo.resolve())
    counts = dict(Counter(row["scope"] for row in rows))
    result = {"scope": "tracked desktop, shared Rust, Android and identity source candidates",
              "counts": counts, "candidateCount": len(rows), "candidates": rows,
              "manualReviewRequired": bool(rows), "releaseApproved": False}
    if args.registry:
        with args.registry.open(encoding="utf-8") as review:
            result.update(evaluate(rows, json.load(review)))
    elif args.strict:
        parser.error("--strict requires --registry")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open("x", encoding="utf-8") as out:
        json.dump(result, out, indent=2, ensure_ascii=False)
    print(json.dumps({k: v for k, v in result.items() if k not in {"candidates", "pendingContexts", "unmatchedContexts", "deferredIdentityContexts"}}, indent=2))
    if args.registry:
        print("Pending contexts:", len(result["pendingContexts"]), "unmatched:", len(result["unmatchedContexts"]))
        if not result["inventoryMatched"] or (args.strict and not result["sourceGatePassed"]):
            return 1
    # An inventory never claims final brand acceptance.
    return 0


if __name__ == "__main__":
    sys.exit(main())
