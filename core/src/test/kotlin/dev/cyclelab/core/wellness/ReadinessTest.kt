package dev.cyclelab.core.wellness

import dev.cyclelab.core.fitness.PmcPoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReadinessTest {
    /** PMC built the same way FitnessAnalyzer does (TSB on a point = morning form). */
    private fun pmc(tss: List<Double>, startDay: Long = 1000): List<PmcPoint> {
        var ctl = 0.0; var atl = 0.0
        return tss.mapIndexed { i, t ->
            val tsb = ctl - atl
            ctl += (t - ctl) / 42.0; atl += (t - atl) / 7.0
            PmcPoint(startDay + i, t, ctl, atl, tsb)
        }
    }

    private val build = List(120) { 70.0 }

    @Test
    fun loadScoreRisesWithFormAndIsBounded() {
        val xs = (-80..60 step 5).map { ReadinessAnalyzer.loadScore(it.toDouble(), 60.0) }
        assertTrue(xs.zipWithNext().all { (a, b) -> b >= a }, "monotone")
        assertTrue(xs.all { it in 0.0..100.0 })
        // Relative to fitness: -15 form is heavy for a CTL-30 rider, moderate for CTL 90.
        assertTrue(ReadinessAnalyzer.loadScore(-15.0, 30.0) < ReadinessAnalyzer.loadScore(-15.0, 90.0))
    }

    @Test
    fun taperReadsHighAndHeavyBlockReadsLow_withoutAnyWellnessData() {
        val taper = pmc(build + List(10) { 30.0 })
        val heavy = pmc(build + List(10) { 140.0 })
        val t = assertNotNull(ReadinessAnalyzer.readiness(taper.last().epochDay, taper, emptyList()))
        val h = assertNotNull(ReadinessAnalyzer.readiness(heavy.last().epochDay, heavy, emptyList()))
        assertTrue(t.score >= 85, "taper ${t.score}")
        assertTrue(h.score <= 35, "heavy ${h.score}")
        assertEquals(t.loadScore, t.score)
        assertTrue(t.usesWellness.isEmpty())
        assertEquals(1, t.factors.size) // training load only: no HRV/RHR/sleep rows invented
    }

    @Test
    fun restDaysAfterTheLastRideKeepRaisingReadiness() {
        val p = pmc(build + List(5) { 120.0 })
        val last = p.last().epochDay
        val a = ReadinessAnalyzer.readiness(last, p, emptyList())!!.score
        val b = ReadinessAnalyzer.readiness(last + 4, p, emptyList())!!.score
        assertTrue(b > a + 15, "$a -> $b")
    }

    private fun normalWellness(from: Long, to: Long) = (from..to).map { d ->
        WellnessDay(d, hrvMs = 60.0 + (d % 5) - 2, restingHr = 48.0 + (d % 3) - 1, sleepHours = 7.5)
    }

    @Test
    fun wellnessOnlyTakesPointsOff_andLowHrvRaisedRhrShortSleepAllCount() {
        val p = pmc(build)
        val day = p.last().epochDay
        val base = ReadinessAnalyzer.readiness(day, p, emptyList())!!
        val normal = ReadinessAnalyzer.readiness(day, p, normalWellness(day - 70, day))!!
        assertEquals(base.score, normal.score, "normal wellness changes nothing")
        assertEquals(listOf("HRV", "Resting HR", "Sleep"), normal.usesWellness)

        val bad = normalWellness(day - 70, day - 1) + WellnessDay(day, hrvMs = 38.0, restingHr = 56.0, sleepHours = 4.5)
        val r = ReadinessAnalyzer.readiness(day, p, bad)!!
        assertTrue(r.score <= base.score - 35, "${base.score} -> ${r.score}")
        assertTrue(r.factors.filter { it.name != "Training load" }.all { it.points < 0 })
    }

    @Test
    fun hrvWithoutEnoughBaselineIsIgnored_andYesterdaysValuesStandInForToday() {
        val p = pmc(build)
        val day = p.last().epochDay
        val short = (day - 5..day).map { WellnessDay(it, hrvMs = 20.0) }
        assertTrue("HRV" !in ReadinessAnalyzer.readiness(day, p, short)!!.usesWellness)
        val upToYesterday = normalWellness(day - 70, day - 1)
        assertTrue("HRV" in ReadinessAnalyzer.readiness(day, p, upToYesterday)!!.usesWellness)
        val stale = normalWellness(day - 70, day - 3)
        assertTrue(ReadinessAnalyzer.readiness(day, p, stale)!!.usesWellness.isEmpty())
    }

    @Test
    fun reportHidesMeasuresYouDontRecord() {
        assertNull(ReadinessAnalyzer.report(emptyList(), 0, 5000))
        val sleepOnly = (1000L..1030L).map { WellnessDay(it, sleepHours = 7.0) }
        val r = assertNotNull(ReadinessAnalyzer.report(sleepOnly, 900, 1100))
        assertTrue(r.hasSleep)
        assertTrue(!r.hasHrv && !r.hasRestingHr && !r.hasWeight)
        // Garbage values are dropped, not charted.
        val junk = (1000L..1030L).map { WellnessDay(it, restingHr = 0.0, hrvMs = 999.0) }
        assertNull(ReadinessAnalyzer.report(junk, 900, 1100))
    }

    @Test
    fun mergeReplacesDaysAndDropsEmptyOnes() {
        val a = listOf(WellnessDay(1, restingHr = 50.0), WellnessDay(2, restingHr = 51.0))
        val m = mergeWellness(a, listOf(WellnessDay(2, restingHr = 49.0), WellnessDay(3, sleepHours = 7.0), WellnessDay(1)))
        assertEquals(listOf(2L, 3L), m.map { it.epochDay })
        assertEquals(49.0, m.first().restingHr)
    }
}
