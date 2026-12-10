#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOCK_FILE="$ROOT/RUST/Cargo.lock"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
DEST_ROOT="${SHERPA_ANDROID_LIB_DIR:-$ROOT/RUST/vendor/sherpa-onnx/jniLibs}"

if [[ -z "$NDK" || ! -d "$NDK" ]]; then
  echo "Set ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) to an installed Android NDK." >&2
  exit 2
fi
if [[ ! -f "$LOCK_FILE" ]]; then
  echo "Cannot find Sherpa version lockfile: $LOCK_FILE" >&2
  exit 2
fi

VERSION="$(awk '/name = "sherpa-onnx-sys"/ { if (getline && match($0, /"[0-9][^"]*"/)) { value=substr($0, RSTART+1, RLENGTH-2); print value; exit } }' "$LOCK_FILE")"
if [[ -z "$VERSION" ]]; then
  echo "Could not read sherpa-onnx-sys version from $LOCK_FILE" >&2
  exit 2
fi

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
ARCHIVE="${SHERPA_ANDROID_ARCHIVE:-$WORK/sherpa-onnx-android.tar.bz2}"
if [[ -z "${SHERPA_ANDROID_ARCHIVE:-}" ]]; then
  URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v${VERSION}/sherpa-onnx-v${VERSION}-android.tar.bz2"
  echo "Downloading Sherpa-ONNX ${VERSION} Android runtimes"
  curl -fsSL --retry 5 --retry-all-errors "$URL" -o "$ARCHIVE"
fi

tar -xjf "$ARCHIVE" -C "$WORK"
HOST_TAG=""
for toolchain in "$NDK"/toolchains/llvm/prebuilt/*; do
  if [[ -d "$toolchain" ]]; then
    HOST_TAG="${toolchain##*/}"
    break
  fi
done
if [[ -z "$HOST_TAG" ]]; then
  echo "No LLVM prebuilt toolchain found under $NDK" >&2
  exit 3
fi

# Android ABI, Rust target triple, NDK sysroot triple.
ABIS=(arm64-v8a armeabi-v7a)
TARGETS=(aarch64-linux-android armv7-linux-androideabi)
SYSROOTS=(aarch64-linux-android arm-linux-androideabi)
RUNTIMES=(libsherpa-onnx-c-api.so libonnxruntime.so)
rm -rf "$DEST_ROOT/x86_64"

for i in "${!ABIS[@]}"; do
  abi="${ABIS[$i]}"
  target="${TARGETS[$i]}"
  sysroot="${SYSROOTS[$i]}"
  source_dir="$WORK/jniLibs/$abi"
  target_dir="$DEST_ROOT/$abi"
  libcxx="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/sysroot/usr/lib/$sysroot/libc++_shared.so"

  if [[ ! -d "$source_dir" ]]; then
    echo "Sherpa release ${VERSION} has no Android ABI directory: $abi" >&2
    exit 4
  fi
  for library in "${RUNTIMES[@]}"; do
    if [[ ! -s "$source_dir/$library" ]]; then
      echo "Missing or empty Sherpa runtime: $source_dir/$library" >&2
      exit 4
    fi
  done
  if [[ ! -s "$libcxx" ]]; then
    echo "NDK libc++ runtime not found: $libcxx" >&2
    exit 5
  fi

  mkdir -p "$target_dir"
  for library in "${RUNTIMES[@]}"; do
    install -m 0644 "$source_dir/$library" "$target_dir/$library"
  done
  install -m 0644 "$libcxx" "$target_dir/libc++_shared.so"
  echo "Installed libsherpa-onnx-c-api.so, libonnxruntime.so, and libc++_shared.so for $abi ($target)"
done
