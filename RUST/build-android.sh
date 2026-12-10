#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORKSPACE="$ROOT/RUST"
ANDROID_API="${ANDROID_API:-29}"
ABIS=(arm64-v8a armeabi-v7a)
TARGETS=(aarch64-linux-android armv7-linux-androideabi)

if ! command -v cargo-ndk >/dev/null 2>&1; then
  echo "cargo-ndk is required. Install it with: cargo install cargo-ndk" >&2
  exit 2
fi
if [[ -z "${ANDROID_NDK_HOME:-}${ANDROID_NDK_ROOT:-}" ]]; then
  echo "Set ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) to an installed Android NDK." >&2
  exit 2
fi

rustup target add "${TARGETS[@]}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_NDK_ROOT}"
export RUSTFLAGS="${RUSTFLAGS:+$RUSTFLAGS }-C link-arg=-Wl,-z,max-page-size=16384"

cd "$WORKSPACE"
rm -rf "$ROOT/app/src/main/jniLibs/x86_64"
for i in "${!ABIS[@]}"; do
  abi="${ABIS[$i]}"
  target="${TARGETS[$i]}"
  ffmpeg_dir="$WORKSPACE/vendor/ffmpeg/$target"
  if [[ "${BUILD_FFMPEG:-1}" == "1" && ! -f "$ffmpeg_dir/lib/libavformat.a" ]]; then
    "$ROOT/src/scripts/ffmpeg-mobile.sh" "$target" "$ffmpeg_dir"
  fi
  if [[ ! -f "$ffmpeg_dir/include/libavformat/avformat.h" || ! -f "$ffmpeg_dir/lib/libavformat.a" ]]; then
    echo "FFmpeg Android development files missing for $target: $ffmpeg_dir" >&2
    echo "Run src/scripts/ffmpeg-mobile.sh $target $ffmpeg_dir" >&2
    exit 4
  fi
  sherpa_lib_dir="$WORKSPACE/vendor/sherpa-onnx/jniLibs/$abi"
  for library in libsherpa-onnx-c-api.so libonnxruntime.so; do
    if [[ ! -s "$sherpa_lib_dir/$library" ]]; then
      echo "Sherpa runtime missing for $abi: $sherpa_lib_dir/$library" >&2
      echo "Run RUST/fetch-sherpa-android.sh before building Android libraries." >&2
      exit 5
    fi
  done
  FFMPEG_DIR="$ffmpeg_dir" SHERPA_ONNX_LIB_DIR="$sherpa_lib_dir" \
    cargo ndk -t "$abi" --platform "$ANDROID_API" build --release -p concat-android

  source="$WORKSPACE/target/$target/release/libconcat_android.so"
  destination="$ROOT/app/src/main/jniLibs/$abi/libconcat_android.so"
  if [[ ! -f "$source" ]]; then
    echo "Expected native library was not produced: $source" >&2
    exit 3
  fi
  mkdir -p "$(dirname "$destination")"
  for library in libsherpa-onnx-c-api.so libonnxruntime.so libc++_shared.so; do
    install -m 0644 "$sherpa_lib_dir/$library" "$ROOT/app/src/main/jniLibs/$abi/$library"
  done
  install -m 0644 "$source" "$destination"
  echo "Installed $destination"
done
