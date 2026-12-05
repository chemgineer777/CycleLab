package dev.cyclelab.core.response

import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.metrics.TrainingType
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * False-alarm rate of the training-response model over 100 simulated riders per scenario (blind
 * review, 2026-12-05: 6-12 seasons can't tell a 5% false-alarm rate from a 30% one). Training does
 * nothing in any of these riders; every graded finding is a false alarm.
 *
 * Run with the app's recency weighting ([ResponseModel.DEFAULT_HALF_LIFE_DAYS]). Results when written
 * (100 seasons each; 95% Wilson interval):
 * - drifting form, random training: 5% of seasons grade some type (2-11%), 5% grade a contrast
 *   between intensity types (2-11%); 18% show an early sign or better for some type (12-27%);
 * - training by feel (intervals when form is up, easy or nothing when it's down or ill): 14% grade
 *   some type (9-22%) - choosing training by form biases single-type effects, which no adjustment
 *   here removes - but only 7% grade an intensity contrast (3-14%), because feeling good leads to
 *   intervals of any kind. That's why the coach acts on intensity contrasts only. 42% show an early
 *   sign (33-52%): early signs are labelled as not clear of chance and never acted on.
 * With the app's dose, time in each power zone weighted by intensity ([ZoneDose], `withZoneTime`):
 * drifting form 6% types (3-12%), 2% intensity contrasts (1-7%), 21% early signs;
 * training by feel 11% types (6-19%), 1% intensity contrasts (0-5%), 33% early signs.
 * Before the placebo rotated fatigue and volume with the training calendar and "possible" needed
 * p ≤ 0.05, the same scenarios gave 11-17% and 22-30% for single types.
 */
class ResponseCalibrationTest {
    private val intensity = setOf(TrainingType.TEMPO_SWEET_SPOT, TrainingType.THRESHOLD, TrainingType.VO2MAX)

    private class Rate(val seasons: Int, val types: Int, val intensityContrasts: Int, val earlySigns: Int) {
        fun pct(k: Int) = 100.0 * k / seasons
        /** 95% Wilson interval, in %. */
        fun ci(k: Int): String {
            val n = seasons.toDouble(); val p = k / n; val z = 1.96
            val c = (p + z * z / (2 * n)) / (1 + z * z / n)
            val h = z * sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / (1 + z * z / n)
            return "%.0f-%.0f%%".format(100 * (c - h), 100 * (c + h))
        }
        override fun toString() = "$seasons seasons: type graded in $types (${ci(types)}), intensity contrast graded in $intensityContrasts (${ci(intensityContrasts)}), " +
            "an early sign (or better) for some type in $earlySigns (${ci(earlySigns)})"
    }

    private fun rate(seasons: List<() -> List<ResponseRide>>, strict: Boolean = true): Rate {
        var n = 0; var types = 0; var pairs = 0; var lean = 0
        for (s in seasons) {
            val r = ResponseModel.analyze(s(), halfLifeDays = ResponseModel.DEFAULT_HALF_LIFE_DAYS, strict = strict) ?: continue
            n++
            if (r.responses.any { it.evidence != Evidence.UNCLEAR }) lean++
            if (r.responses.any { it.evidence.graded }) types++
            if (r.contrasts.any { it.evidence.graded && it.better in intensity && it.worse in intensity }) pairs++
        }
        return Rate(n, types, pairs, lean)
    }

    /** Form drifts at random, the training mix changes at random: ≤10% false alarms of either kind. */
    @Test fun driftingForm_falseAlarmsAtMostTenPercent() {
        val r = rate((1..50).map { s -> { ResponseSim.season(1000 + s, emptyMap(), weeks = 78, drift = 0.06) } } +
            (1..50).map { s -> { ResponseSim.season(2000 + s, emptyMap(), weeks = 156, drift = 0.06) } })
        println("drifting form: $r")
        assertTrue(r.seasons >= 95, "$r")
        assertTrue(r.pct(r.types) <= 10.0, "single-type false alarms: $r")
        assertTrue(r.pct(r.intensityContrasts) <= 10.0, "intensity-contrast false alarms: $r")
    }

    /**
     * The rider trains by feel and gets ill now and then. The coach's evidence (intensity contrasts)
     * must stay ≤10%; single-type grades are biased by this and are held to ≤20% (shown in the report
     * with the caveat that they're associations, never used by the coach).
     */
    @Test fun trainingByFeel_coachEvidenceAtMostTenPercent() {
        val r = rate((1..50).map { s -> { ResponseSim.byFeel(3000 + s, weeks = 104) } } +
            (1..50).map { s -> { ResponseSim.byFeel(4000 + s, weeks = 156) } })
        println("training by feel: $r")
        assertTrue(r.seasons >= 95, "$r")
        assertTrue(r.pct(r.intensityContrasts) <= 10.0, "intensity-contrast false alarms: $r")
        assertTrue(r.pct(r.types) <= 20.0, "single-type false alarms: $r")
    }

    /** The app's dose (weighted zone time, [ZoneDose]) under drifting form: same limits. */
    @Test fun zoneTime_driftingForm_falseAlarmsAtMostTenPercent() {
        val r = rate((1..50).map { s -> { ResponseSim.withZoneTime(ResponseSim.season(1000 + s, emptyMap(), weeks = 78, drift = 0.06), s) } } +
            (1..50).map { s -> { ResponseSim.withZoneTime(ResponseSim.season(2000 + s, emptyMap(), weeks = 156, drift = 0.06), s) } })
        println("zone time, drifting form: $r")
        assertTrue(r.seasons >= 95, "$r")
        assertTrue(r.pct(r.types) <= 10.0, "single-type false alarms: $r")
        assertTrue(r.pct(r.intensityContrasts) <= 10.0, "intensity-contrast false alarms: $r")
    }

    /** The app's dose for a rider who trains by feel: same limits as session labels. */
    @Test fun zoneTime_trainingByFeel_coachEvidenceAtMostTenPercent() {
        val r = rate((1..50).map { s -> { ResponseSim.withZoneTime(ResponseSim.byFeel(3000 + s, weeks = 104), s) } } +
            (1..50).map { s -> { ResponseSim.withZoneTime(ResponseSim.byFeel(4000 + s, weeks = 156), s) } })
        println("zone time, training by feel: $r")
        assertTrue(r.seasons >= 95, "$r")
        assertTrue(r.pct(r.intensityContrasts) <= 10.0, "intensity-contrast false alarms: $r")
        assertTrue(r.pct(r.types) <= 20.0, "single-type false alarms: $r")
    }

    /** Weighted zone time, drifting form, and half the time on a second bike that reads 6% low. */
    @Test fun secondBike_driftingForm_falseAlarmsAtMostTenPercent() {
        val r = rate((1..50).map { s -> { ResponseSim.withSecondBike(ResponseSim.withZoneTime(ResponseSim.season(1000 + s, emptyMap(), weeks = 78, drift = 0.06), s), s) } } +
            (1..50).map { s -> { ResponseSim.withSecondBike(ResponseSim.withZoneTime(ResponseSim.season(2000 + s, emptyMap(), weeks = 156, drift = 0.06), s), s) } })
        println("second bike, drifting form: $r")
        assertTrue(r.seasons >= 95, "$r")
        assertTrue(r.pct(r.types) <= 10.0, "single-type false alarms: $r")
        assertTrue(r.pct(r.intensityContrasts) <= 10.0, "intensity-contrast false alarms: $r")
    }

    /** Weighted zone time, training by feel, and a second bike that reads 6% low. */
    @Test fun secondBike_trainingByFeel_coachEvidenceAtMostTenPercent() {
        val r = rate((1..50).map { s -> { ResponseSim.withSecondBike(ResponseSim.withZoneTime(ResponseSim.byFeel(3000 + s, weeks = 104), s), s) } } +
            (1..50).map { s -> { ResponseSim.withSecondBike(ResponseSim.withZoneTime(ResponseSim.byFeel(4000 + s, weeks = 156), s), s) } })
        println("second bike, training by feel: $r")
        assertTrue(r.seasons >= 95, "$r")
        assertTrue(r.pct(r.intensityContrasts) <= 10.0, "intensity-contrast false alarms: $r")
        assertTrue(r.pct(r.types) <= 20.0, "single-type false alarms: $r")
    }

    /**
     * The looser tests (report comparison mode, owner's request 2026-12-05) on the same null riders:
     * they're expected to raise far more false alarms, which is the point of showing both.
     */
    @Test fun looseTests_raiseMoreFalseAlarms() {
        val drift = rate((1..50).map { s -> { ResponseSim.withSecondBike(ResponseSim.withZoneTime(ResponseSim.season(1000 + s, emptyMap(), weeks = 78, drift = 0.06), s), s) } } +
            (1..50).map { s -> { ResponseSim.withSecondBike(ResponseSim.withZoneTime(ResponseSim.season(2000 + s, emptyMap(), weeks = 156, drift = 0.06), s), s) } }, strict = false)
        val feel = rate((1..50).map { s -> { ResponseSim.withSecondBike(ResponseSim.withZoneTime(ResponseSim.byFeel(3000 + s, weeks = 104), s), s) } } +
            (1..50).map { s -> { ResponseSim.withSecondBike(ResponseSim.withZoneTime(ResponseSim.byFeel(4000 + s, weeks = 156), s), s) } }, strict = false)
        println("loose, drifting form: $drift")
        println("loose, training by feel: $feel")
        assertTrue(drift.pct(drift.types) > 10.0 || feel.pct(feel.types) > 20.0, "looser tests should flag more null seasons: $drift / $feel")
    }
}
