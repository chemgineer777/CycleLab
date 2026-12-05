package dev.cyclelab.core.response

import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.metrics.TrainingType
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * One ride as the training-response model sees it: what was ridden (the training input), the
 * conditions it was ridden in (confounders), and how well the body performed on it (outcomes).
 * Plain values only, so the model is portable and testable without FIT files.
 */
@Serializable
data class ResponseRide(
    val day: Long,
    /** Kind of training this ride was; null when it can't be classified (no power). */
    val type: TrainingType?,
    val hours: Double,
    val tss: Double,
    // ---- Conditions (confounders) ----
    val indoor: Boolean = false,
    val intensityFactor: Double? = null,
    val tempC: Double? = null,
    /** Climbing, metres per km. */
    val climbMPerKm: Double? = null,
    // ---- Performance outcomes (null when this ride can't measure it) ----
    /** Efficiency factor on a steady aerobic ride (NP / HR). Higher is better. */
    val efficiency: Double? = null,
    /** Heart rate at the fixed reference power. Lower is better. */
    val hrAtRefPower: Double? = null,
    /** Pw:HR decoupling (%) on a long steady ride. Lower is better. */
    val decouplingPct: Double? = null,
    /** Watts lost per hour at constant HR (durability, "power for longer"). Lower is better. */
    val powerFadeWPerH: Double? = null,
    /**
     * Real hours in each power zone ([ZoneDose]); when set, this (weighted by [ZoneDose.WEIGHT]) is the
     * training dose instead of the whole ride under [type].
     */
    val zoneHours: Map<TrainingType, Double>? = null,
    /** Power at the rider's reference heart rate on this ride, W ([dev.cyclelab.core.fitness.PowerAtHr]). Higher is better. */
    val powerAtHr: Double? = null,
    /** On a ride without power: average speed per heartbeat, km/h per 100 bpm. Higher is better. */
    val speedPerHr: Double? = null,
    /**
     * What the ride was measured with: the power meter on rides with power, the kind of ride (Garmin
     * sub-sport) on rides without. Each setup gets its own baseline in every measure, so a meter that
     * reads differently, or a bike that fits differently, isn't mistaken for a change in fitness.
     */
    val setup: String? = null,
) {
    /** The training dose, in aerobic-equivalent hours per slot; null for rides without power. */
    fun dose(): Map<TrainingType, Double>? =
        zoneHours?.mapValues { (t, h) -> h * (ZoneDose.WEIGHT[t] ?: 1.0) } ?: type?.let { mapOf(it to hours) }

    /** Real hours per slot (zone time, or the whole ride under its type). */
    fun realHours(): Map<TrainingType, Double>? = zoneHours ?: type?.let { mapOf(it to hours) }
}

/** The four ways a ride shows fitness. Each is standardised so they can be averaged into one score. */
@Serializable
enum class Outcome(val label: String, val unit: String, val higherIsBetter: Boolean) {
    EFFICIENCY("Efficiency (power per heartbeat)", "W/bpm", true),
    HR_AT_POWER("Heart rate at reference power", "bpm", false),
    DECOUPLING("Aerobic drift (decoupling)", "%", false),
    POWER_FADE("Power fade on long rides", "W/h", false),
    POWER_AT_HR("Power at a fixed heart rate", "W", true),
    SPEED_PER_HR("Speed per heartbeat (rides without power)", "km/h per 100 bpm", true),
}

/** How one setup (power meter or kind of ride) reads against the most-used one, on one measure. */
@Serializable
data class SetupOffset(
    val outcome: Outcome,
    val setup: String,
    /** The most-used setup for this measure, which the offset is relative to. */
    val reference: String,
    /** Rides on this setup that measure it. */
    val rides: Int,
    /** This setup's value minus the reference's, for the same fitness and conditions, in the measure's units. */
    val offset: Double,
    /** [offset] as a percentage of the measure's typical value. */
    val offsetPct: Double?,
)

/** Effect of one extra hour per week of a kind of training, sustained for ~6 weeks. */
@Serializable
data class TypeResponse(
    val type: TrainingType,
    /** Your average real hours per week of this training (time in the zone when the dose is [ZoneDose]). */
    val meanHoursPerWeek: Double,
    /**
     * Change in the composite performance score (in SDs of ride-to-ride variation) per extra h/week of
     * dose. With [ZoneDose] the unit is an aerobic-equivalent hour (one hour aerobic, 15 min sweet spot,
     * 7.5 min threshold, 5 min VO2max, 4 min anaerobic), so contrasts compare kinds for the same load.
     */
    val scorePerHourWeek: Double,
    /**
     * Standard error of [scorePerHourWeek]: the larger of a block bootstrap (8-week blocks) and the
     * spread of effects when the training calendar is shifted against the rides (placebo).
     */
    val scoreStdErr: Double,
    /** 80% interval of [scorePerHourWeek]. */
    val scoreLow80: Double,
    val scoreHigh80: Double,
    /** The same effect on each measure, in its own units (e.g. -1.2 bpm). */
    val perOutcome: Map<Outcome, Double>,
    /** Efficiency change (%) per extra h/week: the headline unit people understand. */
    val efficiencyPctPerHourWeek: Double?,
    /** How much this training moved your score over the last 12 weeks (its share of the change). */
    val contribution12w: Double,
    val evidence: Evidence,
)

/**
 * One kind of training against another, hour for hour: the difference in their effects on the
 * composite score, with the same uncertainty and grading as a single effect (bootstrap and placebo
 * spread of the *difference*, family-wise placebo p across every pair). "Most efficient" is a claim
 * about a contrast, so this is what the coach acts on.
 */
@Serializable
data class TypeContrast(
    val better: TrainingType,
    val worse: TrainingType,
    /** Score gained per h/week moved from [worse] to [better] (≥ 0). */
    val scorePerHourWeek: Double,
    val scoreStdErr: Double,
    /** Family-wise placebo p: how often a shifted calendar gives any pair a difference this far out. */
    val placeboP: Double,
    val evidence: Evidence,
)

@Serializable
data class ResponseValidation(
    /** Forward-chained folds: train on everything before, predict the next 4 weeks. */
    val folds: Int,
    val testRides: Int,
    /** Mean squared error of the model on unseen weeks vs "same as your last 4 weeks". */
    val modelMse: Double,
    val baselineMse: Double,
) {
    /** 1 - modelMse / baselineMse: > 0 means the model predicts unseen weeks better than the baseline. */
    val skill: Double get() = if (baselineMse > 0) 1 - modelMse / baselineMse else 0.0
}

@Serializable
data class ResponseModelReport(
    val rides: Int,
    val outcomeRides: Map<Outcome, Int>,
    /** Composite performance score per ride, adjusted for conditions (for charts). */
    val scoreByDay: List<Pair<Long, Double>>,
    val responses: List<TypeResponse>,
    /** Score change per 100 TSS/week of recent load (fatigue going in; usually negative). */
    val fatiguePer100Tss: Double?,
    val validation: ResponseValidation?,
    /** Change in the modelled score over the last 12 weeks, and how much the model attributes to training. */
    val scoreChange12w: Double?,
    val notes: List<String>,
    /** Every pair of kinds of training, hour for hour (see [TypeContrast]). */
    val contrasts: List<TypeContrast> = emptyList(),
    /** Each power meter or kind of ride against the most-used one (its own baseline in the model). */
    val setupOffsets: List<SetupOffset> = emptyList(),
) {
    /** Effects are only worth showing when the model beat the baseline on weeks it hadn't seen. */
    val trustworthy: Boolean get() = (validation?.skill ?: 0.0) > 0.0 && (validation?.folds ?: 0) >= 3
}

/**
 * Prior knowledge for the per-type effects (in score per h/week), so a population model can later
 * be pooled in: a rider with little data then starts from what works for riders in general.
 * The default is "no effect, ±0.3", i.e. plain ridge regression.
 */
@Serializable
data class ResponsePrior(val mean: Map<TrainingType, Double> = emptyMap(), val sd: Double = 0.3)

/**
 * Per-rider training-response model: which mix of training over the previous six weeks comes
 * before better rides.
 *
 * Each ride gives up to four measures of how well you're going (efficiency, HR at a fixed power,
 * aerobic drift, power fade). For each measure a Bayesian linear regression (Gaussian prior = ridge)
 * explains it with
 *  - the training you did, per kind, as hours/week weighted toward the last 6 weeks (impulse
 *    response: a session's benefit builds and fades, τ = 21 days, window 42 days, the day itself excluded);
 *  - fatigue going in (exponentially weighted TSS over the past week);
 *  - older volume (weeks 7-17), so long-ago training isn't credited to the recent mix;
 *  - the ride's conditions: indoor, intensity, temperature, duration and climbing.
 * The per-type effects of all measures are standardised and averaged into one composite effect.
 *
 * Dose = whole rides by their session type. Tried and rejected on the owner's data (Dec 2026): time
 * in zone, optionally with HR zones and scaled to fitness (unseen-week skill +3.8% / -1.2% vs +6.1%);
 * and only the minutes inside sustained (≥2 min) efforts on power rides, the rest of the ride counted
 * as endurance (skill +1.7% vs +6.0%; with 100 simulated riders who train by feel it graded an
 * intensity contrast in 11% vs 6%).
 *
 * Trust comes from two checks, not from the fit: uncertainty by a block bootstrap (4-week blocks,
 * because neighbouring weeks are strongly linked) and forward-chained validation (train on the
 * past, predict the next 4 weeks; must beat "same as your last 4 weeks"). Only then are effects
 * graded, and observational caveats still apply.
 */
object ResponseModel {

    const val WINDOW_DAYS = 42
    const val TAU_DAYS = 21.0
    private const val OLD_FROM = 43
    private const val OLD_TO = 120
    /** The "earlier level" of each measure is its average over these days before the ride. */
    private const val LEVEL_FROM = 43
    private const val LEVEL_TO = 70
    private const val MIN_FOLDS = 3
    /** Placebo shifts stay at least this far from the real calendar. */
    private const val PLACEBO_MIN_SHIFT = 56
    private const val PLACEBO_MAX = 60
    /**
     * A graded effect (or contrast) must beat this family-wise placebo p. It used to be 0.10 for
     * "possible" when the model validated; 100 random drifting seasons showed that let 13-17% of them
     * report a finding, so both grades now need 0.05.
     */
    private const val MAX_PLACEBO_P = 0.05
    /** "Early sign": pointing one way, not clear of chance. Never acted on; see [Evidence.LEANING]. */
    private const val LEAN_T = 1.5
    private const val LEAN_SAME_SIGN = 0.85
    private const val LEAN_PLACEBO_P = 0.25
    /**
     * Recent rides count more: one this many days older weighs half. Chosen on the owner's data
     * (unseen-week skill +8.5% vs +6.0% unweighted, +7.3% at 730 days) with false alarms in
     * ResponseCalibrationTest unchanged (5% / 5% drifting form, 14% / 7% training by feel).
     */
    const val DEFAULT_HALF_LIFE_DAYS = 365.0

    /**
     * Measures the model uses. Speed per heartbeat on rides without power is left out (it's still
     * charted): on the owner's 5 years it carried no training signal on its own (unseen-week skill
     * -0.1%, -0.9% without mountain biking) and diluted the rest (+9.8% -> +7.9%). Power at a fixed
     * HR kept the skill (+9.8%) on 468 more rides.
     */
    val DEFAULT_MEASURES: Set<Outcome> = Outcome.entries.toSet() - Outcome.SPEED_PER_HR

    /** Length of the "last 12 months" second look. */
    const val RECENT_DAYS = 365

    /**
     * The same model on the last 12 months only (plus the 10 weeks it needs before them), for riders
     * with 2+ years of history. It is a second look at data the main analysis already used, which
     * raises the chance of a fluke (with both shown, 15-17% of random seasons graded something), so
     * its findings are capped at an early sign. Null with less than 2 years of history.
     */
    fun recentLook(rides: List<ResponseRide>, measures: Set<Outcome> = DEFAULT_MEASURES, strict: Boolean = true): ResponseModelReport? {
        if (rides.isEmpty()) return null
        val last = rides.maxOf { it.day }
        if (last - rides.minOf { it.day } < 2 * RECENT_DAYS) return null
        return analyze(rides.filter { it.day >= last - RECENT_DAYS - LEVEL_TO }, maxEvidence = Evidence.LEANING, measures = measures, strict = strict)
    }

    private fun cap(max: Evidence, e: Evidence): Evidence = if (e.ordinal < max.ordinal) max else e

    /** The looser grading (see `strict` on [analyze]): bootstrap interval only. */
    private fun looseGrade(t: Double, sameSign: Double): Evidence = when {
        t >= 1.96 && sameSign >= 0.95 -> Evidence.CLEAR
        t >= 1.645 && sameSign >= 0.9 -> Evidence.POSSIBLE
        t >= 1.28 -> Evidence.LEANING
        else -> Evidence.UNCLEAR
    }
    /** Below this unseen-week skill the model is doing worse than ignoring training, and shows nothing. */
    private const val MIN_SKILL = -0.03
    private const val BLOCK_DAYS = 28
    /** Bootstrap blocks: longer than a training block, since form drifts over weeks to months. */
    private const val BOOT_BLOCK_DAYS = 56
    private const val BOOTSTRAPS = 200
    private const val MIN_RIDES = 60
    private const val MIN_SPAN_DAYS = 150
    private const val MIN_OUTCOME_RIDES = 25

    /** Weight of a ride k days ago, scaled so that 1 h every week reads as 1.0 "h/week". */
    private val kernel: DoubleArray = run {
        val raw = DoubleArray(WINDOW_DAYS + 1) { k -> if (k == 0) 0.0 else exp(-k / TAU_DAYS) }
        val perWeek = raw.sum() / 7.0
        DoubleArray(raw.size) { raw[it] / perWeek }
    }

    fun analyze(
        rides: List<ResponseRide>, prior: ResponsePrior = ResponsePrior(),
        /** Recent rides count more: a ride this many days older than the newest weighs half (null = all equal). */
        halfLifeDays: Double? = null,
        /** Score unseen-week prediction from this day on (null = the second half of the history). */
        validateFromDay: Long? = null,
        /** Strongest grade this analysis may give (a second look at the same data is capped at an early sign). */
        maxEvidence: Evidence = Evidence.CLEAR,
        /** The measures of fitness to use ([DEFAULT_MEASURES]). */
        measures: Set<Outcome> = DEFAULT_MEASURES,
        /**
         * False = the looser tests, for comparison only: uncertainty from the bootstrap alone (no
         * shifted-calendar placebo), no correction for testing several kinds at once, no unseen-week
         * gate, and a 90% interval clear of zero counts as "possible" (95% as "clear"), as in a typical
         * correlation report. With drifting form this grades far more random seasons.
         */
        strict: Boolean = true,
    ): ResponseModelReport? {
        val measureList = Outcome.entries.filter { it in measures }
        val hl = halfLifeDays
        val sorted = rides.sortedBy { it.day }
        if (sorted.size < MIN_RIDES || sorted.last().day - sorted.first().day < MIN_SPAN_DAYS) return null
        val firstDay = sorted.first().day
        val lastDay = sorted.last().day
        val types = TrainingType.entries.filter { t ->
            sorted.sumOf { it.dose()?.get(t) ?: 0.0 } >= 5.0
        }
        if (types.isEmpty()) return null

        val design = Design.build(sorted, types, firstDay, lastDay)
        // Only rides with a full training window and a "before" level behind them are used.
        val usable = sorted.indices.filter { sorted[it].day >= firstDay + LEVEL_TO }
        // Each power meter / kind of ride with enough rides gets its own baseline (fixed effect).
        val setups = measureList.associateWith { o -> setupColumns(sorted, usable, o) }
        var offsets: Map<Outcome, Map<String, Double>> = emptyMap()
        fun rowsOf(d: Design, o: Outcome) = d.rows(sorted, o, setups.getValue(o), offsets[o].orEmpty())
        val rowsAll = measureList.associateWith { o -> rowsOf(design, o) }
        val outcomes = measureList.filter { o -> usable.count { rowsAll.getValue(o)[it] != null } >= MIN_OUTCOME_RIDES }
        if (outcomes.isEmpty()) return null
        var rows = outcomes.associateWith { rowsAll.getValue(it) }
        val nT = types.size

        var fit = fitAll(sorted, rows, usable, types, prior, hl = hl) ?: return null
        if (outcomes.any { setups.getValue(it).isNotEmpty() }) {
            // The "earlier level" mixes rides from different setups; take each setup's offset out of it
            // (from a first fit), then fit again. The setup columns stay in, so what's left is ~0.
            offsets = outcomes.associateWith { o -> setupCoefs(fit, o, setups.getValue(o)) }
            rows = outcomes.associateWith { rowsOf(design, it) }
            fit = fitAll(sorted, rows, usable, types, prior, hl = hl) ?: return null
        }

        // ---- Block bootstrap: resample 4-week blocks, because neighbouring weeks are linked ---------
        val blocks = usable.groupBy { (sorted[it].day - firstDay) / BOOT_BLOCK_DAYS }.values.toList()
        val rnd = Random(20261204)
        val draws = ArrayList<DoubleArray>()
        repeat(BOOTSTRAPS) {
            val idx = ArrayList<Int>(usable.size)
            repeat(blocks.size) { idx += blocks[rnd.nextInt(blocks.size)] }
            fitAll(sorted, rows, idx, types, prior, scales = fit.scales, hl = hl)?.let { draws += it.composite }
        }

        // ---- Placebo test: slide your training history against your rides ---------------------------
        // Form drifts for reasons training can't explain (illness, stress, a new bike), and two
        // slowly-wandering series correlate by chance far more often than independent data would.
        // Shifting the training calendar by whole weeks keeps both patterns but breaks any real link,
        // so the spread of effects under shifts is the honest yardstick for "could be chance".
        val span = (lastDay - firstDay).toInt()
        val allShifts = (PLACEBO_MIN_SHIFT..(span - PLACEBO_MIN_SHIFT) step 7).toList()
        // At most PLACEBO_MAX shifts, evenly spread (long histories have hundreds).
        val shifts = if (allShifts.size <= PLACEBO_MAX) allShifts
            else List(PLACEBO_MAX) { allShifts[it * allShifts.size / PLACEBO_MAX] }
        val placebo = shifts.mapNotNull { k ->
            val d = design.shifted(k)
            val pr = outcomes.associateWith { o -> rowsOf(d, o) }
            fitAll(sorted, pr, usable, types, prior, scales = fit.scales, hl = hl)?.composite
        }
        val nullSd = DoubleArray(nT) { i -> if (placebo.size >= 10) sqrt(placebo.sumOf { it[i] * it[i] } / placebo.size) else Double.NaN }

        val validation = validate(sorted, rows, usable, types, prior, validateFromDay, hl)
        // Unseen-week validation is a weak test with one rider's data (a few extra coefficients cost
        // about as much as a real effect gains over 4 weeks), so it caps the evidence rather than
        // vetoing it: a clear finding needs the model to beat "training mix ignored" on unseen weeks,
        // and a model that does clearly worse there shows nothing at all.
        val validated = validation != null && validation.folds >= MIN_FOLDS
        val skillOk = validated && validation!!.skill > 0
        val skillBad = !validated || validation!!.skill < MIN_SKILL

        // Family-wise placebo p-value: how often does a shifted calendar produce an effect, for any
        // kind of training, as far out as this one? (Several kinds are tested at once.)
        fun familyP(i: Int): Double {
            if (placebo.size < 10 || nullSd.any { it.isNaN() || it <= 0 }) return 1.0
            val z = abs(fit.composite[i]) / nullSd[i]
            val hits = placebo.count { pl -> (0 until nT).maxOf { abs(pl[it]) / nullSd[it] } >= z }
            return (hits + 1.0) / (placebo.size + 1.0)
        }

        // Attribution: how each kind of training moved the score over the last 12 weeks.
        val then = (lastDay - 84).coerceAtLeast(firstDay + WINDOW_DAYS)
        val fNow = design.trainingAt(lastDay + 1)
        val fThen = design.trainingAt(then)

        val totalWeeks = (lastDay - firstDay + 1) / 7.0
        val meanEf = usable.mapNotNull { sorted[it].efficiency }.takeIf { it.isNotEmpty() }?.average()
        val responses = types.mapIndexed { i, t ->
            val est = fit.composite[i]
            val samples = draws.map { it[i] }.sorted()
            // Uncertainty: the larger of the bootstrap and placebo spreads.
            val se = if (strict) maxOf(sd(samples), nullSd[i].takeIf { !it.isNaN() } ?: 0.0) else sd(samples)
            val pFamily = familyP(i)
            val perOutcome = outcomes.associateWith { o -> fit.coef.getValue(o)[i] }
            val tStat = if (se > 0) abs(est) / se else 0.0
            // The bootstrap distribution must agree on the sign too, not just the mean.
            val sameSign = samples.count { (it > 0) == (est > 0) }.toDouble() / samples.size.coerceAtLeast(1)
            TypeResponse(
                type = t,
                meanHoursPerWeek = sorted.sumOf { it.realHours()?.get(t) ?: 0.0 } / totalWeeks,
                scorePerHourWeek = est,
                scoreStdErr = se,
                scoreLow80 = est - 1.2816 * se,
                scoreHigh80 = est + 1.2816 * se,
                perOutcome = perOutcome,
                efficiencyPctPerHourWeek = perOutcome[Outcome.EFFICIENCY]?.let { e -> meanEf?.let { e / it * 100 } },
                contribution12w = est * (fNow[i] - fThen[i]),
                evidence = cap(maxEvidence, if (!strict) looseGrade(tStat, sameSign) else when {
                    skillBad -> Evidence.UNCLEAR
                    skillOk && tStat >= 2.5 && sameSign >= 0.95 && pFamily <= MAX_PLACEBO_P -> Evidence.CLEAR
                    tStat >= 1.5 && sameSign >= 0.85 && pFamily <= MAX_PLACEBO_P -> Evidence.POSSIBLE
                    tStat >= LEAN_T && sameSign >= LEAN_SAME_SIGN && pFamily <= LEAN_PLACEBO_P -> Evidence.LEANING
                    else -> Evidence.UNCLEAR
                }),
            )
        }.sortedByDescending { it.scorePerHourWeek }

        // ---- Contrasts: one kind of training instead of another, hour for hour ----------------------
        val pairs = (0 until nT).flatMap { i -> (i + 1 until nT).map { j -> i to j } }
        val pairNullSd = pairs.map { (i, j) ->
            if (placebo.size >= 10) sqrt(placebo.sumOf { (it[i] - it[j]).let { d -> d * d } } / placebo.size) else Double.NaN
        }
        val contrasts = pairs.mapIndexed { k, (i, j) ->
            val diff = fit.composite[i] - fit.composite[j]
            val samples = draws.map { it[i] - it[j] }
            val nsd = pairNullSd[k]
            val se = if (strict) maxOf(sd(samples), nsd.takeIf { !it.isNaN() } ?: 0.0) else sd(samples)
            val tStat = if (se > 0) abs(diff) / se else 0.0
            val sameSign = samples.count { (it > 0) == (diff > 0) }.toDouble() / samples.size.coerceAtLeast(1)
            val pFamily = if (placebo.size < 10 || pairNullSd.any { it.isNaN() || it <= 0 }) 1.0 else {
                val z = abs(diff) / nsd
                val hits = placebo.count { pl -> pairs.indices.maxOf { q -> abs(pl[pairs[q].first] - pl[pairs[q].second]) / pairNullSd[q] } >= z }
                (hits + 1.0) / (placebo.size + 1.0)
            }
            TypeContrast(
                better = if (diff >= 0) types[i] else types[j],
                worse = if (diff >= 0) types[j] else types[i],
                scorePerHourWeek = abs(diff), scoreStdErr = se, placeboP = pFamily,
                evidence = cap(maxEvidence, if (!strict) looseGrade(tStat, sameSign) else when {
                    skillBad -> Evidence.UNCLEAR
                    skillOk && tStat >= 2.5 && sameSign >= 0.95 && pFamily <= MAX_PLACEBO_P -> Evidence.CLEAR
                    tStat >= 1.5 && sameSign >= 0.85 && pFamily <= MAX_PLACEBO_P -> Evidence.POSSIBLE
                    tStat >= LEAN_T && sameSign >= LEAN_SAME_SIGN && pFamily <= LEAN_PLACEBO_P -> Evidence.LEANING
                    else -> Evidence.UNCLEAR
                }),
            )
        }.sortedWith(compareBy<TypeContrast>({ it.evidence.ordinal }, { -it.scorePerHourWeek }))

        val scoreByDay = usable.mapNotNull { i -> fit.adjustedScore(sorted[i], rows, i)?.let { sorted[i].day to it } }
        val recent = scoreByDay.filter { it.first > lastDay - 28 }.map { it.second }
        val earlier = scoreByDay.filter { it.first in (lastDay - 112)..(lastDay - 84) }.map { it.second }
        val change = if (recent.size >= 3 && earlier.size >= 3) recent.average() - earlier.average() else null

        val notes = buildList {
            if (!strict) add("Looser tests: ranges from the bootstrap alone, with no shifted-calendar check and no correction for testing several kinds of training at once. Expect some of these to be chance.")
            if (validation == null || validation.folds < MIN_FOLDS) add("Not enough history yet to test the model on weeks it hasn't seen.")
            else if (skillBad) add("Knowing your training mix doesn't predict unseen weeks better than ignoring it, so the effects below are not reliable.")
            else if (!skillOk) add("Knowing your training mix predicts unseen weeks about as well as ignoring it, so no effect is marked clear yet.")
            add("Effects are associations in your own history, adjusted for temperature, indoor riding, intensity, duration, climbing, fatigue going in and your earlier level. They are not proof of cause.")
            if (outcomes.any { setups.getValue(it).isNotEmpty() }) add("Each power meter, and each kind of ride without power, is measured against its own baseline, so a meter that reads differently or a bike that fits differently isn't mistaken for a change in fitness.")
            if (outcomes.size < measureList.size) add("Not measured often enough to use: ${(measureList - outcomes.toSet()).joinToString { it.label.lowercase() }}.")
        }
        return ResponseModelReport(
            rides = usable.size,
            outcomeRides = outcomes.associateWith { o -> usable.count { rows.getValue(o)[it] != null } },
            scoreByDay = scoreByDay,
            responses = responses,
            fatiguePer100Tss = fit.fatigueComposite,
            validation = validation,
            scoreChange12w = change,
            notes = notes,
            contrasts = contrasts,
            setupOffsets = outcomes.flatMap { o ->
                val cols = setups.getValue(o)
                if (cols.isEmpty()) return@flatMap emptyList()
                val have = usable.filter { valueOf(sorted[it], o) != null }
                val ref = refSetup(sorted, have, o)
                val typical = have.map { valueOf(sorted[it], o)!! }.average()
                val total = (offsets[o].orEmpty()).toMutableMap()
                setupCoefs(fit, o, cols).forEach { (k, v) -> total[k] = (total[k] ?: 0.0) + v }
                cols.map { c ->
                    val off = total[c] ?: 0.0
                    SetupOffset(o, c, ref, have.count { setupOf(sorted[it]) == c }, off,
                        if (o.unit == "%" || abs(typical) < 1e-9) null else off / abs(typical) * 100)
                }
            },
        )
    }

    /** Minimum rides measuring an outcome before a setup gets its own baseline. */
    private const val MIN_SETUP_RIDES = 10

    private fun setupOf(r: ResponseRide) = r.setup ?: "?"

    private fun refSetup(rides: List<ResponseRide>, have: List<Int>, o: Outcome): String =
        have.groupingBy { setupOf(rides[it]) }.eachCount().maxByOrNull { it.value }?.key ?: "?"

    /** Setups (other than the most-used) with enough rides measuring [o] to get their own baseline. */
    private fun setupColumns(rides: List<ResponseRide>, usable: List<Int>, o: Outcome): List<String> {
        val have = usable.filter { valueOf(rides[it], o) != null }
        if (have.isEmpty()) return emptyList()
        val counts = have.groupingBy { setupOf(rides[it]) }.eachCount()
        val ref = refSetup(rides, have, o)
        return counts.filter { it.key != ref && it.value >= MIN_SETUP_RIDES }.keys.sorted()
    }

    /** The fitted setup offsets for [o]: they are the last columns of its rows. */
    private fun setupCoefs(fit: Fit, o: Outcome, cols: List<String>): Map<String, Double> {
        val b = fit.coef[o] ?: return emptyMap()
        return cols.mapIndexed { k, c -> c to b[b.size - cols.size + k] }.toMap()
    }

    // ---------------------------------------------------------------------------------------------

    internal fun valueOf(r: ResponseRide, o: Outcome): Double? = when (o) {
        Outcome.EFFICIENCY -> r.efficiency
        Outcome.HR_AT_POWER -> r.hrAtRefPower
        Outcome.DECOUPLING -> r.decouplingPct?.takeIf { abs(it) < 30 }
        Outcome.POWER_FADE -> r.powerFadeWPerH?.takeIf { abs(it) < 150 }
        Outcome.POWER_AT_HR -> r.powerAtHr?.takeIf { it in 30.0..600.0 }
        Outcome.SPEED_PER_HR -> r.speedPerHr?.takeIf { it in 3.0..40.0 }
    }

    /**
     * Columns after the training types: fatigue, older volume, earlier level, and hours of riding that
     * can't be classified (no power: commutes, mountain biking). Conditions follow.
     */
    private const val NUISANCE = 4

    /** Day-indexed training history, so each ride's features are a short kernel sum. */
    private class Design(
        val types: List<TrainingType>,
        val firstDay: Long,
        val hoursByDay: Array<DoubleArray>, // [type][day - firstDay]
        val tssByDay: DoubleArray,
        val allHoursByDay: DoubleArray,
        /** Hours of rides with no training type (no power), so they aren't silently missing from the mix. */
        val unclassifiedByDay: DoubleArray,
        val condCols: List<Cond>,
    ) {
        enum class Cond { INDOOR, IF, TEMP, HOURS, CLIMB }

        /** The same history with the training calendar (and everything built from it) rotated by [days]. */
        fun shifted(days: Int): Design {
            val n = hoursByDay[0].size
            fun rot(xs: DoubleArray) = DoubleArray(n) { d -> xs[(d - days).mod(n)] }
            val types = Array(hoursByDay.size) { t -> rot(hoursByDay[t]) }
            // Fatigue, older volume and riding without power are built from the same rides as the type
            // hours, so they move with them: rotating them together keeps that overlap in the placebo
            // fits too. Rotating the type hours alone made placebo effects look steadier than real ones
            // (blind review, 2026-12-05): with 100 random seasons, false findings fell from 17% to 12%.
            return Design(this.types, firstDay, types, rot(tssByDay), rot(allHoursByDay), rot(unclassifiedByDay), condCols)
        }

        fun trainingAt(day: Long): DoubleArray = DoubleArray(types.size) { t -> kernelSum(hoursByDay[t], day) }

        /** Kernel-weighted h/week of rides that have no training type (no power). */
        fun unclassifiedAt(day: Long): Double = kernelSum(unclassifiedByDay, day)

        private fun kernelSum(byDay: DoubleArray, day: Long): Double {
            var s = 0.0
            for (k in 1..WINDOW_DAYS) {
                val d = (day - k - firstDay).toInt()
                if (d >= 0 && d < byDay.size) s += byDay[d] * kernel[k]
            }
            return s
        }

        /** Exponentially weighted TSS per week over the last week (the ride's own day excluded), in 100s. */
        fun fatigueAt(day: Long): Double {
            var s = 0.0; var w = 0.0
            for (k in 1..7) {
                val d = (day - k - firstDay).toInt()
                val wk = exp(-k / 7.0); w += wk
                if (d >= 0 && d < tssByDay.size) s += tssByDay[d] * wk
            }
            return s / w * 7 / 100.0
        }

        fun olderVolumeAt(day: Long): Double {
            var s = 0.0
            for (k in OLD_FROM..OLD_TO) {
                val d = (day - k - firstDay).toInt()
                if (d >= 0 && d < allHoursByDay.size) s += allHoursByDay[d]
            }
            return s / ((OLD_TO - OLD_FROM + 1) / 7.0)
        }

        fun conditions(r: ResponseRide): DoubleArray = DoubleArray(condCols.size) { c ->
            when (condCols[c]) {
                Cond.INDOOR -> if (r.indoor) 1.0 else 0.0
                Cond.IF -> (r.intensityFactor ?: 0.7) - 0.7
                Cond.TEMP -> if (!r.indoor && r.tempC != null) r.tempC - 15.0 else 0.0
                Cond.HOURS -> r.hours - 1.5
                Cond.CLIMB -> (r.climbMPerKm ?: 0.0)
            }
        }

        /**
         * Regression rows for one measure: [training per type..., fatigue, older volume, earlier
         * level, conditions...], or null where the ride doesn't measure it or there's no earlier level.
         * The earlier level (this measure's average over days 43-70 before) carries everything that
         * happened before the training window, including slow drifts the training can't explain.
         */
        fun rows(
            rides: List<ResponseRide>, o: Outcome,
            /** Setups with their own baseline: one 0/1 column each, after the conditions. */
            setups: List<String> = emptyList(),
            /** Each setup's offset, taken out of the earlier level so it compares like with like. */
            offsets: Map<String, Double> = emptyMap(),
        ): Array<DoubleArray?> {
            val vals = rides.map { r -> valueOf(r, o)?.let { it - (offsets[setupOf(r)] ?: 0.0) } }
            var lo = 0; var hi = 0; var sum = 0.0; var cnt = 0
            return Array(rides.size) { i ->
                val d = rides[i].day
                // Sliding window over day-sorted rides: [d - LEVEL_TO, d - LEVEL_FROM].
                while (hi < rides.size && rides[hi].day <= d - LEVEL_FROM) { vals[hi]?.let { sum += it; cnt++ }; hi++ }
                while (lo < hi && rides[lo].day < d - LEVEL_TO) { vals[lo]?.let { sum -= it; cnt-- }; lo++ }
                val y = vals[i]
                if (y == null || cnt < 2) null
                else trainingAt(d) + doubleArrayOf(fatigueAt(d), olderVolumeAt(d), sum / cnt, unclassifiedAt(d)) + conditions(rides[i]) +
                    DoubleArray(setups.size) { k -> if (setupOf(rides[i]) == setups[k]) 1.0 else 0.0 }
            }
        }

        companion object {
            fun build(rides: List<ResponseRide>, types: List<TrainingType>, firstDay: Long, lastDay: Long): Design {
                val n = (lastDay - firstDay + 1).toInt()
                val hours = Array(types.size) { DoubleArray(n) }
                val tss = DoubleArray(n)
                val all = DoubleArray(n)
                val unclassified = DoubleArray(n)
                for (r in rides) {
                    val d = (r.day - firstDay).toInt()
                    tss[d] += r.tss; all[d] += r.hours
                    val byType = r.dose()
                    if (byType == null) unclassified[d] += r.hours
                    else for ((type, h) in byType) { val t = types.indexOf(type); if (t >= 0) hours[t][d] += h }
                }
                fun varies(xs: List<Double>) = xs.size >= 10 && sd(xs) > 1e-6
                val conds = buildList {
                    val indoorN = rides.count { it.indoor }
                    if (indoorN >= 5 && rides.size - indoorN >= 5) add(Cond.INDOOR)
                    if (varies(rides.mapNotNull { it.intensityFactor })) add(Cond.IF)
                    if (varies(rides.filter { !it.indoor }.mapNotNull { it.tempC })) add(Cond.TEMP)
                    if (varies(rides.map { it.hours })) add(Cond.HOURS)
                    if (varies(rides.mapNotNull { it.climbMPerKm })) add(Cond.CLIMB)
                }
                return Design(types, firstDay, hours, tss, all, unclassified, conds)
            }
        }
    }

    private class Fit(
        /** Per measure: coefficients in its own units, in row order, and the intercept. */
        val coef: Map<Outcome, DoubleArray>,
        val intercept: Map<Outcome, Double>,
        /** Per measure: SD of the condition-adjusted values (sets the common score scale). */
        val scales: Map<Outcome, Double>,
        /** Per measure: mean of the condition-adjusted values, so each measure's score is centred on 0. */
        val centres: Map<Outcome, Double>,
        val composite: DoubleArray,
        val fatigueComposite: Double?,
        val nTypes: Int,
    ) {
        private fun sign(o: Outcome) = if (o.higherIsBetter) 1.0 else -1.0

        /** Ride i's composite score with its conditions taken out: higher = better form. */
        fun adjustedScore(ride: ResponseRide, rows: Map<Outcome, Array<DoubleArray?>>, i: Int): Double? {
            val zs = coef.keys.mapNotNull { o ->
                val row = rows.getValue(o)[i] ?: return@mapNotNull null
                val b = coef.getValue(o)
                var adj = valueOf(ride, o)!!
                for (c in nTypes + NUISANCE until row.size) adj -= b[c] * row[c]
                // Centred per measure: otherwise a ride's score would jump with which measures it has.
                sign(o) * (adj - centres.getValue(o)) / scales.getValue(o)
            }
            return zs.takeIf { it.isNotEmpty() }?.average()
        }

        /** Full prediction of a measure for a ride (its own units). */
        fun predict(o: Outcome, row: DoubleArray): Double {
            val b = coef.getValue(o)
            var p = intercept.getValue(o)
            for (j in row.indices) p += b[j] * row[j]
            return p
        }
    }

    private fun fitAll(
        rides: List<ResponseRide>, rows: Map<Outcome, Array<DoubleArray?>>, idx: List<Int>,
        types: List<TrainingType>, prior: ResponsePrior, scales: Map<Outcome, Double>? = null,
        useTraining: Boolean = true,
        /** Recency half-life in days (null = every ride weighs the same). */
        hl: Double? = null,
    ): Fit? {
        val nT = types.size
        val coef = HashMap<Outcome, DoubleArray>()
        val icpt = HashMap<Outcome, Double>()
        val sc = HashMap<Outcome, Double>()
        val ctr = HashMap<Outcome, Double>()
        for ((o, all) in rows) {
            val use = idx.filter { all[it] != null }
            if (use.size < MIN_OUTCOME_RIDES / 2) return null
            // Without the training mix, the type columns are left out (coefficients fixed at 0).
            val skip = if (useTraining) 0 else nT
            val x = use.map { all[it]!!.let { row -> if (skip == 0) row else row.copyOfRange(skip, row.size) } }
            val ref = use.maxOf { rides[it].day }
            val w = hl?.let { h -> use.map { 0.5.pow((ref - rides[it].day) / h) } }
            val y = use.map { valueOf(rides[it], o)!! }
            val ySd = sd(y).takeIf { it > 0 } ?: return null
            // Prior for training effects is in score units (SDs per h/week); convert to this measure's units.
            val sign = if (o.higherIsBetter) 1.0 else -1.0
            val p = x[0].size
            val priorMean = DoubleArray(p) { j -> if (j < nT - skip) sign * (prior.mean[types[j]] ?: 0.0) * ySd else 0.0 }
            val priorPrec = DoubleArray(p) { j -> if (j < nT - skip) 1.0 / (prior.sd * ySd).let { it * it } else 1e-6 }
            val (b0, bFit) = bayesRidge(x, y, priorMean, priorPrec, w) ?: return null
            val b = if (skip == 0) bFit else DoubleArray(skip) + bFit
            coef[o] = b; icpt[o] = b0
            // Scale = SD of the values once conditions are taken out; centre = their mean.
            val adj = x.indices.map { r -> var v = y[r]; for (c in nT + NUISANCE - skip until p) v -= bFit[c] * x[r][c]; v }
            ctr[o] = adj.average()
            sc[o] = scales?.get(o) ?: (sd(adj).takeIf { it > 0 } ?: ySd)
        }
        val outs = rows.keys
        fun composite(j: Int) = outs.map { o -> (if (o.higherIsBetter) 1.0 else -1.0) * coef.getValue(o)[j] / sc.getValue(o) }.average()
        return Fit(coef, icpt, sc, ctr, DoubleArray(nT) { composite(it) }, composite(nT), nT)
    }

    /**
     * Maximum a posteriori linear regression with independent Gaussian priors (mean, precision) per
     * coefficient, noise variance estimated from the data. The intercept is unpenalised.
     */
    private fun bayesRidge(x: List<DoubleArray>, y: List<Double>, priorMean: DoubleArray, priorPrec: DoubleArray, weights: List<Double>? = null): Pair<Double, DoubleArray>? {
        val p = x[0].size
        // Weighted rows count as their weight; the total is rescaled to the row count, so the prior
        // keeps the same strength relative to the data.
        val wr = weights ?: List(x.size) { 1.0 }
        val wScale = x.size / wr.sum()
        val wt = DoubleArray(x.size) { wr[it] * wScale }
        val n = x.size
        // Centre columns so the intercept separates.
        val mx = DoubleArray(p) { j -> x.indices.sumOf { wt[it] * x[it][j] } / n }
        val my = y.indices.sumOf { wt[it] * y[it] } / n
        val xtx = Array(p) { DoubleArray(p) }
        val xty = DoubleArray(p)
        for (i in 0 until n) {
            val r = x[i]
            val yc = y[i] - my
            val wi = wt[i]
            for (a in 0 until p) {
                val xa = r[a] - mx[a]
                xty[a] += wi * xa * yc
                for (b in a until p) xtx[a][b] += wi * xa * (r[b] - mx[b])
            }
        }
        for (a in 0 until p) for (b in 0 until a) xtx[a][b] = xtx[b][a]
        // A column that doesn't vary among these rides (e.g. every steady ride the same length) can't be
        // estimated: pin its coefficient to the prior instead of making the system singular.
        val flat = BooleanArray(p) { xtx[it][it] <= 1e-9 * n }
        for (a in 0 until p) if (flat[a]) { for (c in 0 until p) { xtx[a][c] = 0.0; xtx[c][a] = 0.0 }; xtx[a][a] = 1.0; xty[a] = 0.0 }
        // Noise variance: residual variance of y (an upper bound; keeps the prior's weight honest).
        val sigma2 = y.indices.sumOf { wt[it] * (y[it] - my) * (y[it] - my) } / (n - 1).coerceAtLeast(1)
        for (a in 0 until p) {
            if (flat[a]) { xty[a] = priorMean[a]; continue }
            xtx[a][a] += sigma2 * priorPrec[a]
            xty[a] += sigma2 * priorPrec[a] * priorMean[a]
        }
        val b = solve(xtx, xty) ?: return null
        var b0 = my
        for (j in 0 until p) b0 -= b[j] * mx[j]
        return b0 to b
    }

    /**
     * Forward-chained validation over the second half of the history: train on everything before a
     * cut-off, predict each measure on the next 4 weeks' rides, then move on 4 weeks. The model is
     * compared with the same model without the training mix (fatigue, earlier level and conditions
     * only), so skill > 0 means knowing what you trained genuinely predicts rides it hasn't seen.
     */
    private fun validate(
        rides: List<ResponseRide>, rows: Map<Outcome, Array<DoubleArray?>>, usable: List<Int>,
        types: List<TrainingType>, prior: ResponsePrior, from: Long? = null, hl: Double? = null,
    ): ResponseValidation? {
        if (usable.isEmpty()) return null
        val start = rides[usable.first()].day
        val end = rides[usable.last()].day
        var cutoff = from?.coerceIn(start + 1, end) ?: (start + (end - start) / 2)
        var se = 0.0; var seBase = 0.0; var n = 0; var folds = 0
        while (cutoff + BLOCK_DAYS <= end + 1) {
            val train = usable.filter { rides[it].day < cutoff }
            val test = usable.filter { rides[it].day in cutoff until cutoff + BLOCK_DAYS }
            val full = fitAll(rides, rows, train, types, prior, hl = hl)
            val base = fitAll(rides, rows, train, types, prior, useTraining = false, hl = hl)
            if (full != null && base != null && test.isNotEmpty()) {
                var used = 0
                for (i in test) for ((o, all) in rows) {
                    val row = all[i] ?: continue
                    val y = valueOf(rides[i], o)!!
                    val s = full.scales.getValue(o)
                    val e1 = (y - full.predict(o, row)) / s
                    val e0 = (y - base.predict(o, row)) / s
                    se += e1 * e1; seBase += e0 * e0; n++; used++
                }
                if (used > 0) folds++
            }
            cutoff += BLOCK_DAYS
        }
        if (n == 0) return null
        return ResponseValidation(folds, n, se / n, seBase / n)
    }

    // ---- small numeric helpers (portable) --------------------------------------------------------

    private fun sd(xs: List<Double>): Double {
        if (xs.size < 2) return 0.0
        val m = xs.average()
        return sqrt(xs.sumOf { (it - m) * (it - m) } / (xs.size - 1))
    }

    private fun solve(a0: Array<DoubleArray>, b0: DoubleArray): DoubleArray? =
        dev.cyclelab.core.util.Stats.solve(a0, b0)
}
