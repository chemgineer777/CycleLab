package dev.cyclelab.core.metrics

import kotlin.math.exp
import kotlin.math.pow

/** Low-level array maths shared by the per-ride analysers. */
object PowerMath {
    /** Durations (s) for the mean-maximal power curve. */
    val MMP_DURATIONS = intArrayOf(
        1, 5, 10, 15, 20, 30, 45, 60, 90, 120, 180, 240, 300, 360, 480, 600,
        720, 900, 1200, 1800, 2400, 3600, 5400, 7200, 10800,
    )

    const val HIST_BIN_W = 5

    fun prefixSums(x: IntArray): LongArray {
        val s = LongArray(x.size + 1)
        for (i in x.indices) s[i + 1] = s[i] + x[i]
        return s
    }

    /** Trailing rolling mean; the first (window-1) entries average over what is available. */
    fun rollingMean(x: IntArray, window: Int): DoubleArray {
        val ps = prefixSums(x)
        return DoubleArray(x.size) { i ->
            val from = (i - window + 1).coerceAtLeast(0)
            (ps[i + 1] - ps[from]).toDouble() / (i + 1 - from)
        }
    }

    /** Coggan Normalized Power: 30 s rolling mean, ^4, mean, ^(1/4). */
    fun normalizedPower(p: IntArray, from: Int = 0, to: Int = p.size): Double {
        val len = to - from
        if (len < 30) return if (len <= 0) 0.0 else p.copyOfRange(from, to).average()
        val ps = prefixSums(p)
        var acc = 0.0
        var cnt = 0
        for (i in from + 29 until to) {
            val m = (ps[i + 1] - ps[i - 29]) / 30.0
            acc += m.pow(4)
            cnt++
        }
        return (acc / cnt).pow(0.25)
    }

    /** Best average power over exactly [duration] seconds within [from, to). Null if too short. */
    fun bestAverage(ps: LongArray, duration: Int, from: Int = 0, to: Int = ps.size - 1): Int? {
        if (to - from < duration) return null
        var best = 0L
        for (end in from + duration..to) {
            val s = ps[end] - ps[end - duration]
            if (s > best) best = s
        }
        return Math.round(best.toDouble() / duration).toInt()
    }

    fun meanMaxCurve(p: IntArray, durations: IntArray = MMP_DURATIONS): Map<Int, Int> {
        val ps = prefixSums(p)
        val out = LinkedHashMap<Int, Int>()
        for (d in durations) bestAverage(ps, d)?.let { out[d] = it }
        return out
    }

    /** Seconds spent in each [HIST_BIN_W]-watt bin. */
    fun histogram(values: DoubleArray): List<Int> {
        if (values.isEmpty()) return emptyList()
        val maxBin = (values.max() / HIST_BIN_W).toInt().coerceIn(0, 600)
        val h = IntArray(maxBin + 1)
        for (v in values) h[(v / HIST_BIN_W).toInt().coerceIn(0, maxBin)]++
        return h.toList()
    }

    /** First-order (exponential) smoothing - approximates heart-rate response kinetics to power. */
    fun expSmooth(p: IntArray, tauSec: Double): DoubleArray {
        val out = DoubleArray(p.size)
        if (p.isEmpty()) return out
        val k = 1 - exp(-1.0 / tauSec)
        var e = p[0].toDouble()
        for (i in p.indices) {
            e += (p[i] - e) * k
            out[i] = e
        }
        return out
    }
}
