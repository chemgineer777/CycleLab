package dev.cyclelab.core.fitness

import dev.cyclelab.core.coach.CoachReport
import dev.cyclelab.core.coach.GoalFocus
import dev.cyclelab.core.coach.TargetEvent
import dev.cyclelab.core.insights.InsightsReport
import dev.cyclelab.core.metrics.SessionType
import kotlinx.serialization.Serializable

/** User-entered settings. Anything left null is estimated from the data. */
@Serializable
data class FtpEntry(val epochDay: Long, val ftp: Double)

@Serializable
data class AthleteSettings(
    /**
     * An FTP you set by hand. It applies from [ftpOverrideFromDay] onwards and takes precedence over
     * [ftpHistory] there; older rides keep the FTP from your history or the estimate, so typing in
     * today's FTP doesn't rescore years of training. With no start day it applies to every ride
     * (tests and the command line's `--ftp`); the app always records the day you saved it.
     */
    val ftpOverride: Double? = null,
    /** First local day (epoch day) [ftpOverride] applies to; null = every ride. */
    val ftpOverrideFromDay: Long? = null,
    /** Known FTP values over time (e.g. from tests); each applies from its date until the next. */
    val ftpHistory: List<FtpEntry> = emptyList(),
    val weightKg: Double? = null,
    val maxHrOverride: Double? = null,
    val thresholdHrOverride: Double? = null,
    /** Look-back window for rolling best-effort estimates (eFTP, 5-min power). */
    val rollingWindowDays: Int = 60,
    /** Used only when there is no power data to estimate from. */
    val fallbackFtp: Double = 200.0,
    /** Rides left out of all analysis (still listed, marked as excluded, so they can be restored). */
    val excludedRideIds: Set<String> = emptySet(),
    /** Rides whose power data is wrong (bad calibration, glitches): analysed from heart rate only. */
    val powerIgnoredRideIds: Set<String> = emptySet(),
    /** Fixed power for the "heart rate at reference power" trend; null = about 65% of current FTP. */
    val hrReferencePower: Double? = null,
    /** Time zone used to bucket rides into days. */
    val zoneId: String = java.time.ZoneId.systemDefault().id,
    /** What you're generally training for (the coach weighs fitness markers by it). */
    val goal: GoalFocus = GoalFocus.GENERAL_FITNESS,
    /** Hours a week you can train; null = plan around what you've been riding recently. */
    val weeklyHoursAvailable: Double? = null,
    /** Events you're training for. */
    val events: List<TargetEvent> = emptyList(),
)

@Serializable
data class TrendPoint(val epochDay: Long, val value: Double)

@Serializable
data class PmcPoint(val epochDay: Long, val tss: Double, val ctl: Double, val atl: Double, val tsb: Double)

/** Critical-power fit (work = CP * t + W') over the rolling mean-max curve. */
@Serializable
data class CpEstimate(
    val epochDay: Long, val cp: Double?, val wPrimeJ: Double?, val r2: Double, val eftp: Double, val source: String,
    /** Backed by genuine hard efforts in the window. Low-confidence values jump when you next ride hard. */
    val confident: Boolean = false,
)

@Serializable
data class RideRow(
    val id: String,
    val epochDay: Long,
    val startEpochSec: Long,
    val indoor: Boolean,
    val movingMin: Double,
    val distanceKm: Double?,
    val tss: Double,
    val intensityFactor: Double?,
    val normalizedPower: Double?,
    val avgPower: Double?,
    val avgHr: Double?,
    val efficiencyFactor: Double?,
    val decouplingPct: Double?,
    val workKj: Double?,
    val avgTempC: Double?,
    val driftBpmPerHour: Double?,
    val ftpUsed: Double,
    val sessionType: SessionType,
    val powerZoneSec: List<Int>,
    /** Left out of all analysis by the user. */
    val excluded: Boolean = false,
    /** Power data ignored by the user; the ride counts from heart rate only. */
    val powerIgnored: Boolean = false,
)

@Serializable
data class WeekRow(
    val weekStartEpochDay: Long,
    val rides: Int,
    val hours: Double,
    val tss: Double,
    val kj: Double,
    /** Hours in Coggan power zones 1..7. */
    val powerZoneHours: List<Double>,
)

@Serializable
data class CurrentThresholds(
    val ftp: Double,
    val ftpSource: String,
    val thresholdHr: Double?,
    val thresholdHrSource: String,
    val maxHr: Double?,
    val maxHrSource: String,
    val weightKg: Double?,
    val cp: Double?,
    val wPrimeJ: Double?,
    val vo2MaxEstimate: Double?,
    val deviceVo2Max: Double?,
    val ctl: Double?,
    val atl: Double?,
    val tsb: Double?,
)

@Serializable
data class TempBin(
    val label: String,
    val rides: Int,
    val meanEf: Double?,
    val meanDecouplingPct: Double?,
    val meanHrAtRefPower: Double?,
    val meanDriftBpmPerHour: Double?,
)

@Serializable
data class TemperatureAnalysis(
    val referencePower: Double?,
    val bins: List<TempBin>,
    /** Across rides: change in HR at the reference power per +1 deg C, controlling for CTL. */
    val hrPerDegC: Double?,
    val hrPerDegCStdErr: Double?,
    /** Across rides: change in EF (W/bpm) per +1 deg C, controlling for CTL. */
    val efPerDegC: Double?,
    /** Across rides: change in decoupling (percentage points) per +1 deg C. */
    val decouplingPerDegC: Double?,
    /** Median of the within-ride temperature coefficients (rides with >= 3 deg C range). */
    val withinRideMedianBpmPerDegC: Double?,
    val ridesUsed: Int,
)

@Serializable
data class DurationBin(val label: String, val rides: Int, val meanDecouplingPct: Double?, val meanDriftBpmPerHour: Double?)

@Serializable
data class DurabilityRow(val afterKj: Int, val durationSec: Int, val bestWatts: Int, val pctOfFresh: Double)

@Serializable
data class FatigueAnalysis(
    /** Median HR rise per hour at constant power, across rides >= 90 min. */
    val medianDriftBpmPerHour: Double?,
    /** Median power lost per hour at constant HR. */
    val medianPowerFadeWPerHour: Double?,
    val driftTrend: List<TrendPoint>,
    val decouplingByDuration: List<DurationBin>,
    /** Best efforts after N kJ, over the recent window, as % of fresh best in the same window. */
    val durabilityCurve: List<DurabilityRow>,
    /** Per ride: best 20-min after 1500 kJ as % of rolling-fresh best 20-min. */
    val durabilityTrend: List<TrendPoint>,
)

@Serializable
data class FitnessReport(
    val generatedEpochSec: Long,
    val current: CurrentThresholds,
    val rides: List<RideRow>,
    val pmc: List<PmcPoint>,
    val cpHistory: List<CpEstimate>,
    val vo2MaxEstimate: List<TrendPoint>,
    val deviceVo2Max: List<TrendPoint>,
    val best5MinRolling: List<TrendPoint>,
    val efficiency: List<TrendPoint>,
    val efficiencyRolling: List<TrendPoint>,
    val referencePower: Double?,
    /** Why this reference power, e.g. "≈65% of your FTP". */
    val referencePowerBasis: String? = null,
    val hrAtReferencePower: List<TrendPoint>,
    val weekly: List<WeekRow>,
    val powerCurveRecent: Map<Int, Int>,
    val powerCurvePrevious: Map<Int, Int>,
    val powerCurveAllTime: Map<Int, Int>,
    /** Which ride set each point of the curves above (duration -> ride id), so a value can be opened. */
    val powerCurveRecentRides: Map<Int, String> = emptyMap(),
    val powerCurvePreviousRides: Map<Int, String> = emptyMap(),
    val powerCurveAllTimeRides: Map<Int, String> = emptyMap(),
    val temperature: TemperatureAnalysis,
    val fatigue: FatigueAnalysis,
    val insights: InsightsReport,
    /** Personal coaching: what works for you, your training phase and this week's plan. */
    val coach: CoachReport? = null,
    /** HRV, resting HR, sleep and weight trends; null when no wellness data has been synced. */
    val wellness: dev.cyclelab.core.wellness.WellnessReport? = null,
    /** Readiness (0-100) for each of the last 90 days. */
    val readinessTrend: List<TrendPoint> = emptyList(),
    /** Which kinds of training come before better rides for you (null until there's enough history). */
    val trainingResponse: dev.cyclelab.core.response.ResponseModelReport? = null,
    /** The same model on the last 12 months only, findings capped at early signs (2+ years of history). */
    val trainingResponseRecent: dev.cyclelab.core.response.ResponseModelReport? = null,
    /** Power-meter comparison; null unless rides came from two or more meters. */
    val powerMeters: PowerMeterReport? = null,
    /** Rides whose best efforts stand far above everything around them (possible power-meter errors). */
    val standoutEfforts: List<StandoutEffort> = emptyList(),
    /** Each ride's fitness measures (for the report's charts), with the setup it was measured on. */
    val measureTrends: List<MeasurePoint> = emptyList(),
    /** The reference heart rate for "power at a fixed heart rate". */
    val powerAtHrReference: PowerAtHr.Reference? = null,
    /** False when the training-response model was run with the looser tests (comparison only). */
    val strictTests: Boolean = true,
)

/** One ride's value of one fitness measure. */
@Serializable
data class MeasurePoint(
    val epochDay: Long,
    val outcome: dev.cyclelab.core.response.Outcome,
    val value: Double,
    val setup: String? = null,
)
