#!/usr/bin/env bash
# Builds the rooted WPS supplicant helper (tools/opxwps/opxwps.c) into the app's jniLibs.
# Needs zig (pip install ziglang); the helper is static (musl), so no Android NDK is needed.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/tools/opxwps/opxwps.c"
CC=(python3 -m ziglang cc)

build() {
    local abi="$1" target="$2"
    local out="$ROOT/app/src/main/jniLibs/$abi/libopxwps.so"
    mkdir -p "$(dirname "$out")"
    "${CC[@]}" -target "$target" -static -fPIE -pie -Os -s -Wall -Wextra "$SRC" -o "$out"
    echo "built $out"
}

build arm64-v8a aarch64-linux-musl
build armeabi-v7a arm-linux-musleabi
build x86_64 x86_64-linux-musl
build x86 x86-linux-musl
