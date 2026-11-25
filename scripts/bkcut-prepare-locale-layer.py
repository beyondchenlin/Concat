#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Prepare a strictly scoped, reviewable runtime layer from the verified frozen delta.
Never reads future locale values to generate the layer, never restores source files.
"""
import argparse
import importlib.util
import json
from pathlib import Path
import subprocess

spec = importlib.util.spec_from_file_location("extractor", Path(__file__).with_name("bkcut-extract-locales.py"))
e = importlib.util.module_from_spec(spec)
spec.loader.exec_module(e)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--repo", type=Path, required=True)
    p.add_argument("--candidate", type=Path, required=True)
    p.add_argument("--out", type=Path, required=True)
    a = p.parse_args()
    raw = json.loads(a.candidate.read_text(encoding="utf-8"))
    if raw["schema"] != 1:
        raise ValueError("unexpected extraction schema")
    if a.out.exists():
        raise FileExistsError(a.out)

    def read(ref, code):
        return e.strict_locale(subprocess.check_output(
            ["git", "-C", str(a.repo), "show", f"{ref}:{e.PREFIX}{code}.json"]))

    data = {"schema": 1, "locales": {}, "protected_keys": []}
    # The protected set is an exact list, derived only from frozen product/official
    # display names. It is not a permission to globally replace these words.
    protected = set()
    for code, d in sorted(raw["locales"].items()):
        base, own = read(raw["base"], code), read(raw["own"], code)
        if e.delta(base, own) != d:
            raise ValueError(f"{code}: candidate differs from frozen commits")
        layer = {
            "added": d["added"],
            "overrides": {k: {"from": base[k], "to": v} for k, v in d["overrides"].items()},
            "removed": {k: base[k] for k in d["removed"]},
        }
        data["locales"][code] = layer
        protected.update(k for k, v in own.items()
                         if isinstance(v, str) and ("BK CUT" in v or e.BRAND.search(v)))
    data["protected_keys"] = sorted(protected)
    a.out.parent.mkdir(parents=True, exist_ok=True)
    with a.out.open("x", encoding="utf-8", newline="\n") as f:
        f.write(json.dumps(data, ensure_ascii=False, indent=2)+"\n")
    print(f"Prepared {len(data['locales'])} locale layers; protected {len(protected)} exact display keys.")
    print("Protected keys:", ", ".join(data["protected_keys"]))


if __name__ == "__main__":
    main()
