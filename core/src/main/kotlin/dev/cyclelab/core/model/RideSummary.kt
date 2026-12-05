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
    /** Mean HR during the best 5-min power (how close to all-out that effort was). */
    val hrAtBest5Min: Double? = null,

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
    /** Submaximal efforts' HR onset and recovery (needs power and HR). */
    val hrEvents: List<HrEvent> = emptyList(),

    val deviceVo2Max: Double? = null,
    val deviceFtp: Int? = null,
    val deviceWeightKg: Double? = null,
    val deviceMaxHr: Int? = null,
    val deviceThresholdHr: Int? = null,
    /** Power meter / smart trainer that measured power (maker + serial), when the file says. */
    val powerMeterId: String? = null,
    val powerMeterName: String? = null,
    /**
     * Power against heart rate on this ride (ANALYSIS_VERSION 6): 60 s smoothed power and HR after the
     * first 10 minutes, in 2-bpm HR bins. Lets "power at a fixed heart rate" be read on any ride with
     * power and HR, at a reference HR chosen across the whole history (threshold-independent).
     */
    val hrPower: HrPowerProfile? = null,
)

/**
 * Seconds and mean power in consecutive 2-bpm heart-rate bins from [fromBpm] (compact: two short
 * integer lists, ~0.3 KB a ride in JSON).
 */
@Serializable
data class HrPowerProfile(val fromBpm: Int, val seconds: List<Int>, val watts: List<Int>) {
    fun bins(): List<HrPowerBin> = seconds.indices.filter { seconds[it] > 0 }
        .map { i -> HrPowerBin(fromBpm + 2 * i, seconds[i], watts[i].toDouble(), fromBpm + 2 * i + 1.0) }
}

/** One bin of [HrPowerProfile]: seconds there, mean power and the bin's centre HR. */
data class HrPowerBin(val hrLow: Int, val seconds: Int, val meanPower: Double, val meanHr: Double)

val RideSummary.hrPowerBins: List<HrPowerBin> get() = hrPower?.bins().orEmpty()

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

/**
 * One submaximal effort's heart-rate response (see [dev.cyclelab.core.metrics.HrKinetics]).
 * [ONSET][Kind.ONSET]: HR rising into an effort; [RECOVERY][Kind.RECOVERY]: HR falling after one.
 */
@Serializable
data class HrEvent(
    val kind: Kind,
    /** Moving seconds into the ride where the effort starts (onset) or ends (recovery). */
    val atSec: Int,
    /** Mean power of the effort, W. */
    val effortW: Double,
    /** Mean power of the easy part before (onset) or after (recovery), W. */
    val easyW: Double,
    /** HR at the start of the change, bpm (before the effort, or at its end). */
    val fromHr: Double,
    /** HR at the end of the change, bpm (3 min into the effort, or 60 s into recovery). */
    val toHr: Double,
    /** On-kinetics time constant, s (onset only). */
    val tauSec: Double?,
    /** HR drop in the first 60 s of recovery, bpm (recovery only). */
    val dropBpm60: Double?,
) {
    enum class Kind { ONSET, RECOVERY }
}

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
