package dev.cyclelab.core

import dev.cyclelab.core.fitness.AllOutCheck
import dev.cyclelab.core.metrics.HrKinetics
import dev.cyclelab.core.model.HrEvent
import dev.cyclelab.core.model.RideSummary
import kotlin.math.abs
import kotlin.math.exp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HrKineticsTest {
    /** 5 min easy, 5 min hard, 5 min easy; HR follows each change with time constant [tau]. */
    private fun intervals(tau: Double, repeats: Int = 3): Triple<IntArray, IntArray, IntArray> {
        val p = ArrayList<Int>(); val hr = ArrayList<Int>()
        var h = 110.0
        repeat(repeats) {
            for ((watts, target, secs) in listOf(Triple(120, 110.0, 300), Triple(260, 150.0, 300))) {
                repeat(secs) { p += watts; h += (target - h) * (1 - exp(-1 / tau)); hr += h.toInt() }
            }
        }
        repeat(300) { p += 120; h += (110.0 - h) * (1 - exp(-1 / tau)); hr += h.toInt() }
        return Triple(IntArray(p.size) { it }, p.toIntArray(), hr.toIntArray())
    }

    @Test fun findsOnsetsAndRecoveries_withTheRightTimeConstant() {
        val (t, p, hr) = intervals(tau = 30.0)
        val ev = HrKinetics.events(t, p, hr)
        val onsets = ev.filter { it.kind == HrEvent.Kind.ONSET }
        val recs = ev.filter { it.kind == HrEvent.Kind.RECOVERY }
        assertEquals(3, onsets.size, "$ev")
        assertEquals(3, recs.size, "$ev")
        onsets.forEach { assertTrue(abs(it.tauSec!! - 30) <= 6, "tau ${it.tauSec}") }
        // 60 s into recovery with τ = 30 s, HR has fallen ~86% of 40 bpm.
        recs.forEach { assertTrue(it.dropBpm60!! in 28.0..38.0, "drop ${it.dropBpm60}") }
    }

    @Test fun fitterHeart_respondsFaster() {
        val fast = HrKinetics.events(intervals(20.0).first, intervals(20.0).second, intervals(20.0).third)
        val slow = HrKinetics.events(intervals(45.0).first, intervals(45.0).second, intervals(45.0).third)
        fun tau(e: List<HrEvent>) = e.mapNotNull { it.tauSec }.average()
        fun drop(e: List<HrEvent>) = e.mapNotNull { it.dropBpm60 }.average()
        assertTrue(tau(fast) < tau(slow)); assertTrue(drop(fast) > drop(slow))
    }

    @Test fun steadyRide_orPausesOrDropouts_giveNothing() {
        val n = 3600
        assertEquals(emptyList(), HrKinetics.events(IntArray(n) { it }, IntArray(n) { 200 }, IntArray(n) { 140 }))
        val (t, p, hr) = intervals(30.0)
        // HR strap dropouts across every effort: nothing measurable.
        val gappy = hr.copyOf().also { for (i in it.indices) if (i % 200 == 0) it[i] = 0 }
        assertEquals(emptyList(), HrKinetics.events(t, p, gappy))
        // One effort with two pauses in it (the clock jumps): neither its onset nor its end counts.
        val (t1, p1, hr1) = intervals(30.0, repeats = 1)
        val paused = t1.copyOf().also { for (i in 400 until it.size) it[i] += 1000; for (i in 550 until it.size) it[i] += 1000 }
        assertEquals(emptyList(), HrKinetics.events(paused, p1, hr1))
    }
}

class AllOutCheckTest {
    private fun ride(id: Int, hr5: Double?, hr20: Double?) = RideSummary(
        id = "r$id", startEpochSec = id * 86_400L, subSport = "ROAD", indoor = false, movingSec = 3600, elapsedSec = 3600,
        hasPower = true, hasHr = hr5 != null || hr20 != null, hrAtBest5Min = hr5, hrAtBest20Min = hr20,
    )

    /** Judged against your own best efforts of the same length, not your sprint max HR. */
    @Test fun judgesEachDurationAgainstItsOwnBest() {
        val history = (0 until 20).map { ride(it, 160.0 + it % 10, 150.0 + it % 10) }
        val check = AllOutCheck(history)
        assertTrue(check.confirmed(ride(100, 165.0, null)), "5-min HR 165 vs typical best ~169")
        assertFalse(check.confirmed(ride(101, 140.0, 135.0)), "an endurance ride's best 5 min isn't all-out")
        assertTrue(check.confirmed(ride(102, 140.0, 155.0)), "a hard 20-min effort counts even with a soft 5 min")
        assertTrue(check.confirmed(ride(103, null, null)), "no HR: can't check, counts as before")
    }
}
