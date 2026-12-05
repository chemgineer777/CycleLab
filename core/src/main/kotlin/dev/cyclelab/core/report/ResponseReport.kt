package dev.cyclelab.core.report

import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.insights.InsightsAnalyzer
import dev.cyclelab.core.insights.MarkerInsight
import dev.cyclelab.core.insights.TrainingBlock
import dev.cyclelab.core.response.ResponseModelReport
import dev.cyclelab.core.util.EpochDays
import dev.cyclelab.core.util.Num
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The "training response report": which kinds of training went with this rider's biggest gains, with
 * the numbers behind every claim (how many blocks, how many of them independent, p-values after the
 * multiple-comparison correction, confidence intervals) and caveats measured from the rider's own data.
 *
 * Built entirely from [FitnessReport] by fixed rules: no AI, no network. Pure Kotlin (KMP-portable).
 */
data class ResponseReport(
    val firstDay: Long,
    val lastDay: Long,
    val rides: Int,
    val ridesWithPower: Int,
    val hours: Double,
    val months: Double,
    val eftpStart: Double?,
    val eftpNow: Double?,
    val eftpSeries: List<Pair<Long, Double>>,
    /** One sentence summing up what the history shows, honest when it shows nothing. */
    val verdict: String,
    val markers: List<MarkerSection>,
    val trust: List<TrustNote>,
    val method: List<String>,
    /** The per-ride training-response model (all four ride measures); null until there's enough history. */
    val model: ResponseModelReport? = null,
    /** The same model on the last 12 months only; its findings are early signs at most. */
    val recentModel: ResponseModelReport? = null,
    /** Next-morning HRV / resting HR after each session type; null without enough wellness data. */
    val recovery: RecoveryCost? = null,
    /** Short plain-language summary under the title. */
    val lede: String = verdict,
    /** Numbered findings, plain language, most useful first. */
    val findings: List<Finding> = emptyList(),
    /** Hours per 4-week block in each power zone (and without power), for the training chart. */
    val zoneBlocks: List<ZoneBlock> = emptyList(),
    /** Each fitness measure over time, adjusted to one setup, for the small charts. */
    val trends: List<MeasureTrend> = emptyList(),
    /** False when the looser tests were used (comparison only). */
    val strict: Boolean = true,
    /** Share of hours with power, 0..1. */
    val powerShare: Double = 0.0,
)

data class Finding(val title: String, val body: String)

/** One 4-week block of training: hours in [ZoneBlock.ZONES] order, then hours without power. */
data class ZoneBlock(val startDay: Long, val hours: List<Double>, val noPowerHours: Double) {
    companion object {
        /** Coggan zones grouped like the model's dose: Z1-2, Z3, Z4, Z5, Z6-7. */
        val ZONES = listOf("Aerobic", "Tempo", "Threshold", "VO2max", "Anaerobic")
    }
}

/** One measure's per-ride values (adjusted to the main setup) and its 28-day rolling median. */
data class MeasureTrend(
    val title: String,
    val unit: String,
    val higherIsBetter: Boolean,
    val points: List<Pair<Long, Double>>,
    val rolling: List<Pair<Long, Double>>,
    val note: String,
)

data class MarkerSection(
    val name: String,
    val description: String,
    val horizonDays: Int,
    /** 4-week blocks analysed (stepping weekly, so they overlap). */
    val blocks: Int,
    /** Roughly independent blocks: blocks × step / horizon. */
    val independentBlocks: Int,
    val baselinePct: Double?,
    val typeEffects: List<TypeRow>,
    val correlations: List<CorrelationRow>,
    /** How many features were tested (the Bonferroni divisor). */
    val featuresTested: Int,
    val best: TrainingBlock?,
    val worst: TrainingBlock?,
    /** Best-effort marker: shown as a trend, never used to judge training (see [MarkerInsight.madeByHardEfforts]). */
    val madeByHardEfforts: Boolean = false,
)

/** Change in the marker (%) per hour of this training type in a 4-week block, ±95% CI half-width. */
data class TypeRow(val label: String, val perHourPct: Double, val ci95: Double, val hoursPerBlock: Double, val evidence: Evidence)

data class CorrelationRow(
    val feature: String,
    val rho: Double,
    /** Two-sided p with effective N, before correction. */
    val p: Double,
    /** Bonferroni-adjusted across [MarkerSection.featuresTested]. */
    val pAdjusted: Double,
    val topThirdPct: Double,
    val bottomThirdPct: Double,
    val significant: Boolean,
)

enum class TrustLevel { OK, WARN }

data class TrustNote(val level: TrustLevel, val title: String, val detail: String)

object ResponseReportBuilder {
    private const val STEP_DAYS = 7

    fun build(r: FitnessReport, strict: Boolean = r.strictTests): ResponseReport? {
        val rides = r.rides.filter { !it.excluded }.sortedBy { it.epochDay }
        if (rides.isEmpty()) return null
        val first = rides.first().epochDay
        val last = rides.last().epochDay
        // Early estimates are built from too few hard efforts and climb as data arrives, not as fitness
        // does: chart only estimates backed by genuine hard efforts when there are any.
        val confident = r.cpHistory.filter { it.confident && it.eftp > 0 }
        val eftp = (confident.takeIf { it.size >= 2 } ?: r.cpHistory.filter { it.eftp > 0 }).map { it.epochDay to it.eftp }
        val markers = r.insights.markers.map { section(it, strict) }
        val trends = ReportTrends.trends(r)
        val findings = ReportFindings.findings(r, markers, trends, strict)
        val hoursAll = rides.sumOf { it.movingMin }

        return ResponseReport(
            firstDay = first, lastDay = last, rides = rides.size,
            ridesWithPower = rides.count { it.normalizedPower != null && !it.powerIgnored },
            hours = rides.sumOf { it.movingMin } / 60.0,
            months = (last - first) / 30.44,
            eftpStart = eftp.firstOrNull()?.second, eftpNow = eftp.lastOrNull()?.second,
            eftpSeries = eftp,
            verdict = verdict(markers),
            lede = ReportFindings.lede(findings, r, strict),
            findings = findings,
            zoneBlocks = ReportTrends.zoneBlocks(rides),
            trends = trends,
            strict = strict,
            powerShare = if (hoursAll > 0) rides.filter { it.normalizedPower != null && !it.powerIgnored }.sumOf { it.movingMin } / hoursAll else 0.0,
            markers = markers,
            trust = trust(r, markers),
            recovery = r.wellness?.let { w -> RecoveryCostAnalyzer.analyze(rides, w.hrv, w.restingHr) },
            method = listOf(
                "Your history is cut into 4-week blocks, starting a new one every week, so neighbouring blocks overlap.",
                "For each block, each fitness marker is compared with its value one week after the block ends (adaptations take time to show).",
                "\"Return per hour\" comes from a multiple regression across blocks: the change per hour of one kind of training, holding the others, your starting fitness and any riding without power fixed. Each ride counts as a whole toward its kind of training. The ± range is a 95% confidence interval.",
                "Markers that need an all-out effort (eFTP, 5-min power) only use efforts that heart rate confirms were all-out: average HR within 5% of what you typically hold in your best efforts of that length. The heart-rate markers (HR at a fixed power, HR rise into efforts, HR recovery) come from ordinary rides and need no test.",
                "Correlations are Spearman rank correlations. Because blocks overlap, only about one in four is independent, and p-values use that smaller number. They are then multiplied by the number of features tested (Bonferroni), so a chance pattern rarely passes.",
                "Evidence is \"clear\" at 2.5 standard errors from zero, \"possible\" at 1.5 to 2.5, otherwise \"unclear\".",
                "\"What the model learned\" works ride by ride instead of block by block: each steady ride's efficiency, heart rate at a fixed power, aerobic drift and power fade are explained by the hours of each kind of training in the previous 6 weeks, how tired you were going in, your level before that, and the ride's conditions (heat, indoors, intensity, length, climbing).",
                "Recent rides count more: a ride a year older than your latest weighs half as much, because what works can change as you get fitter. An \"early sign\" points one way but isn't clear of chance yet: in simulated riders whose training made no difference, about 1 in 5 still showed one (more if they chose sessions by how they felt).",
                "Its ranges come from re-running it with your training calendar slid against your rides by whole weeks, which shows how big an effect chance alone produces when form drifts. It is also tested on later 4-week periods it hadn't seen.",
                "All of this is computed on your phone from your own rides by fixed formulas; nothing is sent anywhere.",
            ),
            model = r.trainingResponse,
            recentModel = r.trainingResponseRecent,
        )
    }

    private fun section(m: MarkerInsight, strict: Boolean = true): MarkerSection {
        val nEff = max(3, m.windows * STEP_DAYS / m.horizonDays)
        val tested = max(1, m.correlations.size)
        val cors = m.correlations.map { c ->
            val df = nEff - 2.0
            val p = if (df < 1 || c.spearman.isNaN()) 1.0 else {
                val t = abs(c.spearman) * sqrt(df / (1 - c.spearman * c.spearman).coerceAtLeast(1e-12))
                InsightsAnalyzer.twoSidedP(t, df)
            }
            // Looser tests: p before the correction for testing every feature.
            CorrelationRow(c.feature, c.spearman, p, (p * tested).coerceAtMost(1.0), c.responseTopThirdPct, c.responseBottomThirdPct,
                if (strict) c.significant else p < 0.05)
        }
        return MarkerSection(
            name = m.marker, description = m.description, horizonDays = m.horizonDays,
            blocks = m.windows, independentBlocks = nEff, baselinePct = m.baselineResponsePct,
            typeEffects = m.typeEffects.map {
                val ev = if (strict) it.evidence else {
                    val t = if (it.stdErrPct > 0) abs(it.perHourPct) / it.stdErrPct else 0.0
                    when { t >= 1.96 -> Evidence.CLEAR; t >= 1.645 -> Evidence.POSSIBLE; else -> Evidence.UNCLEAR }
                }
                TypeRow(it.type.label, it.perHourPct, 1.96 * it.stdErrPct, it.meanHoursPerBlock, ev)
            },
            correlations = cors, featuresTested = tested,
            best = m.bestBlocks.firstOrNull(), worst = m.worstBlocks.firstOrNull(),
            madeByHardEfforts = strict && m.madeByHardEfforts,
        )
    }

    private fun verdict(markers: List<MarkerSection>): String {
        val enough = markers.filter { it.blocks >= 8 }
        if (enough.isEmpty()) return "There isn't enough history yet to say what works for you: it needs roughly 3 months or more of rides with power and heart rate."
        // eFTP and 5-min power are produced by the hard sessions themselves, so they never decide this.
        val usable = enough.filter { !it.madeByHardEfforts }
        if (usable.isEmpty()) return "Only eFTP and 5-min power have enough history so far, and interval sessions produce those numbers themselves, so they can't show which training worked. Aerobic efficiency needs more steady rides with power and heart rate."
        data class Lead(val marker: String, val row: TypeRow)
        val leads = usable.flatMap { m -> m.typeEffects.filter { it.evidence.graded }.map { Lead(m.name, it) } }
            .sortedWith(compareBy<Lead>({ it.row.evidence.ordinal }, { -abs(it.row.perHourPct) }))
        val sigCors = usable.sumOf { m -> m.correlations.count { it.significant } }
        if (leads.isEmpty() && sigCors == 0) {
            val blocks = usable.maxOf { it.independentBlocks }
            return "No kind of training stands out yet. Across about $blocks independent 4-week blocks, every difference is small enough to be chance."
        }
        if (leads.isEmpty()) return "A few training features track your gains (see the correlations), but no single kind of training has a measurable return per hour yet."
        val top = leads.first()
        val dir = if (top.row.perHourPct > 0) "went with the biggest gains in" else "went with falls in"
        val strength = if (top.row.evidence == Evidence.CLEAR) "clear evidence" else "possible, not yet conclusive"
        val more = leads.drop(1).take(2).joinToString("; ") { "${it.row.label.lowercase()} for ${it.marker} (${it.row.evidence.label.lowercase()})" }
        return "${top.row.label} $dir your ${top.marker}: ${Num.signed(top.row.perHourPct, 1)}% per hour in a 4-week block ($strength)." +
            (if (more.isNotEmpty()) " Also: $more." else "")
    }

    private fun durationLabel(sec: Int): String = if (sec % 60 == 0) "${sec / 60}-min" else "${sec}-s"

    private fun trust(r: FitnessReport, markers: List<MarkerSection>): List<TrustNote> {
        val out = ArrayList<TrustNote>()
        val rides = r.rides.filter { !it.excluded }.sortedBy { it.epochDay }
        val nEff = markers.maxOfOrNull { it.independentBlocks } ?: 0
        out += TrustNote(
            if (nEff >= 12) TrustLevel.OK else TrustLevel.WARN, "About $nEff independent blocks",
            if (nEff >= 12) "Enough to detect a strong effect; a modest one can still hide in the noise."
            else "That's a small sample. Only strong effects can show up, and one unusual month can sway the results.",
        )
        // Gaps (illness, travel, injury).
        val gaps = rides.zipWithNext().map { (a, b) -> a.epochDay to (b.epochDay - a.epochDay) }.filter { it.second >= 10 }
        if (gaps.isNotEmpty()) {
            val longest = gaps.maxBy { it.second }
            out += TrustNote(TrustLevel.WARN, "${gaps.size} break${if (gaps.size == 1) "" else "s"} of 10+ days",
                "The longest was ${longest.second} days from ${EpochDays.toIso(longest.first)}. Fitness lost to illness or time off lands in whichever block came before, which can make that training look worse than it was.")
        }
        // FTP changes shift zone boundaries.
        val ftps = rides.map { it.ftpUsed }.filter { it > 0 }
        val changes = ftps.zipWithNext().count { (a, b) -> abs(b - a) / a > 0.03 }
        if (changes > 0) out += TrustNote(TrustLevel.WARN, "FTP moved $changes time${if (changes == 1) "" else "s"}",
            "Zone hours are measured against the FTP of the day. After a retest, the same ride can move zones, so the zone features shift a little.")
        // Season: most blocks in one part of the year.
        val monthsCovered = rides.map { EpochDays.toIso(it.epochDay).substring(5, 7) }.distinct().size
        if (monthsCovered < 10) out += TrustNote(TrustLevel.WARN, "Only $monthsCovered calendar months covered",
            "Training type and season go together (base in winter, racing in summer), so a type can get credit for a seasonal rise.")
        // Rides without power have no training type: they count toward load but not toward any kind.
        val hours = rides.sumOf { it.movingMin }
        val noPowerHours = rides.filter { it.normalizedPower == null || it.powerIgnored }.sumOf { it.movingMin }
        if (hours > 0 && noPowerHours / hours >= 0.2) out += TrustNote(TrustLevel.WARN,
            "${Num.fixed(noPowerHours / hours * 100, 0)}% of your riding has no power",
            "Those rides (${Num.fixed(noPowerHours / 60, 0)} h) count toward your load and are held fixed in the comparisons, but they can't be sorted into a kind of training, so what they did for you can't be credited to one.")
        // A single best effort far above everything around it can carry a finding on its own.
        val standout = r.standoutEfforts.filter { s -> rides.any { it.id == s.rideId } }
        if (standout.isNotEmpty()) {
            val list = standout.take(3).joinToString("; ") { e ->
                "${EpochDays.toIso(e.epochDay)}: ${durationLabel(e.durationSec)} ${e.watts} W, ${Num.fixed(e.marginPct, 0)}% above any other ride within 6 months (${e.nextBestWatts} W)"
            }
            out += TrustNote(TrustLevel.WARN,
                "${standout.size} ride${if (standout.size == 1) "" else "s"} far above everything around ${if (standout.size == 1) "it" else "them"}",
                "$list. If the power meter read high that day, open the ride and choose \"Ignore power data\": one effort like this sets eFTP and 5-min power for weeks and can make the training before it look better than it was.")
        }
        // Best-effort markers.
        out += TrustNote(TrustLevel.WARN, "eFTP and 5-min power only move when you go hard",
            "Interval sessions produce the very efforts these are measured from, so a block of intervals always looks good on them. They're shown as trends only and don't decide which training worked; the heart-rate and efficiency markers do.")
        val indoorShare = rides.count { it.indoor }.toDouble() / rides.size
        if (indoorShare > 0.15) out += TrustNote(TrustLevel.OK, "${Num.fixed(indoorShare * 100, 0)}% of rides indoors",
            "Efficiency is corrected for indoor riding, heat and intensity before it's compared.")
        out += TrustNote(TrustLevel.OK, "Association, not proof",
            "This shows what went with your gains in your own history. Treat a clear result as something to try on purpose, then check it here again.")
        return out
    }
}
