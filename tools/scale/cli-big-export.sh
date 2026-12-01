#!/usr/bin/env bash
# Builds a large fabricated Garmin Connect export (default 1,500 three-hour 1 Hz rides, ~250 MB of FIT inside one
# zip) and runs the CLI on it with a capped heap, to check the import streams instead of buffering the export.
#
#   tools/scale/cli-big-export.sh [out-dir] [rides] [heap]
set -euo pipefail
cd "$(dirname "$0")/../.."
OUT="${1:-build/big-export}"
RIDES="${2:-1500}"
HEAP="${3:-256m}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
if [ ! -f "$OUT/export/manifest.txt" ]; then
  CYCLELAB_BIG_EXPORT_DIR="$OUT/export" CYCLELAB_BIG_EXPORT_RIDES="$RIDES" \
    ./gradlew :core:test --tests 'dev.cyclelab.core.scale.BigExportWriter' --rerun -q
fi
cat "$OUT/export/manifest.txt"; echo
./gradlew :cli:installDist -q
set +e
start=$(date +%s)
# timeout: after an OutOfMemoryError in the main thread the CLI's non-daemon parse pool keeps the JVM alive forever
JAVA_OPTS="-Xmx$HEAP" timeout "${CLI_TIMEOUT:-900}" cli/build/install/cyclelab/bin/cyclelab "$OUT/export" --tz Europe/London \
  > "$OUT/report.txt" 2> "$OUT/stderr.txt"
code=$?
set -e
echo "wall: $(( $(date +%s) - start )) s"
grep -E "Found|OutOfMemory|Exception" "$OUT/stderr.txt" | head -20
[ "$code" = 124 ] && echo "CLI did not exit within ${CLI_TIMEOUT:-900} s (hung)"
echo "exit=$code  (report: $OUT/report.txt)"
