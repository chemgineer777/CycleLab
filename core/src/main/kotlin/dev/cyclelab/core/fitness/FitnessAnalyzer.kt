package dev.cyclelab.core.fitness

import dev.cyclelab.core.coach.CoachAnalyzer
import dev.cyclelab.core.coach.PlanSnapshot
import dev.cyclelab.core.wellness.ReadinessAnalyzer
import dev.cyclelab.core.wellness.WellnessDay
import dev.cyclelab.core.insights.InsightsAnalyzer
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.response.ResponseModel
import dev.cyclelab.core.response.ZoneDose
import dev.cyclelab.core.response.ResponseRide
import dev.cyclelab.core.metrics.AthleteThresholds
import dev.cyclelab.core.metrics.RideMetrics
import dev.cyclelab.core.metrics.ThresholdMetrics
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.util.Stats
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/** A ride with its derived metrics and the day it happened on. */
class DatedRide(val day: Long, val metrics: RideMetrics) {
    val summary: RideSummary get() = metrics.summary
}

/**
 * Cross-ride analysis: thresholds over time, training load, fitness trends,
 * temperature and fatigue effects, and "what worked" insights.
 */
object FitnessAnalyzer {
    private const val CP_MIN_DUR = 180
    private const val CP_MAX_DUR = 1800
    private const val EF_ROLLING_DAYS = 28
    private const val RECENT_DAYS = 42
    /** A real all-out 3-6 min effort sits well above CP; endurance surges don't. */
    private const val MIN_CREDIBLE_WPRIME = 6000.0
    /** Look-back for the "what worked" fitness markers. */
    private const val MARKER_WINDOW_DAYS = 28

    fun analyze(
        summaries: List<RideSummary>,
        rawSettings: AthleteSettings = AthleteSettings(),
        today: LocalDate? = null,
        /** Daily wellness (HRV, resting HR, sleep, weight) - optional; everything works without it. */
        wellness: List<WellnessDay> = emptyList(),
        /** Week plans you adopted, for "planned vs done". */
        plans: List<PlanSnapshot> = emptyList(),
        /** False = the training-response model's looser tests, for comparison only (see [ResponseModel.analyze]). */
        strictTests: Boolean = true,
    ): FitnessReport {
        // Ignore impossible user values (0 W FTP, 0 kg) rather than letting them produce NaN/Infinity.
        val settings = rawSettings.copy(
            ftpOverride = rawSettings.ftpOverride?.takeIf { it in 30.0..1000.0 },
            weightKg = rawSettings.weightKg?.takeIf { it in 20.0..250.0 },
            maxHrOverride = rawSettings.maxHrOverride?.takeIf { it in 80.0..250.0 },
            thresholdHrOverride = rawSettings.thresholdHrOverride?.takeIf { it in 60.0..240.0 },
            ftpHistory = rawSettings.ftpHistory.filter { it.ftp in 30.0..1000.0 },
            rollingWindowDays = rawSettings.rollingWindowDays.coerceIn(7, 730),
            hrReferencePower = rawSettings.hrReferencePower?.takeIf { it in 50.0..600.0 },
            weeklyHoursAvailable = rawSettings.weeklyHoursAvailable?.takeIf { it in 1.0..40.0 },
        )
        val zone = ZoneId.of(settings.zoneId)
        // User choices: rides with bad power are analysed from HR only; excluded rides are left out
        // of every calculation (but still listed, so they can be restored).
        val unique = summaries.distinctBy { it.id }.map { if (it.id in settings.powerIgnoredRideIds) withoutPower(it) else it }
        val excludedSummaries = unique.filter { it.id in settings.excludedRideIds }
        val rides = dedupeOverlapping(unique.filter { it.id !in settings.excludedRideIds }).sortedBy { it.startEpochSec }
        // A ride belongs to the local day it was ridden on (device-recorded offset), so travelling -
        // or the phone changing zone - doesn't move history around. Older files without it use [zone].
        val days = rides.map { dayOf(it, zone) }
        val endDay = maxOf(today?.toEpochDay() ?: LocalDate.now(zone).toEpochDay(), days.maxOrNull() ?: 0L)
        val window = settings.rollingWindowDays
        val byDay = DayIndex(days)

        // ---- Thresholds over time ------------------------------------------------------------
        val rollingCurves = LinkedHashMap<Long, Map<Int, Int>>() // day -> rolling mean-max curve
        val cpHistory = ArrayList<CpEstimate>()
        var lastCredible: CpEstimate? = null
        for (d in days.distinct()) {
            val inWindow = byDay.between(d - window + 1, d).filter { rides[it].hasPower }
            val curve = maxCurve(inWindow.map { rides[it].mmp })
            rollingCurves[d] = curve
            if (inWindow.size < 3) continue
            val raw = fitCp(curve, d) ?: continue
            // A credible fit needs genuinely hard short efforts (a real W'). Without them - e.g. easy
            // rides after a break - the "best efforts" are just endurance pace, so instead of
            // collapsing to that, let the last credible value decay ~1%/week (floor 70%).
            val credible = raw.cp != null && (raw.wPrimeJ ?: 0.0) >= MIN_CREDIBLE_WPRIME &&
                curve.any { (t, w) -> t in CP_MIN_DUR..360 && w >= 1.2 * raw.cp }
            val anchor = lastCredible
            cpHistory += if (credible) raw.copy(confident = true) else if (anchor == null) raw else {
                val weeks = (d - anchor.epochDay) / 7.0
                val floor = anchor.eftp * maxOf(0.7, 1 - 0.01 * weeks)
                if (raw.eftp >= floor) raw
                else raw.copy(eftp = floor, cp = null, wPrimeJ = null, source = "decayed from ${LocalDate.ofEpochDay(anchor.epochDay)} (no recent hard efforts)")
            }
            if (credible) lastCredible = raw
        }

        fun eftpAt(day: Long): CpEstimate? = cpHistory.lastOrNull { it.epochDay <= day } ?: cpHistory.firstOrNull()

        val latestDeviceFtp = rides.lastOrNull { it.deviceFtp != null }?.deviceFtp?.toDouble()
        val history = settings.ftpHistory.sortedBy { it.epochDay }
        val overrideFrom = settings.ftpOverrideFromDay ?: Long.MIN_VALUE
        fun ftpAt(day: Long): Double = settings.ftpOverride?.takeIf { day >= overrideFrom }
            ?: (history.lastOrNull { it.epochDay <= day } ?: history.firstOrNull())?.ftp
            ?: eftpAt(day)?.eftp ?: latestDeviceFtp ?: settings.fallbackFtp

        val (maxHr, maxHrSource) = estimateMaxHr(rides, days, endDay, settings)
        val (lthr, lthrSource) = estimateLthr(rides, days, endDay, settings)
        val wellnessWeight = wellness.lastOrNull { it.sanitised().weightKg != null && it.epochDay <= endDay }?.sanitised()?.weightKg
        val weight = settings.weightKg ?: wellnessWeight ?: rides.lastOrNull { it.deviceWeightKg != null }?.deviceWeightKg

        // ---- Per-ride derived metrics ---------------------------------------------------------
        val dated = rides.mapIndexed { i, s ->
            val t = AthleteThresholds(ftp = ftpAt(days[i]), thresholdHr = lthr, maxHr = maxHr, weightKg = weight)
            DatedRide(days[i], ThresholdMetrics.compute(s, t))
        }

        // ---- Training load (performance management chart) -------------------------------------
        val pmc = performanceManagement(dated, endDay)
        val ctlByDay = pmc.associate { it.epochDay to it.ctl }

        // ---- Fitness markers --------------------------------------------------------------------
        val best5 = rollingCurves.mapNotNull { (d, c) -> c[300]?.let { TrendPoint(d, it.toDouble()) } }
        val vo2 = if (weight != null) best5.map { TrendPoint(it.epochDay, vo2MaxFromFiveMin(it.value, weight)) } else emptyList()
        val deviceVo2 = dated.mapNotNull { r -> r.summary.deviceVo2Max?.let { TrendPoint(r.day, it) } }

        val efByRide = normalizedEfficiencyByRide(dated, pmc.associate { it.epochDay to it.ctl })
        val efPoints = efByRide.map { (r, ef) -> TrendPoint(r.day, ef) }
        val efRolling = rollingMedian(efPoints, EF_ROLLING_DAYS, minPoints = 3, fromDay = days.firstOrNull() ?: endDay, toDay = endDay)

        // ---- Temperature & fatigue --------------------------------------------------------------
        val (refPower, refBasis) = referencePower(dated, ftpAt(endDay), settings.hrReferencePower) ?: (null to null)
        val temperature = temperatureAnalysis(dated, refPower, ctlByDay)
        val hrAtRef = if (refPower == null) emptyList() else dated.mapNotNull { r ->
            val hr = hrAtReference(r, refPower) ?: return@mapNotNull null
            val temp = r.summary.avgTempC
            val corr = if (temperature.hrPerDegC != null && temp != null) temperature.hrPerDegC * (temp - 15.0) else 0.0
            TrendPoint(r.day, hr - corr)
        }
        val fatigue = fatigueAnalysis(dated, rollingCurves, endDay)

        // ---- Power curves ---------------------------------------------------------------------
        fun ridesBetween(from: Long, to: Long) = dated.filter { it.day in from..to }
        val recentRides = ridesBetween(endDay - RECENT_DAYS + 1, endDay)
        val previousRides = ridesBetween(endDay - 2 * RECENT_DAYS + 1, endDay - RECENT_DAYS)
        val recent = maxCurve(recentRides.map { it.summary.mmp })
        val previous = maxCurve(previousRides.map { it.summary.mmp })
        val allTime = maxCurve(dated.map { it.summary.mmp })

        val lastPmc = pmc.lastOrNull()
        val latestCp = cpHistory.lastOrNull()
        val currentFtp = ftpAt(endDay)
        val current = CurrentThresholds(
            ftp = currentFtp,
            ftpSource = when {
                settings.ftpOverride != null && endDay >= overrideFrom ->
                    settings.ftpOverrideFromDay?.let { "Set manually, used from ${LocalDate.ofEpochDay(it)}" } ?: "Set manually"
                history.isNotEmpty() -> "From your FTP history"
                latestCp != null -> "Estimated: ${latestCp.source}" + if (latestCp.cp != null) ", last $window days" else ""
                latestDeviceFtp != null -> "From Garmin device settings"
                else -> "Default - add rides with power or set it manually"
            },
            thresholdHr = lthr,
            thresholdHrSource = lthrSource,
            maxHr = maxHr,
            maxHrSource = maxHrSource,
            weightKg = weight,
            cp = latestCp?.cp,
            wPrimeJ = latestCp?.wPrimeJ,
            vo2MaxEstimate = vo2.lastOrNull()?.value,
            deviceVo2Max = deviceVo2.lastOrNull()?.value,
            ctl = lastPmc?.ctl,
            atl = lastPmc?.atl,
            tsb = lastPmc?.tsb,
        )

        val efAdjusted = efPoints
        // "What worked" needs markers that can fall as well as rise, on time: a 60-day rolling best
        // hides a decline for two months and then books it against whatever training came later.
        // So use only credible CP fits (genuine hard efforts) over a short window, and best 5-min
        // power over the same window.
        val shortCp = ArrayList<TrendPoint>()
        val shortBest5 = ArrayList<TrendPoint>()
        // Heart rate confirms an effort was all-out: its average HR must be close to what you typically
        // hold in your best efforts of that length (not your sprint max HR). Rides without HR can't be
        // checked and count as before.
        val allOut = AllOutCheck(rides)
        for (d in days.distinct()) {
            val inWin = byDay.between(d - MARKER_WINDOW_DAYS + 1, d).filter { rides[it].hasPower && allOut.confirmed(rides[it]) }
            if (inWin.isEmpty()) continue
            val curve = maxCurve(inWin.map { rides[it].mmp })
            // Only a window that contains a genuinely hard 5-min effort says anything about 5-min
            // fitness; otherwise the "best" is just endurance pace and the marker swings wildly.
            val p5 = curve[300]
            val p20 = curve[1200]
            if (p5 != null && (p20 == null || p5 >= 1.1 * p20)) shortBest5 += TrendPoint(d, p5.toDouble())
            val fit = fitCp(curve, d) ?: continue
            if (fit.cp != null && (fit.wPrimeJ ?: 0.0) >= MIN_CREDIBLE_WPRIME && curve.any { (t, w) -> t in CP_MIN_DUR..360 && w >= 1.2 * fit.cp }) {
                shortCp += TrendPoint(d, fit.cp)
            }
        }
        val kinetics = HrKineticsNorm.byRide(dated)
        val insights = InsightsAnalyzer.analyze(
            hrAtRefPoints = hrAtRef,
            onsetPoints = dated.mapNotNull { r -> kinetics[r.summary.id]?.onsetRiseBpm?.let { TrendPoint(r.day, it) } },
            recoveryPoints = dated.mapNotNull { r -> kinetics[r.summary.id]?.recoveryDropBpm?.let { TrendPoint(r.day, it) } },
            rides = dated,
            eftpMarker = shortCp,
            efPoints = efAdjusted,
            best5 = shortBest5,
            pmc = pmc,
            endDay = endDay,
            sleepByDay = wellness.mapNotNull { w -> w.sanitised().sleepHours?.let { w.epochDay to it } }.toMap(),
        )

        val refHr = PowerAtHr.reference(dated.map { it.summary })
        val responseInput = responseRides(dated, refPower, refHr)
        val report = FitnessReport(
            generatedEpochSec = Instant.now().epochSecond,
            current = current,
            rides = (dated.map { it.toRow(settings) } + excludedSummaries.map { s ->
                val d = dayOf(s, zone)
                DatedRide(d, ThresholdMetrics.compute(s, AthleteThresholds(ftp = ftpAt(d), thresholdHr = lthr, maxHr = maxHr, weightKg = weight)))
                    .toRow(settings).copy(excluded = true)
            }).sortedBy { it.startEpochSec },
            pmc = pmc,
            cpHistory = cpHistory,
            vo2MaxEstimate = vo2,
            deviceVo2Max = deviceVo2,
            best5MinRolling = best5,
            efficiency = efPoints,
            efficiencyRolling = efRolling,
            referencePower = refPower,
            referencePowerBasis = refBasis,
            hrAtReferencePower = hrAtRef,
            weekly = weekly(dated),
            powerCurveRecent = recent,
            powerCurvePrevious = previous,
            powerCurveAllTime = allTime,
            powerCurveRecentRides = curveSources(recentRides),
            powerCurvePreviousRides = curveSources(previousRides),
            powerCurveAllTimeRides = curveSources(dated),
            temperature = temperature,
            fatigue = fatigue,
            insights = insights,
            wellness = ReadinessAnalyzer.report(wellness, endDay - 365, endDay),
            readinessTrend = ReadinessAnalyzer.trend(endDay - 89, endDay, pmc, wellness),
            powerMeters = PowerMeterGuard.analyze(dated, normalizedEfficiencyByRide(dated, pmc.associate { it.epochDay to it.ctl }, adjustIntensity = false)),
            trainingResponse = ResponseModel.analyze(responseInput, halfLifeDays = ResponseModel.DEFAULT_HALF_LIFE_DAYS, strict = strictTests),
            trainingResponseRecent = ResponseModel.recentLook(responseInput, strict = strictTests),
            measureTrends = responseInput.flatMap { r ->
                dev.cyclelab.core.response.Outcome.entries.mapNotNull { o ->
                    ResponseModel.valueOf(r, o)?.let { MeasurePoint(r.day, o, it, r.setup) }
                }
            },
            powerAtHrReference = refHr,
            strictTests = strictTests,
            standoutEfforts = StandoutEfforts.find(dated.filter { it.summary.hasPower }.map { StandoutEfforts.Effort(it.summary.id, it.day, it.summary.mmp) }),
        )
        return report.copy(coach = CoachAnalyzer.analyze(report, dated, settings, endDay, wellness, plans))
    }

    // ---------------------------------------------------------------------------------------------

    /** For each duration, the ride holding the best power (the earliest one on a tie). Same points as [maxCurve]. */
    fun curveSources(rides: List<DatedRide>): Map<Int, String> {
        val best = HashMap<Int, Int>()
        val src = HashMap<Int, String>()
        for (r in rides.sortedBy { it.summary.startEpochSec }) for ((d, w) in r.summary.mmp) {
            if (w > (best[d] ?: 0)) { best[d] = w; src[d] = r.summary.id }
        }
        return src
    }

    fun maxCurve(curves: List<Map<Int, Int>>): Map<Int, Int> {
        val out = sortedMapOf<Int, Int>()
        for (c in curves) for ((d, w) in c) if (w > (out[d] ?: 0)) out[d] = w
        return out
    }

    /**
     * Two-parameter critical power (P = CP + W'/t) over the 3-30 min mean-max curve.
     *
     * The curve only touches your true limit at durations you actually rode all-out; elsewhere
     * it sags (your best 4 min sits inside a 5-min effort; best 30 min is a 20-min effort plus
     * easy riding). Least squares over everything would be dragged down by those points, so we
     * find the upper envelope: every pair of points defines a candidate curve; keep candidates
     * no point rises above, choose the one most points lie on, then refit on those points.
     * Falls back to 95% of best 20 min when no plausible fit exists.
     */
    fun fitCp(curve: Map<Int, Int>, day: Long): CpEstimate? {
        val pts = curve.filterKeys { it in CP_MIN_DUR..CP_MAX_DUR }.toList().sortedBy { it.first }
        var bestSupport: List<Pair<Int, Int>>? = null
        var bestViolations = Int.MAX_VALUE
        for (i in pts.indices) for (j in i + 1 until pts.size) {
            val (t1, p1) = pts[i]; val (t2, p2) = pts[j]
            val cp = (p2.toDouble() * t2 - p1.toDouble() * t1) / (t2 - t1)
            val wp = p1.toDouble() * t1 - cp * t1
            if (cp <= 0 || wp <= 0) continue
            fun model(t: Int) = cp + wp / t
            val violations = pts.count { (t, w) -> w > model(t) * 1.015 }
            // Real maximal efforts scatter a little around the model; ~3% below still counts as on the curve.
            val support = pts.filter { (t, w) -> w >= model(t) * 0.97 && w <= model(t) * 1.015 }
            val better = violations < bestViolations ||
                (violations == bestViolations && support.size > (bestSupport?.size ?: 0)) ||
                (violations == bestViolations && support.size == bestSupport?.size &&
                    support.last().first - support.first().first > bestSupport.last().first - bestSupport.first().first)
            if (better) { bestViolations = violations; bestSupport = support }
        }
        val support = bestSupport
        if (support != null && support.size >= 3) {
            val reg = Stats.ols(support.map { doubleArrayOf(it.first.toDouble()) }, support.map { (t, w) -> t.toDouble() * w })
            if (reg != null) {
                val wPrime = reg.coefficients[0]
                val cp = reg.coefficients[1]
                if (cp in 50.0..600.0 && wPrime in 2000.0..60000.0 && reg.r2 > 0.95) {
                    return CpEstimate(day, cp, wPrime, reg.r2, eftp = cp, source = "critical power fit")
                }
            }
        }
        val p20 = curve[1200] ?: return null
        return CpEstimate(day, null, null, 0.0, eftp = 0.95 * p20, source = "95% of best 20 min")
    }

    /** Estimated VO2max (ml/kg/min) from best 5-min power: ACSM leg-cycling equation, 10.8*W/kg + 7. */
    fun vo2MaxFromFiveMin(watts: Double, weightKg: Double): Double = 10.8 * watts / weightKg + 7.0

    private fun estimateMaxHr(rides: List<RideSummary>, days: List<Long>, endDay: Long, s: AthleteSettings): Pair<Double?, String> {
        s.maxHrOverride?.let { return it to "Set manually" }
        val recent = rides.indices.filter { days[it] >= endDay - 365 }.mapNotNull { rides[it].maxHr }.sortedDescending()
        if (recent.size >= 2) return recent[1].toDouble() to "Observed (2nd-highest ride max, last 12 months)"
        rides.lastOrNull { it.deviceMaxHr != null }?.deviceMaxHr?.let { return it.toDouble() to "From Garmin device settings" }
        return null to "Unknown"
    }

    private fun estimateLthr(rides: List<RideSummary>, days: List<Long>, endDay: Long, s: AthleteSettings): Pair<Double?, String> {
        s.thresholdHrOverride?.let { return it to "Set manually" }
        val candidates = rides.indices.filter { days[it] >= endDay - 90 && rides[it].hrAtBest20Min != null && rides[it].mmp[1200] != null }
            .ifEmpty { rides.indices.filter { rides[it].hrAtBest20Min != null && rides[it].mmp[1200] != null } }
        val best = candidates.maxByOrNull { rides[it].mmp[1200]!! }
        if (best != null) return rides[best].hrAtBest20Min!! * 0.98 to "Estimated from HR in your best 20-min effort"
        rides.lastOrNull { it.deviceThresholdHr != null }?.deviceThresholdHr?.let { return it.toDouble() to "From Garmin device settings" }
        return null to "Unknown"
    }

    fun performanceManagement(rides: List<DatedRide>, endDay: Long): List<PmcPoint> {
        if (rides.isEmpty()) return emptyList()
        val tssByDay = rides.groupBy { it.day }.mapValues { (_, v) -> v.sumOf { it.metrics.tss } }
        val out = ArrayList<PmcPoint>()
        var ctl = 0.0; var atl = 0.0
        for (d in rides.first().day..endDay) {
            val tsb = ctl - atl // form uses yesterday's values
            val tss = tssByDay[d] ?: 0.0
            ctl += (tss - ctl) / 42.0
            atl += (tss - atl) / 7.0
            out += PmcPoint(d, tss, ctl, atl, tsb)
        }
        return out
    }

    /** Steady aerobic rides are the fair comparison set for efficiency factor. */
    fun isSteadyAerobic(r: DatedRide): Boolean {
        val m = r.metrics
        val iF = m.intensityFactor ?: return false
        return r.summary.efficiencyFactor != null && r.summary.movingSec >= 2400 &&
            iF in 0.55..0.85 && (m.variabilityIndex ?: 9.0) < 1.15
    }

    fun rollingMedian(points: List<TrendPoint>, days: Int, minPoints: Int, fromDay: Long, toDay: Long): List<TrendPoint> {
        if (points.isEmpty()) return emptyList()
        val sorted = points.sortedBy { it.epochDay }
        val out = ArrayList<TrendPoint>()
        var lo = 0; var hi = 0
        for (d in fromDay..toDay) {
            while (hi < sorted.size && sorted[hi].epochDay <= d) hi++
            while (lo < hi && sorted[lo].epochDay <= d - days) lo++
            if (hi - lo >= minPoints) out += TrendPoint(d, Stats.median(sorted.subList(lo, hi).map { it.value }))
        }
        return out
    }

    fun dayOf(s: RideSummary, zone: ZoneId): Long =
        (s.utcOffsetSec?.let { Instant.ofEpochSecond(s.startEpochSec + it).atZone(java.time.ZoneOffset.UTC).toLocalDate() }
            ?: Instant.ofEpochSecond(s.startEpochSec).atZone(zone).toLocalDate()).toEpochDay()

    /** Ride indices by day, for O(log n) window lookups (instead of scanning every ride per day). */
    private class DayIndex(days: List<Long>) {
        private val order = days.indices.sortedBy { days[it] }
        private val sortedDays = order.map { days[it] }.toLongArray()
        fun between(from: Long, to: Long): List<Int> {
            var i = java.util.Arrays.binarySearch(sortedDays, from).let { if (it < 0) -it - 1 else it }
            while (i > 0 && sortedDays[i - 1] >= from) i--
            val out = ArrayList<Int>()
            while (i < sortedDays.size && sortedDays[i] <= to) { out += order[i]; i++ }
            return out
        }
    }

    /**
     * The same ride recorded on two devices (head unit + watch) arrives as two files a few seconds
     * apart. Rides overlapping by 90%+ of the shorter one are one ride: keep the richer recording.
     */
    fun dedupeOverlapping(rides: List<RideSummary>): List<RideSummary> {
        fun end(r: RideSummary) = r.startEpochSec + maxOf(r.elapsedSec, r.movingSec)
        fun score(r: RideSummary) = (if (r.hasPower) 2_000_000 else 0) + (if (r.hasHr) 1_000_000 else 0) + r.movingSec
        val kept = ArrayList<RideSummary>()
        for (r in rides.sortedBy { it.startEpochSec }) {
            val clash = kept.indexOfLast { k ->
                val overlap = minOf(end(k), end(r)) - maxOf(k.startEpochSec, r.startEpochSec)
                val shorter = minOf(end(k) - k.startEpochSec, end(r) - r.startEpochSec).coerceAtLeast(1)
                overlap >= 0.9 * shorter
            }
            if (clash < 0) kept += r else if (score(r) > score(kept[clash])) kept[clash] = r
        }
        return kept
    }

    /**
     * Efficiency factor on steady rides, normalised so the trend reflects fitness rather than
     * conditions: indoor riding (no cooling, fan), intensity (EF rises with IF) and outdoor heat are
     * estimated together from your own rides (controlling for fitness via CTL) and adjusted to an
     * outdoor, 15 degC, IF 0.70 equivalent.
     */
    fun normalizedEfficiency(rides: List<DatedRide>, ctlByDay: Map<Long, Double>): List<TrendPoint> =
        normalizedEfficiencyByRide(rides, ctlByDay).map { (r, ef) -> TrendPoint(r.day, ef) }

    /**
     * [normalizedEfficiency] with the ride each value came from. [adjustIntensity] = false leaves
     * intensity in: IF is power / FTP, so a meter that reads high also rides at a "higher IF", and
     * removing the IF effect would hide exactly the difference the power-meter guard looks for.
     */
    fun normalizedEfficiencyByRide(rides: List<DatedRide>, ctlByDay: Map<Long, Double>, adjustIntensity: Boolean = true): List<Pair<DatedRide, Double>> {
        val steady = rides.filter { isSteadyAerobic(it) }
        if (steady.size < 12) return steady.map { it to it.summary.efficiencyFactor!! }
        val indoorN = steady.count { it.summary.indoor }
        val useIndoor = indoorN >= 5 && steady.size - indoorN >= 5
        val outdoorTemps = steady.filter { !it.summary.indoor && it.summary.avgTempC != null }.map { it.summary.avgTempC!! }
        val useTemp = outdoorTemps.size >= 10 && Stats.stdDev(outdoorTemps) >= 3.0
        val ifs = steady.map { it.metrics.intensityFactor!! }
        val useIf = adjustIntensity && Stats.stdDev(ifs) >= 0.03
        fun tempTerm(r: DatedRide) = if (!r.summary.indoor && r.summary.avgTempC != null) r.summary.avgTempC!! - 15.0 else 0.0
        val rows = steady.map { r ->
            buildList {
                if (useIndoor) add(if (r.summary.indoor) 1.0 else 0.0)
                if (useIf) add(r.metrics.intensityFactor!! - 0.70)
                if (useTemp) add(tempTerm(r))
                add(ctlByDay[r.day] ?: 0.0)
            }.toDoubleArray()
        }
        val reg = Stats.ols(rows, steady.map { it.summary.efficiencyFactor!! }) ?: return steady.map { it to it.summary.efficiencyFactor!! }
        return steady.mapIndexed { i, r ->
            var k = 1
            var adj = r.summary.efficiencyFactor!!
            if (useIndoor) adj -= reg.coefficients[k++] * rows[i][k - 2]
            if (useIf) adj -= reg.coefficients[k++] * rows[i][k - 2]
            if (useTemp) adj -= reg.coefficients[k++] * rows[i][k - 2]
            r to adj
        }
    }

    /**
     * The fixed power at which "heart rate at reference power" is tracked across your whole history
     * (it must stay fixed: as you get fitter, HR at the same watts falls - that's the signal).
     * Default: an aerobic power, ~65% of current FTP (mid zone 2), rounded to 5 W. If too few of your
     * rides were ridden near it to model reliably, falls back to your typical steady-ride power.
     */
    private fun referencePower(rides: List<DatedRide>, ftp: Double, override: Double?): Pair<Double, String>? {
        if (override != null) return override to "set in Settings"
        fun modelPower(r: DatedRide) = r.summary.hrModel?.takeIf { it.bpmPerWatt != null }?.meanPower
        if (rides.count { modelPower(it) != null } < 3) return null
        // Judge by steady aerobic rides: hard interval sessions can average near any power.
        // (Steadiness judged without FTP - smooth power, 40 min+ - since FTP is what we're scaling by.)
        val steady = rides.filter { (it.metrics.variabilityIndex ?: 9.0) < 1.1 && it.summary.movingSec >= 2400 }
        val ps = steady.mapNotNull(::modelPower).takeIf { it.size >= 3 } ?: rides.mapNotNull(::modelPower)
        val aerobic = (0.65 * ftp / 5.0).roundToInt() * 5.0
        val near = ps.count { kotlin.math.abs(it - aerobic) <= 60 }
        if (near >= maxOf(3, ps.size / 4)) return aerobic to "≈65% of your FTP"
        return (Stats.median(ps) / 10.0).roundToInt() * 10.0 to "your typical steady-ride power"
    }

    /**
     * Rides as the training-response model sees them: training input, conditions, and each
     * performance measure only where this ride can measure it fairly.
     */
    fun responseRides(rides: List<DatedRide>, refPower: Double?, refHr: PowerAtHr.Reference? = PowerAtHr.reference(rides.map { it.summary })): List<ResponseRide> = rides.map { r ->
        val s = r.summary
        val m = r.metrics
        val steady = isSteadyAerobic(r)
        val long = s.movingSec >= 3600
        val model = s.hrModel
        ResponseRide(
            day = r.day,
            type = TrainingType.of(m.sessionType),
            hours = s.movingSec / 3600.0,
            tss = m.tss,
            indoor = s.indoor,
            intensityFactor = m.intensityFactor,
            tempC = s.avgTempC,
            climbMPerKm = s.ascentM?.let { a -> s.distanceKm?.takeIf { it >= 5 }?.let { a / it } },
            efficiency = if (steady) s.efficiencyFactor else null,
            hrAtRefPower = refPower?.let { hrAtReference(r, it) },
            decouplingPct = if (steady && long) s.decouplingPct else null,
            powerFadeWPerH = if (steady && s.movingSec >= 5400 && (model?.r2 ?: 0.0) >= 0.5) model?.powerFadeWattsPerHour else null,
            zoneHours = if (TrainingType.of(m.sessionType) == null) null else ZoneDose.hours(s, m.thresholds.ftp),
            powerAtHr = if (s.hasPower) refHr?.let { PowerAtHr.value(s, it) } else null,
            speedPerHr = speedPerHeartbeat(s),
            setup = if (s.hasPower) s.powerMeterId ?: "unknown meter" else s.subSport,
        )
    }

    /** Average speed per heartbeat (km/h per 100 bpm) on an outdoor ride without power, ≥ 20 min and 3 km. */
    fun speedPerHeartbeat(s: RideSummary): Double? {
        if (s.hasPower || s.indoor || s.movingSec < 1200) return null
        val km = s.distanceKm?.takeIf { it >= 3 } ?: return null
        val hr = s.avgHr?.takeIf { it >= 80 } ?: return null
        return km / (s.movingSec / 3600.0) / hr * 100
    }

    /** The ride as if no power meter had been fitted: it still counts, from heart rate. */
    fun withoutPower(s: RideSummary): RideSummary = s.copy(
        hasPower = false, avgPower = null, normalizedPower = null, maxPower = null, workKj = null,
        efficiencyFactor = null, decouplingPct = null, hrAtBest20Min = null, hrAtBest5Min = null, mmp = emptyMap(),
        powerHist = emptyList(), powerHist30s = emptyList(), durability = emptyList(), hrModel = null, hrEvents = emptyList(),
        fatigueSegments = s.fatigueSegments.map { it.copy(avgPower = null, normalizedPower = null, wattsPerBeat = null, cumulativeKj = null) },
        deviceFtp = null, powerMeterId = null, powerMeterName = null, hrPower = null,
    )

    /** HR this ride's model predicts at [refPower] after 1 h, at the ride's own temperature. */
    private fun hrAtReference(r: DatedRide, refPower: Double): Double? {
        val m = r.summary.hrModel ?: return null
        // Only trust physiologically plausible slopes, and don't extrapolate far from what was ridden.
        if (m.bpmPerWatt == null || m.bpmPerWatt !in 0.1..1.0 || kotlin.math.abs(m.meanPower - refPower) > 60) return null
        return m.predictHr(refPower, 1.0, r.summary.avgTempC)
    }

    private fun temperatureAnalysis(rides: List<DatedRide>, refPower: Double?, ctlByDay: Map<Long, Double>): TemperatureAnalysis {
        // Indoor rides record room temperature and get fan cooling: they say nothing about heat.
        val withTemp = rides.filter { it.summary.avgTempC != null && !it.summary.indoor }
        val bins = listOf(
            "< 5 °C" to (-99.0 to 5.0), "5–10 °C" to (5.0 to 10.0), "10–15 °C" to (10.0 to 15.0),
            "15–20 °C" to (15.0 to 20.0), "20–25 °C" to (20.0 to 25.0), "25–30 °C" to (25.0 to 30.0), "≥ 30 °C" to (30.0 to 99.0),
        ).map { (label, range) ->
            val rs = withTemp.filter { it.summary.avgTempC!! >= range.first && it.summary.avgTempC!! < range.second }
            TempBin(
                label = label,
                rides = rs.size,
                meanEf = rs.filter { isSteadyAerobic(it) }.map { it.summary.efficiencyFactor!! }.meanOrNull(),
                meanDecouplingPct = rs.mapNotNull { it.summary.decouplingPct }.meanOrNull(),
                meanHrAtRefPower = refPower?.let { p -> rs.mapNotNull { hrAtReference(it, p) }.meanOrNull() },
                meanDriftBpmPerHour = rs.mapNotNull { it.summary.hrModel?.bpmPerHour }.meanOrNull(),
            )
        }.filter { it.rides > 0 }

        fun ctl(r: DatedRide) = ctlByDay[r.day] ?: 0.0
        fun tempSpreadOk(rs: List<DatedRide>) = rs.size >= 10 && (Stats.stdDev(rs.map { it.summary.avgTempC!! }) >= 3.0)

        val hrRides = if (refPower != null) withTemp.filter { hrAtReference(it, refPower) != null } else emptyList()
        val hrReg = if (tempSpreadOk(hrRides)) Stats.ols(
            hrRides.map { doubleArrayOf(it.summary.avgTempC!!, ctl(it)) },
            hrRides.map { hrAtReference(it, refPower!!)!! },
        ) else null

        val efRides = withTemp.filter { isSteadyAerobic(it) }
        val efReg = if (tempSpreadOk(efRides)) Stats.ols(
            efRides.map { doubleArrayOf(it.summary.avgTempC!!, ctl(it)) },
            efRides.map { it.summary.efficiencyFactor!! },
        ) else null

        val dcRides = withTemp.filter { it.summary.decouplingPct != null }
        val dcReg = if (tempSpreadOk(dcRides)) Stats.ols(
            dcRides.map { doubleArrayOf(it.summary.avgTempC!!, it.summary.movingSec / 3600.0) },
            dcRides.map { it.summary.decouplingPct!! },
        ) else null

        val within = rides.mapNotNull { it.summary.hrModel?.bpmPerDegC }

        return TemperatureAnalysis(
            referencePower = refPower,
            bins = bins,
            hrPerDegC = hrReg?.coefficients?.get(1),
            hrPerDegCStdErr = hrReg?.standardErrors?.get(1),
            efPerDegC = efReg?.coefficients?.get(1),
            decouplingPerDegC = dcReg?.coefficients?.get(1),
            withinRideMedianBpmPerDegC = if (within.size >= 3) Stats.median(within) else null,
            ridesUsed = hrRides.size,
        )
    }

    private fun fatigueAnalysis(rides: List<DatedRide>, rollingCurves: Map<Long, Map<Int, Int>>, endDay: Long): FatigueAnalysis {
        val long = rides.filter { it.summary.movingSec >= 5400 && it.summary.hrModel != null }
        val drifts = long.map { it.summary.hrModel!!.bpmPerHour }
        val fades = long.mapNotNull { it.summary.hrModel!!.powerFadeWattsPerHour }

        val durBins = listOf("< 1.5 h" to (0.0 to 1.5), "1.5–2.5 h" to (1.5 to 2.5), "2.5–3.5 h" to (2.5 to 3.5), "≥ 3.5 h" to (3.5 to 99.0))
            .map { (label, r) ->
                val rs = rides.filter { (it.summary.movingSec / 3600.0).let { h -> h >= r.first && h < r.second } }
                DurationBin(
                    label, rs.size,
                    rs.mapNotNull { it.summary.decouplingPct }.meanOrNull(),
                    rs.mapNotNull { it.summary.hrModel?.bpmPerHour }.meanOrNull(),
                )
            }.filter { it.rides > 0 }

        val recent = rides.filter { it.day > endDay - 90 }.ifEmpty { rides }
        val pts = recent.flatMap { it.summary.durability }
        val fresh = pts.filter { it.afterKj == 0 }.groupBy { it.durationSec }.mapValues { (_, v) -> v.maxOf { it.watts } }
        val curve = pts.groupBy { it.afterKj to it.durationSec }.mapNotNull { (k, v) ->
            val f = fresh[k.second] ?: return@mapNotNull null
            val best = v.maxOf { it.watts }
            DurabilityRow(k.first, k.second, best, 100.0 * best / f)
        }.sortedWith(compareBy({ it.durationSec }, { it.afterKj }))

        val durTrend = rides.mapNotNull { r ->
            val after = r.summary.durability.firstOrNull { it.afterKj == 1500 && it.durationSec == 1200 } ?: return@mapNotNull null
            val freshBest = rollingCurves[r.day]?.get(1200) ?: return@mapNotNull null
            TrendPoint(r.day, 100.0 * after.watts / freshBest)
        }

        return FatigueAnalysis(
            medianDriftBpmPerHour = if (drifts.size >= 3) Stats.median(drifts) else null,
            medianPowerFadeWPerHour = if (fades.size >= 3) Stats.median(fades) else null,
            driftTrend = long.map { TrendPoint(it.day, it.summary.hrModel!!.bpmPerHour) },
            decouplingByDuration = durBins,
            durabilityCurve = curve,
            durabilityTrend = durTrend,
        )
    }

    private fun weekly(rides: List<DatedRide>): List<WeekRow> =
        rides.groupBy { r -> LocalDate.ofEpochDay(r.day).let { it.minusDays((it.dayOfWeek.value - 1).toLong()).toEpochDay() } }
            .toSortedMap()
            .map { (wk, rs) ->
                WeekRow(
                    weekStartEpochDay = wk,
                    rides = rs.size,
                    hours = rs.sumOf { it.summary.movingSec } / 3600.0,
                    tss = rs.sumOf { it.metrics.tss },
                    kj = rs.sumOf { it.summary.workKj ?: 0.0 },
                    powerZoneHours = (0 until 7).map { z -> rs.sumOf { it.metrics.powerZoneSec[z] } / 3600.0 },
                )
            }

    private fun DatedRide.toRow(settings: AthleteSettings) = RideRow(
        powerIgnored = summary.id in settings.powerIgnoredRideIds,
        id = summary.id,
        epochDay = day,
        startEpochSec = summary.startEpochSec,
        indoor = summary.indoor,
        movingMin = summary.movingSec / 60.0,
        distanceKm = summary.distanceKm,
        tss = metrics.tss,
        intensityFactor = metrics.intensityFactor,
        normalizedPower = summary.normalizedPower,
        avgPower = summary.avgPower,
        avgHr = summary.avgHr,
        efficiencyFactor = summary.efficiencyFactor,
        decouplingPct = summary.decouplingPct,
        workKj = summary.workKj,
        avgTempC = summary.avgTempC,
        driftBpmPerHour = summary.hrModel?.bpmPerHour,
        ftpUsed = metrics.thresholds.ftp,
        sessionType = metrics.sessionType,
        powerZoneSec = metrics.powerZoneSec.toList(),
    )

    private fun List<Double>.meanOrNull(): Double? = if (isEmpty()) null else average()
}

/**
 * Was a ride's best effort all-out? Its average HR over the best 5 (or 20) minutes must reach 95% of
 * what you typically hold in your best efforts of that length (the 90th percentile across your rides),
 * so a 20-min effort is judged against 20-min efforts, not against sprint max HR.
 */
class AllOutCheck(rides: List<RideSummary>) {
    private fun ref(xs: List<Double>): Double? = xs.sorted().takeIf { it.size >= 10 }?.let { it[(it.size * 9) / 10] }
    private val ref5 = ref(rides.mapNotNull { it.hrAtBest5Min })
    private val ref20 = ref(rides.mapNotNull { it.hrAtBest20Min })

    fun confirmed(r: RideSummary): Boolean {
        if (!r.hasHr || (r.hrAtBest5Min == null && r.hrAtBest20Min == null)) return true
        val ok5 = ref5 != null && r.hrAtBest5Min != null && r.hrAtBest5Min >= FRACTION * ref5
        val ok20 = ref20 != null && r.hrAtBest20Min != null && r.hrAtBest20Min >= FRACTION * ref20
        // Before there's a reference to judge by, nothing is rejected.
        return ok5 || ok20 || (ref5 == null && ref20 == null)
    }

    companion object { const val FRACTION = 0.95 }
}
