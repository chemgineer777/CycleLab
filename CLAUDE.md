# CycleLab — handover

Everything a fresh Claude Code session (or a developer) needs to carry on, without reading the whole
conversation. The full conversation is in `conversation/transcript.md`.

**Owner preference:** address the owner as "boss".

---

## 1. What it is

An Android app (plus a JVM command-line tool) that takes Garmin cycling data and does a deep technical
analysis. The owner's original goals:

- learn which past sessions correlated with the biggest fitness gains ("what worked");
- how power falls / heart rate rises as you tire (fatigue, durability);
- temperature effects;
- trends over time in power, heart rate, VO2max, threshold;
- sync recent activities automatically, with historical data too.

## 2. Where everything is

| | |
|---|---|
| GitHub | `AH-Ternary/CycleLab`, branch `main` (pushed 2026-12-02, commit `7a3b97d`) |
| GitHub (continued) | `chemgineer777/CycleLab` — history restored from the export bundle; coach work on `claude/coach-training-efficiency-9hyx3r` |
| This export | `code/cyclelab.bundle` (full git history), `code/source/` (working tree), `apk/cyclelab-debug.apk` |
| Restore from bundle | `git clone code/cyclelab.bundle CycleLab` |

GitHub note: the owner's Claude organisation blocks adding the GitHub *connector* (needs an org owner),
but attaching the repo to a cloud session with `add_repo` worked and allowed pushing.

## 3. Architecture

```
core/  Pure Kotlin/JVM engine. No Android. All maths + FIT parsing + sync engine. Heavily tested.
cli/   Command-line runner for the engine (analyse a folder/export; sync from intervals.icu).
app/   Android app: Jetpack Compose, Material 3, custom Canvas charts, WorkManager sync.
```

Key files:

- `core/.../fit/FitParser.kt` — Garmin FIT SDK (`com.garmin:fit:21.222.0`) → 1 Hz `RideStreams`. Gaps ≤10 s
  filled, longer = pauses removed. Sensor dropouts (field missing >5 s) read as no data. Multisport: keeps
  cycling legs only. Damaged full-length files rejected; truncated files keep what decoded. Records UTC offset.
- `core/.../metrics/RideAnalyzer.kt` — threshold-independent `RideSummary` per ride: NP, power curve,
  histograms, decoupling, fatigue segments, durability, HR~power+time+temp regression model.
  **`ANALYSIS_VERSION`** — bump whenever per-ride output changes (see §4).
- `core/.../metrics/ThresholdMetrics.kt` — FTP-dependent metrics derived on demand: IF, TSS, zones, session type.
- `core/.../fitness/FitnessAnalyzer.kt` — cross-ride: eFTP/CP (upper-envelope fit, credibility + decay),
  CTL/ATL/TSB, VO2max, normalised EF, HR at reference power, temperature + fatigue analysis, dedupe of
  multi-device rides, local-day bucketing, exclusions.
- `core/.../insights/InsightsAnalyzer.kt` — "what worked": 4-week blocks vs marker change 1 week later;
  Spearman with effective-N + Bonferroni p-values; session-type lift; ridge regression; best/worst blocks.
- `core/.../coach/CoachAnalyzer.kt`, `CoachModel.kt` — the coach: per-training-type return per hour
  (from `InsightsAnalyzer`'s `TypeEffect` regression), phase from the next A/B event, CTL/TSB
  projection to race day with taper, limiters, and this week's sessions. Goal, available hours and
  events live in `AthleteSettings` (`goal`, `weeklyHoursAvailable`, `events`). `FitnessReport.coach`.
- `core/.../sync/SyncEngine.kt`, `IntervalsIcuClient.kt` — two-phase sync (recent, then resumable history
  backfill), checkpointed; transient failures never advance cursors; per-activity give-up after 5 runs.
- `core/.../sample/SampleSeason.kt` — writes a realistic synthetic season of FIT files (demo data, tests).
- `app/.../data/RideStore.kt` — on-device storage. **`fit/` is the source of truth**; `summaries.json` is a
  batched cache rebuilt from `fit/` on load; JSON written fsync + `.bak`. Sync epoch; re-analysis.
- `app/.../data/SyncWorker.kt` — WorkManager: every ~6 h, on app open, pull-to-refresh, "Sync now";
  continues long backfills across runs (250 rides/run). `sourceFactory` injectable for tests.
- `app/.../AppTasks.kt` — app-scoped, serial queue for imports/demo/delete/re-analysis (survives the UI).
- `app/.../AppViewModel.kt`, `MainActivity.kt`, `ui/screens/*` (incl. `CoachScreen.kt`), `ui/charts/Charts.kt`.

## 4. Design decisions / invariants (don't break these)

1. **Bump `RideAnalyzer.ANALYSIS_VERSION`** whenever parsing or per-ride metrics change. On launch the app
   re-analyses older rides from their FIT files (no re-upload); the CLI cache refreshes too.
2. **`fit/` is the source of truth.** Never make `summaries.json` the only copy of anything.
3. **Summaries are threshold-independent.** Anything depending on FTP/HR zones is derived at analysis time
   (histograms stored), so changing FTP never requires re-parsing.
4. **HR at reference power uses one fixed power across all history** (default ≈65% of current FTP, judged
   against steady rides — FTP-independent steadiness: VI < 1.1, ≥40 min; fallback: typical steady power;
   user-settable). It must not scale with FTP per ride, or it hides fitness change.
5. **Per-ride user choices live in `AthleteSettings`** (`excludedRideIds`, `powerIgnoredRideIds`), not in
   summaries, so re-analysis and sync respect them. Delete-all clears them.
6. **"What worked" is observational and conservative:** responsive 28-day markers that can fall, 7-day
   adaptation lag, effective N = windows/4, Bonferroni across features, minimum meaningful variation.
   Random seasons should rarely produce headlines (test: ≤1 in 6).
7. **Charts:** single y-axis only (never dual-axis); validated CVD-safe palette in fixed order; date axes
   calendar-aligned; lines break across >28-day gaps; no repeated tick labels.
8. **Indoor rides** are excluded from heat regressions; EF is normalised for indoor, intensity and heat.
9. **The coach personalises conservatively.** The weekly mix starts from standard periodisation for
   phase + goal; personal "what works" evidence only redistributes time *between* intensity types
   (×1.5 clear, ×1.25 possible) and never changes total intensity. Random seasons must rarely
   personalise (test: ≤1 in 6). Load is capped by available hours (or ~15% above usual hours).
10. **No text fields inside `AlertDialog`** — under Robolectric they never go idle (tests hang).
   Editors are inline (see `CoachScreen`'s goal/event editors).
11. **Keep `core/` portable to iOS (Kotlin Multiplatform).** The owner may want an iOS version later;
   `core/` should then move to KMP as a lift-and-shift, not a rewrite. In **new or changed** engine code:
   - no `java.*` / `javax.*` APIs: use `kotlinx-datetime` style epoch days / plain Kotlin for dates,
     `kotlin.math`, Kotlin collections; no `java.io.File`, streams, `java.net` or `java.util.*`;
   - no `String.format` / `"%.1f".format(...)` (JVM-only): use a small common formatting helper;
   - keep anything platform-specific (FIT decoding, files, gzip/zip, HTTP, system time zone) behind a
     small interface at the edge, so pure logic never touches it;
   - kotlinx.serialization is fine (it's multiplatform).
   Existing JVM-only code (the porting backlog, don't add to it): `fit/FitParser.kt` and
   `sample/SampleSeason.kt` (Garmin Java FIT SDK, java.io, zip), `sync/IntervalsIcuClient.kt` (java.net),
   `java.time` in `FitnessAnalyzer`, `InsightsAnalyzer`, `CoachAnalyzer`, `SyncEngine`, `FitnessReport`,
   `Ride`, `TextReport`; `String.format` in `CoachAnalyzer`, `InsightsAnalyzer`, `TextReport`. When
   touching one of these anyway, prefer moving it toward the portable form.
12. **Garmin's official API** is business-only → intervals.icu (basic auth `API_KEY:<key>`, athlete `0` = me,
   `/api/v1/athlete/{id}/activities?oldest&newest`, `/api/v1/activity/{id}/file` gzip). Strava-sourced
   activities can't be downloaded.

## 5. Build & test

| Command | What |
|---|---|
| `./gradlew :core:test` | 162 engine tests (known-truth physiology, FIT edge cases, scale, sync vs fake server, exclusion) |
| `./gradlew :app:testDebugUnitTest -ProboDir=<dir>` | 195 app tests (screens, flows, sync worker, storage, re-analysis) |
| `tools/fake-icu/e2e.sh` | CLI sync end-to-end against a Python fake intervals.icu |
| `./gradlew :app:assembleDebug` | `app/build/outputs/apk/debug/app-debug.apk` |
| `./gradlew :cli:installDist` | `cli/build/install/cyclelab/bin/cyclelab` |

Status: core 162 tests, app 195 tests, all passing in isolation. **Timing-sensitive under full-suite load**
(re-run alone before treating as real): `DemoFlowTest.freshInstall_demo_trends_rides_detail_back`,
`ImportFlowTest` (`sendMultiple_*`, `viewFitGz`), `RecreateFlowTest.processDeathRecreation_doesNotReimportLaunchIntent`
(the UI consumes snackbar messages on display and the tests' collector can miss them).
`ScalePerformanceTest` now times the fastest of 5 runs after a full warm-up; `analyze` is ~90–130 ms for
1,500 rides and linear (ratio ~2.4) since the "what worked" window loop and rolling median stopped
re-scanning the whole history per window/day — keep it that way (binary-searched slices, sliding windows).

Run `tools/setup-dev-env.sh` in a fresh Linux container first. Environment gotchas it handles:

- `dl.google.com/android/repository/repository2-3.xml` was blocked, but direct package zips download fine
  (platform-35_r02.zip, build-tools_r35_linux.zip). `sdkmanager` can't be used.
- Maven Central rate-limits (HTTP 429, ~11 h) some large Robolectric artefacts. The app pins
  `nativeruntime-dist-compat:1.0.15`, and the Android 15 image is used offline via `-ProboDir`
  (jar 15-robolectric-14663667-i7 saved under the name 12650502-i7 that Robolectric 4.14.1 expects).
- Robolectric screenshots: `captureToImage()` hangs — tests draw `decorView` into a Bitmap instead;
  `@GraphicsMode(NATIVE)` + `robolectric.pixelCopyRenderMode=hardware`.
- Bytecode targets Java 17 (no toolchain download); JDK 21 runs Gradle 8.14.3.

**Signing (from v0.2.0):** builds are signed with a permanent personal key, SHA-256
`bd711c3e…63d27b`. It lives in `signing/` (`cyclelab-release.jks` + `keystore.properties`), which is
**gitignored — never commit it, the repo is public**. The owner keeps a private copy
(`CycleLab-signing-key-KEEP-PRIVATE.zip`). In a new container, ask the owner to upload that zip and unzip
it into `signing/` before building; `app/build.gradle.kts` then signs debug and release builds with it.
Without it, builds fall back to the container's own debug key and **will not install over the owner's
app** (an uninstall would delete their on-phone rides). v0.1.0 was signed with an old container debug
key (`0128a4c5…3a7ff0`) that no longer exists, so moving to v0.2.0 needed one uninstall + re-sync.

## 6. How it was tested

Two rounds of three parallel test subagents (in isolated git worktrees) fabricated data with known
answers and tried to break the code; every finding became a failing test, then a fix:

- Round 1: sync vs fake server (8 bugs), analytics on fabricated rides (12), UI rendering (8 groups).
- Round 2: app-level sync/storage integration (11), scale & realism (8 + perf), end-to-end app flows (15).

Their reports are in `conversation/transcript.md`; raw logs in `conversation/raw/subagents/`.

## 7. Not yet verified

- Never run on a physical phone, on the owner's real Garmin data, or against a real intervals.icu account.
- The minified release APK (R8) was built but never run.

## 8. Open ideas / known limitations

- Power glitches: `PowerMath.despike` (applied in `RideAnalyzer.summarize`, ANALYSIS_VERSION 3) removes
  isolated 1–3 s spikes (>2× and ≥500 W above the surrounding 3 s on both sides) and anything >3,000 W.
  Longer bad stretches still need the manual "Ignore power data".
- FTP history editor UI (engine supports `ftpHistory`).
- Power-meter swap/calibration guard.
- Rides uploaded >30 days after the ride date are caught only if older than the backfill reach.
- eFTP needs genuine hard efforts; low-confidence estimates are flagged (`CpEstimate.confident`).
- `summaries.json` single file is fine to a few thousand rides; consider Room beyond that.
- Sync notifications; Garmin wellness data (sleep, HRV, resting HR) from the export as extra predictors.
