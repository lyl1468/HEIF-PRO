#!/bin/sh
# 重新编译影调预览用原生 LUT 插值库（arm64-v8a + x86_64）
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/26.3.11579264}"
BIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
SRC="$ROOT/app/src/main/cpp/tonelut.cpp"
"$BIN/aarch64-linux-android30-clang++" -shared -O3 -fPIC -fvisibility=hidden -nostdlib++ \
  -o "$ROOT/app/src/main/jniLibs/arm64-v8a/libtonelut.so" "$SRC"
"$BIN/x86_64-linux-android30-clang++" -shared -O3 -fPIC -fvisibility=hidden -nostdlib++ \
  -o "$ROOT/app/src/main/jniLibs/x86_64/libtonelut.so" "$SRC"
echo "built libtonelut.so"
