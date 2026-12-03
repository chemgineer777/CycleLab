package dev.cyclelab.core

import dev.cyclelab.core.metrics.PowerMath
import dev.cyclelab.core.metrics.RideAnalyzer
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Power-meter glitches must not set bests; real sprints must survive untouched. */
class PowerSpikeTest {
    private val t0 = Instant.parse("2026-05-01T08:00:00Z")

    private fun steadyWith(vararg inserts: Pair<Int, Int>): IntArray {
        val p = IntArray(3600) { 250 + (it % 7) * 3 }
        for ((i, w) in inserts) p[i] = w
        return p
    }

    @Test fun singleSecondGlitchIsRemoved() {
        val clean = PowerMath.despike(steadyWith(1800 to 2200))
        assertTrue(clean[1800] in 240..280, "glitch replaced by surrounding power, got ${clean[1800]}")
        assertTrue(clean.max() < 300)
    }

    @Test fun twoAndThreeSecondGlitchesAreRemoved() {
        assertTrue(PowerMath.despike(steadyWith(1000 to 1900, 1001 to 2100)).max() < 300)
        assertTrue(PowerMath.despike(steadyWith(2000 to 1700, 2001 to 2300, 2002 to 1800)).max() < 400)
    }

    @Test fun impossibleValuesAreAlwaysRemoved() {
        // Even inside a hard effort, 4,000 W is a glitch.
        val p = IntArray(60) { if (it in 20..35) 1200 else 300 }.also { it[28] = 4000 }
        assertTrue(PowerMath.despike(p).max() <= 1300)
    }

    @Test fun realSprintIsUntouched() {
        // Ramp from cruising to a 1,500 W peak and back over ~15 s: neighbouring seconds stay close to the peak.
        val sprint = intArrayOf(300, 500, 800, 1100, 1300, 1420, 1500, 1460, 1380, 1250, 1100, 900, 600, 350, 250)
        val p = IntArray(600) { 240 }
        sprint.copyInto(p, 300)
        assertContentEquals(p, PowerMath.despike(p))
    }

    @Test fun ordinaryRidingIsUntouched() {
        // Coasting with the odd pedal stroke, surges and intervals: nothing is a spike.
        val p = IntArray(1200) { i ->
            when {
                i % 97 == 0 -> 0
                i in 300..540 -> 380
                i in 700..715 -> 650
                i % 31 == 0 -> 420
                else -> 230
            }
        }
        assertContentEquals(p, PowerMath.despike(p))
    }

    @Test fun rideSummaryBestsIgnoreTheGlitch() {
        val segs = listOf(1800 to 250, 1 to 2200, 1799 to 250)
        val s = RideAnalyzer.summarize(Synth.ride(t0, segs))
        assertTrue(s.mmp.getValue(1) < 300, "1 s best should be ~250 W, got ${s.mmp[1]}")
        assertTrue((s.maxPower ?: 0) < 300, "max power should ignore the glitch, got ${s.maxPower}")
        assertEquals(RideAnalyzer.ANALYSIS_VERSION, s.analysisVersion)
    }

    @Test fun sprintRideKeepsItsPeak() {
        val segs = listOf(900 to 200, 2 to 600, 2 to 1000, 3 to 1400, 2 to 1100, 2 to 600, 900 to 200)
        val s = RideAnalyzer.summarize(Synth.ride(t0, segs, powerNoise = 0))
        assertEquals(1400, s.mmp.getValue(1))
    }
}

class PowerSpikeSquareEffortTest {
    /** A perfectly square 5 s, 900 W effort (as an ERG trainer or test might produce) is real, not a glitch. */
    @Test fun squareShortEffortsSurvive() {
        for (len in 4..8) {
            val p = IntArray(200) { 150 }
            for (j in 100 until 100 + len) p[j] = 900
            assertContentEquals(p, PowerMath.despike(p), "square $len s effort")
        }
    }
}
