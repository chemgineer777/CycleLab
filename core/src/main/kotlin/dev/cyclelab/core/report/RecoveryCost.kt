package dev.cyclelab.core.report

import dev.cyclelab.core.fitness.RideRow
import dev.cyclelab.core.fitness.TrendPoint
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.util.Stats
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * How morning HRV and resting HR respond over the week after each kind of session: the dip (recovery
 * cost) and any rebound above normal afterwards.
 *
 * Each morning is compared with the rider's own normal (median of the previous [RecoveryCostAnalyzer.BASELINE_DAYS]
 * days), and a distributed-lag regression splits that difference between every session in the previous
 * 7 days: "a threshold session 1, 2, 3 or 4-7 mornings ago". So back-to-back sessions are separated
 * rather than double-counted. Unlike fitness markers these react overnight, so each session counts.
 */
data class RecoveryCost(
    val hrv: List<ResponseCurve>,
    val restingHr: List<ResponseCurve>,
    /** Mornings used in each fit. */
    val hrvMornings: Int,
    val rhrMornings: Int,
    val baselineDays: Int,
) {
    val hasHrv get() = hrv.isNotEmpty()
    val hasRestingHr get() = restingHr.isNotEmpty()
}

/** One training type's response at each lag bin, in [RecoveryCostAnalyzer.LAG_LABELS] order. */
data class ResponseCurve(val type: TrainingType, val sessions: Int, val lags: List<Estimate>) {
    /** Clearly worse first, then clearly better later (HRV up / resting HR down). */
    fun reboundsAfterCost(higherIsBetter: Boolean): Boolean {
        val sign = if (higherIsBetter) 1 else -1
        val dip = lags.take(3).any { it.clear && it.mean * sign < 0 }
        val up = lags.drop(1).any { it.clear && it.mean * sign > 0 }
        return dip && up
    }
}

/** Effect with its 95% CI half-width; [n] is the number of sessions behind it. */
data class Estimate(val mean: Double, val ci95: Double, val n: Int) {
    /** The 95% range excludes zero and enough sessions back it. */
    val clear: Boolean get() = n >= MIN_N && abs(mean) > ci95

    companion object { const val MIN_N = 5 }
}

object RecoveryCostAnalyzer {
    const val BASELINE_DAYS = 28
    private const val MIN_BASELINE = 10
    private const val MIN_MORNINGS = 45

    /** Lag bins in days after the session; the last bin is one shared per-morning effect for each of days 4-7. */
    val LAGS = listOf(1..1, 2..2, 3..3, 4..7)
    val LAG_LABELS = listOf("Next morning", "2nd", "3rd", "Days 4–7")

    fun analyze(rides: List<RideRow>, hrv: List<TrendPoint>, restingHr: List<TrendPoint>): RecoveryCost? {
        val used = rides.filter { !it.excluded }
        val (h, hn) = fit(used, hrv, log = true)
        val (r, rn) = fit(used, restingHr, log = false)
        if (h.isEmpty() && r.isEmpty()) return null
        return RecoveryCost(h, r, hn, rn, BASELINE_DAYS)
    }

    private fun fit(rides: List<RideRow>, series: List<TrendPoint>, log: Boolean): Pair<List<ResponseCurve>, Int> {
        val dev = deviations(series, log)
        if (dev.size < MIN_MORNINGS) return emptyList<ResponseCurve>() to 0
        val sessionsByDay = HashMap<Long, MutableList<TrainingType>>()
        rides.forEach { rr -> TrainingType.of(rr.sessionType)?.let { sessionsByDay.getOrPut(rr.epochDay) { ArrayList() } += it } }
        val first = dev.keys.min()
        val last = dev.keys.max()
        val counts = TrainingType.entries.associateWith { t -> rides.count { TrainingType.of(it.sessionType) == t && it.epochDay in (first - 7)..last } }
        val types = TrainingType.entries.filter { (counts[it] ?: 0) >= Estimate.MIN_N }
        if (types.isEmpty()) return emptyList<ResponseCurve>() to 0

        val mornings = dev.keys.sorted()
        val rows = mornings.map { m ->
            DoubleArray(types.size * LAGS.size) { k ->
                val t = types[k / LAGS.size]; val lag = LAGS[k % LAGS.size]
                lag.sumOf { l -> sessionsByDay[m - l].orEmpty().count { it == t } }.toDouble()
            }
        }
        val y = mornings.map { dev.getValue(it) }
        // A light ridge keeps rarely-used cells stable; it barely moves well-supported ones.
        val reg = Stats.ols(rows, y, ridge = 0.5) ?: return emptyList<ResponseCurve>() to 0

        // Mornings are autocorrelated (a bad week is several bad mornings): widen the errors to match.
        val resid = rows.indices.map { i -> y[i] - (reg.coefficients[0] + rows[i].indices.sumOf { reg.coefficients[it + 1] * rows[i][it] }) }
        val rho = if (resid.size > 3) Stats.pearson(resid.dropLast(1), resid.drop(1)).takeIf { !it.isNaN() }?.coerceIn(0.0, 0.9) ?: 0.0 else 0.0
        val inflate = sqrt((1 + rho) / (1 - rho))

        val curves = types.mapIndexed { ti, t ->
            val n = counts.getValue(t)
            ResponseCurve(t, n, LAGS.indices.map { li ->
                val k = ti * LAGS.size + li + 1
                val b = reg.coefficients[k]
                val half = 1.96 * reg.standardErrors[k].let { if (it.isNaN()) Double.POSITIVE_INFINITY else it } * inflate
                if (log) Estimate((exp(b) - 1) * 100, half * 100, n) else Estimate(b, half, n)
            })
        }
        return curves to mornings.size
    }

    /**
     * Each morning's value minus the median of the previous [BASELINE_DAYS] days (log scale for HRV).
     * A median, so the post-session dips being measured don't drag "normal" down with them.
     */
    private fun deviations(pts: List<TrendPoint>, log: Boolean): Map<Long, Double> {
        val s = pts.filter { it.value > 0 }.sortedBy { it.epochDay }
        val vals = s.map { if (log) ln(it.value) else it.value }
        val out = HashMap<Long, Double>()
        var lo = 0
        for (i in s.indices) {
            while (lo < i && s[lo].epochDay < s[i].epochDay - BASELINE_DAYS) lo++
            if (i - lo >= MIN_BASELINE) {
                val w = vals.subList(lo, i).sorted() // at most ~28 values
                val med = if (w.size % 2 == 1) w[w.size / 2] else (w[w.size / 2 - 1] + w[w.size / 2]) / 2
                out[s[i].epochDay] = vals[i] - med
            }
        }
        return out
    }
}
