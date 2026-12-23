#!/bin/sh
set -eu

root=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
out_dir=${1:?Usage: build-android.sh <jniLibs-output-dir> [abis...]}
shift
abis=${*:-"arm64-v8a x86_64"}

ndk=${ANDROID_NDK_HOME:-""}
if [ -z "$ndk" ] && [ -n "${ANDROID_HOME:-}" ]; then
  ndk=$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)
fi
if [ -z "$ndk" ] || [ ! -d "$ndk" ]; then
  echo "ANDROID_NDK_HOME must point to an installed Android NDK" >&2
  exit 1
fi
ndk_bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_DIR=${CARGO_TARGET_DIR:-"$root/target"}
export PATH="$HOME/.cargo/bin:$PATH"
export RUSTC_WRAPPER=""
export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

for abi in $abis; do
  case "$abi" in
    x86_64)
      target=x86_64-linux-android
      export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$ndk_bin/x86_64-linux-android26-clang"
      ;;
    arm64-v8a)
      target=aarch64-linux-android
      export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ndk_bin/aarch64-linux-android26-clang"
      ;;
    *)
      echo "Unsupported ABI: $abi" >&2
      exit 1
      ;;
  esac
  cargo build --manifest-path "$root/Cargo.toml" --locked --release --target "$target"
  mkdir -p "$out_dir/$abi"
  cp "$CARGO_TARGET_DIR/$target/release/libspeechdog_decoder.so" "$out_dir/$abi/"
done
