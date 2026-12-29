#!/usr/bin/env bash
# Builds the tests of the engine for an x86_64 emulator into a directory, for test-on-device.sh.
set -euo pipefail
out=$(realpath -m "${1:?Where to write the tests}")
cd "$(dirname "$0")"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK}"
bin=$(echo "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin)
mkdir -p "$out"
for package in crash netstack tunnel; do
  CGO_ENABLED=1 GOOS=android GOARCH=amd64 CC="$bin/x86_64-linux-android26-clang" \
    go test -c -trimpath -o "$out/$package.test" "./$package"
done
