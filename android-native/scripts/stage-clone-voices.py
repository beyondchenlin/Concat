#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build an external, offline clone pack from 45 authorized voice-ID.wav and .txt pairs."""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import warnings

os.environ.update(HF_HUB_OFFLINE="1", HF_HUB_DISABLE_TELEMETRY="1")
import numpy as np
import soundfile as sf
from neutts import NeuTTSMini


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("stage", "recordings", "snapshot", "output"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    catalog = Path(__file__).resolve().parents[1] / "app/src/main/java/app/concat/editor/models/VoiceCatalog.kt"
    profiles = re.findall(r'(?:female|male)\((61\d\d), "([^"]+)", "[^"]+", \d+, \w+, \w+, "([^"]+)"', catalog.read_text("utf8"))
    if sorted(int(key) for key, _, _ in profiles) != list(range(6100, 6145)):
        raise ValueError("Expected one profile per voice ID from 6100 through 6144")
    shutil.copytree(args.stage, args.output)
    root = args.output / "assets/neutts"
    index = json.loads((root / "index.json").read_text("utf8"))
    refs = root / "references"
    refs.mkdir(exist_ok=True)
    samples = root.parent / "neutts-samples"
    samples.mkdir(parents=True, exist_ok=True)
    engine = NeuTTSMini(str(args.snapshot), language="zh", seed=42, n_threads=4,
                        neural_engine="off", telemetry=False)
    seen = set()
    try:
        with (args.output / "recordings.csv").open("w", newline="", encoding="utf-8-sig") as report:
            writer = csv.writer(report)
            writer.writerow(["编号", "角色", "录音秒数", "参考原文", "试听文案", "编码提示", "录音 SHA-256"])
            for key, name, sample in profiles:
                stem = "voice-" + key
                wav = refs / (stem + ".wav")
                transcript = root / (stem + ".txt")
                profile = root / (stem + ".mtv")
                shutil.copyfile(args.recordings / wav.name, wav)
                text = (args.recordings / transcript.name).read_text("utf-8-sig").strip()
                x, rate = sf.read(wav)
                if (not text or x.ndim != 1 or rate != 24000 or not np.isfinite(x).all()
                        or not 2 * rate < len(x) <= 20 * rate or np.max(np.abs(x)) < .001
                        or digest(wav) in seen):
                    raise ValueError(f"Check reference {key}")
                seen.add(digest(wav))
                transcript.write_text(text, encoding="utf8")
                with warnings.catch_warnings(record=True) as messages:
                    warnings.simplefilter("always")
                    engine.add_voice(stem, str(wav), text, language="zh", save_as=str(profile))
                for path in (wav, profile, transcript):
                    index[path.relative_to(root).as_posix()] = digest(path)
                notes = " | ".join(str(m.message) for m in messages)
                writer.writerow([key, name, round(len(x) / rate, 2), text, sample, notes, digest(wav)])
                report.flush()
                print(key, notes, flush=True)
                audio = engine.infer(sample, speaker=stem, language="zh")
                if not np.isfinite(audio).all() or np.max(np.abs(audio)) < .001:
                    raise ValueError(f"Silent or invalid preview {key}")
                output = samples / (stem + ".ogg")
                subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "f32le", "-ar", "24000",
                                "-ac", "1", "-i", "-", "-af", "loudnorm=I=-17:TP=-2:LRA=11",
                                "-ar", "24000", "-c:a", "libvorbis", "-q:a", "6", str(output)],
                               input=np.asarray(audio, dtype="<f4").tobytes(), check=True)
    finally:
        engine.close()
    (root / "index.json").write_text(json.dumps(index, sort_keys=True), encoding="utf8")


if __name__ == "__main__":
    main()
