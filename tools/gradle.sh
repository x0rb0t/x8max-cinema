#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
export ANDROID_HOME=${ANDROID_HOME:-"$HOME/Library/Android/sdk"}
export GRADLE_USER_HOME=${GRADLE_USER_HOME:-"$PWD/.gradle-home"}
exec ./gradlew "$@"
