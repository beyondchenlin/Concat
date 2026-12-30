# SPDX-License-Identifier: AGPL-3.0-or-later
"""Offline workbench/asset backup. Close both apps before capture.
Use only on trusted, private storage. A restored tree can contain absolute
paths. Never start the older editor against it on the original machine.
"""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import stat


def ordinary(path):
    info = path.lstat()
    if (getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT
            or not (stat.S_ISREG(info.st_mode) or stat.S_ISDIR(info.st_mode))):
        raise ValueError(f"link or special file: {path}")
    return stat.S_ISDIR(info.st_mode)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def inventory(root):
    if not ordinary(root):
        raise ValueError("expected a directory")
    entries = {}

    def visit(folder):
        for path in sorted(folder.iterdir()):
            name = path.relative_to(root).as_posix()
            if ordinary(path):
                entries[name] = None
                visit(path)
            else:
                entries[name] = digest(path)

    visit(root)
    return entries


def separate(left, right):
    a, b = left.resolve(), right.resolve()
    if a.is_relative_to(b) or b.is_relative_to(a):
        raise ValueError("snapshot, source and restore directories must be disjoint")


def verify(snapshot):
    manifest = snapshot / "manifest.json"
    if not ordinary(snapshot) or ordinary(manifest):
        raise ValueError("missing backup manifest")
    data = json.loads(manifest.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or data.get("version") != 1:
        raise ValueError("invalid backup manifest")
    sources = data.get("sources")
    if (not isinstance(sources, list) or not sources
            or not all(isinstance(s, str) and Path(s).is_absolute() for s in sources)):
        raise ValueError("missing source directories")
    entries = inventory(snapshot / "files")
    roots = {str(i) for i in range(len(sources))}
    if (entries != data.get("entries") or {p for p in entries if "/" not in p} != roots
            or any(entries[k] is not None for k in roots)):
        raise ValueError("backup incomplete or changed")
    return entries


def capture(snapshot, roots):
    # Logical root numbers keep distinct volumes, libraries and project folders
    # separate. The inventory includes empty directories and all hidden files.
    for root in roots:
        separate(snapshot, root)
    originals = [inventory(root) for root in roots]
    snapshot.mkdir(mode=0o700, parents=True)
    files = snapshot / "files"
    files.mkdir()
    for i, root in enumerate(roots):
        shutil.copytree(root, files / str(i), symlinks=True)
    entries = {}
    for i, root in enumerate(roots):
        if inventory(root) != originals[i]:
            raise ValueError("source changed during capture")
        entries[str(i)] = None
        entries.update({f"{i}/{name}": value for name, value in originals[i].items()})
    if inventory(files) != entries:
        raise ValueError("copy incomplete")
    data = {"version": 1, "sources": [str(r.resolve()) for r in roots], "entries": entries}
    with (snapshot / "manifest.json").open("x", encoding="utf-8") as stream:
        json.dump(data, stream, ensure_ascii=False, indent=2)
    verify(snapshot)


def restore(snapshot, output):
    separate(snapshot, output)
    entries = verify(snapshot)
    data = json.loads((snapshot / "manifest.json").read_text(encoding="utf-8"))
    for source in data["sources"]:
        separate(Path(source), output)
    output.mkdir(mode=0o700, parents=True)
    # Never use a path from the manifest to choose a write destination.
    shutil.copytree(snapshot / "files", output / "files", symlinks=True)
    if inventory(output / "files") != entries:
        raise ValueError("restore verification failed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    create = commands.add_parser("capture")
    create.add_argument("snapshot", type=Path)
    create.add_argument("roots", nargs="+", type=Path)
    commands.add_parser("verify").add_argument("snapshot", type=Path)
    trial = commands.add_parser("restore")
    trial.add_argument("snapshot", type=Path)
    trial.add_argument("output", type=Path)
    args = parser.parse_args()
    if args.command == "capture":
        capture(args.snapshot, args.roots)
    elif args.command == "restore":
        restore(args.snapshot, args.output)
    entries = verify(args.snapshot)
    print(f"Verified {sum(d is not None for d in entries.values())} files in supplied roots only.")


if __name__ == "__main__":
    main()
