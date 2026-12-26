#!/usr/bin/env bash
# Builds the engine for every ABI into the resources of the patches file.
# Needs Go and the Android NDK (ANDROID_NDK_HOME).
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK}"
bin=$(echo "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin)
lib=../patches/src/main/resources/ytmvpn/lib
work=$(mktemp -d) # Go also writes a C header, which must not end up in the patches file.

build() { # ABI GOARCH compiler [GOARM]
  echo "Building $1"
  CGO_ENABLED=1 GOOS=android GOARCH=$2 GOARM=${4:-7} CC="$bin/$3" \
    go build -trimpath -buildmode=c-shared \
    -ldflags "-s -w -extldflags '-Wl,-z,max-page-size=16384 -Wl,-soname,libn2k02vpn.so'" \
    -o "$work/$1/libn2k02vpn.so" .
  install -D -m 644 "$work/$1/libn2k02vpn.so" "$lib/$1/libn2k02vpn.so"
}

build arm64-v8a arm64 aarch64-linux-android26-clang
build armeabi-v7a arm armv7a-linux-androideabi26-clang 7
build x86_64 amd64 x86_64-linux-android26-clang
