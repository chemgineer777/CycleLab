package dev.cyclelab.core.model

import kotlinx.serialization.Serializable

/**
 * Everything we keep about a ride after parsing it once.
 *
 * Deliberately independent of the athlete's FTP / HR zones: anything that depends on
 * thresholds (TSS, IF, time in zone, session type) is derived on demand from the stored
 * histograms via [dev.cyclelab.core.metrics.ThresholdMetrics], so changing your FTP (or the
 * app re-estimating it) never requires re-parsing FIT files.
 */
@Serializable
data class RideSummary(
    val id: String,
    val startEpochSec: Long,
    val subSport: String,
    val indoor: Boolean,
    val movingSec: Int,
    val elapsedSec: Int,
    val distanceKm: Double? = null,
    /** Local UTC offset where the ride happened, so it's counted on the day it was ridden. */
    val utcOffsetSec: Int? = null,
    /**
     * Version of the per-ride analysis that produced this summary ([dev.cyclelab.core.metrics.RideAnalyzer.ANALYSIS_VERSION]).
     * Summaries saved by older app versions decode as 0 and are re-analysed from their FIT files.
     */
    val analysisVersion: Int = 0,
    val ascentM: Double? = null,

    val hasPower: Boolean,
    val hasHr: Boolean,
    val avgPower: Double? = null,
    val normalizedPower: Double? = null,
    val maxPower: Int? = null,
    val workKj: Double? = null,
    val avgHr: Double? = null,
    val maxHr: Int? = null,
    val avgCadence: Double? = null,
    val avgTempC: Double? = null,
    val minTempC: Double? = null,
    val maxTempC: Double? = null,

    /** Efficiency factor: NP / average HR (watts per beat). Higher = fitter aerobically. */
    val efficiencyFactor: Double? = null,
    /** Pw:HR aerobic decoupling, % (first half vs second half EF, excluding warm-up). */
    val decouplingPct: Double? = null,
    /** Average HR during the best 20-min power window (used to estimate threshold HR). */
    val hrAtBest20Min: Double? = null,

    /** Mean-maximal power: duration (s) -> best average watts. */
    val mmp: Map<Int, Int> = emptyMap(),
    /** Seconds per 5 W bin of 1 s power (bin i = [5i, 5i+5) W). */
    val powerHist: List<Int> = emptyList(),
    /** Seconds per 5 W bin of 30 s rolling power (used for session classification). */
    val powerHist30s: List<Int> = emptyList(),
    /** Seconds per 1 bpm bin of heart rate (index = bpm). */
    val hrHist: List<Int> = emptyList(),

    val fatigueSegments: List<FatigueSegment> = emptyList(),
    val durability: List<DurabilityPoint> = emptyList(),
    val hrModel: HrPowerModel? = null,

    val deviceVo2Max: Double? = null,
    val deviceFtp: Int? = null,
    val deviceWeightKg: Double? = null,
    val deviceMaxHr: Int? = null,
    val deviceThresholdHr: Int? = null,
    /** Power meter / smart trainer that measured power (maker + serial), when the file says. */
    val powerMeterId: String? = null,
    val powerMeterName: String? = null,
)

/** A slice of the ride, used to show how output and HR evolve as you tire. */
@Serializable
data class FatigueSegment(
    val startMin: Double,
    val endMin: Double,
    val avgPower: Double?,
    val normalizedPower: Double?,
    val avgHr: Double?,
    /** avgPower / avgHr for the segment. */
    val wattsPerBeat: Double?,
    val avgCadence: Double?,
    val avgTempC: Double?,
    val cumulativeKj: Double?,
)

/** Best power for a duration, using only the part of the ride after [afterKj] kJ of work. */
@Serializable
data class DurabilityPoint(val afterKj: Int, val durationSec: Int, val watts: Int)

/**
 * Within-ride regression of heart rate on (lag-smoothed) power, elapsed time and temperature:
 *
 *   HR = intercept + bpmPerWatt * P + bpmPerHour * hours + bpmPerDegC * (T)
 *
 * bpmPerHour is cardiac drift at constant power (fatigue/dehydration/heat); bpmPerDegC is the
 * heat effect. Terms that can't be identified (constant power on an ERG trainer, <3 deg C range)
 * are null.
 */
@Serializable
data class HrPowerModel(
    val intercept: Double,
    val bpmPerWatt: Double?,
    val bpmPerHour: Double,
    val bpmPerDegC: Double?,
    val r2: Double,
    val blocks: Int,
    val meanPower: Double,
    val meanTempC: Double?,
    val meanHours: Double,
) {
    /** Watts lost per hour at a constant heart rate (positive = power fades). */
    val powerFadeWattsPerHour: Double?
        get() = bpmPerWatt?.takeIf { it > 0.05 }?.let { bpmPerHour / it }

    fun predictHr(power: Double, hours: Double, tempC: Double?): Double =
        intercept + (bpmPerWatt ?: 0.0) * power + bpmPerHour * hours +
            (bpmPerDegC ?: 0.0) * ((tempC ?: meanTempC ?: 0.0))
}
