#!/usr/bin/env bash
# The shared libraries an Android build carries beside the engine, laid out
# as an APK's native library directory takes them:
# vendor/android/jniLibs/<abi>/*.so.
#
#   scripts/android-libs.sh aarch64-linux-android [out-dir]
#   scripts/android-libs.sh x86_64-linux-android  [out-dir]
#
# Both ABIs load Microsoft's ONNX Runtime on demand. The AAR is pinned
# in scripts/ci/deps.lock. Package its library and the NDK's C++ runtime.
#
# android-native/build-rust.sh copies both libraries into the app's jniLibs.
set -euo pipefail

target=${1:?target triple: aarch64-linux-android or x86_64-linux-android}
workspace=$(cd "$(dirname "$0")/.." && pwd)
root=$(cd "$workspace/.." && pwd)
out=${2:-$workspace/vendor/android/jniLibs}

case "$target" in
  aarch64-linux-android) abi=arm64-v8a ;;
  x86_64-linux-android) abi=x86_64 ;;
  *) echo "unknown target $target" >&2; exit 1 ;;
esac

ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
if [ -z "$ndk" ]; then
  sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
  ndk=$(ls -d "$sdk"/ndk/* 2>/dev/null | sort -V | tail -1 || true)
fi
[ -d "$ndk" ] || { echo "no Android NDK: set ANDROID_NDK_HOME" >&2; exit 1; }
host_tag=$(ls "$ndk/toolchains/llvm/prebuilt" | head -1)

# Only the ABI the app is built for ships.
mkdir -p "$out/$abi"
find "$out" -mindepth 1 -maxdepth 1 -type d ! -name "$abi" -exec rm -rf {} +

cp "$ndk/toolchains/llvm/prebuilt/$host_tag/sysroot/usr/lib/$target/libc++_shared.so" \
  "$out/$abi/"

scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
"$root/scripts/ci/fetch.sh" onnxruntime-android "$scratch/onnxruntime-android.aar"
unzip -qo -j "$scratch/onnxruntime-android.aar" "jni/$abi/libonnxruntime.so" -d "$scratch"
cp "$scratch/libonnxruntime.so" "$out/$abi/"

echo "The Android libraries for $target are in $out/$abi"
