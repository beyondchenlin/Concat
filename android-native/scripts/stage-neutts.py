# SPDX-License-Identifier: AGPL-3.0-or-later
"""Stage an already-authorized 2.1.0 snapshot. No login, token or network access."""
import hashlib
import json
import shutil
import sys
from pathlib import Path

snapshot, package, source, stage = map(Path, sys.argv[1:])
root = stage / "assets" / "neutts"
root.mkdir(parents=True, exist_ok=True)
files = {}
def put(src, path):
    dst = root / path
    dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(src, dst)
    files[path] = hashlib.sha256(dst.read_bytes()).hexdigest()

for part, expected in [("backbone", 54083840), ("decoder", 24452704)]:
    name = f"neutts-{part}-q8_0.gguf"
    if (snapshot / name).stat().st_size != expected:
        raise ValueError(name)
    put(snapshot / name, name)
data = package / "neutts-data"
for src in [data / "zh_g2p.bin", *data.glob("*/acronyms.txt")]:
    put(src, "data/" + src.relative_to(data).as_posix())
voices = json.loads((package / "voices/voices.json").read_text("utf8"))
for name in ("lin", "wei", "jun"):
    put(package / f"voices/{name}.mtv", name + ".mtv")
    transcript = voices[name]["transcript"].encode()
    (root / (name + ".txt")).write_bytes(transcript)
    files[name + ".txt"] = hashlib.sha256(transcript).hexdigest()

notice = root.parent / "neutts-licenses"
for folder, dest in [(source / "runtime", notice), (snapshot, notice / "model")]:
    dest.mkdir(parents=True, exist_ok=True)
    for name in ["LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md"]:
        if (folder / name).is_file():
            shutil.copyfile(folder / name, dest / name)
    shutil.copytree(folder / "licenses", dest / "licenses", dirs_exist_ok=True)
shutil.copyfile(package / "voices/VOICES.md", notice / "VOICES.md")
(root / "index.json").write_text(json.dumps(files, sort_keys=True), encoding="utf8")
print(f"{len(files)} files in {root}")
