package dev.cyclelab.core.fabricated

import dev.cyclelab.core.Physiology
import dev.cyclelab.core.Synth
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.metrics.SessionType
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.report.TextReport
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Season-level robustness: FitnessAnalyzer.analyze on degenerate and long histories. Each report is serialized with
 * kotlinx.serialization (allowSpecialFloatingPointValues) and rendered with TextReport; no NaN/Infinity may appear
 * where a value should be null, and nothing may crash.
 */
class SeasonRobustnessTest {
    private val settings = AthleteSettings(zoneId = "UTC", weightKg = 72.0)
    private fun at(d: LocalDate, h: Int = 8) = d.atTime(h, 0).toInstant(ZoneOffset.UTC)

    private fun endurance(d: LocalDate, watts: Int, sec: Int = 5400, temp: Double = 15.0) =
        RideAnalyzer.summarize(Synth.ride(at(d), (0 until sec / 300).map { 300 to (watts * listOf(0.95, 1.05, 1.1, 0.9)[it % 4]).toInt() },
            tempStart = temp, tempEnd = temp + 4))

    private fun check(label: String, r: FitnessReport): String {
        val bad = Fab.reportSpecialFloats(r)
        val txt = TextReport.render(r)
        val problems = buildList {
            if (bad.isNotEmpty()) add("${bad.size} NaN/Infinity in JSON, e.g. ${bad.take(6)}")
            if (Regex("NaN|Infinity").containsMatchIn(txt)) add("text report contains NaN/Infinity")
        }
        assertTrue(problems.isEmpty(), "$label: " + problems.joinToString("; "))
        return txt
    }

    @Test fun emptyHistory() {
        val r = FitnessAnalyzer.analyze(emptyList(), settings, today = LocalDate.of(2026, 6, 1))
        assertTrue(r.rides.isEmpty() && r.pmc.isEmpty())
        check("empty", r)
    }

    @Test fun singleRide() {
        val r = FitnessAnalyzer.analyze(listOf(endurance(LocalDate.of(2026, 5, 4), 180)), settings, today = LocalDate.of(2026, 5, 10))
        assertEquals(1, r.rides.size)
        assertEquals(7, r.pmc.size)
        check("single ride", r)
    }

    @Test fun twoWeeksOfVariedEnduranceRides() {
        val start = LocalDate.of(2026, 5, 4)
        val rides = (0 until 8).map { k -> endurance(start.plusDays(k * 2L), 170 + k * 3) }
        val r = FitnessAnalyzer.analyze(rides, settings, today = start.plusDays(14))
        assertEquals(8, r.rides.size)
        check("2 weeks varied", r)
    }

    /**
     * BUG (NaN leak): 2 weeks of steady (e.g. ERG / turbo) rides -> the CP fit fails and FitnessAnalyzer.fitCp's
     * "95% of best 20 min" fallback stores cp = NaN and wPrimeJ = NaN; these reach CurrentThresholds.cp/wPrimeJ and
     * every cpHistory entry, i.e. NaN instead of null in the serialized report (CLI --json, app cache).
     */
    @Test fun twoWeeksOfSteadyRides() {
        val start = LocalDate.of(2026, 5, 4)
        val rides = (0 until 8).map { k -> RideAnalyzer.summarize(Synth.ride(at(start.plusDays(k * 2L)), listOf(3600 to 180 + k * 3), powerNoise = 3)) }
        val r = FitnessAnalyzer.analyze(rides, settings, today = start.plusDays(14))
        assertEquals(8, r.rides.size)
        check("2 weeks steady", r)
    }

    @Test fun hrOnlySeason() {
        val start = LocalDate.of(2026, 1, 5)
        val rnd = Random(21)
        val rides = (0 until 16 * 4).map { k ->
            val d = start.plusDays(k * 7L / 4)
            val p = IntArray(3600 + rnd.nextInt(0, 3600)) { 140 + 40 * ((it / 600) % 2) }
            val hr = Fab.physioHr(p, base = 70.0, rnd = rnd)
            RideAnalyzer.summarize(Fab.ride(at(d), null, hr, DoubleArray(p.size) { 10.0 + k / 8.0 }))
        }
        val r = FitnessAnalyzer.analyze(rides, settings, today = start.plusWeeks(16))
        assertTrue(r.rides.all { it.sessionType == SessionType.HR_ONLY })
        assertTrue(r.rides.all { it.tss > 10 }, "HR-TSS should be computed for HR-only rides")
        assertTrue(r.current.ctl!! > 5)
        assertTrue(r.cpHistory.isEmpty())
        check("HR-only season", r)
    }

    @Test fun duplicatesOfTheSameRide() {
        val d = LocalDate.of(2026, 5, 4)
        val s = endurance(d, 190)
        val again = endurance(d, 190) // re-parsed copy, same id
        val r = FitnessAnalyzer.analyze(listOf(s, s, again, s), settings.copy(ftpOverride = 250.0), today = d.plusDays(3))
        assertEquals(1, r.rides.size)
        assertEquals(r.rides.single().tss, r.pmc.first().tss, 1e-9)
        assertEquals(1, r.weekly.single().rides)
        check("duplicates", r)
    }

    private val threeYears: List<RideSummary> by lazy {
        val start = LocalDate.of(2023, 1, 2)
        val rnd = Random(33)
        var cp = 240.0
        val out = ArrayList<RideSummary>()
        for (w in 0 until 156) {
            if (w in 70 until 79) continue // ~2-month gap (injury)
            val wk = start.plusWeeks(w.toLong())
            val temp = 12 + 10 * sin(2 * PI * (w - 13) / 52.0)
            out += endurance(wk.plusDays(1), (cp * 0.65).toInt(), 3600 + rnd.nextInt(0, 1800), temp + rnd.nextDouble(-3.0, 3.0))
            out += endurance(wk.plusDays(3), (cp * 0.7).toInt(), 3600, temp + rnd.nextDouble(-3.0, 3.0))
            if (w % 2 == 0) out += RideAnalyzer.summarize(Synth.testRide(at(wk.plusDays(5)), cp, phys = Physiology()))
            cp = (cp * (1 + rnd.nextDouble(-0.006, 0.009))).coerceIn(200.0, 320.0)
            if (w in 79 until 83) cp *= 0.99
        }
        out
    }

    @Test fun threeYearsWithTwoMonthGap() {
        val t = System.nanoTime()
        val r = FitnessAnalyzer.analyze(threeYears, settings, today = LocalDate.of(2026, 1, 10))
        val secs = (System.nanoTime() - t) / 1e9
        assertTrue(secs < 30, "analyze took $secs s")
        assertEquals(threeYears.size, r.rides.size)
        assertTrue(r.insights.markers.isNotEmpty())
        // PMC is continuous through the gap and CTL decays during it
        val gapStart = LocalDate.of(2023, 1, 2).plusWeeks(70).toEpochDay()
        val gapEnd = gapStart + 9 * 7 - 1
        assertEquals(r.pmc.size.toLong(), r.pmc.last().epochDay - r.pmc.first().epochDay + 1)
        val ctlIn = r.pmc.first { it.epochDay == gapStart }.ctl
        val ctlOut = r.pmc.first { it.epochDay == gapEnd }.ctl
        assertTrue(ctlOut < ctlIn * 0.3, "CTL should decay over a 9-week gap: $ctlIn -> $ctlOut")
        check("3 years with gap", r)
    }

    /**
     * BUG (misclassification): after a 10-week break the rider returns with easy rides only. The 60-day rolling window
     * now holds no hard efforts, the CP fit fails and eFTP falls back to 95% of the best 20 min of an *endurance* ride.
     * Every comeback endurance ride is then rated IF ~1.0 and classified as threshold / sweet spot, and TSS is doubled.
     */
    @Test fun eftpDoesNotCollapseToEnduranceAfterBreak() {
        val start = LocalDate.of(2026, 1, 5)
        val rides = ArrayList<RideSummary>()
        for (w in 0 until 12) {
            val wk = start.plusWeeks(w.toLong())
            rides += RideAnalyzer.summarize(Synth.testRide(at(wk.plusDays(5)), 280.0))
            rides += endurance(wk.plusDays(1), 170)
            rides += endurance(wk.plusDays(3), 175)
        }
        val back = start.plusWeeks(12 + 10)
        for (k in 0 until 12) rides += endurance(back.plusDays(k * 7L / 3), 160, sec = 5400)
        val r = FitnessAnalyzer.analyze(rides, settings, today = back.plusWeeks(4))
        val comeback = r.rides.filter { it.epochDay >= back.toEpochDay() }
        val worst = comeback.minBy { it.ftpUsed }
        val misclassified = comeback.count { it.sessionType !in setOf(SessionType.ENDURANCE, SessionType.LONG_ENDURANCE, SessionType.RECOVERY) }
        assertTrue(
            worst.ftpUsed >= 0.8 * 280 && misclassified == 0,
            "comeback rides at 160 W: FTP used ${"%.0f".format(worst.ftpUsed)} W (was ~280), IF ${"%.2f".format(worst.intensityFactor)}, " +
                "TSS ${"%.0f".format(worst.tss)} for 1.5 h; $misclassified/${comeback.size} classified as ${comeback.map { it.sessionType }.distinct()}",
        )
    }

    @Test fun textReportRendersForAllSeasons() {
        val d = LocalDate.of(2026, 5, 4)
        for ((label, rides) in listOf("one" to listOf(endurance(d, 180)), "3y" to threeYears)) {
            val txt = TextReport.render(FitnessAnalyzer.analyze(rides, settings, today = d.plusDays(30)))
            assertTrue(txt.contains("Where you are now"), label)
            assertFalse(txt.contains("null W"), "$label: text report prints 'null'")
        }
    }
}
