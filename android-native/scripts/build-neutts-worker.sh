#!/usr/bin/env bash
# Bootstraps the official NeuTTS 2.1.0 CLI for use as an isolated Android worker.
set -eu
: "${ANDROID_NDK:?Set ANDROID_NDK to NDK r28c}"
scripts=$(cd "$(dirname "$0")" && pwd)
cd "$1/runtime"
abi=$2
flags=()
case $abi in
  arm64-v8a) target=android-arm64;;
  x86_64)
    target=android-x86_64
    # The Windows Hypervisor emulator exposes SSE4 but can mask AVX2.
    python3 "$scripts/neutts-emulator.py" "$PWD"
    flags=(-DNEUTTS_X86=OFF -DGGML_NATIVE=OFF -DGGML_AVX=OFF -DGGML_AVX2=OFF -DGGML_FMA=OFF -DGGML_F16C=OFF)
    ;;
  *) exit 2;;
esac
export ICU_WORK_DIR=$PWD/build-icu ANDROID_API=24
if [[ ! -f $ICU_WORK_DIR/$target-trimmed/lib/libicuuc.a ]]; then
    src/runtime/text/icu/build_icu.sh --target "$target" --jobs 8
fi
cmake -S . "${flags[@]}" -B "build-bk/$abi-mobile" -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM=24 -DANDROID_STL=c++_static \
    -DNORMALISER_ICU_PREFIX="$ICU_WORK_DIR/$target-trimmed" -DNEUTTS_SHARED=OFF \
    -DGGML_CPU_KLEIDIAI=OFF -DNEUTTS_TELEMETRY_DEFAULT=-1 -DNEUTTS_TELEMETRY_URL= -DNEUTTS_CLI=ON
cmake --build "build-bk/$abi-mobile" --target neutts-cli -j 7
bin=$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
mkdir -p "$3/jniLibs/$abi"
"$bin/llvm-strip" --strip-unneeded -o "$3/jniLibs/$abi/libbkneu.so" "build-bk/$abi-mobile/neutts"
"$bin/llvm-readelf" -d "$3/jniLibs/$abi/libbkneu.so" | grep NEEDED
