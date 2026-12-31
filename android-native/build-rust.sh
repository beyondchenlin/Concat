#!/usr/bin/env bash
# Builds the engine for the Android app and generates its Kotlin bindings:
#
#   android-native/build-rust.sh [release|debug] [aarch64-linux-android|x86_64-linux-android] [isolated|production]
#
# libconcat_mobile.so goes into app/src/main/jniLibs/<abi> beside the
# runtime libraries the engine uses (libc++_shared, ONNX Runtime), and
# the UniFFI Kotlin into app/src/main/java/uniffi.
#
# FFmpeg and the Android libraries come from the main checkout's vendor/
# (made by src/scripts/ffmpeg-mobile.sh and android-libs.sh) when this checkout
# has none, and CARGO_TARGET_DIR defaults to the main checkout's target/,
# so a worktree never starts a second one.
set -euo pipefail

profile=${1:-release}
case $profile in release|debug) ;; *) echo "invalid build profile" >&2; exit 2 ;; esac
identity=${3:-isolated}
case $identity in
  isolated|production) ;;
  *) echo "identity must be isolated or production" >&2; exit 2 ;;
esac
# The phones' arm64 unless told otherwise; x86_64 is for the emulators CI
# smoke-tests on.
target=${2:-aarch64-linux-android}
case $target in
  aarch64-linux-android) abi=arm64-v8a ;;
  x86_64-linux-android) abi=x86_64 ;;
  *) echo "build-rust.sh: no Android ABI for $target" >&2; exit 2 ;;
esac
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/.." && pwd)
workspace=$repo/src
vendor_from=$workspace
if [ ! -d "$workspace/vendor/ffmpeg/$target" ]; then
  # A worktree: the main checkout is the one whose .git is a directory.
  main=$(git -C "$repo" worktree list --porcelain | sed -n '1s/^worktree //p')
  vendor_from=$main/src
fi
export CARGO_TARGET_DIR=${CARGO_TARGET_DIR:-$vendor_from/target}

mobile_env=$("$vendor_from/scripts/mobile-env.sh" "$target")
eval "$mobile_env"

flags=()
if [ "$profile" = release ]; then
  flags+=(--release)
else
  # The workspace's dev wildcard only optimizes external dependencies.
  # Keep the pixel loops fast enough for interactive previews on a phone.
  for crate in render text media export host; do
    flags+=(--config "profile.dev.package.concat-$crate.opt-level=2")
  done
fi
cd "$workspace"
started=$(date +%s)
BK_CUT_BUILD_IDENTITY="$identity" cargo ndk -t "$abi" --platform 26 build --locked "${flags[@]}" -p concat-mobile
echo "cargo ndk took $(( $(date +%s) - started ))s"

so=$CARGO_TARGET_DIR/$target/$profile/libconcat_mobile.so
libs=$here/app/src/main/jniLibs/$abi
mkdir -p "$libs"
cp "$so" "$libs/"
# ORT loads on demand, so DT_NEEDED on the engine cannot identify
# these libraries. Always refresh both, even for an incremental build.
for lib in libc++_shared.so libonnxruntime.so; do
  cp "$CONCAT_ANDROID_LIBS/$lib" "$libs/"
done

# The bindings, from the library's own metadata, by a bindgen built for
# this machine from the same uniffi.
(
  unset RUSTFLAGS
  cd "$here/uniffi-bindgen"
  cargo run -q --release --locked -- \
    generate --library "$so" --language kotlin --no-format \
    --out-dir "$here/app/src/main/java"
)
ls -la "$libs"
