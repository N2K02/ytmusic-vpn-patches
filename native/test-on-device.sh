#!/usr/bin/env bash
# Runs the tests of build-android-tests.sh on a connected emulator, also without a network.
set -euo pipefail
tests=${1:?Where the tests are}
device=/data/local/tmp/engine

run() { # Package and arguments
  local package=$1
  shift
  echo "== $package $*"
  adb shell "cd $device && TMPDIR=$device HOME=$device ENGINE_NETWORK=${network:-} ./$package.test -test.timeout 10m $*"
}

airplane_mode() {
  adb shell cmd connectivity airplane-mode "$1"
  sleep 15
}

adb shell "rm -rf $device && mkdir -p $device"
adb push "$tests"/*.test "$device/" >/dev/null
adb shell "chmod 755 $device/*.test"

run crash
run netstack
run tunnel
network=on run tunnel -test.v -test.run '^TestNetworkOfTheDevice$'
airplane_mode enable
network=off run tunnel -test.v -test.run '^TestNetworkOfTheDevice$'
airplane_mode disable
network=on run tunnel -test.v -test.run '^TestNetworkOfTheDevice$'
