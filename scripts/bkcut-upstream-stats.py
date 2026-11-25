#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Repeatable, NUL-safe three-way upstream statistics. Does not check out or merge.
git merge-tree writes only candidate objects; it does not modify the index/worktree.
Use an independent evidence directory and frozen commit IDs.
"""
from __future__ import annotations

import argparse
import collections
import json
from pathlib import Path, PurePosixPath
import subprocess


def parse_name_status(raw: bytes) -> list[dict]:
    if not raw:
        return []
    fields = raw.decode("utf-8").split("\0")
    if fields.pop() != "":
        raise ValueError("unterminated name-status")
    rows = []
    i = 0
    while i < len(fields):
        status = fields[i]
        size = 2 if status.startswith(("R", "C")) else 1
        paths = fields[i + 1:i + 1 + size]
        if not status or len(paths) != size or any(not x for x in paths):
            raise ValueError("invalid name-status row")
        rows.append({"status": status, "paths": paths})
        i += size + 1
    return rows


def parse_numstat(raw: bytes) -> dict:
    if not raw:
        return {}
    fields = raw.decode("utf-8").split("\0")
    if fields.pop() != "":
        raise ValueError("unterminated numstat")
    stats = {}
    i = 0
    while i < len(fields):
        added, deleted, path = fields[i].split("\t", 2)
        i += 1
        if path:
            paths = (path,)
        else:
            paths = tuple(fields[i:i + 2])
            if len(paths) != 2 or not all(paths):
                raise ValueError("invalid rename/copy record")
            i += 2
        if paths in stats:
            raise ValueError("duplicate numstat row")
        stats[paths] = {
            "additions": None if added == "-" else int(added),
            "deletions": None if deleted == "-" else int(deleted),
            "binary": added == "-" or deleted == "-",
        }
    return stats


def parse_preview(raw: bytes, exit_code: int) -> tuple[str, list[str]]:
    if exit_code not in (0, 1):
        raise ValueError(f"merge-tree failed: {exit_code}")
    fields = raw.split(b"\0")
    oid = fields[0].decode("ascii")
    if len(oid) not in (40, 64) or any(c not in "0123456789abcdef" for c in oid):
        raise ValueError("invalid candidate tree")
    paths = []
    if exit_code == 1:
        for field in fields[1:]:
            if not field:
                break
            paths.append(field.decode("utf-8"))
        if not paths or len(paths) != len(set(paths)):
            raise ValueError("invalid conflicted path list")
    return oid, paths


def category(path: str) -> str:
    if path.startswith("src/crates/concat/locales/") and path.endswith(".json"):
        return "upstream_locale"
    if path.startswith("android-native/") and "/res/" in path:
        return "android_resource"
    if path.startswith("src/crates/concat-android/"):
        return "old_android"
    if path.startswith(".github/"):
        return "workflow"
    return "other"


def core_source(path: str) -> bool:
    # Explicit counting scope: tracked handwritten native/editor source extensions.
    # Generated/bindings directories and filenames are excluded and still appear in full-tree rows.
    p = PurePosixPath(path)
    return (path.startswith("src/crates/") and
            p.suffix in {".rs", ".slint", ".c", ".cpp", ".h", ".wgsl", ".glsl"} and
            not any(part in {"generated", "bindings", "target", "vendor"} for part in p.parts) and
            not p.name.startswith(("generated_", "bindings_")))


def dump(path: Path, data) -> None:
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def analyze(repo: Path, own_ref: str, target_ref: str, out: Path) -> dict:
    out.mkdir(parents=True, exist_ok=True)
    if any(out.iterdir()):
        raise FileExistsError(f"evidence directory is not empty: {out}")

    def git(*args, allowed=(0,), save=None):
        r = subprocess.run(["git", "-C", str(repo), *args], capture_output=True)
        if save:
            (out / save).write_bytes(r.stdout)
            if r.stderr:
                (out / (save + ".stderr")).write_bytes(r.stderr)
        if r.returncode not in allowed:
            raise RuntimeError(f"{args}: exit {r.returncode}: {r.stderr.decode(errors='replace')}")
        return r

    def value(*args):
        return git(*args).stdout.decode("utf-8").strip()

    own = value("rev-parse", "--verify", own_ref + "^{commit}")
    target = value("rev-parse", "--verify", target_ref + "^{commit}")
    bases = value("merge-base", "--all", own, target).splitlines()
    if len(bases) != 1:
        raise RuntimeError(f"expected one merge base: {bases}")
    base = bases[0]

    def tree(ref):
        raw = git("ls-tree", "-r", "--name-only", "-z", ref).stdout
        return set(raw.decode("utf-8").rstrip("\0").split("\0")) if raw else set()

    def changes(ref, stem):
        rows = parse_name_status(git("diff", "--find-renames", "--name-status", "-z", base, ref,
                                     save=stem + ".name-status.z").stdout)
        counts = parse_numstat(git("diff", "--find-renames", "--numstat", "-z", base, ref,
                                   save=stem + ".numstat.z").stdout)
        if {tuple(row["paths"]) for row in rows} != set(counts):
            raise RuntimeError("name-status and numstat disagree")
        for row in rows:
            row.update(counts[tuple(row["paths"])])
            row["category"] = category(row["paths"][-1])
        git("diff", "--find-renames", "--stat", base, ref, save=stem + ".stat.txt")
        dump(out / (stem + ".json"), rows)
        return rows

    local, upstream = changes(own, "own"), changes(target, "upstream")
    base_tree, own_tree, target_tree = map(tree, (base, own, target))
    own_paths = {p for row in local for p in row["paths"]}
    up_paths = {p for row in upstream for p in row["paths"]}
    surviving = sorted(own_paths & base_tree & own_tree & target_tree)
    surviving_rows = [r for r in local if r["paths"][-1] in surviving]
    preview = git("merge-tree", "--write-tree", "--name-only", "-z", own, target,
                  allowed=(0, 1), save="merge-preview.raw")
    candidate, conflicts = parse_preview(preview.stdout, preview.returncode)
    plain = git("merge-tree", "--write-tree", "--name-only", own, target,
                allowed=(0, 1), save="merge-preview.txt")
    if plain.returncode != preview.returncode or plain.stdout.splitlines()[0].decode("ascii") != candidate:
        raise RuntimeError("two merge-tree previews disagree")
    groups = collections.Counter(category(p) for p in conflicts)
    ledger = [{"path": p, "category": category(p), "own": own, "target": target, "base": base,
               "status": "unresolved", "resolution": None, "test_evidence": None}
              for p in conflicts]
    dump(out / "conflict-ledger.json", ledger)
    def totals(rows):
        return {"files": len(rows),
                "additions": sum(r["additions"] or 0 for r in rows),
                "deletions": sum(r["deletions"] or 0 for r in rows),
                "binary_files": sum(r["binary"] for r in rows)}
    summary = {
        "own": own, "target": target, "base": base, "exclusive_commits": value(
            "rev-list", "--left-right", "--count", own + "..." + target).split(),
        "own_status": dict(collections.Counter(r["status"][0] for r in local)),
        "upstream_status": dict(collections.Counter(r["status"][0] for r in upstream)),
        "own_all": totals(local), "upstream_all": totals(upstream),
        "own_tree_changes": len(local), "upstream_tree_changes": len(upstream),
        "overlapping_paths": len(own_paths & up_paths),
        "own_changed_surviving_base": totals(surviving_rows),
        "own_changed_surviving_core": totals([r for r in surviving_rows if core_source(r["paths"][-1])]),
        "own_changed_surviving_locale": totals([r for r in surviving_rows if category(r["paths"][-1]) == "upstream_locale"]),
        "own_changed_surviving_paths": surviving,
        "core_scope": "src/crates native source extensions; excludes generated/bindings/target/vendor directories and generated_/bindings_ filenames",
        "target_added_paths": sorted(target_tree - base_tree),
        "own_added_paths": sorted(own_tree - base_tree),
        "own_deleted_paths": sorted(base_tree - own_tree),
        "target_deleted_paths": sorted(base_tree - target_tree),
        "preview_tree": candidate, "preview_exit": preview.returncode,
        "conflict_count": len(conflicts), "conflict_groups": dict(groups), "conflicts": conflicts,
    }
    dump(out / "summary.json", summary)
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", required=True, type=Path)
    parser.add_argument("--own", required=True)
    parser.add_argument("--target", required=True)
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    summary = analyze(args.repo, args.own, args.target, args.out)
    print(json.dumps({k: v for k, v in summary.items() if not isinstance(v, list) or k == "exclusive_commits"},
                     ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
