package dev.cyclelab.core.scale

import dev.cyclelab.core.fabricated.Fab
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.report.TextReport
import dev.cyclelab.core.util.Stats
import java.time.LocalDate
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Winter on the trainer, summer outdoors. Trainer rides typically show 5-10 bpm higher HR at the same power (no
 * airflow), and a head unit indoors records ~20 °C - so in a heat regression across rides, "warm" is confounded with
 * "indoor". None of the cross-ride analyses look at RideSummary.indoor.
 */
class IndoorOutdoorTest {
    private val settings = AthleteSettings(zoneId = "Europe/London", weightKg = 72.0)

    private fun analyze(cfg: ScaleRider.Config): FitnessReport {
        val all = ScaleRider.summaries(cfg)
        return FitnessAnalyzer.analyze(all, settings, LocalDate.ofEpochDay(all.maxOf { it.startEpochSec } / 86400 + 1))
    }

    private fun heat(r: FitnessReport) = "hrPerDegC=${r.temperature.hrPerDegC?.let { "%.3f".format(it) }} ±${r.temperature.hrPerDegCStdErr?.let { "%.3f".format(it) }} " +
        "efPer10C=${r.temperature.efPerDegC?.let { "%.3f".format(it * 10) }} rides=${r.temperature.ridesUsed}"

    /** Control: no heat effect and no indoor HR offset -> no heat effect found. */
    @Test fun noHeatEffectFoundWhenThereIsNone() {
        val r = analyze(ScaleRider.Config(heatBpmPerDegC = 0.0, indoorHrOffset = 0.0))
        println("control: ${heat(r)}")
        val b = r.temperature.hrPerDegC ?: 0.0
        assertTrue(abs(b) < 0.1, "control: ${heat(r)}")
    }

    /**
     * BUG: true heat effect is zero; trainer rides (Nov-Feb weekdays, logged at ~20-23 °C) carry +8 bpm. The across-ride
     * regression attributes the indoor offset to temperature and reports a confident heat effect, which is then used
     * to "temperature-adjust" HR@ref and EF for every ride.
     */
    @Test fun indoorTrainerRidesDoNotCreateASpuriousHeatEffect() {
        val r = analyze(ScaleRider.Config(heatBpmPerDegC = 0.0, indoorHrOffset = 8.0))
        println("indoor +8 bpm, no heat: ${heat(r)}")
        val b = r.temperature.hrPerDegC ?: 0.0
        assertTrue(abs(b) < 0.1, "spurious heat effect from indoor rides: ${heat(r)} (truth 0 bpm/°C)")
    }

    /** With a real heat effect of 0.5 bpm/°C, indoor rides at +8 bpm must not bias the estimate by more than 20 %. */
    @Test fun indoorTrainerRidesDoNotBiasARealHeatEffect() {
        val r = analyze(ScaleRider.Config(heatBpmPerDegC = 0.5, indoorHrOffset = 8.0))
        println("indoor +8 bpm, heat 0.5: ${heat(r)}")
        val b = r.temperature.hrPerDegC ?: 0.0
        assertTrue(abs(b - 0.5) < 0.1, "heat effect biased by indoor rides: ${heat(r)} (truth 0.5 bpm/°C)")
    }

    private fun winterVsSummerEfPct(rep: FitnessReport): Double {
        fun med(months: Set<Int>) = Stats.median(rep.efficiency.filter { LocalDate.ofEpochDay(it.epochDay).monthValue in months }.map { it.value })
        return (med(setOf(12, 1, 2)) / med(setOf(6, 7, 8)) - 1) * 100
    }

    /**
     * BUG: constant fitness, no heat effect, +8 bpm on the trainer. The report's EF trend (Monthly trends, and the
     * rolling EF the app charts) mixes trainer and road rides, so every winter shows as a ~4-5 % loss of aerobic
     * efficiency that isn't there. Expected: indoor rides excluded from (or adjusted in) the EF trend.
     */
    @Test fun indoorWinterDoesNotShowAsAnAerobicEfficiencyLoss() {
        val r = analyze(ScaleRider.Config(constantFitness = true, heatBpmPerDegC = 0.0, indoorHrOffset = 8.0))
        val ctrl = analyze(ScaleRider.Config(constantFitness = true, heatBpmPerDegC = 0.0, indoorHrOffset = 0.0))
        val dip = winterVsSummerEfPct(r) - winterVsSummerEfPct(ctrl)
        val msg = "winter-vs-summer EF: indoor rider ${"%+.1f".format(winterVsSummerEfPct(r))}%, same rider without the trainer offset " +
            "${"%+.1f".format(winterVsSummerEfPct(ctrl))}% -> trainer-induced shift ${"%+.1f".format(dip)}%"
        println(msg)
        assertTrue(abs(dip) < 1.5, msg)
    }

    /**
     * BUG: a rider whose fitness never changes (constant FTP and HR-power relation, no heat effect, no indoor offset)
     * still gets an "Aerobic efficiency: 4-week blocks with more X were followed by ..." headline. EF = NP / HR is
     * not intensity-neutral (HR has a resting offset, so EF rises with NP, and drift lowers it on long rides), so the
     * 28-day EF median moves with the mix of steady rides in the window, and that mix is what the blocks differ in.
     */
    @Test fun constantFitnessRiderGetsNoAerobicEfficiencyFinding() {
        val ctrl = analyze(ScaleRider.Config(constantFitness = true, heatBpmPerDegC = 0.0, indoorHrOffset = 0.0))
        val efHeadlines = ctrl.insights.headlines.filter { it.startsWith("Aerobic efficiency") && "were followed by" in it }
        val byType = ctrl.rides.filter { it.efficiencyFactor != null && (it.intensityFactor ?: 0.0) in 0.55..0.85 }
            .groupBy { it.sessionType.label }.mapValues { (_, v) -> "%.2f".format(Stats.median(v.map { it.efficiencyFactor!! })) }
        println("constant fitness: EF headlines=$efHeadlines; median EF by session type=$byType")
        assertTrue(efHeadlines.isEmpty(), "constant-fitness rider gets aerobic-efficiency findings: $efHeadlines (median EF by type $byType)")
    }

    /**
     * A new power meter that reads 5 % high from mid-2023. There's no guard (the files carry the meter's serial
     * number in device_info, which isn't read), but at minimum nothing may crash or go NaN; record what the user sees.
     */
    @Test fun powerMeterChangeMidSeason() {
        val change = LocalDate.of(2023, 6, 1)
        val base = analyze(ScaleRider.Config())
        val r = analyze(ScaleRider.Config(powerMeterScale = 1.05, powerMeterChangeDay = change))
        Fab.assertNoSpecialFloats(r, "power meter change")
        val txt = TextReport.render(r)
        assertFalse(txt.contains("NaN"))
        fun efAround(rep: FitnessReport, from: Long, to: Long) = Stats.median(rep.efficiency.filter { it.epochDay in from until to }.map { it.value })
        val d = change.toEpochDay()
        val jumpEf = efAround(r, d, d + 60) / efAround(r, d - 60, d) - 1
        val jumpEfBase = efAround(base, d, d + 60) / efAround(base, d - 60, d) - 1
        println("power meter +5%%: EF 60-day median step %.1f%% (no-change baseline %.1f%%), final FTP %.0f vs %.0f".format(
            jumpEf * 100, jumpEfBase * 100, r.current.ftp, base.current.ftp))
    }
}
