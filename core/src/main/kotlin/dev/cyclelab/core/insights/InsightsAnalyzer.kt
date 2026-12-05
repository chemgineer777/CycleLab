package dev.cyclelab.core.insights

import dev.cyclelab.core.fitness.DatedRide
import dev.cyclelab.core.fitness.PmcPoint
import dev.cyclelab.core.fitness.TrendPoint
import dev.cyclelab.core.metrics.SessionType
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.util.Stats
import kotlinx.serialization.Serializable
import java.time.LocalDate
import kotlin.math.abs

@Serializable
data class FeatureCorrelation(
    val feature: String,
    /** Spearman rank correlation between the feature (training in the block) and the marker change. */
    val spearman: Double,
    val windows: Int,
    /** Mean marker change (%) in blocks where this feature was in its top / bottom third. */
    val responseTopThirdPct: Double,
    val responseBottomThirdPct: Double,
    /** Passes a 5% significance test using the effective number of independent blocks. */
    val significant: Boolean = false,
)

@Serializable
data class FeatureEffect(val feature: String, val standardizedBeta: Double)

@Serializable
data class SessionTypeResponse(
    val type: SessionType,
    val sessions: Int,
    /** Mean marker change (%) over the horizon after sessions of this type. */
    val meanResponsePct: Double,
    /** ...relative to the average change over any horizon-length period. */
    val liftPct: Double,
    /** Lift is at least ~2 standard errors from zero, counting clustered sessions once. */
    val significant: Boolean = false,
)

/** How strongly the data supports an estimated effect. */
@Serializable
enum class Evidence(val label: String) {
    /** At least ~2.5 standard errors from zero after accounting for overlapping blocks. */
    CLEAR("Clear"),
    /** 1.5-2.5 standard errors: a lead worth testing, not a conclusion. */
    POSSIBLE("Possible"),
    /**
     * Early sign: pointing one way, but not clear of chance (training-response model only). Shown,
     * clearly labelled, so riders can see what their data is leaning toward; never acted on.
     */
    LEANING("Early sign"),
    UNCLEAR("Unclear");

    /** Clear or possible: strong enough to be stated as a finding and acted on by the coach. */
    val graded: Boolean get() = this == CLEAR || this == POSSIBLE
}

/**
 * How much a marker changed per hour of one kind of training in a 4-week block, holding the other
 * kinds and starting fitness fixed (multiple regression across blocks). This is the "return on time"
 * of that training for this athlete - observational, like everything in [InsightsReport].
 */
@Serializable
data class TypeEffect(
    val type: TrainingType,
    /** Average hours of this training per 4-week block in your history. */
    val meanHoursPerBlock: Double,
    /** Marker change (%) per extra hour of this training in a 4-week block. */
    val perHourPct: Double,
    /** Standard error of [perHourPct], inflated for overlapping blocks. */
    val stdErrPct: Double,
    /** Typical TSS per hour of this training (its fatigue cost). */
    val tssPerHour: Double?,
    val evidence: Evidence,
) {
    /** Marker change (%) per 100 TSS of this training: return per unit of fatigue rather than per hour. */
    val per100TssPct: Double? get() = tssPerHour?.takeIf { it > 0 }?.let { perHourPct / it * 100 }
}

@Serializable
data class BlockSession(val rideId: String, val epochDay: Long, val type: SessionType, val tss: Double)

@Serializable
data class TrainingBlock(
    val startDay: Long,
    val endDay: Long,
    val responsePct: Double,
    val rides: Int,
    val hours: Double,
    val tss: Double,
    val startCtl: Double,
    val powerZoneHours: List<Double>,
    val sessionCounts: Map<SessionType, Int>,
    val keySessions: List<BlockSession>,
)

@Serializable
data class MarkerInsight(
    val marker: String,
    val description: String,
    val unit: String,
    val horizonDays: Int,
    val windows: Int,
    val baselineResponsePct: Double?,
    val correlations: List<FeatureCorrelation>,
    val multivariate: List<FeatureEffect>,
    val sessionTypes: List<SessionTypeResponse>,
    val bestBlocks: List<TrainingBlock>,
    val worstBlocks: List<TrainingBlock>,
    /** Return per hour of each kind of training (empty until there are enough blocks, and for [madeByHardEfforts]). */
    val typeEffects: List<TypeEffect> = emptyList(),
    /**
     * A best-effort marker (eFTP, 5-min power): the hard sessions themselves produce its value, so it
     * is shown as a trend but never used to judge which kind of training worked (no return per hour,
     * nothing marked significant, no headline).
     */
    val madeByHardEfforts: Boolean = false,
)

@Serializable
data class InsightsReport(
    val markers: List<MarkerInsight>,
    val headlines: List<String>,
    val caveats: List<String>,
)

/**
 * "What worked": relates the training you did in each N-week block to how your fitness
 * markers changed across that block, and how markers moved after each kind of session.
 *
 * This is observational - it finds associations in your own history, not causes.
 */
object InsightsAnalyzer {
    const val HORIZON_DAYS = 28
    private const val STEP_DAYS = 7
    private const val MIN_WINDOWS = 8
    private const val BURN_IN_DAYS = 42
    /** Rides measuring a submaximal marker before it's analysed. */
    private const val MIN_MARKER_POINTS = 30
    /** Fitness gains show up roughly a week after the training that caused them. */
    const val ADAPTATION_LAG_DAYS = 7

    private class Marker(
        val name: String, val description: String, val unit: String, val byDay: Map<Long, Double>, val higherIsBetter: Boolean = true,
        /** The training produces the value (best efforts): describe it, never judge training by it. */
        val madeByHardEfforts: Boolean = false,
    )

    fun analyze(
        rides: List<DatedRide>,
        eftpMarker: List<TrendPoint>,
        efPoints: List<TrendPoint>,
        best5: List<TrendPoint>,
        pmc: List<PmcPoint>,
        endDay: Long,
        /** Nightly sleep, when recorded, becomes one more thing "what worked" can test. */
        sleepByDay: Map<Long, Double> = emptyMap(),
        /** Submaximal markers (per ride): HR at the fixed reference power, HR rise into efforts, HR recovery. */
        hrAtRefPoints: List<TrendPoint> = emptyList(),
        onsetPoints: List<TrendPoint> = emptyList(),
        recoveryPoints: List<TrendPoint> = emptyList(),
    ): InsightsReport {
        if (rides.isEmpty() || rides.last().day - rides.first().day < BURN_IN_DAYS + HORIZON_DAYS) {
            return InsightsReport(emptyList(), emptyList(), listOf("Not enough history yet - you need roughly 3+ months of rides with power and HR for meaningful results."))
        }
        // Rolling-best markers are meaningless until the look-back window has filled with rides.
        val firstDay = rides.first().day + BURN_IN_DAYS
        val ctl = pmc.associate { it.epochDay to it.ctl }

        val markers = listOf(
            Marker("eFTP", "Critical power from hard efforts in the previous 4 weeks", "W",
                stepSeries(eftpMarker, firstDay, endDay, maxCarryDays = 14), madeByHardEfforts = true),
            Marker("Aerobic efficiency", "Efficiency factor (NP ÷ HR) on steady rides, temperature-adjusted, 28-day median", "W/bpm",
                rollingMedianSeries(efPoints, 28, 3, firstDay, endDay)),
            Marker("5-min power", "Best all-out 5-min power in the previous 4 weeks (VO2max proxy; heart rate confirms the effort was all-out)", "W",
                stepSeries(best5, firstDay, endDay, maxCarryDays = 14), madeByHardEfforts = true),
        ) + listOfNotNull(
            // Submaximal markers: no all-out effort needed, so they move whether or not you tested.
            Marker("HR at reference power", "Heart rate at a fixed power, temperature-adjusted, 28-day median (lower is fitter; changes are shown as % improvement)", "bpm",
                rollingMedianSeries(hrAtRefPoints, 28, 3, firstDay, endDay), higherIsBetter = false).takeIf { hrAtRefPoints.size >= MIN_MARKER_POINTS },
            Marker("HR rise into efforts", "How far heart rate climbs in the first 3 min of a steady effort, for a typical step in power, 28-day median (lower is fitter; changes are shown as % improvement)", "bpm",
                rollingMedianSeries(onsetPoints, 28, 3, firstDay, endDay), higherIsBetter = false).takeIf { onsetPoints.size >= MIN_MARKER_POINTS },
            Marker("HR recovery", "How far heart rate falls in the first minute after a steady effort, for a typical effort, 28-day median (higher is fitter)", "bpm",
                rollingMedianSeries(recoveryPoints, 28, 3, firstDay, endDay)).takeIf { recoveryPoints.size >= MIN_MARKER_POINTS },
        )

        val results = markers.map { analyzeMarker(it, rides, ctl, firstDay, endDay, sleepByDay) }
        val caveats = buildList {
            add("These are correlations in your own history, not proof of cause. Blocks overlap (weekly steps, 4-week horizon), so the number of truly independent observations is roughly a quarter of the window count.")
            add("Best-effort markers (eFTP, 5-min power) only move when you actually ride hard: interval sessions produce the very efforts they're measured from. They're shown as trends, but not used to judge which training worked.")
            add("Aerobic efficiency is affected by heat, hydration, fatigue and indoor vs outdoor riding - see the temperature analysis.")
            if (results.all { it.windows < MIN_WINDOWS }) add("Not enough history yet - you need roughly 3+ months of rides with power and HR for meaningful results.")
        }
        return InsightsReport(results, headlines(results), caveats)
    }

    private fun analyzeMarker(
        m: Marker, rides: List<DatedRide>, ctl: Map<Long, Double>, firstDay: Long, endDay: Long, sleepByDay: Map<Long, Double>,
    ): MarkerInsight {
        val h = HORIZON_DAYS
        // Adaptation trails training (and a test only reveals it afterwards), so the marker change is
        // measured over the same span shifted ADAPTATION_LAG_DAYS later than the training block.
        fun response(d: Long): Double? {
            val a = m.byDay[d + ADAPTATION_LAG_DAYS] ?: return null
            val b = m.byDay[d + h + ADAPTATION_LAG_DAYS] ?: return null
            if (a <= 0) return null
            // Change as a % improvement: for lower-is-better markers a fall is a gain.
            return (if (m.higherIsBetter) 1.0 else -1.0) * (b - a) / a * 100.0
        }

        // --- Block features ------------------------------------------------------------------
        data class Window(
            val start: Long, val response: Double, val features: MutableMap<String, Double>, val block: TrainingBlock,
            val typeHours: Map<TrainingType, Double>, val typeTss: Map<TrainingType, Double>,
            /** Hours of rides without a training type (no power), held fixed in the per-type regression. */
            val unclassifiedHours: Double,
        )
        val windows = ArrayList<Window>()
        // Rides sorted by day once, so each window is a binary-searched slice rather than a scan of the
        // whole history (which made this quadratic in the number of rides).
        val byDay = rides.sortedBy { it.day }
        val dayKeys = LongArray(byDay.size) { byDay[it].day }
        fun lowerBound(day: Long): Int {
            var lo = 0; var hi = dayKeys.size
            while (lo < hi) { val mid = (lo + hi) ushr 1; if (dayKeys[mid] < day) lo = mid + 1 else hi = mid }
            return lo
        }
        val typesPresent = rides.mapTo(HashSet()) { it.metrics.sessionType }
        var d = firstDay
        while (d + h + ADAPTATION_LAG_DAYS <= endDay) {
            val resp = response(d)
            if (resp != null) {
                val rs = byDay.subList(lowerBound(d), lowerBound(d + h))
                val zoneH = (0 until 7).map { z -> rs.sumOf { it.metrics.powerZoneSec[z] } / 3600.0 }
                val totalH = rs.sumOf { it.summary.movingSec } / 3600.0
                val counts = rs.groupingBy { it.metrics.sessionType }.eachCount()
                val features = linkedMapOf(
                    "Total hours" to totalH,
                    "Total TSS" to rs.sumOf { it.metrics.tss },
                    "Rides" to rs.size.toDouble(),
                    "Z1–2 hours (endurance)" to zoneH[0] + zoneH[1],
                    "Z3 hours (tempo)" to zoneH[2],
                    "Z4 hours (threshold)" to zoneH[3],
                    "Z5+ hours (VO2max and above)" to zoneH[4] + zoneH[5] + zoneH[6],
                    "% time at/above threshold" to if (totalH > 0) (zoneH[3] + zoneH[4] + zoneH[5] + zoneH[6]) / totalH * 100 else 0.0,
                    "Long rides (3 h+)" to rs.count { it.summary.movingSec >= 3 * 3600 }.toDouble(),
                    "Interval sessions" to rs.count { it.metrics.sessionType in INTERVAL_TYPES }.toDouble(),
                    "Starting CTL (fitness)" to (ctl[d] ?: 0.0),
                    "CTL ramp over block" to ((ctl[d + h] ?: 0.0) - (ctl[d] ?: 0.0)),
                )
                for (t in SessionType.entries) if (t in typesPresent) features["${t.label} sessions"] = (counts[t] ?: 0).toDouble()
                // Sleep only counts for a block when most of its nights were recorded.
                val nights = (d until d + h).mapNotNull { sleepByDay[it] }
                if (nights.size >= h / 2) features[SLEEP_FEATURE] = nights.average()

                val block = TrainingBlock(
                    startDay = d, endDay = d + h - 1, responsePct = resp, rides = rs.size, hours = totalH,
                    tss = rs.sumOf { it.metrics.tss }, startCtl = ctl[d] ?: 0.0, powerZoneHours = zoneH,
                    sessionCounts = counts,
                    keySessions = rs.sortedByDescending { it.metrics.tss }.take(5)
                        .map { BlockSession(it.summary.id, it.day, it.metrics.sessionType, it.metrics.tss) },
                )
                // Hours (and TSS) per kind of training: whole rides, as classified. Tried and dropped
                // (Dec 2026, owner's choice on real data): time in zone, optionally scaled to fitness. It
                // predicted unseen weeks worse and failed the coach's random-season calibration.
                val byType = rs.groupBy { TrainingType.of(it.metrics.sessionType) }
                val typeHours = TrainingType.entries.associateWith { t -> byType[t].orEmpty().sumOf { it.summary.movingSec } / 3600.0 }
                val typeTss = TrainingType.entries.associateWith { t -> byType[t].orEmpty().sumOf { it.metrics.tss } }
                val undosed = byType[null].orEmpty().sumOf { it.summary.movingSec } / 3600.0
                windows += Window(
                    d, resp, features, block,
                    typeHours = typeHours,
                    typeTss = typeTss,
                    unclassifiedHours = undosed,
                )
            }
            d += STEP_DAYS
        }

        // A wellness feature is used only if every block has it (else blocks without it would read as 0).
        if (windows.any { SLEEP_FEATURE !in it.features }) windows.forEach { it.features.remove(SLEEP_FEATURE) }

        // --- Per-session-type response ---------------------------------------------------------
        val allDailyResponses = (firstDay..endDay - h - ADAPTATION_LAG_DAYS).mapNotNull { response(it) }
        val baseline = allDailyResponses.takeIf { it.size >= 7 }?.average()
        val dailySd = if (allDailyResponses.size >= 7) Stats.stdDev(allDailyResponses) else Double.NaN
        val sessionTypes = if (baseline == null) emptyList() else rides
            .mapNotNull { r -> response(r.day)?.let { Triple(r.metrics.sessionType, r.day, it) } }
            .groupBy { it.first }
            .filter { it.value.size >= 3 }
            .map { (t, v) ->
                val mean = v.map { it.third }.average()
                // Sessions within one horizon share most of their response window, so count clusters, not sessions.
                val nEff = clusters(v.map { it.second }, h).coerceAtLeast(1)
                val se = dailySd / kotlin.math.sqrt(nEff.toDouble())
                SessionTypeResponse(t, v.size, mean, mean - baseline, significant = !m.madeByHardEfforts && se > 0 && kotlin.math.abs(mean - baseline) >= 2 * se)
            }
            .sortedByDescending { it.liftPct }

        if (windows.size < MIN_WINDOWS) {
            return MarkerInsight(m.name, m.description, m.unit, h, windows.size, baseline, emptyList(), emptyList(), sessionTypes, emptyList(), emptyList(), madeByHardEfforts = m.madeByHardEfforts)
        }

        // --- Correlations ------------------------------------------------------------------------
        val y = windows.map { it.response }
        val featureNames = windows.first().features.keys.toList()
        // Overlapping windows: only about one in (horizon / step) is independent.
        val nEff = (windows.size * STEP_DAYS / h).coerceAtLeast(3)
        // ~12 features are tested per marker: correct for multiple comparisons (Bonferroni) so a
        // season with no real relationship doesn't usually produce a "finding" by chance.
        val tested = featureNames.count { f ->
            val x = windows.map { it.features[f] ?: 0.0 }
            x.distinct().size >= 3 && x.max() - x.min() >= minMeaningfulRange(f)
        }.coerceAtLeast(1)
        val correlations = featureNames.mapNotNull { f ->
            val x = windows.map { it.features[f] ?: 0.0 }
            if (x.distinct().size < 3) return@mapNotNull null
            // Ranks magnify trivial differences (a few stray minutes in a zone); require real variation.
            if (x.max() - x.min() < minMeaningfulRange(f)) return@mapNotNull null
            val rho = Stats.spearman(x, y).takeIf { !it.isNaN() } ?: return@mapNotNull null
            val order = windows.indices.sortedBy { x[it] }
            val third = (order.size / 3).coerceAtLeast(1)
            FeatureCorrelation(
                feature = f, spearman = rho, windows = windows.size,
                responseTopThirdPct = order.takeLast(third).map { y[it] }.average(),
                responseBottomThirdPct = order.take(third).map { y[it] }.average(),
                significant = !m.madeByHardEfforts && isSignificant(rho, nEff, alpha = 0.05 / tested),
            )
        }.sortedByDescending { abs(it.spearman) }

        // --- Multivariate (ridge on standardised features) ---------------------------------------
        val mvFeatures = listOf(
            "Z1–2 hours (endurance)", "Z3 hours (tempo)", "Z4 hours (threshold)",
            "Z5+ hours (VO2max and above)", "Long rides (3 h+)", "Starting CTL (fitness)",
        )
        val multivariate = run {
            val cols = mvFeatures.map { f -> windows.map { it.features[f] ?: 0.0 } }
            val means = cols.map { it.average() }
            val sds = cols.map { Stats.stdDev(it) }
            if (sds.any { it.isNaN() || it == 0.0 }) return@run emptyList()
            val ySd = Stats.stdDev(y).takeIf { it > 0 } ?: return@run emptyList()
            val yMean = y.average()
            val rows = windows.indices.map { i -> DoubleArray(cols.size) { c -> (cols[c][i] - means[c]) / sds[c] } }
            val reg = Stats.ols(rows, y.map { (it - yMean) / ySd }, ridge = windows.size * 0.1) ?: return@run emptyList()
            mvFeatures.mapIndexed { i, f -> FeatureEffect(f, reg.coefficients[i + 1]) }.sortedByDescending { abs(it.standardizedBeta) }
        }

        // Non-overlapping best/worst blocks.
        fun pick(sorted: List<Window>): List<TrainingBlock> {
            val chosen = ArrayList<Window>()
            for (w in sorted) {
                if (chosen.none { abs(it.start - w.start) < h }) chosen += w
                if (chosen.size == 3) break
            }
            return chosen.map { it.block }
        }

        // --- Return per hour of each kind of training ------------------------------------------------
        // Same blocks, but features are hours of each training type (whole rides, as classified) plus
        // starting CTL and hours without power as controls, so each coefficient is "% marker change per
        // extra hour of this training in a block, the rest of the mix and your starting fitness held fixed".
        val typeEffects = if (m.madeByHardEfforts) emptyList() else run {
            val types = TrainingType.entries.filter { t ->
                val x = windows.map { it.typeHours.getValue(t) }
                x.distinct().size >= 3 && x.max() - x.min() >= 1.0
            }
            if (types.isEmpty()) return@run emptyList()
            // Controls: starting fitness, and hours ridden without power (commutes, mountain biking), so
            // that riding the model can't classify isn't silently credited to whatever it can.
            val unclassified = windows.map { it.unclassifiedHours }
            val controls = listOf(windows.map { it.features["Starting CTL (fitness)"] ?: 0.0 }) +
                (if (Stats.stdDev(unclassified).let { !it.isNaN() && it > 0 }) listOf(unclassified) else emptyList())
            val cols = types.map { t -> windows.map { it.typeHours.getValue(t) } } + controls
            val means = cols.map { it.average() }
            val sds = cols.map { Stats.stdDev(it) }
            val ySd = Stats.stdDev(y)
            if (sds.any { it.isNaN() || it == 0.0 } || ySd.isNaN() || ySd == 0.0) return@run emptyList()
            val yMean = y.average()
            val rows = windows.indices.map { i -> DoubleArray(cols.size) { c -> (cols[c][i] - means[c]) / sds[c] } }
            val reg = Stats.ols(rows, y.map { (it - yMean) / ySd }, ridge = windows.size * 0.1) ?: return@run emptyList()
            // Overlapping windows share most of their data: standard errors from the regression treat
            // them as independent, so widen by sqrt(windows / independent blocks).
            val inflate = kotlin.math.sqrt(windows.size.toDouble() / nEff)
            types.mapIndexed { i, t ->
                val scale = ySd / sds[i]
                val beta = reg.coefficients[i + 1] * scale
                val se = reg.standardErrors[i + 1] * scale * inflate
                val tStat = if (se > 0 && !se.isNaN()) abs(beta) / se else 0.0
                val hours = windows.sumOf { it.typeHours.getValue(t) }
                TypeEffect(
                    type = t,
                    meanHoursPerBlock = cols[i].average(),
                    perHourPct = beta,
                    stdErrPct = se,
                    tssPerHour = if (hours > 0) windows.sumOf { it.typeTss.getValue(t) } / hours else null,
                    evidence = when {
                        tStat >= 2.5 -> Evidence.CLEAR
                        tStat >= 1.5 -> Evidence.POSSIBLE
                        else -> Evidence.UNCLEAR
                    },
                )
            }.sortedByDescending { it.perHourPct }
        }

        return MarkerInsight(
            marker = m.name, description = m.description, unit = m.unit, horizonDays = h, windows = windows.size,
            baselineResponsePct = baseline,
            correlations = correlations,
            multivariate = multivariate,
            sessionTypes = sessionTypes,
            bestBlocks = pick(windows.sortedByDescending { it.response }),
            worstBlocks = pick(windows.sortedBy { it.response }),
            typeEffects = typeEffects,
            madeByHardEfforts = m.madeByHardEfforts,
        )
    }

    /** Smallest across-block range of a feature worth correlating. */
    const val SLEEP_FEATURE = "Average sleep (h/night)"

    private fun minMeaningfulRange(feature: String): Double = when {
        feature == SLEEP_FEATURE -> 0.3           // 20 min a night
        feature.contains("hours") -> 0.5          // 30 min of a zone over 4 weeks
        feature.contains("sessions") || feature.contains("rides") || feature == "Rides" -> 2.0
        feature.contains("TSS") -> 50.0
        feature.startsWith("%") -> 2.0
        else -> 0.0
    }

    /** Two-sided test of a (Spearman) correlation via t = r*sqrt((n-2)/(1-r^2)), df = n-2. */
    fun isSignificant(r: Double, n: Int, alpha: Double = 0.05): Boolean {
        if (n < 4 || r.isNaN()) return false
        val df = n - 2.0
        val t = abs(r) * kotlin.math.sqrt(df / (1 - r * r).coerceAtLeast(1e-12))
        return twoSidedP(t, df) < alpha
    }

    /** Two-sided p-value of Student's t: I_{df/(df+t^2)}(df/2, 1/2). */
    fun twoSidedP(t: Double, df: Double): Double = regIncBeta(df / (df + t * t), df / 2, 0.5)

    /** Regularized incomplete beta I_x(a, b) (continued fraction, Numerical Recipes). */
    private fun regIncBeta(x: Double, a: Double, b: Double): Double {
        if (x <= 0) return 0.0
        if (x >= 1) return 1.0
        val lnFront = lnGamma(a + b) - lnGamma(a) - lnGamma(b) + a * kotlin.math.ln(x) + b * kotlin.math.ln(1 - x)
        return if (x < (a + 1) / (a + b + 2)) kotlin.math.exp(lnFront) * betaCf(x, a, b) / a
        else 1 - kotlin.math.exp(lnFront) * betaCf(1 - x, b, a) / b
    }

    private fun betaCf(x: Double, a: Double, b: Double): Double {
        val tiny = 1e-30
        var c = 1.0; var d = 1 - (a + b) * x / (a + 1); if (abs(d) < tiny) d = tiny; d = 1 / d
        var h = d
        for (m in 1..300) {
            val m2 = 2 * m
            var aa = m * (b - m) * x / ((a + m2 - 1) * (a + m2))
            d = 1 + aa * d; if (abs(d) < tiny) d = tiny; c = 1 + aa / c; if (abs(c) < tiny) c = tiny; d = 1 / d; h *= d * c
            aa = -(a + m) * (a + b + m) * x / ((a + m2) * (a + m2 + 1))
            d = 1 + aa * d; if (abs(d) < tiny) d = tiny; c = 1 + aa / c; if (abs(c) < tiny) c = tiny; d = 1 / d
            val del = d * c; h *= del
            if (abs(del - 1) < 1e-12) break
        }
        return h
    }

    private fun lnGamma(z: Double): Double {
        val g = doubleArrayOf(76.18009172947146, -86.50532032941677, 24.01409824083091, -1.231739572450155, 0.1208650973866179e-2, -0.5395239384953e-5)
        var y = z; val tmp = z + 5.5 - (z + 0.5) * kotlin.math.ln(z + 5.5)
        var ser = 1.000000000190015
        for (c in g) { y += 1; ser += c / y }
        return -tmp + kotlin.math.ln(2.5066282746310005 * ser / z)
    }

    /** Distinct [span]-day periods containing at least one of [days] (sessions in one period share a response). */
    private fun clusters(days: List<Long>, span: Int): Int = days.map { Math.floorDiv(it, span.toLong()) }.distinct().size

    private val VOLUME_FEATURES = setOf("Total hours", "Total TSS", "Rides", "CTL ramp over block", "Starting CTL (fitness)")

    private val INTERVAL_TYPES = setOf(SessionType.SWEET_SPOT, SessionType.THRESHOLD, SessionType.VO2MAX, SessionType.ANAEROBIC)

    private fun headlines(markers: List<MarkerInsight>): List<String> = buildList {
        for (m in markers) {
            if (m.windows < MIN_WINDOWS || m.madeByHardEfforts) continue
            // Skip features that just restate the marker or are dominated by the fitness baseline.
            // Lead with the kind of training (zones, session types) - that's the actionable question -
            // then volume/load, which often moves with it.
            val candidates = m.correlations.filter { it.significant && abs(it.spearman) >= 0.3 && !it.feature.startsWith("Starting CTL") }
            // "What worked" = what preceded gains, so prefer the strongest positive association.
            val kind = candidates.firstOrNull { it.feature !in VOLUME_FEATURES && it.spearman > 0 }
                ?: candidates.firstOrNull { it.feature !in VOLUME_FEATURES }
            val volume = candidates.firstOrNull { it.feature in VOLUME_FEATURES }
            for (top in listOfNotNull(kind, volume)) {
                val dir = if (top.spearman > 0) "bigger" else "smaller"
                add(
                    "${m.marker}: 4-week blocks with more ${lowerFirst(top.feature)} were followed by $dir gains " +
                        "(ρ = ${"%.2f".format(top.spearman)}; top third ${signed(top.responseTopThirdPct)} vs bottom third ${signed(top.responseBottomThirdPct)})."
                )
            }
            m.sessionTypes.firstOrNull { it.significant && it.liftPct > 0 && it.sessions >= 5 }?.let {
                add("${m.marker}: in the 4 weeks after ${it.type.label.lowercase()} sessions it changed ${signed(it.meanResponsePct)}, ${signed(it.liftPct)} vs your typical 4-week change (${it.sessions} sessions).")
            }
            m.bestBlocks.firstOrNull()?.let { b ->
                val start = LocalDate.ofEpochDay(b.startDay)
                val mix = b.sessionCounts.entries.sortedByDescending { it.value }.take(3).joinToString { "${it.value}× ${it.key.label.lowercase()}" }
                add("${m.marker}: your best block started $start (${signed(b.responsePct)}): ${"%.1f".format(b.hours)} h, ${b.tss.toInt()} TSS, $mix.")
            }
        }
    }

    /** "Total hours" -> "total hours", but keep "Z3 hours" as is. */
    private fun lowerFirst(s: String) = if (s.length > 1 && s[1].isLowerCase()) s.replaceFirstChar { it.lowercase() } else s

    private fun signed(pct: Double) = (if (pct >= 0) "+" else "") + "%.1f%%".format(pct)

    /** Carry the last known value forward each day, for at most [maxCarryDays] (stale is unknown). */
    private fun stepSeries(points: List<TrendPoint>, from: Long, to: Long, maxCarryDays: Long): Map<Long, Double> {
        if (points.isEmpty()) return emptyMap()
        val sorted = points.sortedBy { it.epochDay }
        val out = HashMap<Long, Double>()
        var i = 0
        var cur: TrendPoint? = null
        for (d in from..to) {
            while (i < sorted.size && sorted[i].epochDay <= d) { cur = sorted[i]; i++ }
            cur?.takeIf { d - it.epochDay <= maxCarryDays }?.let { out[d] = it.value }
        }
        return out
    }

    private fun rollingMedianSeries(points: List<TrendPoint>, days: Int, minPoints: Int, from: Long, to: Long): Map<Long, Double> {
        val out = HashMap<Long, Double>()
        // Sliding window over day-sorted points (a per-day scan of all points was quadratic).
        val sorted = points.sortedBy { it.epochDay }
        var lo = 0; var hi = 0
        for (d in from..to) {
            while (hi < sorted.size && sorted[hi].epochDay <= d) hi++
            while (lo < hi && sorted[lo].epochDay < d - days + 1) lo++
            if (hi - lo >= minPoints) out[d] = Stats.median(sorted.subList(lo, hi).map { it.value })
        }
        return out
    }
}
