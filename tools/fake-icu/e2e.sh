#!/usr/bin/env bash
# End-to-end test of `cyclelab sync` against tools/fake-icu/fake_icu.py.
# Usage: ./gradlew :cli:installDist && tools/fake-icu/e2e.sh
# Prints PASS/FAIL per check; "BUG" lines reproduce known defects. Exit status = number of FAILs.
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
CLI="$ROOT/cli/build/install/cyclelab/bin/cyclelab"
FAKE="$ROOT/tools/fake-icu/fake_icu.py"
WORK=$(mktemp -d)
FAILS=0
pass() { echo "PASS  $*"; }
failc() { echo "FAIL  $*"; FAILS=$((FAILS + 1)); }
check() { if eval "$1"; then pass "$2"; else failc "$2 ($1)"; fi; }
PIDS=()
cleanup() { for p in "${PIDS[@]}"; do kill "$p" 2>/dev/null; done; rm -rf "$WORK"; }
trap cleanup EXIT

"$CLI" generate-sample "$WORK/fit" 30 >/dev/null
start_fake() { # $1 = name, rest = extra args; sets URL
  rm -f "$WORK/$1.port"
  python3 -I "$FAKE" --fit-dir "$WORK/fit" --log "$WORK/$1.log" --port-file "$WORK/$1.port" "${@:2}" 2>/dev/null &
  PIDS+=($!)
  for _ in $(seq 50); do [ -s "$WORK/$1.port" ] && break; sleep 0.1; done
  URL="http://127.0.0.1:$(cat "$WORK/$1.port")"
}
TODAY=$(date +%F); HF=$(date -d "-150 days" +%F); TOMORROW=$(date -d "+1 day" +%F)
EXPECTED=$(ls "$WORK/fit" | sed -n 's/^sample_\([0-9-]*\)_.*/\1/p' | awk -v a="$HF" -v b="$TOMORROW" '$1>=a && $1<=b' | wc -l)
nfiles() { ls "$1" 2>/dev/null | grep -c '^icu_i[0-9]*\.fit\(\.gz\)\?$'; }

start_fake main
OUT=$("$CLI" sync "$WORK/a" --icu-key good-key --icu-url "$URL" --history-from "$HF" 2>/dev/null); RC=$?
check "[ $RC -eq 0 ]" "first sync exits 0"
check "[ $(nfiles "$WORK/a") -eq $EXPECTED ]" "first sync wrote all $EXPECTED in-range rides (got $(nfiles "$WORK/a"))"
check "! grep -q '\"download\": \"i900[12]\"' '$WORK/main.log'" "Run/EBikeRide never downloaded"
check "! [ -e '$WORK/a/icu_i9004.fit' ] && ! [ -e '$WORK/a/icu_i9004.fit.gz' ]" "duplicate (after a 429) not written twice"
check "grep -q 'History downloaded back to $HF' <<<\"\$OUT\"" "history complete back to $HF"
check "python3 -I -c 'import json,sys; s=json.load(open(sys.argv[1]))[\"state\"]; assert \"i9003\" in s[\"unavailableIds\"]' '$WORK/a/.cyclelab-sync.json'" "403 recorded as unavailable in state JSON"

: > "$WORK/main.log"
OUT=$("$CLI" sync "$WORK/a" --icu-key good-key --icu-url "$URL" --history-from "$HF" 2>/dev/null); RC=$?
check "[ $RC -eq 0 ] && grep -q 'downloaded 0' <<<\"\$OUT\"" "re-run downloads nothing"
check "[ $(grep -c '\"list\"' "$WORK/main.log") -eq 1 ]" "re-run is a single listing call"

OUT=$("$CLI" sync "$WORK/bad" --icu-key wrong --icu-url "$URL" --history-from "$HF" 2>/dev/null); RC=$?
check "[ $RC -eq 2 ] && grep -q '^Error:' <<<\"\$OUT\"" "bad key exits 2 with an error"

for i in $(seq 30); do
  OUT=$("$CLI" sync "$WORK/b" --icu-key good-key --icu-url "$URL" --history-from "$HF" --max-downloads 15 2>/dev/null)
  grep -q 'history still downloading' <<<"$OUT" || break
done
check "[ $(nfiles "$WORK/b") -eq $EXPECTED ]" "--max-downloads 15 over $i runs: all $EXPECTED rides, no gaps (got $(nfiles "$WORK/b"))"

# ---- known bugs -------------------------------------------------------------------------------
start_fake corrupt --corrupt-gzip
ERR=$("$CLI" sync "$WORK/c" --icu-key good-key --icu-url "$URL" --history-from "$HF" 2>&1 >/dev/null); RC=$?
if [ $RC -ne 0 ] && grep -q ZipException <<<"$ERR"; then echo "BUG   corrupt .fit.gz crashes 'cyclelab sync' (exit $RC, ZipException) and every re-run"; else pass "corrupt gzip handled"; fi

cp "$WORK/a/.cyclelab-sync.json" "$WORK/state.bak"; head -c 40 "$WORK/state.bak" > "$WORK/a/.cyclelab-sync.json"
ERR=$("$CLI" sync "$WORK/a" --icu-key good-key --icu-url "$URL" --history-from "$HF" 2>&1 >/dev/null); RC=$?
if [ $RC -ne 0 ] && grep -q 'Exception' <<<"$ERR"; then echo "BUG   truncated .cyclelab-sync.json (non-atomic writeText interrupted) crashes every run (exit $RC)"; else pass "truncated state file handled"; fi

echo "$FAILS failure(s)"
exit $FAILS
