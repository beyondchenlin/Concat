# SPDX-License-Identifier: AGPL-3.0-or-later
"""Independent build-time checks for product locale layering.
Does not write upstream locales. All conflicts require exact source-value review.
"""
from collections import Counter
import json
from pathlib import Path
import re

TOKEN = re.compile(r"\{(?:0|[1-9][0-9]*)\}")
LEGACY_KEYS = {
    "modelSettings.verification": (
        "Independent verification results",
        "Frozen 0.2.13 product translation retained for compatibility; "
        "the latest settings layout no longer directly renders it.",
    ),
}


def strict_json(path):
    def unique(items):
        result = {}
        for key, value in items:
            if key in result:
                raise ValueError(f"{path}: duplicate key {key}")
            result[key] = value
        return result
    return json.loads(Path(path).read_text(encoding="utf-8"), object_pairs_hook=unique)


def tokens(text):
    return Counter(TOKEN.findall(text))


def load_layer(path):
    layer = strict_json(path)
    if set(layer) != {"schema", "locales", "protected_keys"} or layer["schema"] != 1:
        raise ValueError("unsupported locale layer schema")
    if "en" not in layer["locales"]:
        raise ValueError("product English layer missing")
    protected = layer["protected_keys"]
    if not isinstance(protected, list) or len(protected) != len(set(protected)):
        raise ValueError("invalid protected display key set")
    for code, delta in layer["locales"].items():
        if set(delta) != {"added", "overrides", "removed"}:
            raise ValueError(f"{code}: invalid layer fields")
        a, o, r = (set(delta[k]) for k in ("added", "overrides", "removed"))
        if "_" in a | o | r or a & o or a & r or o & r:
            raise ValueError(f"{code}: overlapping layer keys")
        for key, edit in delta["overrides"].items():
            if set(edit) != {"from", "to"} or tokens(edit["from"]) != tokens(edit["to"]):
                raise ValueError(f"{code}: invalid override {key}")
    return layer


def apply_layer(code, source, layer):
    source = dict(source)
    delta = layer["locales"].get(code)
    if delta is None:
        return source
    for key in delta["added"]:
        if key in source:
            raise ValueError(f"{code}: unreviewed new-key collision {key}")
    for key, edit in delta["overrides"].items():
        if source.get(key) != edit["from"]:
            raise ValueError(f"{code}: changed upstream override {key}")
    for key, old in delta["removed"].items():
        if source.get(key) != old:
            raise ValueError(f"{code}: changed upstream removal {key}")
    source.update(delta["added"])
    source.update({k: v["to"] for k, v in delta["overrides"].items()})
    for key in delta["removed"]:
        del source[key]
    return source


def read_effective(path, layer):
    return apply_layer(path.stem, strict_json(path), layer)


def retain_legacy(wanted, current, problems):
    for key, (expected, reason) in LEGACY_KEYS.items():
        if current.get(key) != expected:
            problems.append(f"registered compatibility key changed or missing: {key} ({reason})")
        else:
            wanted[key] = expected


def check_catalogues(folder, layer):
    errors = []
    raw_en = strict_json(folder / "en.json")
    effective_en = apply_layer("en", raw_en, layer)
    effective_keys = set(effective_en) - {"_"}
    for key in layer["protected_keys"]:
        if key not in effective_keys:
            errors.append(f"unknown protected display key: {key}")
    files = sorted(folder.glob("*.json"))
    codes = {p.stem for p in files}
    for code in sorted(set(layer["locales"]) - codes):
        errors.append(f"product layer has no upstream locale file: {code}")
    for path in files:
        raw = strict_json(path)
        if set(raw) != set(raw_en):
            errors.append(f"{path.stem}: raw upstream inventory differs from English")
        effective = apply_layer(path.stem, raw, layer)
        if set(effective) != set(effective_en):
            errors.append(f"{path.stem}: frozen effective inventory differs from English")
        for key in sorted((set(effective) & set(effective_en)) - {"_"}):
            if not isinstance(effective[key], str) or not isinstance(effective_en[key], str):
                errors.append(f"{path.stem}: non-string value {key}")
            elif tokens(effective[key]) != tokens(effective_en[key]):
                errors.append(f"{path.stem}: placeholder mismatch {key}")
    return errors
