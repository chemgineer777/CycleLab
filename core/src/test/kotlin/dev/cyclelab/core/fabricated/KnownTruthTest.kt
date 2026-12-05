package dev.cyclelab.core.fabricated

import dev.cyclelab.core.Synth
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FtpEntry
import dev.cyclelab.core.metrics.AthleteThresholds
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.metrics.SessionType
import dev.cyclelab.core.metrics.ThresholdMetrics
import dev.cyclelab.core.model.RideSummary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Per-ride and cross-ride metrics checked against independently computed ground truth. */
class KnownTruthTest {
    private val t0 = Instant.parse("2026-06-01T08:00:00Z")
    private fun at(d: LocalDate, h: Int = 8) = d.atTime(h, 0).toInstant(ZoneOffset.UTC)

    // ---- NP / IF / TSS ------------------------------------------------------------------------

    @Test fun npIfTssForConstructedProfile() {
        val p = Fab.profile(1200 to 300, 1200 to 100, 1200 to 200)
        val s = RideAnalyzer.summarize(Fab.ride(t0, p, Fab.physioHr(p)))
        val npRef = Fab.referenceNp(p)
        val npAnalytic = ((300.0.pow(4) + 100.0.pow(4) + 200.0.pow(4)) / 3).pow(0.25) // 239.1 ignoring transitions
        assertEquals(npRef, s.normalizedPower!!, 1e-6)
        assertEquals(npAnalytic, s.normalizedPower!!, npAnalytic * 0.015)
        val m = ThresholdMetrics.compute(s, AthleteThresholds(ftp = 250.0))
        assertEquals(npRef / 250.0, m.intensityFactor!!, 1e-9)
        assertEquals(100.0 * (npRef / 250.0).pow(2), m.tss, 0.01) // 1 h
        assertEquals(npRef / 200.0, m.variabilityIndex!!, 1e-9)
    }

    @Test fun tssExcludesPausedTime() {
        val p = IntArray(3600) { 250 }
        val el = IntArray(3600) { if (it < 1800) it else it + 1800 } // 30-min cafe stop
        val s = RideAnalyzer.summarize(Fab.ride(t0, p, Fab.physioHr(p, el), elapsed = el))
        assertEquals(100.0, ThresholdMetrics.compute(s, AthleteThresholds(ftp = 250.0)).tss, 0.5)
    }

    @Test fun hrTssAtLthrIs100() {
        val s = RideAnalyzer.summarize(Fab.ride(t0, null, IntArray(3600) { 165 }))
        assertEquals(100.0, ThresholdMetrics.compute(s, AthleteThresholds(ftp = 250.0, thresholdHr = 165.0)).tss, 1.0)
    }

    // ---- power curve --------------------------------------------------------------------------

    @Test fun powerCurveValues() {
        val p = Fab.profile(600 to 150, 5 to 900, 595 to 150, 60 to 500, 540 to 150, 300 to 380, 600 to 150, 1200 to 300, 600 to 120)
        val mmp = RideAnalyzer.summarize(Fab.ride(t0, p, Fab.physioHr(p))).mmp
        assertEquals(900, mmp[1]); assertEquals(900, mmp[5]); assertEquals(500, mmp[60])
        assertEquals(380, mmp[300]); assertEquals(300, mmp[1200])
        val ds = mmp.keys.sorted()
        for (i in 1 until ds.size) assertTrue(mmp[ds[i]]!! <= mmp[ds[i - 1]]!!, "curve must be non-increasing at ${ds[i]} s")
    }

    // ---- decoupling ---------------------------------------------------------------------------

    private fun expectedDecoupling(n: Int, drift: Double, steadyHr: Double): Double {
        val start = 600; val mid = start + (n - start) / 2
        val h1 = steadyHr + drift * ((start + mid) / 2.0) / 3600
        val h2 = steadyHr + drift * ((mid + n) / 2.0) / 3600
        return (1 - h1 / h2) * 100
    }

    @Test fun decouplingSignAndSize() {
        val n = 9000
        val p = IntArray(n) { 200 }
        for (drift in listOf(-4.0, 0.0, 4.0, 8.0)) {
            val hr = Fab.physioHr(p, drift = drift, noise = 0.5, rnd = Random(drift.toInt() + 10))
            val d = RideAnalyzer.summarize(Fab.ride(t0, p, hr)).decouplingPct!!
            val exp = expectedDecoupling(n, drift, 60 + 0.38 * 200)
            assertEquals(exp, d, 0.4, "drift $drift")
        }
    }

    /**
     * BUG: rides between 40:01 and 49:59 never get a decoupling value, while a 40:00 ride does: the warm-up is
     * skipped only when n > 2400, after which the remaining length (< 2400) fails the 40-minute minimum.
     */
    @Test fun decouplingDefinedForRidesBetween40And50Minutes() {
        val forty = IntArray(2400) { 200 }
        assertNotNull(RideAnalyzer.summarize(Fab.ride(t0, forty, Fab.physioHr(forty, drift = 6.0))).decouplingPct)
        val fortyFive = IntArray(2700) { 200 }
        val d = RideAnalyzer.summarize(Fab.ride(t0, fortyFive, Fab.physioHr(fortyFive, drift = 6.0))).decouplingPct
        assertNotNull(d, "45-minute steady ride has no decoupling although a 40-minute one does")
    }

    // ---- within-ride HR model: drift and heat ------------------------------------------------

    /** Temperature oscillates (shade / sun, climbs) so it is not collinear with time. */
    private fun hrModelFor(drift: Double, heat: Double, seed: Int) = run {
        val n = 3 * 3600
        val rnd = Random(seed)
        val p = IntArray(n) { listOf(170, 210, 240, 190)[(it / 300) % 4] + rnd.nextInt(-8, 9) }
        val temp = DoubleArray(n) { 18 + 5 * sin(2 * PI * it / 2400.0) }
        val hr = Fab.physioHr(p, temp = temp, drift = drift, heat = heat, rnd = rnd)
        RideAnalyzer.summarize(Fab.ride(t0, p, hr, temp)).hrModel!!
    }

    @Test fun recoversDriftAndHeatAtSeveralMagnitudes() {
        val cases = listOf(0.0 to 0.0, 2.0 to 0.3, 4.0 to 0.6, 8.0 to 1.0, 4.0 to 0.0, 0.0 to 1.5)
        for ((i, c) in cases.withIndex()) {
            val (drift, heat) = c
            val m = hrModelFor(drift, heat, 100 + i)
            assertEquals(0.38, m.bpmPerWatt!!, 0.03, "bpm/W for $c")
            assertEquals(drift, m.bpmPerHour, 0.8, "drift for $c")
            assertEquals(heat, assertNotNull(m.bpmPerDegC, "heat term for $c"), 0.12, "heat for $c")
        }
    }

    /**
     * Steady warming through a morning ride makes temperature collinear with elapsed time. Truth: drift 4 bpm/h,
     * NO heat effect. The model should either refuse the temperature term or still put the effect on time.
     */
    @Test fun warmingRideDoesNotInventHeatEffect() {
        val msgs = ArrayList<String>()
        for (quantized in listOf(false, true)) for (seed in listOf(77, 78)) {
            val n = 9000
            val rnd = Random(seed)
            val p = IntArray(n) { listOf(170, 210, 240, 190)[(it / 300) % 4] + rnd.nextInt(-8, 9) }
            // FIT stores temperature as whole degrees, so also try the integer-quantised version a real file would give
            val temp = DoubleArray(n) { (12.0 + 10.0 * it / n).let { t -> if (quantized) kotlin.math.round(t) else t } }
            val m = RideAnalyzer.summarize(Fab.ride(t0, p, Fab.physioHr(p, temp = temp, drift = 4.0, heat = 0.0, rnd = rnd), temp)).hrModel!!
            val ok = m.bpmPerDegC == null || (abs(m.bpmPerDegC!!) < 0.3 && abs(m.bpmPerHour - 4.0) < 1.5)
            if (!ok) msgs += "${if (quantized) "integer" else "float"} temps seed $seed: drift ${"%.1f".format(m.bpmPerHour)} bpm/h (truth 4), heat ${"%.2f".format(m.bpmPerDegC)} bpm/°C (truth 0)"
        }
        assertTrue(msgs.isEmpty(), "warming 12->22 °C over 2.5 h: " + msgs.joinToString("; "))
    }

    // ---- zones & classification ---------------------------------------------------------------

    @Test fun zoneSecondsExact() {
        val p = Fab.profile(1800 to 100, 1200 to 180, 600 to 320, 600 to 215)
        val hr = Fab.profile(1800 to 130, 1200 to 150, 600 to 165, 600 to 158)
        val s = RideAnalyzer.summarize(Fab.ride(t0, p, hr))
        val m = ThresholdMetrics.compute(s, AthleteThresholds(ftp = 250.0, thresholdHr = 170.0))
        // 100 W=40% Z1, 180 W=72% Z2, 215 W=86% Z3, 320 W=128% Z6
        assertEquals(listOf(1800, 1200, 600, 0, 0, 600, 0), m.powerZoneSec.toList())
        // LTHR 170: 130 (<137.7) Z1, 150 (<153) Z2, 158 (<159.8) Z3, 165 (<170) Z4
        assertEquals(listOf(1800, 1200, 600, 600, 0), m.hrZoneSec.toList())
        assertEquals(s.movingSec, m.powerZoneSec.sum())
    }

    @Test fun zoneSecondsSumToRideTimeForNoisyRides() {
        val rnd = Random(4)
        repeat(5) { k ->
            val p = IntArray(3000 + k * 977) { (rnd.nextDouble() * 600).toInt() }
            val s = RideAnalyzer.summarize(Fab.ride(t0, p, Fab.physioHr(p, rnd = rnd)))
            val m = ThresholdMetrics.compute(s, AthleteThresholds(ftp = 230.0 + k * 10, maxHr = 190.0))
            assertEquals(p.size, m.powerZoneSec.sum())
            assertEquals(p.size, m.hrZoneSec.sum())
        }
    }

    @Test fun classifiesConstructedSessions() {
        val ftp = AthleteThresholds(ftp = 250.0)
        fun type(vararg segs: Pair<Int, Int>): SessionType {
            val p = Fab.profile(*segs)
            return ThresholdMetrics.compute(RideAnalyzer.summarize(Fab.ride(t0, p, Fab.physioHr(p))), ftp).sessionType
        }
        val warm = 900 to 150
        assertEquals(SessionType.THRESHOLD, type(warm, 1200 to 250, 300 to 120, 1200 to 250, warm))
        assertEquals(SessionType.VO2MAX, type(warm, *Array(5) { listOf(240 to 288, 240 to 120) }.flatMap { it }.toTypedArray(), warm))
        assertEquals(SessionType.SWEET_SPOT, type(warm, 1200 to 228, 300 to 120, 1200 to 228, warm))
        assertEquals(SessionType.TEMPO, type(warm, 2400 to 205, warm))
        assertEquals(SessionType.ANAEROBIC, type(warm, *Array(8) { listOf(60 to 350, 180 to 110) }.flatMap { it }.toTypedArray(), warm))
        assertEquals(SessionType.LONG_ENDURANCE, type(4 * 3600 to 165))
        assertEquals(SessionType.ENDURANCE, type(5400 to 170))
        assertEquals(SessionType.RECOVERY, type(2700 to 120))
        assertEquals(SessionType.RACE_OR_HARD_GROUP, type(warm, *Array(60) { listOf(45 to 450, 75 to 150) }.flatMap { it }.toTypedArray()))
    }

    // ---- CP / W' / eFTP -----------------------------------------------------------------------

    private fun cpFit(cp: Double, wp: Double) = run {
        val start = LocalDate.of(2026, 3, 2)
        val rides = (0 until 3).map { k -> RideAnalyzer.summarize(Synth.testRide(at(start.plusDays(4L * k)), cp, wp)) }
        FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "UTC", weightKg = 70.0), today = start.plusDays(10))
    }

    private val cpCases = listOf(220.0 to 12000.0, 280.0 to 18000.0, 250.0 to 20000.0, 340.0 to 30000.0)

    @Test fun recoversCpFromMaximalEfforts() {
        for ((cp, wp) in cpCases) {
            val r = cpFit(cp, wp)
            assertEquals(cp, r.current.cp!!, cp * 0.03, "CP for $cp/$wp")
            assertEquals(cp, r.current.ftp, cp * 0.03)
            // VO2max from 5-min power: 10.8 * W/kg + 7
            assertEquals(10.8 * (cp + wp / 300) / 70.0 + 7, r.current.vo2MaxEstimate!!, 0.6)
        }
    }

    /**
     * BUG (accuracy): W' is systematically underestimated by ~30% from realistic test rides (maximal 3/5/10/20-min
     * efforts with easy riding between). The rolling mean-max curve also contains sub-maximal points (best 4 min taken
     * inside the 5-min effort, best 30 min = 20-min effort + easy riding); the first OLS fit includes them, which flattens
     * the work-time line, and the ">= 98% of model" filter is then judged against that biased model, so they survive.
     */
    @Test fun recoversWPrimeFromMaximalEfforts() {
        val msgs = cpCases.mapNotNull { (cp, wp) ->
            val w = cpFit(cp, wp).current.wPrimeJ!!
            if (abs(w - wp) > wp * 0.2) "W' truth ${wp.toInt()} -> fit ${"%.0f".format(w)} (${"%+.0f".format((w - wp) / wp * 100)}%)" else null
        }
        assertTrue(msgs.isEmpty(), msgs.joinToString("; "))
    }

    @Test fun eftpFallsDuringDetraining() {
        val start = LocalDate.of(2025, 9, 1)
        val rides = ArrayList<RideSummary>()
        val trueCp = ArrayList<Pair<Long, Double>>()
        for (w in 0 until 24) {
            val cp = if (w < 10) 300.0 else 250.0
            val d = start.plusWeeks(w.toLong())
            rides += RideAnalyzer.summarize(Synth.testRide(at(d.plusDays(5)), cp))
            rides += RideAnalyzer.summarize(Synth.ride(at(d.plusDays(1)), listOf(5400 to (cp * 0.65).toInt())))
            rides += RideAnalyzer.summarize(Synth.ride(at(d.plusDays(3)), listOf(3600 to (cp * 0.7).toInt())))
            trueCp += d.plusDays(5).toEpochDay() to cp
        }
        val r = FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "UTC"), today = start.plusWeeks(24))
        val before = r.cpHistory.last { it.epochDay < start.plusWeeks(10).toEpochDay() }.eftp
        assertEquals(300.0, before, 9.0)
        assertEquals(250.0, r.cpHistory.last().eftp, 250 * 0.04)
        // after the drop eFTP never rises
        val after = r.cpHistory.filter { it.epochDay >= start.plusWeeks(10).toEpochDay() }.map { it.eftp }
        for (i in 1 until after.size) assertTrue(after[i] <= after[i - 1] + 2.0, "eFTP rose during detraining: ${after[i - 1]} -> ${after[i]}")
    }

    // ---- training load ------------------------------------------------------------------------

    @Test fun ctlAtlTsbMatchHandComputedEwma() {
        val start = LocalDate.of(2026, 1, 5)
        val rnd = Random(8)
        val rides = ArrayList<RideSummary>()
        val tssByDay = HashMap<Long, Double>()
        for (d in 0 until 120) {
            val day = start.plusDays(d.toLong())
            val nRides = listOf(0, 1, 1, 1, 2)[rnd.nextInt(5)]
            for (k in 0 until nRides) {
                val w = 120 + rnd.nextInt(0, 160)
                val mins = 30 + rnd.nextInt(0, 150)
                rides += RideAnalyzer.summarize(Synth.ride(at(day, 7 + 5 * k), listOf(mins * 60 to w), powerNoise = 0))
                tssByDay.merge(day.toEpochDay(), mins / 60.0 * (w / 250.0).pow(2) * 100, Double::plus)
            }
        }
        val end = start.plusDays(140)
        val r = FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "UTC", ftpOverride = 250.0), today = end)
        val firstDay = rides.minOf { it.startEpochSec } / 86400
        var ctl = 0.0; var atl = 0.0; var ctlExp = 0.0
        val byDay = r.pmc.associateBy { it.epochDay }
        for (d in firstDay..end.toEpochDay()) {
            val pt = byDay[d]!!
            assertEquals(ctl - atl, pt.tsb, 0.01, "TSB = yesterday's CTL - ATL on day $d")
            val tss = tssByDay[d] ?: 0.0
            assertEquals(tss, pt.tss, 0.05, "daily TSS on day $d")
            ctl += (tss - ctl) / 42; atl += (tss - atl) / 7
            ctlExp += (tss - ctlExp) * (1 - exp(-1.0 / 42))
            assertEquals(ctl, pt.ctl, 0.05); assertEquals(atl, pt.atl, 0.05)
            assertEquals(ctlExp, pt.ctl, 1.0) // exponential-form convention agrees within a TSS point
        }
        assertEquals(r.pmc.last().ctl, r.current.ctl!!, 1e-9)
    }

    // ---- settings ------------------------------------------------------------------------------

    @Test fun ftpOverrideAndHistoryHonoured() {
        val start = LocalDate.of(2026, 2, 2)
        val rides = (0 until 30).map { d -> RideAnalyzer.summarize(Synth.ride(at(start.plusDays(d * 2L)), listOf(3600 to 200), powerNoise = 0)) }
        val hist = listOf(FtpEntry(start.plusDays(20).toEpochDay(), 260.0), FtpEntry(start.plusDays(40).toEpochDay(), 280.0))
        val r = FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "UTC", ftpHistory = hist.reversed()), today = start.plusDays(60))
        for (row in r.rides) {
            val expected = if (row.epochDay >= hist[1].epochDay) 280.0 else 260.0
            assertEquals(expected, row.ftpUsed, 0.0, "day ${LocalDate.ofEpochDay(row.epochDay)}")
            assertEquals(100 * (200 / expected).pow(2), row.tss, 0.2)
        }
        assertEquals(280.0, r.current.ftp)
        val o = FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "UTC", ftpHistory = hist, ftpOverride = 240.0), today = start.plusDays(60))
        assertTrue(o.rides.all { it.ftpUsed == 240.0 }); assertEquals(240.0, o.current.ftp)
        assertEquals("Set manually", o.current.ftpSource)
    }

    @Test fun ftpOverrideFromADayLeavesOlderRidesAlone() {
        // Typing in today's FTP must not rescore the history (blind review, 2026-12-05).
        val start = LocalDate.of(2026, 2, 2)
        val rides = (0 until 30).map { d -> RideAnalyzer.summarize(Synth.ride(at(start.plusDays(d * 2L)), listOf(3600 to 200), powerNoise = 0)) }
        val hist = listOf(FtpEntry(start.toEpochDay(), 260.0))
        val from = start.plusDays(40).toEpochDay()
        val o = FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "UTC", ftpHistory = hist, ftpOverride = 240.0, ftpOverrideFromDay = from), today = start.plusDays(60))
        for (row in o.rides) assertEquals(if (row.epochDay >= from) 240.0 else 260.0, row.ftpUsed, 0.0, "day ${LocalDate.ofEpochDay(row.epochDay)}")
        assertEquals(240.0, o.current.ftp)
        assertTrue(o.current.ftpSource.startsWith("Set manually"))
        // Without a history, older rides fall back to the estimate rather than the hand-set value.
        val e = FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "UTC", ftpOverride = 240.0, ftpOverrideFromDay = from), today = start.plusDays(60))
        assertTrue(e.rides.filter { it.epochDay < from }.none { it.ftpUsed == 240.0 })
        assertTrue(e.rides.filter { it.epochDay >= from }.all { it.ftpUsed == 240.0 })
    }

    @Test fun timeZoneDayAndWeekBucketing() {
        // Sunday 2026-03-08 23:30 UTC = Monday 00:30 in Berlin = Sunday 16:30 in Los Angeles
        val ride = RideAnalyzer.summarize(Synth.ride(Instant.parse("2026-03-08T23:30:00Z"), listOf(3600 to 200)))
        fun bucket(zone: String) = FitnessAnalyzer.analyze(listOf(ride), AthleteSettings(zoneId = zone), today = LocalDate.of(2026, 3, 20))
        val berlin = bucket("Europe/Berlin"); val la = bucket("America/Los_Angeles"); val utc = bucket("UTC")
        assertEquals(LocalDate.of(2026, 3, 9).toEpochDay(), berlin.rides.single().epochDay)
        assertEquals(LocalDate.of(2026, 3, 9).toEpochDay(), berlin.weekly.single().weekStartEpochDay)
        assertEquals(LocalDate.of(2026, 3, 8).toEpochDay(), la.rides.single().epochDay)
        assertEquals(LocalDate.of(2026, 3, 2).toEpochDay(), la.weekly.single().weekStartEpochDay)
        assertEquals(LocalDate.of(2026, 3, 2).toEpochDay(), utc.weekly.single().weekStartEpochDay)
        assertEquals(LocalDate.of(2026, 3, 9).toEpochDay(), berlin.pmc.first().epochDay)
        assertNull(berlin.current.thresholdHr?.takeIf { it.isNaN() })
    }
}
