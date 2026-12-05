package dev.cyclelab.core.response

import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.metrics.TrainingType.ENDURANCE
import dev.cyclelab.core.metrics.TrainingType.TEMPO_SWEET_SPOT
import dev.cyclelab.core.metrics.TrainingType.THRESHOLD
import dev.cyclelab.core.metrics.TrainingType.VO2MAX
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The training-response model on simulated riders whose true response to each kind of training is
 * known. The simulator deliberately differs from the model (longer fitness memory, a slow random
 * drift in form, seasonal heat, indoor winters) so the tests check the method, not a copy of it.
 */
class ResponseModelTest {

    private fun show(r: ResponseModelReport, name: String = "") {
        println("$name validation: ${r.validation} skill=${r.validation?.skill}")
        for (t in r.responses) println("  ${t.type}: ${"%.3f".format(t.scorePerHourWeek)} ±${"%.3f".format(t.scoreStdErr)} [${"%.3f".format(t.scoreLow80)}, ${"%.3f".format(t.scoreHigh80)}] EF ${t.efficiencyPctPerHourWeek?.let { "%.2f".format(it) }}%/h·wk ${t.evidence} contrib12w=${"%.2f".format(t.contribution12w)}")
        println("  fatigue per 100 TSS/wk: ${r.fatiguePer100Tss}; notes: ${r.notes}")
    }

    /**
     * VO2max work helps most, threshold half as much, tempo not at all. With three years of history
     * the model should rank VO2max first, grade it, and never grade tempo as helping. (With one year
     * it usually ranks VO2max first but can't yet grade it: see the PR notes for the learning curve.)
     */
    @Test fun vo2Responder_isRankedFirstAndDetected_withThreeYears() {
        val truth = mapOf(VO2MAX to 0.6, THRESHOLD to 0.3, TEMPO_SWEET_SPOT to 0.0, ENDURANCE to 0.1)
        var first = 0; var detected = 0
        for (s in 1..4) {
            val r = assertNotNull(ResponseModel.analyze(ResponseSim.season(s, truth, weeks = 156, drift = 0.02)))
            show(r, "vo2 seed $s")
            if (r.responses.first().type == VO2MAX) first++
            val vo2 = r.responses.first { it.type == VO2MAX }
            if (vo2.evidence.graded) detected++
            // The effect on each measure has the right sign: more efficiency, lower HR, less drift.
            assertTrue(vo2.perOutcome.getValue(Outcome.EFFICIENCY) > 0, "$vo2")
            assertTrue(vo2.perOutcome.getValue(Outcome.HR_AT_POWER) < 0, "$vo2")
            assertTrue(vo2.perOutcome.getValue(Outcome.DECOUPLING) < 0, "$vo2")
            val tempo = r.responses.first { it.type == TEMPO_SWEET_SPOT }
            assertTrue(!tempo.evidence.graded || tempo.scorePerHourWeek < 0, "tempo has no true effect: $tempo")
            assertTrue((r.validation?.folds ?: 0) >= 3)
        }
        assertEquals(4, first, "VO2max should be ranked first every time")
        assertTrue(detected >= 3, "VO2max should be graded in most seasons: $detected of 4")
    }

    @Test fun ordering_isRecoveredAcrossSeeds() {
        val truth = mapOf(THRESHOLD to 0.6, VO2MAX to 0.0, TEMPO_SWEET_SPOT to 0.2, ENDURANCE to 0.1)
        var right = 0
        val seeds = 1..6
        for (s in seeds) {
            val r = ResponseModel.analyze(ResponseSim.season(100 + s, truth)) ?: continue
            if (r.responses.first().type == THRESHOLD) right++ else show(r, "ordering $s")
        }
        assertTrue(right >= 5, "threshold should come first in most seasons: $right of ${seeds.count()}")
    }

    /**
     * No kind of training does anything; form only drifts at random. The model should rarely claim
     * any effect (the "what worked" standard: at most 1 season in 6).
     */
    @Test fun nullSeasons_rarelyProduceFindings() {
        // Half 18-month, half 3-year histories; form drifts at random and training does nothing.
        val seasons = (1..6).map { 78 to it } + (1..6).map { 156 to it }
        var claims = 0
        for ((weeks, s) in seasons) {
            val r = ResponseModel.analyze(ResponseSim.season(500 + s, emptyMap(), weeks = weeks, drift = 0.06)) ?: continue
            val found = r.responses.filter { it.evidence.graded }
            if (found.isNotEmpty()) { claims++; show(r, "null $weeks w seed $s false finding") }
        }
        assertTrue(claims <= 2, "random seasons produced findings in $claims of ${seasons.size}")
    }

    /**
     * VO2max blocks always fall in summer, and heat lowers efficiency. Without adjusting for
     * temperature VO2max would look harmful; VO2max here truly helps.
     */
    @Test fun heatConfounding_doesNotHideTheEffect() {
        val truth = mapOf(VO2MAX to 0.5, ENDURANCE to 0.1)
        val r = assertNotNull(ResponseModel.analyze(ResponseSim.season(7, truth, vo2InSummer = true)))
        show(r, "heat")
        val vo2 = r.responses.first { it.type == VO2MAX }
        assertTrue(vo2.scorePerHourWeek > 0, "VO2max should still read as positive after heat adjustment: $vo2")
    }

    @Test fun tooLittleHistory_givesNoReport() {
        val r = ResponseSim.season(3, mapOf(VO2MAX to 0.2), weeks = 15)
        assertNull(ResponseModel.analyze(r))
    }

    /** Six years of riding (~1,500 rides) must stay quick enough to run on every app launch. */
    @Test fun sixYears_isFast() {
        val rides = ResponseSim.season(11, mapOf(VO2MAX to 0.4), weeks = 312)
        assertNotNull(ResponseModel.analyze(rides)) // warm-up
        val ms = (1..3).minOf { val t0 = kotlin.time.TimeSource.Monotonic.markNow(); ResponseModel.analyze(rides); t0.elapsedNow().inWholeMilliseconds }
        println("ResponseModel on ${rides.size} rides: $ms ms")
        assertTrue(ms < 1500, "took $ms ms")
    }

    /**
     * Each ride's score is centred per measure. Before, a ride's score jumped by several SDs with
     * which measures it happened to have (only HR at power vs all of them), so the score history
     * and the 12-week change read as nonsense.
     */
    @Test fun scores_areCentredWhicheverMeasuresARideHas() {
        val r = assertNotNull(ResponseModel.analyze(ResponseSim.season(21, mapOf(VO2MAX to 0.3))))
        val all = r.scoreByDay.map { it.second }
        assertTrue(kotlin.math.abs(all.average()) < 0.3, "mean ${all.average()}")
        val sd = sqrt(all.sumOf { (it - all.average()) * (it - all.average()) } / all.size)
        assertTrue(sd in 0.3..2.0, "sd $sd")
    }

    /**
     * Rides without power (commutes, mountain biking) have no type. They're held fixed as their own
     * column, so the model still runs and still finds what works when a third of riding has no power.
     */
    @Test fun ridingWithoutPower_isHeldFixed() {
        val truth = mapOf(VO2MAX to 0.6, THRESHOLD to 0.3, ENDURANCE to 0.1)
        val rnd = Random(3)
        val rides = ResponseSim.season(1, truth, weeks = 156, drift = 0.02).map {
            if (it.type == ENDURANCE && rnd.nextDouble() < 0.5) it.copy(type = null, efficiency = null, hrAtRefPower = null, decouplingPct = null) else it
        }
        val r = assertNotNull(ResponseModel.analyze(rides))
        show(r, "no-power share")
        assertEquals(VO2MAX, r.responses.first().type)
    }

    /** The last-12-months look is a second look at the same data: early signs at most, and only with 2+ years. */
    @Test fun recentLook_isCappedAtEarlySigns() {
        val truth = mapOf(VO2MAX to 0.6, THRESHOLD to 0.3, ENDURANCE to 0.1)
        val r = assertNotNull(ResponseModel.recentLook(ResponseSim.season(2, truth, weeks = 156, drift = 0.02)))
        assertTrue(r.responses.none { it.evidence.graded } && r.contrasts.none { it.evidence.graded }, "${r.responses}")
        assertTrue(r.rides < 400, "only the last year: ${r.rides}")
        assertNull(ResponseModel.recentLook(ResponseSim.season(2, truth, weeks = 90)))
    }

    @Test fun deterministic() {
        val rides = ResponseSim.season(9, mapOf(THRESHOLD to 0.2))
        assertEquals(ResponseModel.analyze(rides), ResponseModel.analyze(rides))
    }
}
