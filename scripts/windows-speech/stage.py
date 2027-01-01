"""Stage pinned native assets for a private Windows x64 speech test build.

Run from an x64 VS developer shell. No model downloads or credentials.
"""
from pathlib import Path
import argparse
import concurrent.futures
import hashlib
import json
import shutil
import subprocess
import tempfile
import wave

ROOT = Path(__file__).resolve().parents[2]


def verify(path, expected):
    with path.open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
    if actual != expected.lower():
        raise ValueError(f"Unexpected {path.name} digest {actual}")


def stage(neu, native, sense, output):
    target = output / "speech"
    target.mkdir(parents=True, exist_ok=True)
    verify(neu / "neutts.h", "c7b1faa988274503bb5e46a2992e09296e8a8cfa13d2c414d93bd7d5a9d1c39d")
    verify(native / "c-api.h", "437b1279047877167d8fadc74a60d47f3df514d703fdac1c1b6851da9bc2fdb4")
    package = neu / ".venv/Lib/site-packages"
    for dll, digest in [
        (package / "neutts/neutts.dll", "f0e47bea43182045c1ca7803c4e76fbcd483df723c1ed2ae949a60c740d49af1"),
        (native / "sherpa-onnx-c-api.dll", "a0e5d20e0e2a358d54ac59d30b08163985644ee9055c99df03a15b27684f43b6"),
        (native / "onnxruntime.dll", "756c938b0f2d14c45c7ad469c6429041d7e905ee6c6ad6049aa67ce937567e97"),
    ]:
        verify(dll, digest)
        shutil.copy2(dll, target)
    for name in ["sherpa-LICENSE.txt", "SenseVoice-MODEL_LICENSE.md",
                 "ONNXRuntime-LICENSE.txt", "ONNXRuntime-ThirdPartyNotices.txt"]:
        shutil.copy2(native / name, target)
    assets = neu / "stage45/assets"
    for src, dest in [(assets / "neutts-licenses", "neutts-licenses"),
                      (package / "neutts-2.1.0.dist-info/licenses", "neutts-runtime-licenses")]:
        shutil.copytree(src, target / dest, dirs_exist_ok=True)
    index = assets / "neutts/index.json"
    verify(index, "b5fd9b9b41cf5f594cf30217a65b7aa759f5b084f4cbf26ce322eec8718c7073")
    for name, digest in json.loads(index.read_text("utf8")).items():
        dest = target / "neutts" / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(index.parent / name, dest)
        verify(dest, digest)
    shutil.copy2(index, target / "neutts")
    models = target / "sensevoice-small-int8"
    models.mkdir(exist_ok=True)
    for name, digest in [
        ("sensevoice.int8.onnx", "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
        ("sensevoice.tokens.txt", "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
    ]:
        shutil.copy2(sense / name, models)
        verify(models / name, digest)
    previews = target / "preview"
    previews.mkdir(exist_ok=True)

    def decode(voice):
        if voice < 6100:
            speaker = ("lin", "wei", "jun")[voice - 6000]
            source = ROOT / f"android-native/app/src/main/assets/neutts-samples/{speaker}-bright.ogg"
        else:
            source = assets / f"neutts-samples/voice-{voice}.ogg"
        out = previews / f"{voice}.wav"
        subprocess.run(["ffmpeg", "-y", "-v", "error", "-i", source,
                        "-ac", "1", "-ar", "24000", out], check=True)
        with wave.open(str(out)) as wav:
            if wav.getnframes() < 2400:
                raise ValueError(f"Empty sample {voice}")
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        list(pool.map(decode, [6000, 6001, 6002, *range(6100, 6145)]))
    with tempfile.TemporaryDirectory() as build:
        subprocess.run(["cl", "/nologo", "/EHsc", "/MT", "/std:c++17", "/O2", "/utf-8",
                        "/I" + str(native), "/I" + str(neu), Path(__file__).resolve().with_name("worker.cpp"),
                        "/Fe" + str(target / "bk-speech.exe")], cwd=build, check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ["neu", "native", "sense", "output"]:
        parser.add_argument("--" + arg, required=True, type=lambda v: Path(v).resolve())
    stage(**vars(parser.parse_args()))
