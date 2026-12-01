#!/usr/bin/env bash
# Steam Audio (Valve, Apache-2.0) for the headphone scene: the pinned SDK release + our thin JNI renderer
# (app/src/main/cpp/spatial). ARM only (arm64-v8a, armeabi-v7a); other ABIs keep the Kotlin renderer.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
if [ -z "$NDK" ]; then NDK=$(sed -n 's/^ndk.dir=//p' "$ROOT/local.properties"); fi
VERSION=4.8.1
SHA=4a0aa5ec1176f38f0b0993a37c2259d9e86f27e22d5e24f83ec4c3cb9a1d5449
WORK="$ROOT/build/steam-audio"
mkdir -p "$WORK"
ZIP="$WORK/steamaudio_$VERSION.zip"
if [ ! -f "$ZIP" ] || ! echo "$SHA  $ZIP" | shasum -a 256 -c - >/dev/null 2>&1; then
  curl -fsSL --retry 3 --retry-delay 2 "https://github.com/ValveSoftware/steam-audio/releases/download/v$VERSION/steamaudio_$VERSION.zip" -o "$ZIP"
fi
echo "$SHA  $ZIP" | shasum -a 256 -c -
rm -rf "$WORK/sdk"
unzip -q "$ZIP" 'steamaudio/include/*' 'steamaudio/lib/android-armv8/*' 'steamaudio/lib/android-armv7/*' 'steamaudio/THIRDPARTY.md' -d "$WORK/sdk"
SDK="$WORK/sdk/steamaudio"
STRIP="$NDK/toolchains/llvm/prebuilt/$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)/bin/llvm-strip"
for pair in arm64-v8a:android-armv8 armeabi-v7a:android-armv7; do
  ABI=${pair%%:*}; LIB=${pair##*:}
  OUT="$ROOT/app/src/main/jniLibs/$ABI"
  mkdir -p "$OUT"
  # Debug info only (the ARM library carries no Intel IPP; the code itself is unchanged).
  "$STRIP" --strip-debug -o "$OUT/libphonon.so" "$SDK/lib/$LIB/libphonon.so"
  cmake -S "$ROOT/app/src/main/cpp/spatial" -B "$WORK/build-$ABI" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM=android-24 -DCMAKE_BUILD_TYPE=Release \
    -DSTEAM_AUDIO_DIR="$SDK" -DPHONON_LIB="$OUT/libphonon.so"
  cmake --build "$WORK/build-$ABI" --target mytts_spatial --parallel 2
  cp "$WORK/build-$ABI/libmytts_spatial.so" "$OUT/"
  ls -la "$OUT/libphonon.so" "$OUT/libmytts_spatial.so"
done
