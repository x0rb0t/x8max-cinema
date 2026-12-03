#!/usr/bin/env bash
# Pass the projector serial via ANDROID_SERIAL when more than one device is attached.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-"$HOME/Library/Android/sdk"}
platform="$sdk/platforms/android-35/android.jar"
adb="$sdk/platform-tools/adb"
tmp=$(mktemp -d)
remote="/data/local/tmp/x8max-pause-${tmp##*/}.jar"
trap 'rm -rf "$tmp"; "$adb" shell rm -f "$remote" >/dev/null' EXIT
mkdir -p "$tmp/classes"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 8 -cp "$platform" -d "$tmp/classes" \
  src/net/x8max/player/PcmClock.java src/net/x8max/player/PcmOutput.java tests/{PcmClockProbe,AudioPauseProbe}.java
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$tmp/classes" net.x8max.player.PcmClockProbe
"$sdk/build-tools/35.0.0/d8" --min-api 28 --lib "$platform" --output "$tmp/probe.jar" \
  "$tmp"/classes/net/x8max/player/*.class
"$adb" push "$tmp/probe.jar" "$remote"
"$adb" shell chmod 444 "$remote"
"$adb" shell CLASSPATH="$remote" app_process / net.x8max.player.AudioPauseProbe
