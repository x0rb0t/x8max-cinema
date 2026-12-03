#!/usr/bin/env bash
# Run the synthetic receiver integration check on a running Android emulator.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-"$HOME/Library/Android/sdk"}
serial=${ANDROID_SERIAL:-emulator-5568}
if [[ ! "$serial" =~ ^emulator-[0-9]+$ ]]; then
  echo 'Set ANDROID_SERIAL to an Android emulator serial.' >&2
  exit 2
fi
adb=("$sdk/platform-tools/adb" -s "$serial")
(
  classes=$(mktemp -d)
  trap 'rm -rf "$classes"' EXIT
  "${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 8 -d "$classes" \
    src/net/x8max/player/EncodedQueue.java tests/EncodedQueueProbe.java
  "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Xmx64m -cp "$classes" net.x8max.player.EncodedQueueProbe
)
bash tools/gradle.sh -I tests/receiver.gradle assembleDebug assembleDebugAndroidTest
abi=$("${adb[@]}" shell getprop ro.product.cpu.abi | tr -d '\r')
app=$(find build/outputs/apk/debug -name "*-${abi}-debug.apk" -print -quit)
if [[ -z "$app" ]]; then
  echo "No debug APK for emulator ABI $abi" >&2
  exit 1
fi
test_apk=$(find build/outputs/apk/androidTest/debug -name '*.apk' -print -quit)
"${adb[@]}" install -r -t "$app"
"${adb[@]}" install -r -t "$test_apk"
report=$("${adb[@]}" shell am instrument -w -r net.x8max.player.probe.test/net.x8max.player.AirMediaProbe)
echo "$report"
[[ "$report" == *"receiver media probe passed"* && "$report" == *"INSTRUMENTATION_CODE: -1"* ]]
