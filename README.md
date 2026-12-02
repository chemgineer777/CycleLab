# CycleLab

An Android app (plus a command-line tool) that takes your Garmin cycling data and digs into it:
power, heart rate, fitness trends, fatigue, heat effects, and *which training actually preceded your
biggest fitness gains*. Everything runs on the phone; nothing is uploaded anywhere.

| Trends | Insights | Ride detail |
|---|---|---|
| ![Trends](docs/screenshots/1_trends.jpg) | ![Insights](docs/screenshots/3_insights.jpg) | ![Ride](docs/screenshots/4_ride_detail.jpg) |

*(Screenshots use the built-in synthetic demo season.)*

## Getting your data in

**Recommended: automatic sync.** Garmin's Activity API is only granted to approved business
partners, so a personal app can't use it directly. intervals.icu is free, syncs from Garmin Connect
automatically and gives each user a personal API key — CycleLab pulls your rides from there:

1. Create an intervals.icu account and connect Garmin Connect (directly, not via Strava — Strava-sourced
   activities can't be downloaded through the API).
2. intervals.icu → Settings → Developer Settings → copy the API key.
3. CycleLab → Settings → Automatic sync → paste the key → *Sync now*.

How sync behaves:

- **New rides first.** Each sync checks everything since the last one (with a 3-day overlap to catch late
  uploads), so recent rides show up within a minute.
- **History fills in behind.** It then walks backwards through your history (default 5 years, configurable)
  in 4-month windows, checkpointing after each, so an interrupted backfill resumes where it stopped.
  Large histories are split across background runs automatically.
- **Automatic.** Runs when the app opens, every ~6 hours in the background (when online), on
  pull-to-refresh, and on *Sync now*. Settings shows last sync, how far back history has been
  downloaded, and any error.
- **Nothing is skipped.** A download that fails transiently is retried on the next run; the window isn't
  marked done until every ride in it is in.

**Alternatively, import files:**

| Route | How |
|---|---|
| **Garmin export** | garmin.com → Account → Data Management → *Export Your Data*; import the zip (Settings → Import). Full history in one go; nested zips are streamed. |
| **Individual FIT files** | Import, or "Share → CycleLab" / "Open with" from Files, Drive, email. |

Duplicates are detected by ride start time, so mixing an export with sync is safe.

**Updates never need a re-upload.** The original FIT files stay on the phone. Each stored ride
records which version of the analysis produced it; when an update improves the per-ride analysis,
the app re-analyses older rides from their FIT files in the background on first launch. (The CLI's
`--cache` refreshes the same way.)

## What it analyses

**Per ride** — NP, IF, TSS, VI, kJ, power curve, time in Coggan power zones / HR zones, efficiency
factor (NP ÷ HR), Pw:HR decoupling, automatic session classification (endurance, tempo, sweet spot,
threshold, VO2max, anaerobic, race/group…), and:

- **How you fade** — the ride split into segments showing power, HR and watts-per-beat as you tire.
- **Heart-rate model** — HR regressed on lag-smoothed power, elapsed time and temperature over
  30-second blocks: gives *cardiac drift* (bpm/hour at constant power), *power fade* (W/hour at
  constant HR) and a within-ride heat coefficient.
- **Durability** — best 1/5/20-min power still available after 500, 1000, 1500 … kJ of work.

**Over time** — CTL/ATL/TSB (fitness/fatigue/form), estimated FTP (critical-power fit to the upper
envelope of your rolling 3–30 min bests), W′, VO2max (10.8 × 5-min W/kg + 7, plus Garmin's own
figure when the device records it), efficiency factor, HR at a reference power, weekly zone
distribution, power curve now vs 6 weeks ago vs all time — with a best-efforts table under it
where every number opens the ride that set it.

**Temperature** — across rides, HR-at-reference-power, EF and decoupling are regressed on average
temperature while controlling for fitness (CTL) or ride length, plus a table by temperature band.

**What worked** — every week, the next 4 weeks' training (hours per zone, session-type counts,
long rides, load ramp…) is compared with how three fitness markers changed over those 4 weeks
(eFTP, temperature-adjusted aerobic efficiency, 5-min power). You get Spearman correlations,
top-third-vs-bottom-third comparisons, a ridge regression of the training mix, the change after
each session type relative to your typical 4-week change, and your best and worst blocks with
what they contained. It's honest about being correlational — caveats are shown in the app.

**Coach** (its own tab) — tell it what you train for (general fitness, gran fondo, ultra, road
race, criterium, time trial, climbing, gravel), the hours you have, and your events (A = main goal,
B = important, C = training race). It then gives you:

- **What works for you** — for each kind of training (endurance, tempo/sweet spot, threshold,
  VO2max/anaerobic, racing), the fitness gain per extra hour (and per 100 TSS) in a 4-week block of
  *your* history, other training and starting fitness held fixed, weighted by the markers that
  matter for your goal, with an evidence level (clear / possible / unclear) that accounts for
  overlapping blocks.
- **Phase** — base, build, peak, taper (or recovery after an A event), counted back from your next
  A event (or a close B event).
- **Load plan** — weekly TSS for a safe CTL ramp within the time you have, projected day by day to
  race day: fitness and form on the morning of each event, with a taper (A) or mini-taper (B).
- **Strengths and limiters** — long-ride readiness, durability at the event's workload, aerobic
  decoupling, VO2max and anaerobic power relative to FTP, consistency, too much tempo.
- **This week** — hours, mix and sessions with target watts. The mix starts from standard
  periodisation for your phase and goal; your own evidence only shifts time *between* intensity
  types, and only when it's at least "possible", so noise can't send you off doing nothing but
  intervals.

**Bad data** — on any ride's page: *Ignore power data* (mis-calibrated meter, glitches: the ride
still counts toward training load from heart rate, but leaves the power curve, FTP, VO2max and
efficiency) or *Exclude ride* (left out of everything). Both are reversible and the ride stays
listed, marked.

**Heart rate at reference power** — HR at one fixed power, tracked across your history: as you
get fitter it falls. The power defaults to an easy aerobic ~65% of FTP (or your typical steady
power if you rarely ride near that), and can be set in Settings.

Thresholds (FTP, LTHR, max HR) are estimated from your data but can be set manually. Changing them
is instant: rides are stored as threshold-independent summaries (with power/HR histograms), so
nothing needs re-parsing.

## Project layout

```
core/   Pure Kotlin/JVM analytics engine — FIT parsing (Garmin FIT SDK), all the maths. Unit-tested.
cli/    Command-line runner for the engine.
app/    Android app (Jetpack Compose, Material 3, custom Canvas charts).
```

The engine is deliberately Android-free so it can be tested quickly and reused (CLI, a future
desktop/web version).

## Building

Requirements: JDK 17+ and the Android SDK (Android Studio installs it).

```bash
./gradlew :core:test                 # 151 engine tests: known-truth physiology, FIT edge cases, scale, sync vs a fake server
./gradlew :app:assembleDebug         # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease       # minified, signed with the debug key for sideloading
./gradlew :app:testDebugUnitTest     # 190+ app tests: screens, user flows, sync worker + storage integration, upgrade re-analysis
tools/fake-icu/e2e.sh                # CLI sync end-to-end against a fake intervals.icu server
```

The test suites use fabricated data with known answers: a simulated rider whose FTP, cardiac
drift and heat response are set, seasons where a particular kind of training drives the gains
(the insights must find it) and random seasons (they must stay quiet), plus hostile inputs —
truncated/corrupt files, sensor dropouts, HR spikes, rate limits, HTML error pages, failing
downloads. If Robolectric can't download its Android image, pass `-ProboDir=<folder with the jar>`.

Or open the folder in Android Studio and press Run. Without an Android SDK configured, the build
skips `:app` and still builds `core` and `cli`.

### Command line

```bash
./gradlew :cli:installDist
cli/build/install/cyclelab/bin/cyclelab ~/Downloads/garmin-export --weight 72 --cache rides.json
cli/build/install/cyclelab/bin/cyclelab generate-sample /tmp/sample   # synthetic season to try it
```

Options: `--weight`, `--ftp`, `--lthr`, `--maxhr`, `--tz`, `--cache <file>` (only parse new files
next time), `--json <file>` (full machine-readable analysis). Coach: `--goal gran_fondo`,
`--hours 9`, `--event "2027-06-15,A,gran_fondo,6,Dragon Ride;2027-05-04,B,road_race"`.

Sync from intervals.icu into a folder (incremental on re-runs), then analyse it:

```bash
cyclelab sync ~/rides --icu-key $INTERVALS_API_KEY --history-from 2020-01-01
cyclelab ~/rides --weight 72 --cache ~/rides/.summaries.json
```

## Limitations / next steps

- Device temperature sensors read high in sun; indoor rides record room temperature.
- eFTP comes from best efforts, so it lags if you haven't ridden hard recently — set FTP manually
  or add an FTP history (`AthleteSettings.ftpHistory`, supported by the engine; UI not yet built).
- "What worked" needs ~3+ months of power+HR data; meaningful results need a year or more.
- Storage is a single JSON summary file — fine for a few thousand rides; move to Room beyond that.
- Ideas: FTP-history editor, W′ balance per ride, Garmin
  wellness data (sleep/HRV/resting HR) from the export as extra predictors in "what worked".
