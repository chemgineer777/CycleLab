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
| GitHub (continued) | `chemgineer777/CycleLab` — history restored from the export bundle; coach work on `claude/coach-training-efficiency-9hyx3r` (PRs #1–#8 merged into it; blind-review fixes v0.3.5 + recency/early signs v0.3.6 + weighted zone-time dose v0.3.7 in PR #9 from `claude/project-thread-rt180a`) |
| APK releases | the Claude project's shared `releases/` folder, named `cyclelab-v<versionName>-debug.apk` |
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
- `core/.../coach/CoachAnalyzer.kt`, `CoachModel.kt` — the coach: "what works" comes from `ResponseModel`
  (per-type effects shown; the plan acts only on graded hour-for-hour `TypeContrast`s between intensity
  types, scaled by `aerobicWeight(goal)`), NOT the `InsightsAnalyzer` block regression (blind review
  2026-12-05: its errors are too narrow). Phase from the next A/B event, CTL/TSB
  projection to race day with taper, limiters, and this week's sessions. Goal, available hours and
  events live in `AthleteSettings` (`goal`, `weeklyHoursAvailable`, `events`). `FitnessReport.coach`.
- `core/.../wellness/Wellness.kt` — `WellnessDay` (HRV, resting HR, sleep, weight; all optional),
  `ReadinessAnalyzer` (readiness 0–100: form/CTL sets it, wellness can only subtract), `WellnessReport`
  (each measure only when recorded — the app hides the rest). `sync/WellnessSync.kt` fetches it.
- `core/.../coach/PlanTracker.kt` — planned vs done: adopted `PlanSnapshot`s (stored in the app's
  `AppSettings.plans`) matched to rides; shrinks the plan when recent plans keep being under-ridden.
  `CoachAnalyzer.schedule` puts sessions on days; `PlannedSession.workout` holds structured steps.
- `core/.../sync/IcuApi.kt` — intervals.icu JSON (wellness, events) and the workout text format;
  `PlanPublisher` sends a plan to the calendar, replacing only CycleLab's own events
  (`external_id` `cyclelab-…` or the "Planned by CycleLab" marker).
- `core/.../fitness/StandoutEfforts.kt` — names rides whose 5/20/60-min best is ≥15% above every other ride
  within ±180 days (≥10 others): usually a power meter reading high. Shown as a trust note in the report;
  never excluded automatically (the rider chooses "Ignore power data"). `FitnessReport.standoutEfforts`.
- `core/.../metrics/HrKinetics.kt` — submaximal HR kinetics per ride (`RideSummary.hrEvents`, ANALYSIS_VERSION 5):
  ONSET = ≥60 s easy then ≥180 s steady at ≥1.6× (τ fitted 5–120 s, HR rise at 3 min); RECOVERY = ≥180 s
  steady effort then ≥60 s at ≤1/1.6 (HR drop in 60 s). `fitness/HrKineticsNorm.kt` adjusts each event for
  power step and starting HR (rider-wide OLS, ≥30 events) → per-ride "HR rise into efforts" (lower = fitter)
  and "HR recovery" (higher = fitter). These and "HR at reference power" are extra `InsightsAnalyzer` markers
  (28-day medians, ≥30 rides; lower-is-better markers report % improvement). Kept OUT of `ResponseModel`
  (they diluted its unseen-week skill on the owner's data, +6.1% → +1%).
- `AllOutCheck` (in `FitnessAnalyzer.kt`) — eFTP / 5-min markers only use rides whose HR in the best 5 or
  20 min is ≥95% of the rider's 90th-percentile HR for that duration (`RideSummary.hrAtBest5Min`,
  `hrAtBest20Min`); rides without HR count as before. Judged per duration, not against sprint max HR.
- Dose for the training-response model (v0.3.7, owner's choice 2026-12-05) = **time in 5 power zones from 30 s
  power, weighted by intensity** (`response/ZoneDose.kt`: aerobic <76% FTP ×1, 76–95% ×4, 95–106% ×8, 106–120% ×12,
  >120% ×15; reuses the `TrainingType` slots, RACING = anaerobic; shown with `ZoneDose.label`). Owner's data
  unseen-week skill +9.9% vs +8.5% for session labels; by-feel false alarms no worse. Contrasts therefore compare
  zones for the same training load. The `InsightsAnalyzer` "return per hour" still uses whole rides by
  `TrainingType`. Also rejected 2026-12-05: zone time unweighted (+5.5%), sustained-effort zone time (+2.6%,
  weighted +6.7%), whole rides in 5 or 3 content buckets (+7.6%, +6.9%), dropping no-power rides (+7.0%). Earlier
  dose = whole rides by `TrainingType` (owner's choice, Dec 2026). Tried
  and rejected on real data: time in zone (30 s power, HR zones without power), optionally scaled to fitness
  (CTL) — worse unseen-week skill and it failed the coach's random-season test; a 2 h cap on session hours;
  estimating power from HR + its rate of change on no-power rides (found all ≥2 min efforts but only 54% of
  its flags were real); only the minutes inside sustained ≥2 min efforts on power rides (unseen-week skill
  +1.7% vs +6.0% for labels, and more false alarms for riders who train by feel; patch kept in the project's
  `experiments/` folder). No-power hours are a control column in both regressions.
- eFTP and 5-min power are trend markers only (`MarkerInsight.madeByHardEfforts`): interval sessions produce
  the efforts they're measured from, so they get no return per hour, nothing significant and no headline.
- `AthleteSettings.ftpOverride` applies from `ftpOverrideFromDay` (the app stamps the day it's saved and
  migrates old settings to the day of upgrade); null = every ride (tests, CLI `--ftp` without `--ftp-from`).
- `core/.../fitness/PowerMeters.kt` — power-meter guard: each meter vs the main (most-used) one by
  normalised EF on steady rides within ±60 days; ≥20% apart is flagged (owner's choice). Meter identity comes from FIT
  `device_info` (BIKE_POWER, else FITNESS_EQUIPMENT) → `RideSummary.powerMeterId` (ANALYSIS_VERSION 4).
- `core/.../response/ResponseModel.kt` — training-response model (prototype, `FitnessReport.trainingResponse`,
  text in `ResponseText`; shown as the "What the model learned" section of the training response report). Per ride, up to four outcomes (steady-ride EF, HR at
  reference power, decoupling, power fade) are each regressed (Bayesian ridge, `ResponsePrior` for future
  cross-rider pooling) on weighted zone hours/week (`ZoneDose`) over the previous 42 days (τ 21 d), fatigue
  going in, older volume, the outcome's own earlier level (days 43–70) and ride conditions; per-type
  effects are standardised and averaged. Uncertainty = max(8-week block bootstrap, placebo spread from
  shifting the training calendar); evidence also needs a family-wise placebo p and forward-chained
  validation vs the same model without training. `FitnessAnalyzer.responseRides` builds its input.
  Rides are recency-weighted (`DEFAULT_HALF_LIFE_DAYS = 365`: owner's data unseen-week skill +8.5% vs +6.0%
  unweighted, +7.3% at 730 d; calibration unchanged). `ResponseModel.recentLook` = last 12 months only
  (2+ years of history), capped at `Evidence.LEANING` because a second look raised random-season findings
  to 15–17% → `FitnessReport.trainingResponseRecent`. `Evidence.LEANING` ("Early sign": t ≥ 1.5, bootstrap
  sign ≥ 85%, family placebo p ≤ 0.25; 18% of drifting / 42% of train-by-feel null seasons show one) is
  shown, labelled, in the report, coach note and coach card, never acted on: use `Evidence.graded`
  (clear/possible) for anything that claims or acts.
- Measures (v0.3.8): `Outcome.POWER_AT_HR` — power at one reference HR for all history (`fitness/PowerAtHr.kt`:
  band centre where most rides have ≥300 s within ±7 bpm, rider-wide W/bpm slope; per-ride `RideSummary.hrPower`
  (`HrPowerProfile`: seconds + mean W per 2-bpm HR bin, 60 s smoothed, after 10 min; ~0.3 KB/ride), ANALYSIS_VERSION 6). `Outcome.SPEED_PER_HR` (km/h per 100 bpm
  on outdoor rides without power) is charted but NOT in `ResponseModel.DEFAULT_MEASURES`: on the owner's data it
  carried no signal (skill −0.1%) and diluted the model (+9.8% → +7.9%). `ResponseRide.setup` (power meter id, or
  sub-sport without power) gets its own baseline in every measure (fixed effect, ≥10 rides; also taken out of the
  "earlier level"), reported as `ResponseModelReport.setupOffsets` — owner's choice: never drop a meter, the
  difference may be bike fit. `ResponseSim.withSecondBike` tests it.
- Looser tests (`ResponseModel.analyze(strict = false)`, `FitnessAnalyzer.analyze(strictTests = false)`, CLI
  `--tests loose`): bootstrap-only ranges, no placebo / family-wise p / unseen-week gate, 90% = possible,
  95% = clear; report blocks at unadjusted p. Comparison only (owner's request): it grades 72–75% of null riders.
- `core/.../report/ReportFindings.kt` — the report's plain-language layout (owner's choice 2026-12-06, after an
  uploaded "Training zones vs performance" report): lede, tiles, numbered findings (`ReportFindings`), training by
  zone per 4-week block, each measure over time with a 28-day rolling median, setup-adjusted (`ReportTrends`),
  then model, block check, limits, method fold.
- `core/.../report/ResponseReport.kt`, `ResponseReportHtml.kt` — the "training response report": what went
  with the rider's gains, with block counts, ≈independent blocks, Bonferroni-adjusted p, 95% CIs and caveats
  measured from their data (breaks, FTP changes, season coverage). Fixed rules, no AI. Renders one
  self-contained HTML page (no scripts, no network). App: Insights card → `ReportScreen` (WebView) and
  Share (FileProvider `${applicationId}.reports`, `cache/reports/`). CLI: `--report <file.html>`.
  Shows only what's useful (owner's choice): markers or recovery rows with nothing clear collapse to one
  line, numbers in a native `<details>` fold ("Show the numbers anyway"), which works in the WebView with
  no scripts. `RecoveryCost.kt`: next-morning to day-7 HRV / resting HR after each
  training type (distributed-lag regression vs a 28-day median, CIs widened for autocorrelation) → dip and rebound.
  Lag bins: next morning, 2nd, 3rd, days 4–7 (`RecoveryCostAnalyzer.LAGS`); because every session in the
  previous 7 days is in the same regression, back-to-back sessions are separated rather than double-counted.
  The fitness sections (markers eFTP, Aerobic efficiency, 5-min power from `InsightsAnalyzer`) use 4-week
  blocks (`HORIZON_DAYS = 28`), a new one starting every week (`STEP_DAYS = 7`, so they overlap), each
  marker measured 1 week after the block ends (`ADAPTATION_LAG_DAYS = 7`).
- `core/.../util/Portable.kt` — `EpochDays` (ISO dates, weekdays) and `Num` (number formatting): use
  these instead of `java.time` / `String.format` in new engine code.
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
   phase + goal; only a graded `ResponseModel` contrast between two intensity types moves time from
   one to the other (×(1±0.5) clear, ×(1±0.25) possible, times `aerobicWeight(goal)`), never changing
   total intensity, and not in a taper or recovery week. Random seasons must rarely personalise (test:
   ≤1 in 6; `ResponseCalibrationTest`: ≤10% of 100 seasons, also for riders who train by feel).
   Load is capped by available hours (or ~15% above usual hours).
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
12. **Wellness is optional everywhere.** Nothing may require HRV/RHR/sleep; screens show a measure only
   when `WellnessReport.has*` is true; readiness without wellness = training-load score; a wellness
   download failure never fails ride sync (`SyncState.wellnessError`).
13. **The training-response model must stay calibrated against drift:** form wanders for reasons
   training can't explain, so its "could be chance" yardstick is the placebo (shifted calendar), not
   the regression's own errors. The placebo rotates the type hours together with fatigue, older volume
   and no-power hours; both grades need family-wise placebo p ≤ 0.05. `ResponseCalibrationTest` (100
   seasons each): drifting form ≤10% graded types and ≤10% graded intensity contrasts; riders who train
   by feel (`ResponseSim.byFeel`) ≤10% intensity contrasts, ≤20% single types (form-driven training biases
   single-type effects; that's why the coach uses contrasts). 1 year usually grades nothing, ~3 years
   finds a strong responder.
14. **Calendar writes only touch CycleLab's own events** (see `CalendarEvent.isOurs`). Never delete or
   edit anything else on the user's intervals.icu calendar.
15. **Garmin's official API** is business-only → intervals.icu (basic auth `API_KEY:<key>`, athlete `0` = me,
   `/api/v1/athlete/{id}/activities?oldest&newest`, `/api/v1/activity/{id}/file` gzip,
   `/api/v1/athlete/{id}/wellness?oldest&newest`, `/events` GET / `DELETE /events/{id}` / `POST /events/bulk`).
   Strava-sourced activities can't be downloaded. Workouts reach the Garmin only if the user enables
   "Upload planned workouts" in intervals.icu's Garmin settings.

## 5. Build & test

| Command | What |
|---|---|
| `./gradlew :core:test` | 225 engine tests (~5 min) (known-truth physiology, FIT edge cases, scale, sync vs fake server, exclusion, readiness, plans, power meters, training response) |
| `./gradlew :app:testDebugUnitTest -ProboDir=<dir>` | 208 app tests (~6 min) (screens, flows, sync worker, storage, re-analysis) |
| `tools/fake-icu/e2e.sh` | CLI sync end-to-end against a Python fake intervals.icu |
| `./gradlew :app:assembleDebug` | `app/build/outputs/apk/debug/app-debug.apk` |
| `./gradlew :cli:installDist` | `cli/build/install/cyclelab/bin/cyclelab` |

Status: core 225 tests, app 208 tests (v0.3.7, full suites), all passing. Flow tests record messages through `AppTasks.onPost` (as they are posted), which fixed the old
flakes where the UI consumed a snackbar message before the tests' collector saw it.
`ScalePerformanceTest` now times the fastest of 5 runs after a full warm-up; `analyze` is ~90–130 ms for
1,500 rides and linear (ratio ~2.4) since the "what worked" window loop and rolling median stopped
re-scanning the whole history per window/day — keep it that way (binary-searched slices, sliding windows).

Run `tools/setup-dev-env.sh` in a fresh Linux container first. Environment gotchas it handles:

- **`dl.google.com` must be reachable** (Android SDK zips *and* Gradle's `google()` Maven repo, which
  `maven.google.com` redirects to). Without it even `:core` won't configure, because the root build
  declares the Android plugin. Engine-only workaround: a scratch Gradle build whose settings include
  `core`/`cli` by `projectDir` with `mavenCentral()` only and the repo's version catalog.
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

**Releasing an APK:** bump `versionCode` and `versionName` in `app/build.gradle.kts` for every APK you hand
over (now `versionCode = 14`, `versionName = "0.3.8"`), build it signed with the owner's key (above), and
copy it to the project's `releases/` folder as `cyclelab-v<versionName>-debug.apk`. Cloud builds need
network access to `dl.google.com`; check with `curl -sI https://dl.google.com` before starting.

## 6. How it was tested

Two rounds of three parallel test subagents (in isolated git worktrees) fabricated data with known
answers and tried to break the code; every finding became a failing test, then a fix:

- Round 1: sync vs fake server (8 bugs), analytics on fabricated rides (12), UI rendering (8 groups).
- Round 2: app-level sync/storage integration (11), scale & realism (8 + perf), end-to-end app flows (15).

Their reports are in `conversation/transcript.md`; raw logs in `conversation/raw/subagents/`.

## 7. Not yet verified

- The owner ran v0.2.x on their phone with real data (2026-12-04). Still unverified against the real
  intervals.icu API: the wellness field names (`hrv`, `restingHR`, `sleepSecs`, `sleepScore`, `weight`)
  and the events endpoints/upload format (`category=WORKOUT`, `external_id`, workout text steps).
- The minified release APK (R8) was built but never run.

## 8. Open ideas / known limitations

- Power glitches: `PowerMath.despike` (applied in `RideAnalyzer.summarize`, ANALYSIS_VERSION 3) removes
  isolated 1–3 s spikes (>2× and ≥500 W above the surrounding 3 s on both sides) and anything >3,000 W.
  Longer bad stretches still need the manual "Ignore power data".
- Power-meter guard compares meters, not one meter drifting over time (fitness changes look the same).
- Rides uploaded >30 days after the ride date are caught only if older than the backfill reach.
- eFTP needs genuine hard efforts; low-confidence estimates are flagged (`CpEstimate.confident`).
- `summaries.json` single file is fine to a few thousand rides; consider Room beyond that.
- Sync notifications. Wellness from a Garmin export (not just intervals.icu). HRV/RHR as "what worked"
  inputs (only sleep is one now — HRV and RHR are partly outcomes of training).

## 9. Compaction

- When compacting, preserve exactly: parameter values, units, file paths, failing test output, error messages, and rejected approaches with reasons.
- Before any compaction, update NOTES.md with a handoff note.
- Never paraphrase numbers or code in summaries.
