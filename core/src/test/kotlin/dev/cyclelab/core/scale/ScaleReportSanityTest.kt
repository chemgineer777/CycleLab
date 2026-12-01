package dev.cyclelab.core.scale

import dev.cyclelab.core.fabricated.Fab
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.report.TextReport
import java.time.LocalDate
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/** What a user sees for a 5-year history: plausibility of the numbers in the report. */
class ScaleReportSanityTest {
    private val settings = AthleteSettings(zoneId = "Europe/London", weightKg = 72.0)

    private fun today(rs: List<RideSummary>) = LocalDate.ofEpochDay(rs.maxOf { it.startEpochSec } / 86400 + 1)
    private fun analyze(rs: List<RideSummary>) = FitnessAnalyzer.analyze(rs, settings, today(rs))

    @Test fun fiveYearReportNumbersArePlausible() {
        val rs = ScaleRider.summaries(ScaleRider.Config())
        val r = analyze(rs)
        Fab.assertNoSpecialFloats(r, "5-year")
        val txt = TextReport.render(r)
        val problems = buildList {
            if (Regex("NaN|Infinity").containsMatchIn(txt)) add("NaN in text")
            r.vo2MaxEstimate.filter { it.value !in 25.0..90.0 }.take(3).forEach { add("VO2 ${it.value}") }
            r.rides.filter { it.movingMin <= 0 || it.tss < 0 }.take(3).forEach { add("ride ${it.id} moving ${it.movingMin} tss ${it.tss}") }
            r.rides.filter { (it.decouplingPct ?: 0.0) !in -30.0..30.0 }.take(3).forEach { add("decoupling ${it.decouplingPct}") }
            r.fatigue.durabilityCurve.filter { it.pctOfFresh !in 0.0..100.0 }.take(3).forEach { add("durability ${it.pctOfFresh}%") }
            r.weekly.filter { it.hours > 7 * 24 || it.hours < 0 }.take(3).forEach { add("week hours ${it.hours}") }
            // eFTP should not jump more than 10 % within a week except at the very start of the history
            // Compare estimates backed by genuine hard efforts; a low-confidence estimate (endurance-only
            // riding) legitimately jumps when the next real effort reveals actual fitness.
            val cp = r.cpHistory.filter { it.confident }
            cp.zipWithNext().filter { (a, b) -> b.epochDay - a.epochDay <= 7 && abs(b.eftp / a.eftp - 1) > 0.10 }.take(3)
                .forEach { (a, b) -> add("eFTP ${a.eftp.toInt()} (${LocalDate.ofEpochDay(a.epochDay)}) -> ${b.eftp.toInt()} (${LocalDate.ofEpochDay(b.epochDay)})") }
            if (r.temperature.bins.isEmpty()) add("temperature bins empty")
            if (r.fatigue.durabilityCurve.isEmpty()) add("durability empty")
            if (r.efficiencyRolling.isEmpty()) add("EF rolling empty")
            if (r.insights.markers.all { it.correlations.isEmpty() }) add("what-worked empty")
        }
        assertTrue(problems.isEmpty(), "implausible values: $problems")
    }

    /**
     * Cosmetic: TextReport's fixed 12-char columns are narrower than some headers, so they run together
     * ("RidesPw:HR decoupling" in the fatigue table) and session types are cut ("Race / har" in Recent rides).
     */
    @Test fun textReportColumnsDoNotRunTogether() {
        val txt = TextReport.render(analyze(ScaleRider.summaries(ScaleRider.Config())))
        val bad = txt.lines().filter { "RidesPw" in it || Regex("\\b\\w+ / [a-z]{1,3}\\s").containsMatchIn(it) }
        assertTrue(bad.isEmpty(), "garbled table lines:\n" + bad.take(4).joinToString("\n"))
    }

    /**
     * BUG: the 5-min power "what worked" marker is the best 5-min power in the previous 4 weeks, with no check that
     * the window contains a hard effort. One missed test / hard ride drops it to endurance pace (-40 %) and the next
     * hard effort "restores" it (+70 %), so the headline credits a block of endurance rides with a +73 % gain in
     * 5-min power. True fitness changed by < 3 % per 4 weeks in this rider.
     */
    @Test fun fiveMinutePowerBlocksArePhysiologicallyPlausible() {
        val r = analyze(ScaleRider.Config().let(ScaleRider::summaries))
        val m = r.insights.markers.first { it.marker == "5-min power" }
        val extremes = (m.bestBlocks + m.worstBlocks).map { "${LocalDate.ofEpochDay(it.startDay)} ${"%+.1f".format(it.responsePct)}%" }
        val headline = r.insights.headlines.firstOrNull { it.startsWith("5-min power: your best block") }
        println("5-min power blocks: $extremes; headline: $headline")
        assertTrue((m.bestBlocks + m.worstBlocks).all { abs(it.responsePct) < 25.0 },
            "implausible 4-week 5-min power changes $extremes; headline: $headline")
    }

    /**
     * A single ride with 60 s of garbage power (a mis-paired trainer / meter glitch at ~1,600 W) in a 5-year history.
     * The parser accepts up to 2,500 W; nothing downstream rejects it, so the all-time curve, the 60-day best 5-min
     * power and the VO2max estimate all jump. Expected: implausible efforts rejected (or at least VO2max <= 90).
     */
    @Test fun oneGlitchyRideDoesNotProduceAnImplausibleVo2max() {
        val cfg = ScaleRider.Config()
        val plans = ScaleRider.plans(cfg)
        val last = plans.last { it.kind == "endurance" }
        val glitch = ScaleRider.ride(last, cfg).let { ride ->
            val p = ride.streams.power!!
            for (i in 1800 until 1860) p[i] = 1600
            RideAnalyzer.summarize(ride)
        }
        val rs = ScaleRider.summaries(cfg).filter { it.id != glitch.id } + glitch
        val r = analyze(rs)
        val vo2 = r.current.vo2MaxEstimate
        println("glitch: VO2max ${vo2}, best5 ${r.best5MinRolling.last().value}, all-time 1 min ${r.powerCurveAllTime[60]}, FTP ${r.current.ftp} (${r.current.ftpSource})")
        assertTrue(vo2 != null && vo2 <= 90.0, "VO2max estimate $vo2 ml/kg/min after one 60 s power glitch (5-min best ${r.best5MinRolling.last().value} W)")
    }
}
