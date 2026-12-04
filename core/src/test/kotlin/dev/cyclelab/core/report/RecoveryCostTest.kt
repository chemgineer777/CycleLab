package dev.cyclelab.core.report

import dev.cyclelab.core.fitness.RideRow
import dev.cyclelab.core.fitness.TrendPoint
import dev.cyclelab.core.metrics.SessionType
import dev.cyclelab.core.metrics.TrainingType
import kotlin.math.abs
import kotlin.math.exp
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecoveryCostTest {
    private fun ride(day: Long, t: SessionType) = RideRow(
        id = "r$day", epochDay = day, startEpochSec = day * 86400, indoor = false, movingMin = 90.0, distanceKm = 40.0,
        tss = 80.0, intensityFactor = 0.7, normalizedPower = 200.0, avgPower = 190.0, avgHr = 140.0, efficiencyFactor = 1.4,
        decouplingPct = 3.0, workKj = 1000.0, avgTempC = 15.0, driftBpmPerHour = 2.0, ftpUsed = 260.0, sessionType = t,
        powerZoneSec = List(7) { 0 },
    )

    private class Season(val rides: List<RideRow>, val hrv: List<TrendPoint>, val rhr: List<TrendPoint>)

    /**
     * Known truth: a VO2max session cuts HRV 12% the next morning and lifts resting HR 4 bpm, then HRV
     * rebounds 5% above normal on days 4-7. Threshold, endurance and tempo do nothing.
     */
    private fun season(seed: Int, dip: Double = 0.12, rebound: Double = 0.05, rhrHit: Double = 4.0, days: Int = 300): Season {
        val rnd = Random(seed)
        val week = mapOf(1 to SessionType.VO2MAX, 3 to SessionType.ENDURANCE, 4 to SessionType.TEMPO, 5 to SessionType.ENDURANCE, 6 to SessionType.THRESHOLD)
        val types = HashMap<Long, SessionType>()
        // Shuffle the weekly pattern a little so lags aren't perfectly collinear with weekdays.
        for (d in 20_000L until 20_000L + days) {
            val t = week[((d + if (rnd.nextDouble() < 0.25) 1 else 0) % 7).toInt()] ?: continue
            if (rnd.nextDouble() < 0.9) types[d] = t
        }
        val hrv = ArrayList<TrendPoint>(); val rhr = ArrayList<TrendPoint>()
        for (d in 20_000L until 20_000L + days) {
            var lnEffect = 0.0; var rEffect = 0.0
            if (types[d - 1] == SessionType.VO2MAX) { lnEffect -= dip; rEffect += rhrHit }
            for (l in 4..7) if (types[d - l] == SessionType.VO2MAX) lnEffect += rebound
            hrv += TrendPoint(d, 60.0 * exp(lnEffect + rnd.nextDouble(-0.1, 0.1)))
            rhr += TrendPoint(d, 50.0 + rEffect + rnd.nextDouble(-2.0, 2.0))
        }
        return Season(types.map { (d, t) -> ride(d, t) }.sortedBy { it.epochDay }, hrv, rhr)
    }

    @Test fun findsAKnownDipAndRebound() {
        val s = season(1)
        val c = assertNotNull(RecoveryCostAnalyzer.analyze(s.rides, s.hrv, s.rhr))
        val vo2 = c.hrv.first { it.type == TrainingType.VO2MAX }
        val next = vo2.lags[0]
        assertTrue(next.clear && abs(next.mean - (-11.3)) < 3.5, "VO2 HRV next morning $next")
        val late = vo2.lags[3]
        assertTrue(late.clear && abs(late.mean - 5.1) < 3, "VO2 HRV days 4-7 rebound $late")
        assertTrue(vo2.reboundsAfterCost(higherIsBetter = true))
        val rhrNext = c.restingHr.first { it.type == TrainingType.VO2MAX }.lags[0]
        assertTrue(rhrNext.clear && abs(rhrNext.mean - 4.0) < 1.5, "VO2 resting HR next morning $rhrNext")
        // Threshold has no real effect at any lag.
        val thr = c.hrv.first { it.type == TrainingType.THRESHOLD }
        assertTrue(thr.lags.none { it.clear && abs(it.mean) > 5 }, "threshold: ${thr.lags}")
    }

    @Test fun noEffect_rarelyClaimsOne() {
        var flagged = 0; var total = 0
        for (seed in 1..20) {
            val s = season(seed, dip = 0.0, rebound = 0.0, rhrHit = 0.0)
            val c = RecoveryCostAnalyzer.analyze(s.rides, s.hrv, s.rhr)!!
            (c.hrv + c.restingHr).flatMap { it.lags }.forEach { total++; if (it.clear) flagged++ }
        }
        // 95% ranges, so about 1 in 20 by chance; allow some slack, catch real overconfidence.
        assertTrue(flagged.toDouble() / total < 0.10, "false alarms $flagged / $total")
    }

    @Test fun withoutWellness_noSection() {
        val s = season(1)
        assertNull(RecoveryCostAnalyzer.analyze(s.rides, emptyList(), emptyList()))
        assertNull(RecoveryCostAnalyzer.analyze(s.rides, s.hrv.take(20), emptyList()), "too few mornings")
    }

    private fun page(c: RecoveryCost) = ResponseReportHtml.render(
        ResponseReport(20_000, 20_300, 10, 10, 15.0, 10.0, null, null, emptyList(), "v", emptyList(), emptyList(), emptyList(), recovery = c), 20_300,
    )

    @Test fun hrvOnly_showsHrvAndHidesQuietTypes() {
        val s = season(2)
        val c = assertNotNull(RecoveryCostAnalyzer.analyze(s.rides, s.hrv, emptyList()))
        assertTrue(c.hasHrv); assertFalse(c.hasRestingHr)
        val html = page(c)
        assertTrue("Recovery cost and rebound" in html)
        assertTrue("Dip, then rebound" in html)
        assertFalse("Resting heart rate" in html, "no resting-HR table without resting-HR data")
        assertTrue("No clear change after" in html, "types without a pattern are summarised in one line")
        assertEquals(0, Regex("NaN|Infinity").findAll(html).count())
    }

    @Test fun nothingClear_collapsesToOneLine() {
        val s = season(3, dip = 0.0, rebound = 0.0, rhrHit = 0.0)
        val c = assertNotNull(RecoveryCostAnalyzer.analyze(s.rides, s.hrv, emptyList()))
        if (c.hrv.any { cv -> cv.lags.any { it.clear } }) return // a chance flag in this seed; covered by the rate test
        val html = page(c)
        assertTrue("No clear change in your hrv after any kind of session" in html)
        assertTrue("<details><summary>Show the numbers anyway" in html)
    }
}
