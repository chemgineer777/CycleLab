package dev.cyclelab.core.metrics

import dev.cyclelab.core.model.HrEvent
import kotlin.math.exp

/**
 * Heart-rate kinetics on submaximal efforts: how quickly HR rises when an effort starts, and how quickly
 * it falls when it stops. Both get faster with aerobic fitness and are measured on ordinary rides, so they
 * don't need an all-out test.
 *
 * Events are found from the streams alone (threshold-independent, like the rest of a ride summary):
 *  - **onset**: at least [PRE_SEC] s easy, then at least [EFFORT_SEC] s steady at ≥ [STEP_RATIO]× that power.
 *    HR is fitted as baseline + A·(1 − e^(−t/τ)) over the first [EFFORT_SEC] s: τ (s) is the on-kinetics
 *    time constant, A / Δpower the HR cost of the step.
 *  - **recovery**: at least [EFFORT_SEC] s steady effort, then at least [RECOVERY_SEC] s at ≤ 1/[STEP_RATIO]
 *    of it. The HR drop in the first 60 s is the recovery.
 * Pauses, HR dropouts and unsteady efforts (any 30 s mean outside 0.8–1.25× the effort mean) are skipped.
 */
object HrKinetics {
    const val PRE_SEC = 60
    const val EFFORT_SEC = 180
    const val RECOVERY_SEC = 60
    const val STEP_RATIO = 1.6
    /** HR must change by at least this much for τ to mean anything. */
    const val MIN_AMPLITUDE_BPM = 10.0
    /** An effort this hard on average (watts) counts; below it HR barely moves. */
    const val MIN_EFFORT_W = 120.0

    fun events(elapsed: IntArray, p: IntArray, hr: IntArray): List<HrEvent> {
        val n = p.size
        if (n < PRE_SEC + EFFORT_SEC + RECOVERY_SEC) return emptyList()
        val ps = LongArray(n + 1); val hs = LongArray(n + 1)
        for (i in 0 until n) { ps[i + 1] = ps[i] + p[i]; hs[i + 1] = hs[i] + hr[i] }
        fun meanP(a: Int, b: Int) = (ps[b] - ps[a]).toDouble() / (b - a)
        fun meanHr(a: Int, b: Int) = (hs[b] - hs[a]).toDouble() / (b - a)
        fun contiguous(a: Int, b: Int) = elapsed[b - 1] - elapsed[a] == b - a - 1
        // HR dropouts read as 0 after parsing; any in a window disqualifies it.
        val zeroHr = IntArray(n + 1); for (i in 0 until n) zeroHr[i + 1] = zeroHr[i] + if (hr[i] <= 0) 1 else 0
        fun hrOk(a: Int, b: Int) = zeroHr[b] - zeroHr[a] == 0
        fun steady(a: Int, b: Int): Boolean {
            val m = meanP(a, b)
            var s = a
            while (s + 30 <= b) { val x = meanP(s, s + 30); if (x < 0.8 * m || x > 1.25 * m) return false; s += 30 }
            return true
        }

        val out = ArrayList<HrEvent>()
        // ---- Onsets -------------------------------------------------------------------------------
        var i = PRE_SEC
        while (i + EFFORT_SEC <= n) {
            val pre = meanP(i - PRE_SEC, i)
            val eff = meanP(i, i + EFFORT_SEC)
            // The step must start here: the first 10 s already well above the easy part.
            if (eff >= MIN_EFFORT_W && eff >= STEP_RATIO * pre && meanP(i, i + 10) >= 0.8 * eff &&
                contiguous(i - PRE_SEC, i + EFFORT_SEC) && hrOk(i - PRE_SEC, i + EFFORT_SEC) && steady(i, i + EFFORT_SEC)
            ) {
                val base = meanHr(i - 10, i)
                val amp = meanHr(i + EFFORT_SEC - 30, i + EFFORT_SEC) - base
                if (amp >= MIN_AMPLITUDE_BPM) {
                    val tau = fitTau(hr, i, base, amp)
                    out += HrEvent(HrEvent.Kind.ONSET, i, eff, pre, base, base + amp, tauSec = tau, dropBpm60 = null)
                }
                i += EFFORT_SEC
                continue
            }
            i++
        }
        // ---- Recoveries ---------------------------------------------------------------------------
        var e = EFFORT_SEC
        while (e + RECOVERY_SEC <= n) {
            val eff = meanP(e - EFFORT_SEC, e)
            val rec = meanP(e, e + RECOVERY_SEC)
            if (eff >= MIN_EFFORT_W && rec * STEP_RATIO <= eff && meanP(e - 10, e) >= 0.8 * eff && meanP(e, e + 10) <= 1.25 * eff / STEP_RATIO &&
                contiguous(e - EFFORT_SEC, e + RECOVERY_SEC) && hrOk(e - EFFORT_SEC, e + RECOVERY_SEC) && steady(e - EFFORT_SEC, e)
            ) {
                val start = meanHr(e - 5, e)
                val after = meanHr(e + RECOVERY_SEC - 5, e + RECOVERY_SEC)
                if (start - after >= 0) out += HrEvent(HrEvent.Kind.RECOVERY, e, eff, rec, start, after, tauSec = null, dropBpm60 = start - after)
                e += RECOVERY_SEC
                continue
            }
            e++
        }
        return out.sortedBy { it.atSec }
    }

    /** Least-squares τ (5–120 s) of baseline + amp·(1 − e^(−t/τ)) over the effort's first [EFFORT_SEC] s. */
    private fun fitTau(hr: IntArray, start: Int, base: Double, amp: Double): Double {
        var bestTau = 5.0; var bestSse = Double.MAX_VALUE
        var tau = 5.0
        while (tau <= 120.0) {
            var sse = 0.0
            for (t in 0 until EFFORT_SEC) {
                val d = hr[start + t] - (base + amp * (1 - exp(-(t + 1) / tau)))
                sse += d * d
            }
            if (sse < bestSse) { bestSse = sse; bestTau = tau }
            tau += 1.0
        }
        return bestTau
    }
}
