#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Fit a local role matcher. Never change either speech synthesizer's weights."""
from pathlib import Path
import argparse
import csv
import re
import hashlib
import numpy as np
from scipy.optimize import linear_sum_assignment
import sherpa_onnx
import soundfile as sf


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("model", type=Path)
    parser.add_argument("stage", type=Path)
    parser.add_argument("out", type=Path)
    args = parser.parse_args()
    if hashlib.sha256(args.model.read_bytes()).hexdigest() != "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25":
        raise ValueError("Expected the 3D-Speaker Chinese CAMPPlus 16 kHz model")
    src = Path(__file__).resolve().parents[1] / "app/src/main"
    catalog = (src / "java/app/concat/editor/models/VoiceCatalog.kt").read_text("utf8")
    roles = {int(i): (gender, name) for gender, i, name in
             re.findall(r'(female|male)\((\d+), "([^"]+)"', catalog)}
    target = sorted(i for i in roles if i >= 6100)
    presets = sorted(i for i in roles if i < 6000)
    args.out.mkdir(exist_ok=True, parents=True)
    extractor = sherpa_onnx.SpeakerEmbeddingExtractor(
        sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=str(args.model), num_threads=2))

    def embed(x, sr):
        stream = extractor.create_stream()
        stream.accept_waveform(sr, x)
        stream.input_finished()
        v = np.array(extractor.compute(stream))
        return v / np.linalg.norm(v)

    def read(path):
        return embed(*sf.read(path, dtype="float32"))

    # Each label has one recording. Fit a regularized linear classifier on
    # overlapping windows and reserve the independently synthesized lines for evaluation.
    x, y, refs = [], [], []
    for j, i in enumerate(target):
        pcm, rate = sf.read(args.stage / f"assets/neutts/references/voice-{i}.wav", dtype="float32")
        ref = embed(pcm, rate)
        refs.append(ref)
        width = min(len(pcm), max(3 * rate, len(pcm) // 2))
        for offset in np.linspace(0, len(pcm) - width, 4, dtype=int):
            x.append(embed(pcm[offset:offset+width], rate))
            y.append(j)
    x, refs = np.stack(x), np.stack(refs)
    mean = x.mean(axis=0)
    x -= mean
    labels = np.eye(len(target))[y]
    weights = np.linalg.solve(x.T @ x + np.eye(x.shape[1]), x.T @ labels)
    np.savez(args.out / "role-matcher.npz", weights=weights, mean=mean, ids=target, refs=refs)
    demos = np.stack([read(args.stage / f"assets/neutts-samples/voice-{i}.ogg") for i in target])
    pred = ((demos - mean) @ weights).argmax(axis=1)
    print("Held-out synthetic demos, top 1", (pred == np.arange(len(target))).sum(), "/", len(target), flush=True)
    # Select a separate typed preset for every role, retaining gender.
    voices = [np.stack([read(src / f"assets/speech-samples/qwen-{size}-{i}.ogg") for i in presets])
              for size in ("06", "17")]
    scores = np.mean([(v - mean) @ weights for v in voices], axis=0).T
    for a, i in enumerate(target):
        for b, j in enumerate(presets):
            if roles[i][0] != roles[j][0]:
                scores[a, b] = -100
    rows, cols = linear_sum_assignment(-scores)
    with (args.out / "matches.csv").open("w", encoding="utf-8-sig", newline="") as f:
        writer = csv.writer(f)
        writer.writerow(["角色编号", "音色", "预设编号", "预设", "独立试听识别编号", "试听余弦相似度"])
        for a, b in zip(rows, cols):
            i, j = target[a], presets[b]
            assert roles[i][0] == roles[j][0]
            writer.writerow([i, roles[i][1], j, roles[j][1], target[pred[a]], round(refs[a] @ demos[a], 4)])


if __name__ == "__main__":
    main()
