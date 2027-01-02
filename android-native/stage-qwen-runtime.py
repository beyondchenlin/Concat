# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build the offline Qwen3 TTS worker with the same NDK as the app."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent
REV = "1a5ef27a9ebd4931c2317804be7e891934657364"
ABIS = ("arm64-v8a", "x86_64")

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="clean audio.cpp checkout at " + REV)
    parser.add_argument("--abi", choices=ABIS, action="append")
    parser.add_argument("--jobs", type=int, default=6)
    parser.add_argument("--vulkan-headers", type=Path, metavar="INCLUDE",
                        help="Build the additional GPU worker using Vulkan-Headers/include")
    args = parser.parse_args()
    source = args.source.resolve()
    def git(*cmd):
        return subprocess.check_output(["git", "-C", str(source), *cmd], text=True).strip()
    if git("rev-parse", "HEAD") != REV or git("status", "--porcelain"):
        raise SystemExit("Expected a clean https://github.com/0xShug0/audio.cpp checkout at " + REV)
    # Apply the app's speaker mix to a private build copy, never the user's checkout.
    patch = ROOT / "qwen-custom-voice.patch"
    vk_patch = ROOT / "qwen-vulkan.patch"
    mobile_patch = ROOT / "qwen-mobile.patch"
    key = hashlib.sha256(b"\0".join((REV.encode(), patch.read_bytes(), vk_patch.read_bytes(),
                                      mobile_patch.read_bytes()))).hexdigest()[:12]
    staging = ROOT / "build" / ("qwen-src-" + key)
    if not staging.exists():
        staging.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=staging.parent) as temp:
            checkout = Path(temp) / "source"
            subprocess.run(["git", "clone", "--quiet", "--local", "--no-checkout", source, checkout], check=True)
            subprocess.run(["git", "-C", checkout, "checkout", "--quiet", "--detach", REV], check=True)
            subprocess.run(["git", "-C", checkout, "apply", "--index", patch], check=True)
            subprocess.run(["git", "-C", checkout, "apply", "--ignore-space-change", "--index", vk_patch], check=True)
            subprocess.run(["git", "-C", checkout, "apply", "--ignore-space-change", "--index", mobile_patch], check=True)
            checkout.rename(staging)
    source = staging
    vk_source = "external/ggml/src/ggml-vulkan/ggml-vulkan.cpp"
    if git("rev-parse", "HEAD") != REV or git("diff", "--name-only") or \
            git("diff", "--cached", "--name-only").splitlines() != [
                "app/cli/main.cpp", vk_source, "src/models/qwen3_tts/session.cpp", "src/models/qwen3_tts/talker.cpp"]:
        raise SystemExit("Unexpected Qwen build tree: " + str(staging))
    subprocess.run(["git", "-C", staging, "apply", "--reverse", "--check", patch], check=True)
    subprocess.run(["git", "-C", staging, "apply", "--ignore-space-change", "--reverse", "--check", vk_patch], check=True)
    subprocess.run(["git", "-C", staging, "apply", "--ignore-space-change", "--reverse", "--check", mobile_patch], check=True)
    ndk = Path(os.environ["ANDROID_HOME"]) / "ndk/28.2.13676358"
    strip = next((ndk / "toolchains/llvm/prebuilt").glob("*/bin/llvm-strip" + (".exe" if os.name == "nt" else "")))
    for abi in args.abi or ABIS:
        gpu = args.vulkan_headers is not None
        build = ROOT / "build" / (("qwen-vk-" if gpu else "qwen-") + key) / abi
        options = []
        if gpu:
            headers = args.vulkan_headers.resolve()
            if not all((headers / name).is_file() for name in ("vulkan/vulkan.hpp", "spirv/unified1/spirv.hpp")):
                raise SystemExit("Expected a shared include directory for Vulkan-Headers and SPIRV-Headers")
            glslc = next((ndk / "shader-tools").glob("*/glslc" + (".exe" if os.name == "nt" else "")))
            options = ["-DENGINE_ENABLE_VULKAN=ON", "-DVulkan_INCLUDE_DIR=" + headers.as_posix(),
                       "-DVulkan_GLSLC_EXECUTABLE=" + glslc.as_posix()]
        flags = ["ENGINE_ENABLE_NATIVE_CPU", "ENGINE_ENABLE_CUDA", "ENGINE_ENABLE_LLAMAFILE",
                 "ENGINE_ENABLE_OPENMP", "GGML_OPENMP", "GGML_AVX", "GGML_AVX2",
                 "GGML_FMA", "GGML_F16C", "GGML_BMI2"]
        subprocess.run(["cmake", "-S", source, "-B", build, "-G", "Ninja",
                        "-DCMAKE_MAKE_PROGRAM=" + shutil.which("ninja").replace(os.sep, "/"),
                        "-DCMAKE_TOOLCHAIN_FILE=" + (ndk / "build/cmake/android.toolchain.cmake").as_posix(),
                        "-DANDROID_ABI=" + abi, "-DANDROID_PLATFORM=android-28", "-DANDROID_STL=c++_static",
                        "-DCMAKE_BUILD_TYPE=Release", "-DAUDIOCPP_DEPLOYMENT_BUILD=ON",
                        "-DAUDIOCPP_MODEL_SET=custom", "-DAUDIOCPP_MODELS=qwen3_tts",
                        *options, *["-D" + flag + "=OFF" for flag in flags]], check=True)
        subprocess.run(["cmake", "--build", build, "--target", "audiocpp_cli",
                        "--parallel", str(args.jobs)], check=True)
        # Package the PIE as an extracted native file, never as a writable downloaded binary.
        dest = ROOT / "app/src/main/jniLibs" / abi / ("libbkqwenvk.so" if gpu else "libbkqwen.so")
        dest.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
            candidate = Path(tmp) / "worker"
            subprocess.run([strip, "-o", candidate, build / "bin/audiocpp_cli"], check=True)
            binary = candidate.read_bytes()
            if b"Invalid Qwen speaker mix ratio" not in binary or b"BKCUT_SESSION_V1" not in binary:
                raise SystemExit(f"Missing CustomVoice mix support for {abi}")
            if gpu and b"ggml_vulkan" not in binary:
                raise SystemExit(f"Missing Vulkan backend for {abi}")
            candidate.replace(dest)
            print(abi, hashlib.sha256(binary).hexdigest())

if __name__ == "__main__":
    main()
