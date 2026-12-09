#!/bin/bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
PLATFORM="${ANDROID_PLATFORM:-35}"
ANDROID_JAR="$SDK/platforms/android-$PLATFORM/android.jar"
[[ -f "$ANDROID_JAR" ]] || { echo "Android platform $PLATFORM not found in $SDK" >&2; exit 1; }
BUILDTOOLS="${ANDROID_BUILD_TOOLS:-$(find "$SDK/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)}"
[[ -x "$BUILDTOOLS/d8" ]] || { echo "Android d8 not found in $BUILDTOOLS" >&2; exit 1; }
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/classes" "$TMP/dex"
javac -source 8 -target 8 -classpath "$ANDROID_JAR" -d "$TMP/classes" \
  "$ROOT"/mac/audio/android/helper/src/dev/abin/phonebridge/*.java
"$BUILDTOOLS/d8" --release --min-api 33 --lib "$ANDROID_JAR" --output "$TMP/dex" "$TMP"/classes/dev/abin/phonebridge/*.class
jar cf "$ROOT/mac/audio/android/helper/phonebridge-helper.jar" -C "$TMP/dex" classes.dex
echo "Built mac/audio/android/helper/phonebridge-helper.jar"
