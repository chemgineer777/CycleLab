#!/usr/bin/env bash
# Sets up a fresh Linux container (e.g. a Claude Code cloud session) to build and test CycleLab.
# Needs: JDK 17+ and network access to dl.google.com and repo1.maven.org.
# Usage: run from the repository root:  bash setup-dev-env.sh
set -euo pipefail

SDK="${ANDROID_HOME:-$HOME/android-sdk}"
ROBO="${ROBO_DIR:-$HOME/robolectric-offline}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fetch() { curl -fSL --retry 4 --retry-delay 5 -o "$2" "$1"; }

if [ ! -d "$SDK/platforms/android-35" ]; then
  echo "Installing Android SDK platform 35 + build-tools 35.0.0 into $SDK"
  mkdir -p "$SDK/platforms" "$SDK/build-tools" "$SDK/licenses"
  # sdkmanager's repository index may be blocked; the package zips themselves download fine.
  fetch https://dl.google.com/android/repository/platform-35_r02.zip "$TMP/platform.zip"
  unzip -q "$TMP/platform.zip" -d "$SDK/platforms" && mv "$SDK"/platforms/android-* "$SDK/platforms/android-35" 2>/dev/null || true
  fetch https://dl.google.com/android/repository/build-tools_r35_linux.zip "$TMP/bt.zip"
  unzip -q "$TMP/bt.zip" -d "$SDK/build-tools" && mv "$SDK"/build-tools/android-* "$SDK/build-tools/35.0.0" 2>/dev/null || true
  printf "\n24333f8a63b6825ea9c5514f83c2829b004d1fee\n" > "$SDK/licenses/android-sdk-license"
fi
echo "sdk.dir=$SDK" > local.properties

# Robolectric 4.14.1 runs SDK 35 tests on android-all-instrumented 15-robolectric-12650502-i7, which
# Maven Central has rate-limited (HTTP 429). A newer build of the same Android 15 image works; save it
# under the expected name and run tests offline with -ProboDir.
JAR="$ROBO/android-all-instrumented-15-robolectric-12650502-i7.jar"
if [ ! -s "$JAR" ]; then
  echo "Downloading Robolectric Android 15 image (~200 MB) into $ROBO"
  mkdir -p "$ROBO"
  fetch https://repo1.maven.org/maven2/org/robolectric/android-all-instrumented/15-robolectric-14663667-i7/android-all-instrumented-15-robolectric-14663667-i7.jar "$JAR"
fi

cat <<EOF

Ready.
  ./gradlew :core:test
  ./gradlew :app:testDebugUnitTest -ProboDir=$ROBO
  ./gradlew :app:assembleDebug        # -> app/build/outputs/apk/debug/app-debug.apk
  ./gradlew :cli:installDist          # -> cli/build/install/cyclelab/bin/cyclelab
EOF
