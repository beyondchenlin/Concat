#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Extract the exact product-locale delta from a frozen own commit and common ancestor.
The target is read only for collision/change reports; no future strings are copied.
The tool never modifies a source locale or enables the product overlay.
"""
from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import re
import subprocess

PREFIX = "src/crates/concat/locales/"
TOKEN = re.compile(r"\{(?:0|[1-9][0-9]*)\}")
BRAND = re.compile(r"(?i)(?<![A-Za-z0-9])(?:concat|bk[- ]?cat)(?![A-Za-z0-9])")


def strict_locale(raw: bytes) -> dict:
    def pairs(items):
        result = {}
        for key, value in items:
            if key in result:
                raise ValueError(f"duplicate locale key: {key}")
            result[key] = value
        return result

    data = json.loads(raw, object_pairs_hook=pairs)
    if not isinstance(data, dict) or not isinstance(data.get("_"), dict):
        raise ValueError("locale must be an object with metadata")
    if not isinstance(data["_"].get("name"), str) or not data["_"]["name"]:
        raise ValueError("language name missing")
    if any(not isinstance(v, str) for k, v in data.items() if k != "_"):
        raise ValueError("non-string locale entry")
    return data


def placeholders(text: str) -> Counter:
    return Counter(TOKEN.findall(text))


def delta(base: dict, own: dict) -> dict:
    if base["_"] != own["_"]:
        raise ValueError("language metadata changed; requires explicit review")
    added = {k: own[k] for k in sorted(own.keys() - base.keys())}
    overrides = {k: own[k] for k in sorted(base.keys() & own.keys()) if own[k] != base[k]}
    removed = sorted(base.keys() - own.keys())
    for key, value in overrides.items():
        if placeholders(base[key]) != placeholders(value):
            raise ValueError(f"changed upstream placeholder set requires review: {key}")
    result = {"added": added, "overrides": overrides, "removed": removed}
    if apply_delta(base, result) != own:
        raise AssertionError("reconstructed locale differs from frozen product")
    return result


def apply_delta(base: dict, change: dict) -> dict:
    result = dict(base)
    added, overrides, removed = change["added"], change["overrides"], change["removed"]
    if set(added) & result.keys():
        raise ValueError("undeclared key collision")
    if (set(overrides) | set(removed)) - result.keys():
        raise ValueError("override/removal does not exist in base")
    if "_" in set(added) | set(overrides) | set(removed):
        raise ValueError("overlay cannot mutate language metadata")
    if set(overrides) & set(removed):
        raise ValueError("key both overridden and removed")
    result.update(added)
    result.update(overrides)
    for key in removed:
        del result[key]
    return result


def validate_delta(name: str, change: dict, english: dict, target: dict) -> dict:
    for key, value in (change["added"] | change["overrides"]).items():
        if key not in english or placeholders(value) != placeholders(english[key]):
            raise ValueError(f"{name}: placeholder or English inventory mismatch: {key}")
    collisions = sorted(set(change["added"]) & set(target))
    if collisions:
        raise ValueError(f"{name}: unreviewed added keys collide with target: {collisions}")
    return {"changed":len(change["added"])+len(change["overrides"]),
            "removed":len(change["removed"])}


def extract(repo: Path, own_ref: str, target_ref: str, out: Path) -> dict:
    def git(*args):
        return subprocess.check_output(["git", "-C", str(repo), *args])

    own = git("rev-parse", "--verify", own_ref+"^{commit}").decode().strip()
    target = git("rev-parse", "--verify", target_ref+"^{commit}").decode().strip()
    bases = git("merge-base", "--all", own, target).decode().splitlines()
    if len(bases) != 1:
        raise ValueError("expected one common ancestor")
    base = bases[0]

    def files(ref):
        names = git("ls-tree", "-r", "--name-only", "-z", ref, "--", PREFIX).decode().rstrip("\0").split("\0")
        return {n[len(PREFIX):] for n in names if n.startswith(PREFIX) and n.endswith(".json")}

    def read(ref, name):
        return strict_locale(git("show", f"{ref}:{PREFIX}{name}"))

    base_files, own_files, target_files = map(files, (base, own, target))
    if base_files != own_files:
        raise ValueError("own locale file additions/removals need explicit review")
    if "en.json" not in base_files or "en.json" not in target_files:
        raise ValueError("English inventory missing")
    english = read(own, "en.json")
    overlays, changes, candidates = {}, {}, []
    for name in sorted(own_files):
        b, o = read(base, name), read(own, name)
        t = read(target, name) if name in target_files else {}
        if set(o) != set(english):
            raise ValueError(f"{name}: frozen language keys differ from English inventory")
        d = delta(b, o)
        stat = validate_delta(name, d, english, t)
        # Changed and deleted target keys are observations only, not approved overrides.
        stat["added"] = len(d["added"])
        stat["overrides"] = len(d["overrides"])
        stat["target_changed_overrides"] = sorted(k for k in d["overrides"] if k not in t or t[k] != b[k])
        stat["target_contains_removed"] = sorted(set(d["removed"]) & set(t))
        overlays[name.removesuffix(".json")] = d
        changes[name] = stat

    # A scoped audit inventory; every match needs exact disposition, not blanket replacement.
    for name in sorted(target_files):
        for key, value in read(target, name).items():
            if key != "_" and BRAND.search(value):
                candidates.append({"locale": name, "key": key, "value": value, "status":"review_required"})

    result = {"schema":1, "base":base, "own":own, "locales":overlays}
    report = {"base":base, "own":own, "target":target,
              "own_locale_files":len(own_files), "target_locale_files":len(target_files),
              "target_added_locales":sorted(target_files-base_files), "target_deleted_locales":sorted(base_files-target_files),
              "reconstructed_equal":len(overlays), "changed_entries":sum(v["changed"] for v in changes.values()),
              "removed_entries":sum(v["removed"] for v in changes.values()),
              "locale_details":changes, "target_brand_candidate_count":len(candidates),
              "state":"candidate_only_no_runtime_no_restore"}
    out.mkdir(parents=True, exist_ok=True)
    if any(out.iterdir()):
        raise FileExistsError(f"output directory already has evidence: {out}")
    for filename, value in [("overlay-candidate.json", result), ("extraction-report.json", report),
                            ("target-brand-candidates.json", candidates)]:
        (out / filename).write_text(json.dumps(value, ensure_ascii=False, indent=2)+"\n", encoding="utf-8")
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, required=True)
    parser.add_argument("--own", required=True)
    parser.add_argument("--target", required=True)
    parser.add_argument("--out", type=Path, required=True)
    a = parser.parse_args()
    r = extract(a.repo, a.own, a.target, a.out)
    print(json.dumps({k:v for k,v in r.items() if k != "locale_details"}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
