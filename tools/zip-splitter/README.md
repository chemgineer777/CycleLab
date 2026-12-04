# Zip Splitter (Android)

Small standalone app: pick a zip (or "Share"/"Open with" one into the app) and it is split into
standalone zips, each strictly smaller than a chosen size (default 30 MB = 30,000,000 bytes), saved
to `Downloads/ZipSplitter/<name>/`, with Share buttons.

- Files stay whole whenever they fit; a file too big for any part is cut into `name.001`, `name.002`, …
  and `HOW-TO-REJOIN.txt` is added to the last part.
- Each piece is compressed to a temp file before it is placed, so the size limit is exact, not estimated
  (`ZipSplitter.kt`, own minimal zip writer, no zip64).
- A non-zip file is zipped into parts the same way.

Build (from the repo root, after the Android SDK from `tools/setup-dev-env.sh` is installed):

    echo "sdk.dir=$HOME/android-sdk" > tools/zip-splitter/local.properties
    ./gradlew -p tools/zip-splitter :app:testDebugUnitTest :app:assembleDebug

APK: `tools/zip-splitter/app/build/outputs/apk/debug/app-debug.apk` (minSdk 29 / Android 10).
