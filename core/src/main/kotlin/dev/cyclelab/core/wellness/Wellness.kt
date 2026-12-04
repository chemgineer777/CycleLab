package dev.cyclelab.core.wellness

import dev.cyclelab.core.fitness.PmcPoint
import dev.cyclelab.core.fitness.TrendPoint
import dev.cyclelab.core.util.Num
import dev.cyclelab.core.util.Stats
import kotlinx.serialization.Serializable
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * One day of wellness data (as Garmin records it and intervals.icu serves it). Every field is
 * optional: many people have no HRV or sleep tracking, and the app must work without any of it.
 */
@Serializable
data class WellnessDay(
    val epochDay: Long,
    /** Overnight heart-rate variability, rMSSD in ms (Garmin's nightly HRV average). */
    val hrvMs: Double? = null,
    val restingHr: Double? = null,
    val sleepHours: Double? = null,
    /** Device sleep score, 0-100. */
    val sleepScore: Double? = null,
    val weightKg: Double? = null,
) {
    val isEmpty: Boolean get() = hrvMs == null && restingHr == null && sleepHours == null && sleepScore == null && weightKg == null

    /** Ignores impossible values (a 0 resting HR, 30 h of sleep) instead of letting them skew baselines. */
    fun sanitised() = copy(
        hrvMs = hrvMs?.takeIf { it in 5.0..300.0 },
        restingHr = restingHr?.takeIf { it in 25.0..120.0 },
        sleepHours = sleepHours?.takeIf { it in 0.5..16.0 },
        sleepScore = sleepScore?.takeIf { it in 1.0..100.0 },
        weightKg = weightKg?.takeIf { it in 20.0..250.0 },
    )
}

/** Anything that can list wellness days. Dates are epoch days, so this stays platform-neutral. */
interface WellnessSource {
    fun listWellness(oldestDay: Long, newestDay: Long): List<WellnessDay>
}

/** Merges fresh days into what's stored: a fresh day replaces a stored one; empty days are dropped. */
fun mergeWellness(stored: List<WellnessDay>, fresh: List<WellnessDay>): List<WellnessDay> {
    val byDay = LinkedHashMap<Long, WellnessDay>()
    stored.forEach { byDay[it.epochDay] = it }
    fresh.forEach { d -> val s = d.sanitised(); if (s.isEmpty) byDay.remove(d.epochDay) else byDay[d.epochDay] = s }
    return byDay.values.sortedBy { it.epochDay }
}

@Serializable
enum class ReadinessLevel(val label: String) {
    PRIMED("Primed"),
    READY("Ready to train"),
    MODERATE("Some fatigue"),
    LOW("Fatigued"),
    VERY_LOW("Very fatigued"),
}

/** One input to the readiness score and how many points it moved it. */
@Serializable
data class ReadinessFactor(val name: String, val value: String, val points: Int, val detail: String)

@Serializable
data class Readiness(
    val epochDay: Long,
    /** 0-100: how fresh (rested, tapered) you are this morning. */
    val score: Int,
    val level: ReadinessLevel,
    val advice: String,
    /** Score from training load (form) alone, before wellness adjustments. */
    val loadScore: Int,
    val factors: List<ReadinessFactor>,
    /** Wellness inputs that went into the score (empty = training load only). */
    val usesWellness: List<String> = emptyList(),
)

/** Wellness trends. Each list is empty when you don't record that measure, and the app then hides it. */
@Serializable
data class WellnessReport(
    val hrv: List<TrendPoint>,
    /** 7-day rolling mean of HRV (the trend line to watch, not single nights). */
    val hrv7d: List<TrendPoint>,
    /** Normal range: 60-day baseline ± 1 SD (of the 7-day mean... of nightly values, on a log scale). */
    val hrvBaselineLow: List<TrendPoint>,
    val hrvBaselineHigh: List<TrendPoint>,
    val restingHr: List<TrendPoint>,
    val restingHr7d: List<TrendPoint>,
    val sleepHours: List<TrendPoint>,
    val sleepHours7d: List<TrendPoint>,
    val sleepScore: List<TrendPoint>,
    val weightKg: List<TrendPoint>,
    val latest: WellnessDay?,
) {
    val hasHrv get() = hrv.size >= MIN_POINTS
    val hasRestingHr get() = restingHr.size >= MIN_POINTS
    val hasSleep get() = sleepHours.size >= MIN_POINTS || sleepScore.size >= MIN_POINTS
    val hasWeight get() = weightKg.isNotEmpty()
    val hasAny get() = hasHrv || hasRestingHr || hasSleep || hasWeight

    companion object { const val MIN_POINTS = 7 }
}

/**
 * Daily readiness: how fresh you are, out of 100.
 *
 * Training load sets the score: form (TSB) relative to fitness (CTL), so a taper reads as ~90-100
 * and a heavy block as 20-40, whatever your fitness level. Wellness data, where you record it,
 * can only take points off: low HRV against your own 60-day baseline, raised resting HR, or a short
 * night all mean you've recovered less than the training load alone suggests. Without wellness data
 * the score is simply the training-load score.
 */
object ReadinessAnalyzer {
    private const val BASELINE_DAYS = 60
    private const val MIN_BASELINE = 14

    /** Training-load score from form as a % of fitness (piecewise linear between these points). */
    private val LOAD_CURVE = listOf(-50.0 to 5.0, -35.0 to 20.0, -20.0 to 40.0, -8.0 to 60.0, 0.0 to 70.0, 10.0 to 85.0, 20.0 to 95.0, 30.0 to 100.0)

    fun loadScore(tsb: Double, ctl: Double): Double {
        val pct = tsb / maxOf(ctl, 20.0) * 100
        if (pct <= LOAD_CURVE.first().first) return LOAD_CURVE.first().second
        if (pct >= LOAD_CURVE.last().first) return LOAD_CURVE.last().second
        val i = LOAD_CURVE.indexOfLast { it.first <= pct }
        val (x0, y0) = LOAD_CURVE[i]; val (x1, y1) = LOAD_CURVE[i + 1]
        return y0 + (y1 - y0) * (pct - x0) / (x1 - x0)
    }

    fun report(days: List<WellnessDay>, fromDay: Long, toDay: Long): WellnessReport? {
        val ds = days.map { it.sanitised() }.filter { it.epochDay in fromDay..toDay && !it.isEmpty }.sortedBy { it.epochDay }
        if (ds.isEmpty()) return null
        fun series(f: (WellnessDay) -> Double?) = ds.mapNotNull { d -> f(d)?.let { TrendPoint(d.epochDay, it) } }
        val hrv = series { it.hrvMs }
        val rhr = series { it.restingHr }
        val sleep = series { it.sleepHours }
        val low = ArrayList<TrendPoint>(); val high = ArrayList<TrendPoint>()
        if (hrv.size >= MIN_BASELINE) for (p in hrv) {
            val b = baseline(hrv, p.epochDay) ?: continue
            low += TrendPoint(p.epochDay, exp(b.first - b.second)); high += TrendPoint(p.epochDay, exp(b.first + b.second))
        }
        return WellnessReport(
            hrv = hrv, hrv7d = rollingMean(hrv, 7, 3), hrvBaselineLow = low, hrvBaselineHigh = high,
            restingHr = rhr, restingHr7d = rollingMean(rhr, 7, 3),
            sleepHours = sleep, sleepHours7d = rollingMean(sleep, 7, 3),
            sleepScore = series { it.sleepScore }, weightKg = series { it.weightKg },
            latest = ds.last(),
        )
    }

    /** Mean and SD of ln(HRV) over the 60 days before [day] (not including it). */
    private fun baseline(hrv: List<TrendPoint>, day: Long): Pair<Double, Double>? {
        val v = hrv.filter { it.epochDay in (day - BASELINE_DAYS) until day }.map { ln(it.value) }
        if (v.size < MIN_BASELINE) return null
        // A floor on the spread: very consistent sleepers would otherwise flag tiny dips.
        return v.average() to maxOf(Stats.stdDev(v), 0.04)
    }

    private fun plainBaseline(pts: List<TrendPoint>, day: Long): Pair<Double, Double>? {
        val v = pts.filter { it.epochDay in (day - BASELINE_DAYS) until day }.map { it.value }
        if (v.size < MIN_BASELINE) return null
        return v.average() to Stats.stdDev(v)
    }

    private fun rollingMean(pts: List<TrendPoint>, days: Int, minPoints: Int): List<TrendPoint> {
        val out = ArrayList<TrendPoint>()
        var lo = 0
        for (hi in pts.indices) {
            while (pts[lo].epochDay <= pts[hi].epochDay - days) lo++
            if (hi - lo + 1 >= minPoints) out += TrendPoint(pts[hi].epochDay, pts.subList(lo, hi + 1).sumOf { it.value } / (hi - lo + 1))
        }
        return out
    }

    /**
     * Readiness on [day], from the morning form in [pmc] (TSB on a [PmcPoint] is already the
     * morning value) and wellness recorded that day (last night) - or the day before, if today's
     * hasn't synced yet.
     */
    fun readiness(day: Long, pmc: List<PmcPoint>, wellness: List<WellnessDay>): Readiness? {
        val i = pmc.indexOfLast { it.epochDay <= day }
        if (i < 0) return null
        val p = pmc[i]
        // Morning values on [day]: PMC points carry the morning form; past the last point, rest days decay it.
        var ctl: Double
        val tsb: Double
        if (p.epochDay == day) {
            ctl = if (i > 0) pmc[i - 1].ctl else 0.0
            tsb = p.tsb
        } else {
            ctl = p.ctl; var atl = p.atl
            for (d in (p.epochDay + 1) until day) { ctl -= ctl / 42.0; atl -= atl / 7.0 }
            tsb = ctl - atl
        }
        val load = loadScore(tsb, ctl)

        val factors = ArrayList<ReadinessFactor>()
        val used = ArrayList<String>()
        factors += ReadinessFactor("Training load", "form ${Num.signed(tsb)} on fitness ${Num.fixed(ctl, 0)}", load.roundToInt(),
            when {
                load >= 90 -> "Well rested: you've backed off enough to be fully fresh (tapered)."
                load >= 72 -> "Fresh: recent load is below what you're used to."
                load >= 55 -> "Normal training fatigue."
                load >= 35 -> "Recent load is well above your fitness: you're carrying fatigue."
                else -> "Very heavy recent load compared with your fitness."
            })

        val ws = wellness.map { it.sanitised() }.sortedBy { it.epochDay }
        val today = ws.lastOrNull { it.epochDay in (day - 1)..day }
        var penalty = 0.0

        // HRV: last night vs your own 60-day normal (log scale, as it's skewed).
        val hrvPts = ws.mapNotNull { d -> d.hrvMs?.let { TrendPoint(d.epochDay, it) } }
        val hrvToday = today?.hrvMs
        if (hrvToday != null) baseline(hrvPts, today.epochDay)?.let { (mean, sd) ->
            used += "HRV"
            val z = (ln(hrvToday) - mean) / sd
            val pts = if (z < -0.5) ((-z - 0.5) * 14).coerceAtMost(30.0) else 0.0
            penalty += pts
            factors += ReadinessFactor("HRV", "${Num.fixed(hrvToday, 0)} ms (normal ${Num.fixed(exp(mean - sd), 0)}–${Num.fixed(exp(mean + sd), 0)})", -pts.roundToInt(),
                when {
                    z < -1.5 -> "Well below your normal: a strong sign you haven't recovered (or illness, stress, alcohol, travel)."
                    z < -0.5 -> "Below your normal: recovery is incomplete."
                    z > 1.5 -> "Well above your normal. Usually fine; occasionally a sign of deep fatigue if it comes with heavy legs."
                    else -> "Within your normal range."
                })
        }
        // Resting HR: a raised morning HR is one of the oldest fatigue/illness signs.
        val rhrPts = ws.mapNotNull { d -> d.restingHr?.let { TrendPoint(d.epochDay, it) } }
        val rhrToday = today?.restingHr
        if (rhrToday != null) plainBaseline(rhrPts, today.epochDay)?.let { (mean, sd0) ->
            used += "Resting HR"
            val diff = rhrToday - mean
            val sd = maxOf(sd0, 1.5)
            val z = diff / sd
            val pts = if (z > 0.75) ((z - 0.75) * 8).coerceAtMost(15.0) else 0.0
            penalty += pts
            factors += ReadinessFactor("Resting HR", "${Num.fixed(rhrToday, 0)} bpm (normal ${Num.fixed(mean, 0)})", -pts.roundToInt(),
                if (diff >= 5) "${Num.fixed(diff, 0)} bpm above your normal: fatigue, heat, illness or poor sleep."
                else if (pts > 0) "A little above your normal." else "Normal.")
        }
        // Sleep: hours (or the device score when that's all there is).
        val sleepH = today?.sleepHours
        val sleepS = today?.sleepScore
        if (sleepH != null) {
            used += "Sleep"
            val pts = when { sleepH < 5 -> 15.0; sleepH < 6 -> 10.0; sleepH < 7 -> 4.0; else -> 0.0 }
            penalty += pts
            factors += ReadinessFactor("Sleep", "${Num.fixed(sleepH, 1)} h" + (sleepS?.let { " · score ${Num.fixed(it, 0)}" } ?: ""), -pts.roundToInt(),
                when { sleepH < 6 -> "A short night: hard sessions will feel harder and adapt less."; sleepH < 7 -> "A little short."; else -> "Enough sleep." })
        } else if (sleepS != null) {
            used += "Sleep"
            val pts = when { sleepS < 40 -> 12.0; sleepS < 60 -> 6.0; else -> 0.0 }
            penalty += pts
            factors += ReadinessFactor("Sleep", "score ${Num.fixed(sleepS, 0)}", -pts.roundToInt(),
                if (pts > 0) "Poor sleep last night." else "Good sleep.")
        }
        // Several bad signs at once are more than the sum of their parts, but never below 0.
        val score = (load - penalty).coerceIn(0.0, 100.0).roundToInt()
        val level = when {
            score >= 85 -> ReadinessLevel.PRIMED
            score >= 60 -> ReadinessLevel.READY
            score >= 45 -> ReadinessLevel.MODERATE
            score >= 25 -> ReadinessLevel.LOW
            else -> ReadinessLevel.VERY_LOW
        }
        val wellnessDrag = penalty >= 12
        val advice = when (level) {
            ReadinessLevel.PRIMED -> "Fresh enough for a race, a test or your hardest session."
            ReadinessLevel.READY -> if (wellnessDrag) "Training load is fine but your body says recovery is lagging: do the session, but drop the last interval if it feels harder than it should."
            else "Good to go: a normal training day, key sessions included."
            ReadinessLevel.MODERATE -> if (wellnessDrag) "Your recovery signs are down: swap today's hard session for an easy ride, or move it a day."
            else "Some fatigue: fine for endurance or a moderate session; keep the hardest work for a fresher day."
            ReadinessLevel.LOW -> "Fatigued: ride easy or rest today and let the load sink in."
            ReadinessLevel.VERY_LOW -> "Very fatigued: take a rest day. If this lasts, back off the load for a few days."
        }
        return Readiness(day, score, level, advice, load.roundToInt(), factors, used)
    }

    /** Readiness for each day in [fromDay]..[toDay] (for the trend chart). */
    fun trend(fromDay: Long, toDay: Long, pmc: List<PmcPoint>, wellness: List<WellnessDay>): List<TrendPoint> {
        if (pmc.isEmpty()) return emptyList()
        val start = maxOf(fromDay, pmc.first().epochDay)
        return (start..toDay).mapNotNull { d -> readiness(d, pmc, wellness)?.let { TrendPoint(d, it.score.toDouble()) } }
    }
}
