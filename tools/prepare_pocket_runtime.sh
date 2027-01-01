#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
if [ -z "$NDK" ]; then NDK=$(sed -n 's/^ndk.dir=//p' "$ROOT/local.properties"); fi
mkdir -p "$ROOT/build/pocket-headers" "$ROOT/app/src/main/jniLibs/arm64-v8a"
cd "$ROOT"
./gradlew extractOnnxLib
cp "$ROOT"/app/build/onnxruntime/headers/*.h "$ROOT/build/pocket-headers/"
cmake -S app/src/main/cpp/pocket -B build/pocket-native -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release
cmake --build build/pocket-native --target pockettts_jni --parallel 2
cp build/pocket-native/libpockettts_jni.so app/src/main/jniLibs/arm64-v8a/

# Steam Audio headphone scene: built alongside (the public beta workflow runs this script).
bash "$ROOT/tools/prepare_steam_audio_runtime.sh"

# Speech recognition: built alongside for the same reason.
bash "$ROOT/tools/prepare_gigaam_runtime.sh"
