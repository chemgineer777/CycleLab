# CycleLab

An Android app (plus a command-line tool) that takes your Garmin cycling data and digs into it:
power, heart rate, fitness trends, fatigue, heat effects, and *which training actually preceded your
biggest fitness gains*. Everything runs on the phone; nothing is uploaded anywhere.

| Trends | Insights | Ride detail |
|---|---|---|
| ![Trends](docs/screenshots/1_trends.jpg) | ![Insights](docs/screenshots/3_insights.jpg) | ![Ride](docs/screenshots/4_ride_detail.jpg) |

*(Screenshots use the built-in synthetic demo season.)*

## Getting your data in

| Route | How | Notes |
|---|---|---|
| **Garmin export** | garmin.com → Account → Data Management → *Export Your Data*. Import the zip in the app (Settings → Import). | Full history, one-off. Nested zips are streamed, so the whole export works. |
| **Individual FIT files** | Import, or "Share → CycleLab" / "Open with" from Files, Drive, email. | Garmin Connect web → activity → ⚙ → *Export Original*. |
| **intervals.icu sync** (optional) | Connect Garmin in intervals.icu, then paste your API key in Settings → *Sync now*. | Automatic ongoing sync. Activities that reached intervals.icu via Strava can't be downloaded. |

Why not Garmin's API directly? Garmin's Activity/Health APIs are only granted to approved business
partners, so a personal app can't use them. intervals.icu is free, syncs from Garmin automatically
and gives each user a personal API key — it's the practical bridge.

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
distribution, power curve now vs 6 weeks ago vs all time.

**Temperature** — across rides, HR-at-reference-power, EF and decoupling are regressed on average
temperature while controlling for fitness (CTL) or ride length, plus a table by temperature band.

**What worked** — every week, the next 4 weeks' training (hours per zone, session-type counts,
long rides, load ramp…) is compared with how three fitness markers changed over those 4 weeks
(eFTP, temperature-adjusted aerobic efficiency, 5-min power). You get Spearman correlations,
top-third-vs-bottom-third comparisons, a ridge regression of the training mix, the change after
each session type relative to your typical 4-week change, and your best and worst blocks with
what they contained. It's honest about being correlational — caveats are shown in the app.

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
./gradlew :core:test                 # engine tests (synthetic physiology + real FIT round-trips)
./gradlew :app:assembleDebug         # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease       # minified, signed with the debug key for sideloading
./gradlew :app:testDebugUnitTest     # renders screenshots of every screen to app/build/screenshots
```

Or open the folder in Android Studio and press Run. Without an Android SDK configured, the build
skips `:app` and still builds `core` and `cli`.

### Command line

```bash
./gradlew :cli:installDist
cli/build/install/cyclelab/bin/cyclelab ~/Downloads/garmin-export --weight 72 --cache rides.json
cli/build/install/cyclelab/bin/cyclelab generate-sample /tmp/sample   # synthetic season to try it
```

Options: `--weight`, `--ftp`, `--lthr`, `--maxhr`, `--tz`, `--cache <file>` (only parse new files
next time), `--json <file>` (full machine-readable analysis).

## Limitations / next steps

- Device temperature sensors read high in sun; indoor rides record room temperature.
- eFTP comes from best efforts, so it lags if you haven't ridden hard recently — set FTP manually
  or add an FTP history (`AthleteSettings.ftpHistory`, supported by the engine; UI not yet built).
- "What worked" needs ~3+ months of power+HR data; meaningful results need a year or more.
- Storage is a single JSON summary file — fine for a few thousand rides; move to Room beyond that.
- Ideas: background sync with WorkManager, FTP-history editor, W′ balance per ride, Garmin
  wellness data (sleep/HRV/resting HR) from the export as extra predictors in "what worked".
