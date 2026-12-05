# NOTES — handoff log

Update this before any context compaction (see CLAUDE.md §9). Newest entry first. Keep numbers, units,
file paths, test output and error messages exactly as they were; don't paraphrase them.

## YYYY-MM-DD HH:MM UTC — <branch>

- **Goal:** what the owner asked for, in their words.
- **Done:** commits, PRs, files changed.
- **In progress:** the exact next step, with file paths.
- **Failing / errors:** test names and output, verbatim.
- **Rejected approaches:** what was tried and why it was dropped.
- **Open questions for the owner:**

## 2026-12-05 19:20 UTC — `claude/project-thread-f7y9ab` (v0.3.8)

- **Goal (owner):** after an uploaded Python "Training zones vs performance" analysis was compared with CycleLab:
  "Sure, but let's not call it commute. Just classify it as a ride with power or not. Can you account for the power
  meter discrepancy instead of ignoring one? ... It could be a bike fit thing effecting my efficiency. I do prefer
  the layout of the report from the new code." Then: "Can you generate a report with and without the stricter tests
  to compare?"
- **Done:** `Outcome.POWER_AT_HR` (`fitness/PowerAtHr.kt`, `RideSummary.hrPower` (`HrPowerProfile`, compact: a first version with per-bin objects grew summaries.json past `RideStoreRobustnessTest`'s 100 MB-per-250-ride-run limit), ANALYSIS_VERSION 6);
  `Outcome.SPEED_PER_HR` (charted only); `ResponseRide.setup` fixed effects + `setupOffsets`; `strict` flag
  (`--tests loose`); new report layout (`report/ReportFindings.kt`, `ResponseReportHtml.render`);
  `ResponseSim.withSecondBike` + powerAtHr in the sims; calibration tests for a second bike and loose mode.
- **Owner's data (unseen-week skill, hl 365):** base +9.85%; +setups +9.21%; +power at HR +9.82% (setups +8.88%);
  +speed per HR +7.94% (setups +5.97%); all +6.67%; power at HR alone +8.36% (early signs anaerobic t 2.17,
  aerobic t 1.98); speed alone −0.11%, without MTB −0.94%. 468 rides measure power at HR. The second
  power meter reads clearly differently from the main one (details in the project's private notes, not here). Shipped
  model = power at HR + setups: +8.9%, nothing graded. After the compact profile (bin centre HR instead of mean HR):
  477 rides, skill +9.0%, nothing graded.
- **Calibration (100 seasons):** second bike drifting 6% types / 3% contrasts; by feel 12% / 1%. Loose tests:
  drifting 72% / 38%, by feel 75% / 40%.
- **Rejected:** speed per heartbeat in the model (no signal, dilutes); dropping a meter (owner).

## 2026-12-05 09:10 UTC — `claude/project-thread-rt180a` (v0.3.7)

- **Goal (owner):** "If I am getting fitter from training, why can it not determine what type of efforts make
  this happen faster? Is it better if you limit the analysis to fewer types of efforts?" plus "Did the minutes
  in zone do poorly because it didnt weight the zone by its intensity" and "What if you ignore all data without
  power". Owner picked "Intensity-weighted zone time" on a decision card after the experiments below.
- **Experiments (owner's data, hl 365, same folds; unseen-week skill):** labels +8.53%; 5 content buckets
  +7.56%; 3 buckets +6.88%; zone time whole ride +5.54%, weighted 1/4/8/12/15 **+9.85%**; sustained-only
  +2.63%, weighted +6.67%; labels without no-power rides +7.02% (587 of 1345 rides kept); 5 buckets without
  no-power +7.11%. Nothing graded in any. Last 12 months: labels skill 14.0% (VO2max t 2.94, tempo t 3.96 =
  early signs), weighted zone time 29.3% (nothing stands out). Null sims (100 seasons, simulated zone time):
  weighted zone drift 5/6%, by-feel 7/6% vs labels 5/5% and 16/9% (types / intensity contrasts). Responder
  sim (threshold 0.6, 3 years, truth on labels): labels 9/20, weighted zone 6/20, sustained 14/20, 3 buckets 1/20.
  Scratch code: project `experiments/dose-variants-2026-12-05.patch` + `DoseVariantsTest-2026-12-05.kt`.
- **Done:** `response/ZoneDose.kt`, `ResponseRide.zoneHours` + `dose()`/`realHours()`,
  `FitnessAnalyzer.responseRides` fills zone time from `powerHist30s` and the ride's FTP; texts in report, coach,
  CLI and `CoachScreen` say zones / same training load; `ZoneDoseTest`; zone-time calibration tests (drift 6%
  types / 2% contrasts; by feel 11% / 1%). No ANALYSIS_VERSION change. versionCode 13 / "0.3.7".
  Core 225 pass, app 208 pass. CLI on owner's data: skill +9.9%, nothing graded, last 12 months nothing stands out.

## 2026-12-05 03:30 UTC — `claude/project-thread-rt180a` (v0.3.6)

- **Goal (owner):** "I dont understand how it can find no trend ... after 5 years and 2000 hours. Would it
  work better if it only analyzed the last year or two? Also wondering if the statistically significant
  thing is too strict. This is to try to make people feel better about training." Agreed follow-ups:
  (1) recency weighting + last 1–2 years variant, judged by unseen-week skill and calibration; (2) an
  "early signs" tier below possible, clear/possible bars unchanged, coach acts only on graded results.
- **Recency (owner's data, same validation folds = second half of history):** unweighted +6.0%; half-life
  365 d +8.5%; 730 d +7.3%. Last 6 months only as the test window (68 rides, noisy): all −2.5%, hl365 −4.1%,
  2-year-only +1.6%, 1-year-only +14.0% (60 rides). Null calibration (100 seasons): hl365 drift 5/5%,
  by-feel 14/7% (types/intensity contrasts); recent-only histories (62 / 114 weeks) 4–10%. Showing the
  main model AND a last-12-months look graded at full strength: 15–17% of null seasons graded something
  → the recent look is capped at early signs.
- **Done:** `halfLifeDays` (weighted Bayesian ridge, weights rescaled to row count), `validateFromDay`,
  `maxEvidence`, `recentLook`, `Evidence.LEANING` + `Evidence.graded`, report/coach/text early-sign lines.
  versionCode 12 / "0.3.6".
- **Early-sign thresholds:** t ≥ 1.5, sameSign ≥ 0.85, family placebo p ≤ 0.25 (a looser 1.25 / 0.80 / 0.50
  showed signs in 38% / 55% of null seasons; rejected).
- **Owner-specific results:** in the project's private memory.

## 2026-12-05 02:40 UTC — `claude/project-thread-rt180a` (v0.3.5)

- **Goal (owner):** "Sure" to fixing the blind review's top findings (review:
  project file `reviews/blind-review-2026-12-05.md`): (1) manual FTP rewrote the whole history; (2) drive
  the coach from `ResponseModel`; (3) eFTP / 5-min power must not judge session types; (4) try a narrower
  dose (minutes inside sustained ≥2 min efforts, power rides only, no HR dose), keep labels if it loses;
  (5) calibration over ≥100 seeds incl. riders who train by feel. Randomised N-of-1 blocks: out of scope.
- **Done:** `ftpOverrideFromDay` (+ app stamping/migration `stampFtpOverride`, CLI `--ftp-from`);
  `TypeContrast` in `ResponseModel` (bootstrap/placebo SE of the difference, family-wise placebo p over
  pairs); placebo now rotates tss/all-hours/no-power hours with type hours; `MAX_PLACEBO_P = 0.05` for both
  grades (was 0.10 for POSSIBLE when skill > 0); coach uses only graded intensity contrasts × `aerobicWeight`;
  `MarkerInsight.madeByHardEfforts` for eFTP / 5-min power; `ResponseSim` (shared simulator, `byFeel`);
  `ResponseCalibrationTest`. versionCode 11 / "0.3.5". ANALYSIS_VERSION unchanged (5).
- **Calibration (100 seasons each, before → after):** drifting form, single-type grades 11–17% → 4%;
  intensity contrasts → 4%. Train-by-feel: single types 22–30% → 18%; intensity contrasts → 7%.
  Power: VO2 responder graded 10/20 at 3 years (drift 0.02), unchanged by the tightening.
- **Rejected (owner's data):** hard-effort dose: unseen-week skill +1.7% vs +6.0% for session
  labels; on 100 train-by-feel sims it graded intensity contrasts in 11% vs 6%. Patch:
  project file `experiments/hard-effort-dose-2026-12-05.patch` (adds `RideSummary.sustainedPowerSec`,
  ANALYSIS_VERSION 6, `Dose.HARD_EFFORTS`).
- **Effect on the owner's coach:** in the project's private memory (not here: public repo).
- **Tests:** core 219 pass (`./gradlew :core:test`, ~5 min; calibration ~1 min of it); full app suite 208 pass. APK v0.3.5 signed `bd711c3e…63d27b` → `releases/cyclelab-v0.3.5-debug.apk`.
- **Open:** single-type effects stay biased when training follows form (≤20% false grades in sims); fixes
  would be a weekly-decision model or the randomised-block coach. Delayed-response kernel, meter fixed effects
  and IF-as-mediator (review §6) not done.

## 2026-12-05 01:30 UTC — `claude/project-thread-wimv0a` (v0.3.4)

- **Goal (owner):** separate the dose at an intensity from the resulting gain; use submaximal HR kinetics
  (rate of change of HR) as fitness markers; HR should qualify max efforts ("my max HR for a 20 min effort
  is not my sprint max").
- **Done:** `HrKinetics` events (ANALYSIS_VERSION 5), `HrKineticsNorm`, three new submaximal markers, `AllOutCheck`.
- **Owner's choice on a decision card:** session labels as dose + new HR measures (option C). Evidence on
  their data (unseen-week skill of `ResponseModel`): session labels +6.1%; zone time unscaled, power rides
  only +3.8%; zone time + HR zones + fitness scaling −1.2%. Zone-time dose also failed
  `CoachTest.randomSeasonsRarelyPersonalise`.
- **HR → power test (rejected):** pooled per-rider HR = b0 + b·P filtered(τ) + drift; best τ 30 s
  (resid SD 8.6 bpm); 150 train / 69 test rides. Efforts ≥2 min: recall 17/17, precision 54/101;
  20 s–2 min: recall 354/369, precision 328/507; Z5+ time bias +2.8 min/h (true 2.0); per-ride offset IQR ±20 W.
- **Tests:** core 216 pass. Next idea offered to the owner: per-ride whole-ride HR-response fit (lag τ and
  bpm/W on every power ride) as a less noisy kinetics marker.

## 2026-12-04 19:40 UTC — `claude/project-thread-wimv0a` (v0.3.3)

- **Goal (owner):** the training response report "is finding some correlation, but it should be better";
  run it on the owner's real Garmin export and find out why.
- **Data:** the owner's real export is private: never commit it or its numbers (this repo is public). The
  detailed findings are in the Claude project's private memory. Export layout: FIT files are in
  `DI_CONNECT/DI-Connect-Uploaded-Files/UploadedFiles_0-_Part<N>.zip.001/.002` (split volumes: `cat` the
  .001 and .002 together, then unzip); most of the ~57k FIT files are non-cycling and skipped.
- **Why findings were weak (general causes):** many rides without power (commutes, mountain biking) had no
  training type and were missing from every per-type regression; long rides with a few hard minutes were
  credited in full to VO2max/threshold; `ResponseModel.adjustedScore` wasn't centred per measure, so per-ride
  scores jumped by several SDs with which measures a ride had and the 12-week change was meaningless; one
  ride far above everything around it (likely a power meter reading high) can carry a "clear" finding.
- **Done:** see the PR. Core 213 tests pass; app `ReportFlowTest` 2/2; APK v0.3.3 (versionCode 9) signed
  `bd711c3e…63d27b` → `releases/cyclelab-v0.3.3-debug.apk`. Full app suite not re-run.
- **Rejected:** classifying no-power rides by HR zones: on the owner's power rides, HR-based type agreed
  with power-based type only 40–45%, so no-power hours are a control column instead. Loosening grading
  thresholds: not done (owner wants real signal).

## 2026-12-04 — `claude/coach-training-efficiency-9hyx3r` at `c9c57b2` (v0.3.2)

Covers all of the project's work on 2026-12-04: PRs #1–#6 on `chemgineer777/CycleLab`, all merged into
`claude/coach-training-efficiency-9hyx3r`. Sources: the PR descriptions, `git log`, and the code at `c9c57b2`.
Items marked **(uncertain)** could not be checked against the repo.

### Goal and definition of done

- **Goal (owner's words, from the project topic):** "Making an app that processes fitness Data, mainly cycling
  at the moment to give more detailed and technical analysis than standard apps. Also has a coaching function".
- Today's asks: (1) five features: wellness + readiness, send coach workouts to Garmin via intervals.icu,
  power-meter guard, planned vs done, FTP history editor; wellness fields hidden when not recorded;
  readiness out of 100; (2) a report of which training the rider responds to, with recovery cost and
  rebound from HRV / resting HR; (3) an ML model for "which sessions I respond to", judged by more power
  for longer, lower HR, less drift and higher efficiency, shown in the report; (4) compaction rules in
  CLAUDE.md and this NOTES.md.
- **Done means:** merged into the coach branch, the core and app suites passing, and a signed APK in the
  project's `releases/` folder that installs over the owner's app. Met for v0.3.2, except that the full app
  suite was not re-run after PR #3 (see Current state).

### PRs and files changed

| PR | Merged (UTC) | Merge commit | Version |
|---|---|---|---|
| #1 Engine: wellness + readiness, workouts to intervals.icu, power-meter guard, planned vs done | 2026-12-04 10:01 | `bbf280c` | 0.3.0 (versionCode 6) |
| #4 v0.3.0: keep the Rides list at the top; tests for the new cards | 2026-12-04 10:04 | `1ba07d8` | 0.3.0 |
| #2 Training response report, recovery cost and rebound | 2026-12-04 14:24 | `fe87727` | 0.3.1 (versionCode 7) |
| #3 Training-response model, shown in the in-app report | 2026-12-04 14:31 | `7bfc8d0` | — |
| #5 Version 0.3.2 | 2026-12-04 18:17 | `82f0f5c` | 0.3.2 (versionCode 8) |
| #6 CLAUDE.md compaction rules; add NOTES.md | 2026-12-04 18:25 | `c9c57b2` | — |

**PR #1** (all paths from the repo root):
- New engine: `core/src/main/kotlin/dev/cyclelab/core/wellness/Wellness.kt` (`WellnessDay`, `ReadinessAnalyzer`,
  `WellnessReport`), `core/src/main/kotlin/dev/cyclelab/core/sync/WellnessSync.kt`,
  `core/src/main/kotlin/dev/cyclelab/core/sync/IcuApi.kt` (wellness/events JSON, workout text, `PlanPublisher`),
  `core/src/main/kotlin/dev/cyclelab/core/coach/PlanTracker.kt`, `core/src/main/kotlin/dev/cyclelab/core/fitness/PowerMeters.kt`,
  `core/src/main/kotlin/dev/cyclelab/core/util/Portable.kt` (`EpochDays`, `Num`),
  `core/src/main/kotlin/dev/cyclelab/core/sample/SampleWellness.kt`.
- Changed engine: `core/src/main/kotlin/dev/cyclelab/core/coach/CoachAnalyzer.kt`, `.../coach/CoachModel.kt`
  (sessions on days, structured workout steps), `.../fit/FitParser.kt` (power meter identity from `device_info`),
  `.../metrics/RideAnalyzer.kt` (`ANALYSIS_VERSION = 4`), `.../model/RideSummary.kt` (`powerMeterId`),
  `.../model/Ride.kt`, `.../fitness/FitnessAnalyzer.kt`, `.../fitness/FitnessReport.kt`,
  `.../insights/InsightsAnalyzer.kt` (sleep feature), `.../report/TextReport.kt`, `.../sync/IntervalsIcuClient.kt`,
  `.../sync/SyncEngine.kt`, `cli/src/main/kotlin/dev/cyclelab/cli/Main.kt`.
- App: `app/build.gradle.kts`, `app/src/main/java/dev/cyclelab/app/AppViewModel.kt`, `.../MainActivity.kt`,
  `.../data/RideStore.kt`, `.../data/SyncWorker.kt`, `.../ui/Components.kt`, `.../ui/charts/Charts.kt`,
  `.../ui/screens/CoachPlanCards.kt` (new), `.../ui/screens/CoachScreen.kt`, `.../ui/screens/RideDetailScreen.kt`,
  `.../ui/screens/SettingsExtras.kt` (new), `.../ui/screens/SettingsScreen.kt`, `.../ui/screens/TrendsScreen.kt`.
- Tests: `core/src/test/kotlin/dev/cyclelab/core/PortableTest.kt`, `.../PowerMeterTest.kt`, `.../coach/PlanTest.kt`,
  `.../sync/IcuApiTest.kt`, `.../wellness/ReadinessTest.kt`.

**PR #4:** `app/src/main/java/dev/cyclelab/app/AppTasks.kt` (`onPost` hook), `.../ui/screens/RidesScreen.kt`
(stays at the top when new rides arrive: `requestScrollToItem(0)`), `app/src/test/java/dev/cyclelab/app/AppFlowTest.kt`,
`app/src/test/java/dev/cyclelab/app/NewCardsTest.kt` (new, 9 tests).

**PR #2:** `core/src/main/kotlin/dev/cyclelab/core/report/ResponseReport.kt`, `.../report/ResponseReportHtml.kt`,
`.../report/RecoveryCost.kt` (all new); `app/src/main/java/dev/cyclelab/app/ui/screens/ReportScreen.kt` (new),
`.../ui/screens/InsightsScreen.kt`, `.../MainActivity.kt`, `app/src/main/AndroidManifest.xml` (FileProvider
`${applicationId}.reports`), `app/src/main/res/xml/report_paths.xml` (new), `app/build.gradle.kts`,
`cli/src/main/kotlin/dev/cyclelab/cli/Main.kt` (`--report <file.html>`). Tests: `core/src/test/kotlin/dev/cyclelab/core/report/ResponseReportTest.kt`,
`.../report/RecoveryCostTest.kt`, `app/src/test/java/dev/cyclelab/app/ReportFlowTest.kt`.

**PR #3:** `core/src/main/kotlin/dev/cyclelab/core/response/ResponseModel.kt`, `.../response/ResponseText.kt` (new);
`.../fitness/FitnessAnalyzer.kt` (`responseRides()`), `.../fitness/FitnessReport.kt` (`trainingResponse`, nullable),
`.../report/ResponseReport.kt`, `.../report/ResponseReportHtml.kt` ("What the model learned" section),
`.../report/TextReport.kt`. Tests: `core/src/test/kotlin/dev/cyclelab/core/response/ResponseModelTest.kt`,
`.../report/ResponseReportTest.kt`.

**PR #5:** `app/build.gradle.kts` (`versionCode = 8`, `versionName = "0.3.2"`), `CLAUDE.md`.

**PR #6:** `CLAUDE.md` (§9 Compaction, release steps, report details), `NOTES.md` (new template).

### Decisions, alternatives rejected, and why

- **Power-meter guard threshold:** PR #1's description says meters ≥5% apart are flagged; the owner then chose
  20% (`7bb9745`, "Power-meter guard flags meters 20% or more apart (owner's choice)"), and `7d80ac4` compares
  meters without the intensity adjustment. Code: `FLAG_RATIO = 0.20`, `WINDOW_DAYS = 60`, `MIN_RIDES = 4`. The 5%
  in the PR #1 description is out of date.
- **Training-response model uncertainty:** plain regression errors and block-bootstrap errors were rejected as
  "far too optimistic when form drifts" (PR #3). Uncertainty is max(8-week block bootstrap, placebo spread from
  shifting the training calendar against the rides by whole weeks), with a family-wise placebo p.
- **Report only shows clear findings (owner's request):** sections with nothing clear collapse to one line, with
  numbers in a native `<details>` "Show the numbers anyway" fold (no scripts, works in the WebView).
- **Report is built by fixed rules, no AI and no network**, on the phone, as one self-contained HTML page.
- **Recovery cost uses a distributed-lag regression** over every session in the previous 7 days, so back-to-back
  sessions are separated instead of each morning being credited to the latest session only.
- **The coach still uses the existing "what worked" `TypeEffect`s,** not the new ML model (PR #3).
- **HRV / resting HR are not "what worked" inputs** (only sleep is), because they are partly outcomes of training.
- **Version 0.3.2 bump (PR #5)** so the APK with "What the model learned" installs as an update over 0.3.1.
- **Flow tests record messages through `AppTasks.onPost`** instead of collecting the view model's flow, which
  raced with the UI consuming the snackbar (PR #4).

### Exact values

- Versions: app `versionCode = 8`, `versionName = "0.3.2"` (history today: 6 / "0.3.0", 7 / "0.3.1", 8 / "0.3.2").
  `ANALYSIS_VERSION = 4` (3: power spikes removed; 4: which power meter measured the ride).
- Toolchain (`gradle/libs.versions.toml`, wrapper): Gradle 8.14.3, AGP 8.10.1, Kotlin 2.1.21, Compose BOM
  2025.05.00, Robolectric 4.14.1, Garmin FIT SDK `com.garmin:fit:21.222.0`; bytecode Java 17, Gradle run on JDK 21.
  Android SDK platform 35, build-tools 35.0.0.
- `InsightsAnalyzer`: `HORIZON_DAYS = 28`, `STEP_DAYS = 7`, `ADAPTATION_LAG_DAYS = 7`, `MIN_WINDOWS = 8`,
  `BURN_IN_DAYS = 42`. Markers: "eFTP" (W), "Aerobic efficiency" (W/bpm, temperature-adjusted, 28-day median),
  "5-min power" (W). Effective N = blocks / 4; p-values Bonferroni-adjusted across features.
- `RecoveryCostAnalyzer`: `BASELINE_DAYS = 28` (median), `MIN_BASELINE = 10`, `MIN_MORNINGS = 45`, `MIN_N = 5`;
  lag bins `1..1, 2..2, 3..3, 4..7` ("Next morning", "2nd", "3rd", "Days 4–7"); HRV on a log scale.
- `ResponseModel`: `WINDOW_DAYS = 42`, `TAU_DAYS = 21.0`, older volume days `43`–`120`, own earlier level days
  `43`–`70`, `PLACEBO_MIN_SHIFT = 56` days, `PLACEBO_MAX = 60` shifts, `BOOT_BLOCK_DAYS = 56`, `BOOTSTRAPS = 200`,
  validation `BLOCK_DAYS = 28`, `MIN_FOLDS = 3`, `MIN_SKILL = -0.03`, `MIN_RIDES = 60`, `MIN_SPAN_DAYS = 150`,
  `MIN_OUTCOME_RIDES = 25`. Grades: Clear = skill OK && t ≥ 2.5 && sign agreement ≥ 0.95 && family-wise
  p ≤ 0.05; Possible = t ≥ 1.5 && sign agreement ≥ 0.85 && p ≤ 0.10 (skill OK) or ≤ 0.05 (otherwise).
  Outcomes: steady-ride EF (NP ÷ HR), HR at the fixed reference power, decoupling (%), power fade per hour at
  constant HR; per-type effects standardised and averaged into one composite.
- `PowerMeters`: `FLAG_RATIO = 0.20`, `WINDOW_DAYS = 60`, `MIN_RIDES = 4`.
- Signing key SHA-256 `bd711c3e…63d27b` (`signing/cyclelab-release.jks` + `signing/keystore.properties`, gitignored).
  The key zip is in the project's shared uploads (see the `cloud-build-environment` project memory).

### Commands

Working (per CLAUDE.md §5 and today's PRs):
- `bash tools/setup-dev-env.sh` (fresh container; needs `dl.google.com` and `repo1.maven.org`)
- `./gradlew :core:test` (engine suite)
- `./gradlew :app:testDebugUnitTest -ProboDir=<dir>` (app suite; the setup script saves the Robolectric
  image under `$HOME/robolectric-offline`)
- `./gradlew :app:assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`, then copy to the project's
  `releases/cyclelab-v<versionName>-debug.apk`
- `./gradlew :cli:installDist` → `cli/build/install/cyclelab/bin/cyclelab`; `--report <file.html>` writes the report
- `tools/fake-icu/e2e.sh` (CLI sync end-to-end)

Failed / not usable:
- Building in the project's original cloud environment: `dl.google.com` was blocked there, so the Android SDK and
  Gradle's `google()` repo were unreachable (see the `cloud-build-environment` project memory). Fixed by the
  project's "Default" environment with unrestricted network.
- `sdkmanager`: its index `dl.google.com/android/repository/repository2-3.xml` was blocked; direct zips work.
- Robolectric `captureToImage()` hangs; text fields inside `AlertDialog` never go idle under Robolectric.
- Maven Central HTTP 429 on Robolectric `android-all-instrumented-15-robolectric-12650502-i7`; worked around
  offline via `-ProboDir`.

### Current state

- **Engine suite on `c9c57b2`, run 2026-12-04 in this thread:** `./gradlew :core:test` → BUILD SUCCESSFUL in 6m 49s;
  205 tests, 0 failures, 0 errors, 1 skipped (counted from `core/build/test-results/test/*.xml`).
- **App suite on `c9c57b2`: not run.** Its last full run was PR #2 (206 passed).

Test history today (from the PR descriptions):
- PR #4: core 187 (1 skipped), app 204, all passing in one full run; signed v0.3.0 APK built from it.
- PR #2: after merging the base, core 197 passed, app 206 passed.
- PR #3: after merging PR #2, `./gradlew :core:test` 205 passing and the app `*Report*` tests pass; **the full app
  suite was not run.** Earlier in PR #3 the full core suite ran before the last two tweaks (placebo shifts capped
  at 60, fatigue unit fix); only the response tests were re-run after them.
- PR #5: `ReportFlowTest` passes; APK signed with the permanent key. Full suites not re-run (no code change).

Releases in the project's shared files: `releases/cyclelab-v0.3.1-debug.apk`, `releases/cyclelab-v0.3.2-debug.apk`,
`apk/cyclelab-v0.3.0.apk`. No open error messages known.

### Unverified assumptions and caveats

- The training response report and recovery cost have only been tested on synthetic data, not the owner's real
  history. **(uncertain)** whether the owner has looked at the report on their phone yet.
- Recovery cost on synthetic data: found a planted −12% HRV dip and +5% rebound and a resting-HR rise; false
  alarms on pure noise under 10% (`RecoveryCostTest`).
- The ML model on simulated riders (VO2 responder, drift 0.02/day, 6 seeds each): 1 year ranked VO2max first 4/6,
  graded 0/6; 2 years 6/6 and 2/6; 3 years 6/6 and 6/6. Random drifting form, 12 seasons: ≤2 graded (1 at the time).
  With about a year of data, expect a ranking but no firm claims.
- Still unverified against the real intervals.icu API (CLAUDE.md §7): wellness field names (`hrv`, `restingHR`,
  `sleepSecs`, `sleepScore`, `weight`) and the events endpoints / workout upload format.
- The minified release APK (R8) has never been run.
- **(uncertain)** whether the full app suite passes on `c9c57b2`: last full run was PR #2 (206 passed).

### Next steps, in order

1. Owner checks the training response report (Insights > Open report) against their real data and says what
   looks off.
2. Run the full app suite (`./gradlew :app:testDebugUnitTest -ProboDir=<dir>`) on the coach branch, since it hasn't
   been run since PR #3.
3. Verify the wellness and calendar endpoints against the real intervals.icu API.
4. **(uncertain, from the project chat, not in the repo)** Before any paid multi-user sync, check intervals.icu's
   API terms and OAuth; later, move the correlation engine to a server.
