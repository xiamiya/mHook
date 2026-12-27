#!/usr/bin/env bash
# 编译 liblidump.so（arm64-v8a + x86_64）到 app/src/main/jniLibs/<abi>/
# 用法：在 Git Bash 执行 bash native_lidump/build_lidump.sh
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NDK_DEFAULT="/g/AndroidSDK/ndk/27.0.12077973/toolchains/llvm/prebuilt/windows-x86_64/bin"
NDK_BIN="${NDK_BIN:-$NDK_DEFAULT}"
SRC="$ROOT/native_lidump"
OUT_A="$ROOT/app/src/main/jniLibs/arm64-v8a/liblidump.so"
OUT_X="$ROOT/app/src/main/jniLibs/x86_64/liblidump.so"
mkdir -p "$ROOT/app/src/main/jniLibs/arm64-v8a" "$ROOT/app/src/main/jniLibs/x86_64"
"$NDK_BIN/aarch64-linux-android24-clang" -shared -fPIC -O2 -fvisibility=hidden -Wl,-s -o "$OUT_A" "$SRC/li_mem.c" "$SRC/li_dumper.c"
"$NDK_BIN/x86_64-linux-android24-clang" -shared -fPIC -O2 -fvisibility=hidden -Wl,-s -o "$OUT_X" "$SRC/li_mem.c" "$SRC/li_dumper.c"
ls -l "$OUT_A" "$OUT_X"
