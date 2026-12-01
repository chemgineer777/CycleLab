package dev.cyclelab.core.metrics

import dev.cyclelab.core.model.RideSummary
import kotlinx.serialization.Serializable
import kotlin.math.pow

/** The athlete's thresholds at a point in time. */
@Serializable
data class AthleteThresholds(
    val ftp: Double,
    val thresholdHr: Double? = null,
    val maxHr: Double? = null,
    val weightKg: Double? = null,
)

@Serializable
enum class SessionType(val label: String, val description: String) {

    RECOVERY("Recovery", "Short and very easy (IF < 0.6)"),
    ENDURANCE("Endurance", "Steady zone 2 riding"),
    LONG_ENDURANCE("Long endurance", "3 h+ mostly aerobic"),
    TEMPO("Tempo", "30 min+ at 76-88% FTP"),
    SWEET_SPOT("Sweet spot", "20 min+ at 88-95% FTP"),
    THRESHOLD("Threshold", "20 min+ at 95-106% FTP"),
    VO2MAX("VO2max", "8 min+ at 106-120% FTP"),
    ANAEROBIC("Anaerobic", "3 min+ above 120% FTP"),
    RACE_OR_HARD_GROUP("Race / hard group", "75 min+, hard and surgy (VI > 1.15, IF > 0.85, 5 min+ above 120% FTP)"),
    HR_ONLY("No power", "No power data - HR only");

    /** Up to 10 characters, for tables. */
    val shortLabel: String get() = when (this) { RACE_OR_HARD_GROUP -> "Race/group"; LONG_ENDURANCE -> "Long endur"; else -> label.take(10) }
}

/** Metrics that depend on thresholds; derived from a [RideSummary] on demand. */
data class RideMetrics(
    val summary: RideSummary,
    val thresholds: AthleteThresholds,
    val intensityFactor: Double?,
    val tss: Double,
    val variabilityIndex: Double?,
    /** Coggan 7 power zones, seconds. */
    val powerZoneSec: IntArray,
    /** 5 HR zones (Friel, % of LTHR; falls back to % max HR), seconds. */
    val hrZoneSec: IntArray,
    val sessionType: SessionType,
)

object ThresholdMetrics {
    /** Upper bounds (fraction of FTP) of Coggan zones 1-6; zone 7 is everything above. */
    val POWER_ZONE_UPPER = doubleArrayOf(0.55, 0.75, 0.90, 1.05, 1.20, 1.50)
    val POWER_ZONE_NAMES = listOf("Z1 Active recovery", "Z2 Endurance", "Z3 Tempo", "Z4 Threshold", "Z5 VO2max", "Z6 Anaerobic", "Z7 Neuromuscular")
    private val LTHR_ZONE_UPPER = doubleArrayOf(0.81, 0.90, 0.94, 1.00)
    private val MAXHR_ZONE_UPPER = doubleArrayOf(0.68, 0.83, 0.88, 0.95)
    val HR_ZONE_NAMES = listOf("Z1 Recovery", "Z2 Aerobic", "Z3 Tempo", "Z4 Threshold", "Z5 Max")

    fun compute(s: RideSummary, t: AthleteThresholds): RideMetrics {
        val ftp = t.ftp
        val np = s.normalizedPower
        val iF = if (np != null && ftp > 0) np / ftp else null
        val tss = when {
            iF != null -> s.movingSec * np!! * iF / (ftp * 3600.0) * 100.0
            else -> hrTss(s, t)
        }
        val vi = if (np != null && s.avgPower != null && s.avgPower > 0) np / s.avgPower else null
        val pz = zoneSeconds(s.powerHist, PowerMath.HIST_BIN_W.toDouble(), POWER_ZONE_UPPER.map { it * ftp })
        val hz = hrZoneSeconds(s, t)
        return RideMetrics(s, t, iF, tss, vi, pz, hz, classify(s, t, iF, vi))
    }

    private fun zoneSeconds(hist: List<Int>, binWidth: Double, uppers: List<Double>): IntArray {
        val z = IntArray(uppers.size + 1)
        hist.forEachIndexed { i, sec ->
            val mid = (i + 0.5) * binWidth
            var k = uppers.indexOfFirst { mid < it }
            if (k < 0) k = uppers.size
            z[k] += sec
        }
        return z
    }

    private fun hrZoneUppers(t: AthleteThresholds): List<Double>? = when {
        t.thresholdHr != null -> LTHR_ZONE_UPPER.map { it * t.thresholdHr }
        t.maxHr != null -> MAXHR_ZONE_UPPER.map { it * t.maxHr }
        else -> null
    }

    private fun hrZoneSeconds(s: RideSummary, t: AthleteThresholds): IntArray {
        val up = hrZoneUppers(t) ?: return IntArray(5)
        return zoneSeconds(s.hrHist, 1.0, up.map { it + 0.5 })
    }

    /** HR-based training stress for rides without power: sum of (HR/LTHR)^2 per hour, x100. */
    private fun hrTss(s: RideSummary, t: AthleteThresholds): Double {
        val lthr = t.thresholdHr ?: t.maxHr?.times(0.9) ?: return 0.0
        var acc = 0.0
        s.hrHist.forEachIndexed { bpm, sec -> if (bpm > 0) acc += sec * (bpm / lthr).pow(2) }
        return acc / 3600.0 * 100.0
    }

    private fun secondsBetween(hist: List<Int>, lo: Double, hi: Double): Int {
        var sec = 0
        hist.forEachIndexed { i, v ->
            val mid = (i + 0.5) * PowerMath.HIST_BIN_W
            if (mid >= lo && mid < hi) sec += v
        }
        return sec
    }

    fun classify(s: RideSummary, t: AthleteThresholds, iF: Double?, vi: Double?): SessionType {
        if (!s.hasPower || iF == null) return SessionType.HR_ONLY
        val h = s.powerHist30s
        val f = t.ftp
        val above120 = secondsBetween(h, 1.20 * f, Double.MAX_VALUE)
        val vo2 = secondsBetween(h, 1.06 * f, 1.20 * f)
        val thr = secondsBetween(h, 0.95 * f, 1.06 * f)
        val ss = secondsBetween(h, 0.88 * f, 0.95 * f)
        val tempo = secondsBetween(h, 0.76 * f, 0.88 * f)
        val hours = s.movingSec / 3600.0
        return when {
            // Races/group rides: long, hard and surgy. Structured intervals are usually shorter and steadier.
            vi != null && vi > 1.15 && iF > 0.85 && hours >= 1.25 && above120 >= 300 -> SessionType.RACE_OR_HARD_GROUP
            above120 >= 180 && above120 > vo2 -> SessionType.ANAEROBIC
            vo2 >= 480 -> SessionType.VO2MAX
            thr >= 1200 -> SessionType.THRESHOLD
            ss + thr >= 1200 -> SessionType.SWEET_SPOT
            tempo + ss >= 1800 -> SessionType.TEMPO
            hours >= 3.0 -> SessionType.LONG_ENDURANCE
            iF < 0.6 && hours < 1.5 -> SessionType.RECOVERY
            else -> SessionType.ENDURANCE
        }
    }
}
