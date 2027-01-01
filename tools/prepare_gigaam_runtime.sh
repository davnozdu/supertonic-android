#!/usr/bin/env bash
# GigaAM v4 speech recognition (app/src/main/cpp/gigaam, plain C, MIT) for every ABI that is shipped.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
if [ -z "$NDK" ]; then NDK=$(sed -n 's/^ndk.dir=//p' "$ROOT/local.properties"); fi
for ABI in arm64-v8a armeabi-v7a x86 x86_64; do
  OUT="$ROOT/app/src/main/jniLibs/$ABI"; B="$ROOT/build/gigaam-$ABI"
  mkdir -p "$OUT"
  cmake -S "$ROOT/app/src/main/cpp/gigaam" -B "$B" -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-24 -DCMAKE_BUILD_TYPE=Release
  cmake --build "$B" --target mytts_gigaam
  cp "$B/libmytts_gigaam.so" "$OUT/"
done
