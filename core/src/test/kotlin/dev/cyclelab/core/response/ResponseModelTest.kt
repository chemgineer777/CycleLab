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

    /**
     * A rider's season. Every 2-3 weeks the emphasis changes at random; fitness builds from each
     * kind of training with gain [gain] per h/week (τ = 30 days, no cut-off) and drifts at random.
     * Rides then measure fitness through efficiency, HR at a fixed power and decoupling, each also
     * pushed around by temperature, indoor riding, intensity and fatigue.
     */
    private fun season(
        seed: Int,
        gain: Map<TrainingType, Double>,
        weeks: Int = 78,
        drift: Double = 0.04,
        /** When true, VO2max blocks happen in summer (hot days, which lower efficiency). */
        vo2InSummer: Boolean = false,
    ): List<ResponseRide> {
        val rnd = Random(seed)
        fun gauss() = sqrt(-2 * kotlin.math.ln(rnd.nextDouble().coerceAtLeast(1e-12))) * kotlin.math.cos(2 * PI * rnd.nextDouble())
        val days = weeks * 7
        val hoursByDay = Array(TrainingType.entries.size) { DoubleArray(days) }
        val tssByDay = DoubleArray(days)
        val plan = ArrayList<Pair<Int, ResponseRide>>()
        var w = 0
        while (w < weeks) {
            val len = 2 + rnd.nextInt(2)
            val summer = { d: Int -> sin(2 * PI * (d - 100) / 365.0) > 0.3 }
            val focus = if (vo2InSummer) (if (summer(w * 7)) VO2MAX else listOf(ENDURANCE, TEMPO_SWEET_SPOT, THRESHOLD)[rnd.nextInt(3)])
            else listOf(ENDURANCE, TEMPO_SWEET_SPOT, THRESHOLD, VO2MAX)[rnd.nextInt(4)]
            val volume = 0.6 + rnd.nextDouble() * 0.8
            for (ww in w until minOf(weeks, w + len)) {
                for (dow in listOf(1, 2, 4, 5, 6)) {
                    if (rnd.nextDouble() < 0.15) continue
                    val d = ww * 7 + dow
                    val type = when (dow) {
                        2, 4 -> if (rnd.nextDouble() < 0.8) focus else ENDURANCE
                        else -> ENDURANCE
                    }
                    val hours = when (type) {
                        ENDURANCE -> (if (dow == 6) 2.5 else 1.3) * volume
                        TEMPO_SWEET_SPOT -> 1.3 * volume
                        THRESHOLD -> 1.2 * volume
                        else -> 1.1 * volume
                    }
                    val iF = when (type) { ENDURANCE -> 0.65; TEMPO_SWEET_SPOT -> 0.82; THRESHOLD -> 0.88; else -> 0.9 } + 0.03 * gauss()
                    val tss = hours * iF * iF * 100
                    hoursByDay[type.ordinal][d] += hours
                    tssByDay[d] += tss
                    val temp = 12 + 10 * sin(2 * PI * (d - 100) / 365.0) + 3 * gauss()
                    val indoor = temp < 6 && rnd.nextDouble() < 0.6
                    plan += d to ResponseRide(d.toLong(), type, hours, tss, indoor, iF, if (indoor) 19.0 else temp, 5 + 5 * rnd.nextDouble())
                }
            }
            w += len
        }
        // True fitness on each day (score units ~ SD of ride noise).
        val fitness = DoubleArray(days)
        var rw = 0.0
        for (d in 0 until days) {
            var f = 0.0
            for (t in TrainingType.entries) {
                val g = gain[t] ?: continue
                var s = 0.0
                for (k in 1..120) if (d - k >= 0) s += hoursByDay[t.ordinal][d - k] * exp(-k / 30.0)
                f += g * s / 4.3 // ≈ h/week equivalent
            }
            rw += drift * gauss()
            fitness[d] = f + rw
        }
        return plan.map { (d, r) ->
            var fat = 0.0
            for (k in 1..7) if (d - k >= 0) fat += tssByDay[d - k] * exp(-k / 7.0)
            val fatigue = fat / 300.0 // ~ -0.3 score at a heavy week
            val heat = if (r.indoor) 0.0 else r.tempC!! - 15
            val form = fitness[d] - 0.3 * fatigue
            val steady = r.type == ENDURANCE
            r.copy(
                efficiency = if (steady) 1.60 + 0.04 * form - 0.006 * heat + (if (r.indoor) -0.05 else 0.0) + 0.3 * (r.intensityFactor!! - 0.7) + 0.04 * gauss() else null,
                hrAtRefPower = if (rnd.nextDouble() < 0.7) 135 - 2.5 * form + 0.35 * heat + (if (r.indoor) 3.0 else 0.0) + 2.5 * gauss() else null,
                decouplingPct = if (steady && r.hours >= 1.0) 5 - 1.0 * form + 0.15 * heat + 0.8 * (r.hours - 1.5) + 2.0 * gauss() else null,
            )
        }
    }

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
            val r = assertNotNull(ResponseModel.analyze(season(s, truth, weeks = 156, drift = 0.02)))
            show(r, "vo2 seed $s")
            if (r.responses.first().type == VO2MAX) first++
            val vo2 = r.responses.first { it.type == VO2MAX }
            if (vo2.evidence != Evidence.UNCLEAR) detected++
            // The effect on each measure has the right sign: more efficiency, lower HR, less drift.
            assertTrue(vo2.perOutcome.getValue(Outcome.EFFICIENCY) > 0, "$vo2")
            assertTrue(vo2.perOutcome.getValue(Outcome.HR_AT_POWER) < 0, "$vo2")
            assertTrue(vo2.perOutcome.getValue(Outcome.DECOUPLING) < 0, "$vo2")
            val tempo = r.responses.first { it.type == TEMPO_SWEET_SPOT }
            assertTrue(tempo.evidence == Evidence.UNCLEAR || tempo.scorePerHourWeek < 0, "tempo has no true effect: $tempo")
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
            val r = ResponseModel.analyze(season(100 + s, truth)) ?: continue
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
            val r = ResponseModel.analyze(season(500 + s, emptyMap(), weeks = weeks, drift = 0.06)) ?: continue
            val found = r.responses.filter { it.evidence != Evidence.UNCLEAR }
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
        val r = assertNotNull(ResponseModel.analyze(season(7, truth, vo2InSummer = true)))
        show(r, "heat")
        val vo2 = r.responses.first { it.type == VO2MAX }
        assertTrue(vo2.scorePerHourWeek > 0, "VO2max should still read as positive after heat adjustment: $vo2")
    }

    @Test fun tooLittleHistory_givesNoReport() {
        val r = season(3, mapOf(VO2MAX to 0.2), weeks = 15)
        assertNull(ResponseModel.analyze(r))
    }

    /** Six years of riding (~1,500 rides) must stay quick enough to run on every app launch. */
    @Test fun sixYears_isFast() {
        val rides = season(11, mapOf(VO2MAX to 0.4), weeks = 312)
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
        val r = assertNotNull(ResponseModel.analyze(season(21, mapOf(VO2MAX to 0.3))))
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
        val rides = season(1, truth, weeks = 156, drift = 0.02).map {
            if (it.type == ENDURANCE && rnd.nextDouble() < 0.5) it.copy(type = null, efficiency = null, hrAtRefPower = null, decouplingPct = null) else it
        }
        val r = assertNotNull(ResponseModel.analyze(rides))
        show(r, "no-power share")
        assertEquals(VO2MAX, r.responses.first().type)
    }

    @Test fun deterministic() {
        val rides = season(9, mapOf(THRESHOLD to 0.2))
        assertEquals(ResponseModel.analyze(rides), ResponseModel.analyze(rides))
    }
}
