package dev.cyclelab.core.coach

import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.DatedRide
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.fitness.TrendPoint
import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.response.ResponseModel
import dev.cyclelab.core.response.TypeContrast
import dev.cyclelab.core.response.ZoneDose
import dev.cyclelab.core.util.EpochDays
import dev.cyclelab.core.wellness.Readiness
import dev.cyclelab.core.wellness.ReadinessAnalyzer
import dev.cyclelab.core.wellness.WellnessDay
import dev.cyclelab.core.util.Stats
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The coach: turns the analysis into advice for this athlete.
 *
 * 1. **What works for you** - from the training-response model ([ResponseModel]): per kind of
 *    training, the change in aerobic fitness on steady rides per extra hour a week, and - what the
 *    plan acts on - graded contrasts between two intensity types hour for hour ([TypeContrast]).
 *    Best-effort markers (eFTP, 5-min power) never judge training: the intervals produce them.
 * 2. **Where you are in the season** - phase from the next A (or B) event: base, build, peak, taper.
 * 3. **Load** - weekly TSS for a safe CTL ramp, projected forward to the event (fitness and form on the day).
 * 4. **Limiters** - your profile vs the demands of the event/goal (long-ride readiness, durability,
 *    VO2max and anaerobic power relative to threshold, consistency).
 * 5. **This week** - hours, mix and sessions with target watts. The mix starts from standard
 *    periodisation for the phase and goal; personal evidence only shifts time from one intensity type
 *    to another, and only when that contrast is at least "possible", so noise can't send you off doing
 *    nothing but VO2max.
 */
object CoachAnalyzer {
    /** Plan around this event when it's at most this far out. */
    private const val A_HORIZON_DAYS = 40 * 7L
    private const val B_HORIZON_DAYS = 12 * 7L
    private const val MAX_RAMP = 7.0
    /** Daily TSS above CTL needed to raise CTL by 1 per week (CTL time constant 42 days). */
    private const val TSS_PER_RAMP = 6.5
    private val INTENSITY = listOf(TrainingType.TEMPO_SWEET_SPOT, TrainingType.THRESHOLD, TrainingType.VO2MAX)
    private val dateFmt = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)

    fun analyze(
        report: FitnessReport, rides: List<DatedRide>, settings: AthleteSettings, today: Long,
        wellness: List<WellnessDay> = emptyList(), plans: List<PlanSnapshot> = emptyList(),
    ): CoachReport {
        val events = settings.events.sortedBy { it.epochDay }
        val upcoming = events.filter { it.epochDay >= today }
        val target = upcoming.firstOrNull { it.priority == EventPriority.A && it.epochDay - today <= A_HORIZON_DAYS }
            ?: upcoming.firstOrNull { it.priority == EventPriority.B && it.epochDay - today <= B_HORIZON_DAYS }
        val justRaced = events.lastOrNull {
            it.epochDay < today && (
                (it.priority == EventPriority.A && today - it.epochDay <= 7) ||
                    (it.priority == EventPriority.B && today - it.epochDay <= 2))
        }
        val focus = target?.focus ?: settings.goal
        val daysToTarget = target?.let { it.epochDay - today }
        val phase = if (justRaced != null) Phase.RECOVERY else phaseAt(target, daysToTarget)

        val responses = responses(report, rides, today)
        val contrasts = intensityContrasts(report)
        // Personal evidence shapes the mix only where the mix is still being built (not in a taper or recovery).
        val applied = if (phase == Phase.RECOVERY || phase == Phase.TAPER) emptyList() else contrasts.filter { it.evidence.graded }
        val personalised = applied.isNotEmpty()

        val ftp = report.current.ftp
        val tssPerHour = recentTssPerHour(rides, today)
        val usualHours = usualWeeklyHours(report, today)
        val compliance = PlanTracker.evaluate(plans, rides, report.pmc, today)
        // Time you can train caps the load: what you said you have, else ~15% more than you've been riding.
        // If recent plans have consistently asked for more than you managed, plan for what you actually do.
        val achieved = PlanTracker.achievableHours(compliance)
        val capHours = settings.weeklyHoursAvailable ?: (usualHours * 1.15).let { if (achieved != null) minOf(it, achieved) else it }
        val load = loadPlan(report, phase, target, events, today, tssPerHour, capHours * tssPerHour / 7)
        val findings = findings(report, rides, focus, target, phase, today)
        val planned = weekPlan(rides, settings, phase, focus, target, applied, load, ftp, today, tssPerHour, usualHours, capHours)
        // Today counts as day one unless you've already ridden today.
        val startDay = if (rides.any { it.day == today }) today + 1 else today
        val week = planned.copy(
            sessions = schedule(planned.sessions, startDay),
            rationale = planned.rationale + listOfNotNull(
                if (achieved != null && settings.weeklyHoursAvailable == null && achieved < usualHours * 1.15)
                    "Recent plans asked for more than you rode (about ${h1(achieved / 1.1)} h a week done), so this one is sized to what you've been managing." else null,
                if (achieved != null && settings.weeklyHoursAvailable != null && achieved < settings.weeklyHoursAvailable * 0.8)
                    "You've been riding about ${h1(achieved / 1.1)} h of the ${h1(settings.weeklyHoursAvailable)} h you set as available – lowering that setting would make the plan more realistic." else null,
            ),
        )
        val readiness = ReadinessAnalyzer.readiness(today, report.pmc, wellness)
        val outlooks = upcoming.filter { it.epochDay - today <= A_HORIZON_DAYS }.map { outlook(it, today, load) }

        val notes = listOfNotNull(readiness?.let { readinessNote(it, week, today) }) +
            notes(phase, target, daysToTarget, justRaced, focus, contrasts, personalised, report, load, week, findings, outlooks) +
            compliance.notes.take(1)
        val caveats = buildList {
            add("\"What works for you\" comes from the training-response model: it judges training by aerobic fitness on steady rides (efficiency, heart rate at a fixed power, drift, power fade), not by sprint or all-out power. It's an association in your own history, not proof, and needs about 5 months and 60 rides with power and heart rate - usually several years before one kind of training clearly beats another.")
            add("Plans and projections assume you ride roughly as planned; they're recalculated every time new rides arrive.")
            if (!personalised) add("Until your history shows a clear pattern, the plan follows standard periodisation for your goal and phase.")
        }
        return CoachReport(
            goal = focus, phase = phase, targetEvent = target, daysToTarget = daysToTarget,
            notes = notes, responses = responses, personalised = personalised, load = load, week = week,
            findings = findings, upcoming = outlooks, caveats = caveats,
            readiness = readiness, compliance = compliance.takeIf { it.current != null || it.history.isNotEmpty() },
            contrasts = contrasts,
        )
    }

    /** What readiness means for today's planned session. */
    private fun readinessNote(r: Readiness, week: WeekPlan, today: Long): String? {
        val todays = week.sessions.filter { it.epochDay == today }
        val hardToday = todays.any { it.type in INTENSITY || it.type == TrainingType.RACING }
        return when {
            r.score < 45 && hardToday -> "Readiness ${r.score}/100 (${r.level.label.lowercase()}): swap today's ${todays.first { it.type != TrainingType.ENDURANCE }.title.lowercase()} for an easy ride or rest, and move it to a fresher day."
            r.score < 25 -> "Readiness ${r.score}/100: ${r.advice}"
            r.score >= 85 && !hardToday -> "Readiness ${r.score}/100 – you're fresh. ${r.advice}"
            else -> null
        }
    }

    // ---- Phase --------------------------------------------------------------------------------

    fun taperDays(e: TargetEvent): Int = when (e.priority) {
        EventPriority.A -> if (e.hours >= 4.0) 10 else 7
        EventPriority.B -> 3
        EventPriority.C -> 0
    }

    private fun phaseAt(target: TargetEvent?, daysTo: Long?): Phase {
        if (target == null || daysTo == null) return Phase.GENERAL
        val taper = taperDays(target)
        return when {
            daysTo <= taper -> Phase.TAPER
            daysTo <= taper + 21 -> Phase.PEAK
            daysTo <= 12 * 7 -> Phase.BUILD
            else -> Phase.BASE
        }
    }

    // ---- What works for you ---------------------------------------------------------------------

    /**
     * How much aerobic fitness (what the training-response model measures) matters for a goal. It
     * scales how far personal evidence may shift the mix: an hour-for-hour win in aerobic fitness says
     * little about sprinting, so for a criterium it nudges the plan only slightly.
     */
    fun aerobicWeight(focus: GoalFocus): Double = when (focus) {
        GoalFocus.GENERAL_FITNESS, GoalFocus.GRAN_FONDO, GoalFocus.ULTRA -> 1.0
        GoalFocus.GRAVEL -> 0.8
        GoalFocus.ROAD_RACE, GoalFocus.TIME_TRIAL -> 0.5
        GoalFocus.CRITERIUM, GoalFocus.CLIMBING -> 0.3
    }

    /** Per kind of training, as the training-response model sees it (descriptive; the plan uses contrasts). */
    private fun responses(report: FitnessReport, rides: List<DatedRide>, today: Long): List<TypeResponse> {
        val model = report.trainingResponse
        fun zones(r: DatedRide) = if (TrainingType.of(r.metrics.sessionType) == null) null else ZoneDose.hours(r.summary, r.metrics.thresholds.ftp)
        val recent = rides.filter { it.day > today - 84 }.mapNotNull { zones(it) }
        val ever = rides.mapNotNull { zones(it) }
        return TrainingType.entries.mapNotNull { t ->
            val recentHours = recent.sumOf { it[t] ?: 0.0 }
            val m = model?.responses?.firstOrNull { it.type == t }
            when {
                m != null -> TypeResponse(t, m.scorePerHourWeek, m.scoreStdErr, m.efficiencyPctPerHourWeek, m.evidence, recentHours)
                ever.any { (it[t] ?: 0.0) > 0.0 } -> TypeResponse(t, null, null, null, Evidence.UNCLEAR, recentHours)
                else -> null
            }
        }.sortedWith(compareBy<TypeResponse>({ it.scorePerHourWeek == null }, { -(it.scorePerHourWeek ?: 0.0) }))
    }

    /**
     * What the data is leaning toward, so riders can see their training is showing up, clearly marked as
     * not yet clear of chance. Never changes the plan.
     */
    private fun earlySignsNote(report: FitnessReport): String? {
        fun names(m: dev.cyclelab.core.response.ResponseModelReport?) = m?.responses.orEmpty()
            .filter { it.evidence == Evidence.LEANING && it.scorePerHourWeek > 0 }.map { lower(ZoneDose.label(it.type)) }
        val all = names(report.trainingResponse)
        val recent = names(report.trainingResponseRecent) - all.toSet()
        if (all.isEmpty() && recent.isEmpty()) return null
        val parts = listOfNotNull(
            all.takeIf { it.isNotEmpty() }?.let { "${it.joinToString(" and ")} across your history" },
            recent.takeIf { it.isNotEmpty() }?.let { "${it.joinToString(" and ")} in the last 12 months" },
        )
        return "Early signs: ${parts.joinToString("; ")} went with better rides. They aren't clear of chance yet, so the plan doesn't change for them."
    }

    /** The model's hour-for-hour contrasts between two intensity types: the only personal evidence the plan acts on. */
    private fun intensityContrasts(report: FitnessReport): List<TypeContrast> =
        report.trainingResponse?.contrasts.orEmpty().filter { it.better in INTENSITY && it.worse in INTENSITY }

    // ---- Load -------------------------------------------------------------------------------------

    private fun recentTssPerHour(rides: List<DatedRide>, today: Long): Double {
        val r = rides.filter { it.day > today - 42 && it.summary.hasPower }
        val h = r.sumOf { it.summary.movingSec } / 3600.0
        return if (h >= 3) (r.sumOf { it.metrics.tss } / h).coerceIn(30.0, 90.0) else 55.0
    }

    private fun rampFor(phase: Phase, ctl: Double): Double {
        val base = when (phase) {
            Phase.BASE -> 4.0; Phase.BUILD -> 5.0; Phase.PEAK -> 2.0; Phase.GENERAL -> 3.0
            Phase.TAPER, Phase.RECOVERY -> 0.0
        }
        // Low fitness can't absorb big jumps: cap the ramp at ~10% of CTL (+1), and never above 7/week.
        return minOf(base, MAX_RAMP, 1 + 0.1 * ctl)
    }

    /** Planned daily TSS for a week starting at the given CTL. */
    private fun dailyTss(phase: Phase, ctl: Double, cap: Double?): Double {
        val d = when (phase) {
            Phase.TAPER -> 0.55 * ctl
            Phase.RECOVERY -> 0.5 * ctl
            else -> ctl + TSS_PER_RAMP * rampFor(phase, ctl)
        }
        return if (cap != null) minOf(d, cap) else d
    }

    /** Median of the last 6 complete weeks (weeks without rides count as 0); 6 h if you've barely ridden. */
    private fun usualWeeklyHours(report: FitnessReport, today: Long): Double {
        val thisWeekStart = LocalDate.ofEpochDay(today).let { it.minusDays((it.dayOfWeek.value - 1).toLong()).toEpochDay() }
        val weekHours = (1..6).map { w -> report.weekly.firstOrNull { it.weekStartEpochDay == thisWeekStart - 7L * w }?.hours ?: 0.0 }
        return Stats.median(weekHours).takeIf { it >= 1.0 } ?: 6.0
    }

    private fun loadPlan(
        report: FitnessReport, phase: Phase, target: TargetEvent?,
        events: List<TargetEvent>, today: Long, tssPerHour: Double, dailyCap: Double,
    ): LoadPlan? {
        val c = report.current
        val ctl0 = c.ctl ?: return null
        val atl0 = c.atl ?: return null
        val tsb = c.tsb ?: (ctl0 - atl0)
        // Very fatigued: absorb this week (hold CTL) before ramping again.
        val absorbFirst = tsb < -25 && phase != Phase.TAPER && phase != Phase.RECOVERY

        val horizon = (target?.epochDay ?: (today + 56)).coerceAtMost(today + A_HORIZON_DAYS)
        val bEvents = events.filter { it.priority == EventPriority.B && it.epochDay in (today + 1)..horizon }
        val ctlPts = ArrayList<TrendPoint>()
        val tsbPts = ArrayList<TrendPoint>()
        var ctl = ctl0; var atl = atl0
        var daily = 0.0
        var lastPhase: Phase? = null
        var taperBase: Double? = null
        var firstWeekTss = 0.0
        var dayIndex = 0
        for (d in (today + 1)..horizon) {
            // Morning values: what you'd see on that day before riding.
            ctlPts += TrendPoint(d, ctl)
            tsbPts += TrendPoint(d, ctl - atl)
            val ph = if (phase == Phase.RECOVERY && dayIndex < 7) Phase.RECOVERY else phaseAt(target, target?.let { it.epochDay - d })
            if (ph == Phase.TAPER) {
                // Taper: ~45% less than the load you were holding when it started.
                val b = taperBase ?: ctl.also { taperBase = it }
                daily = dailyTss(Phase.TAPER, b, null)
            } else if (dayIndex % 7 == 0 || ph != lastPhase) {
                daily = if (dayIndex == 0 && absorbFirst) minOf(ctl, dailyCap) else dailyTss(ph, ctl, dailyCap)
            }
            lastPhase = ph
            var tss = daily
            // B events: about half load for the 3 days before.
            if (bEvents.any { d in (it.epochDay - 3) until it.epochDay }) tss *= 0.5
            if (dayIndex < 7) firstWeekTss += tss
            ctl += (tss - ctl) / 42.0
            atl += (tss - atl) / 7.0
            dayIndex++
        }
        if (ctlPts.isEmpty()) { ctlPts += TrendPoint(today + 1, ctl0); tsbPts += TrendPoint(today + 1, tsb) }
        val weekly = if (dayIndex >= 7) firstWeekTss else dailyTss(phase, ctl0, dailyCap) * 7
        return LoadPlan(
            ctl = ctl0, atl = atl0, tsb = tsb,
            rampPerWeek = (weekly / 7 - ctl0) / TSS_PER_RAMP,
            weeklyTss = weekly, tssPerHour = tssPerHour,
            projectedCtl = ctlPts, projectedTsb = tsbPts,
        )
    }

    private fun targetTsb(e: TargetEvent) = when (e.priority) {
        EventPriority.A -> ClosedRangeDto(5.0, 20.0)
        EventPriority.B -> ClosedRangeDto(-5.0, 10.0)
        EventPriority.C -> ClosedRangeDto(-20.0, 5.0)
    }

    private fun outlook(e: TargetEvent, today: Long, load: LoadPlan?): EventOutlook {
        // Race day today: today's values are the projection.
        val ctl = if (e.epochDay == today) load?.ctl else load?.projectedCtl?.firstOrNull { it.epochDay == e.epochDay }?.value
        val tsb = if (e.epochDay == today) load?.tsb else load?.projectedTsb?.firstOrNull { it.epochDay == e.epochDay }?.value
        val range = targetTsb(e)
        val taper = taperDays(e)
        val advice = buildString {
            when (e.priority) {
                EventPriority.A -> append("Taper for $taper days: cut volume by ~40–50% but keep 2–3 short efforts at race intensity; openers the day before.")
                EventPriority.B -> append("Ease off for 2–3 days before (about half your usual load) with a short opener the day before. Back to normal training after.")
                EventPriority.C -> append("Ride it as a hard training session – no taper. Treat it as race practice: pacing, fuelling, tactics.")
            }
            if (tsb != null && e.priority != EventPriority.C) {
                when {
                    tsb < range.min -> append(" Projected form ${signed(tsb)} is below the ${signed(range.min)} to ${signed(range.max)} target: start easing off a few days earlier.")
                    tsb > range.max -> append(" Projected form ${signed(tsb)} is above target: you can hold training a few days longer.")
                    else -> append(" Projected form ${signed(tsb)} is on target.")
                }
            }
        }
        return EventOutlook(e, e.epochDay - today, ctl, tsb, range, taper, advice)
    }

    // ---- Limiters ---------------------------------------------------------------------------------

    private fun findings(report: FitnessReport, rides: List<DatedRide>, focus: GoalFocus, target: TargetEvent?, phase: Phase, today: Long): List<CoachFinding> {
        val out = ArrayList<CoachFinding>()
        if (rides.isEmpty()) return out
        val eventHours = target?.hours ?: focus.typicalHours
        val longFocus = focus in setOf(GoalFocus.GRAN_FONDO, GoalFocus.ULTRA, GoalFocus.ROAD_RACE, GoalFocus.GRAVEL) || eventHours >= 2.5
        val surgyFocus = focus in setOf(GoalFocus.CRITERIUM, GoalFocus.ROAD_RACE, GoalFocus.GRAVEL)
        val vo2Focus = surgyFocus || focus == GoalFocus.CLIMBING

        // Long-ride readiness.
        val recent42 = rides.filter { it.day > today - 42 }
        val longest = recent42.maxOfOrNull { it.summary.movingSec / 3600.0 } ?: 0.0
        if (longFocus && eventHours >= 2.5) {
            val need = eventHours * if (focus == GoalFocus.ULTRA || eventHours >= 7) 0.5 else 0.75
            if (longest < need) out += CoachFinding(FindingKind.LIMITER, "Long-ride readiness",
                "Your longest ride in the last 6 weeks was ${h1(longest)} h; for a ~${h1(eventHours)} h event, build a weekly long ride up to about ${h1(need)} h (add 20–30 min a week).")
            else out += CoachFinding(FindingKind.STRENGTH, "Long-ride readiness",
                "Longest ride in the last 6 weeks: ${h1(longest)} h – enough for a ~${h1(eventHours)} h event.")
        }

        // Durability: best 20 min late in long rides vs fresh, at about the work the event takes
        // (riding ~60% of FTP for its duration) - not the deepest point you've ever reached.
        val eventKj = (eventHours * report.current.ftp * 0.6 * 3.6).coerceAtLeast(1000.0)
        val dur = report.fatigue.durabilityCurve.filter { it.durationSec == 1200 && it.afterKj >= 1000 && it.afterKj <= eventKj }.maxByOrNull { it.afterKj }
        if (dur != null && eventHours >= 3) {
            if (dur.pctOfFresh < 88) out += CoachFinding(FindingKind.LIMITER, "Durability",
                "After ${dur.afterKj} kJ of work (about what this event takes) your best 20 min is ${dur.pctOfFresh.roundToInt()}% of your fresh best. " +
                    "Either fatigue resistance is a limiter or you rarely ride hard that late – both are fixed the same way: put tempo or sweet-spot efforts into the last hour of long rides.")
            else if (dur.pctOfFresh >= 95) out += CoachFinding(FindingKind.STRENGTH, "Durability",
                "You keep ${dur.pctOfFresh.roundToInt()}% of your fresh 20-min power after ${dur.afterKj} kJ.")
        }

        // Aerobic decoupling on long rides.
        val longRides = rides.filter { it.day > today - 90 && it.summary.movingSec >= 3 * 3600 }.mapNotNull { it.summary.decouplingPct }
        if (longRides.size >= 3 && longFocus) {
            val med = Stats.median(longRides)
            if (med > 5) out += CoachFinding(FindingKind.LIMITER, "Aerobic endurance",
                "Heart rate drifts ${"%.1f".format(med)}% against power on your 3 h+ rides (under 5% is well conditioned). More steady zone 2 volume is the usual fix.")
            else if (med < 3) out += CoachFinding(FindingKind.STRENGTH, "Aerobic endurance",
                "Only ${"%.1f".format(med)}% decoupling on 3 h+ rides – a solid aerobic base.")
        }

        // Power profile vs threshold.
        val ftp = report.current.ftp
        val p5 = report.powerCurveRecent[300]
        val p1 = report.powerCurveRecent[60]
        val reliableFtp = report.cpHistory.lastOrNull()?.confident == true || !report.current.ftpSource.startsWith("Estimated")
        if (p5 != null && ftp > 0 && reliableFtp) {
            val r5 = p5 / ftp
            if (r5 < 1.12 && vo2Focus) out += CoachFinding(FindingKind.LIMITER, "VO2max ceiling",
                "Your best 5 min in the last 6 weeks (${p5} W) is only ${pct(r5)} of FTP. VO2max intervals (3–5 min at 110–120%) should lift both the ceiling and, over time, threshold.")
            else if (r5 < 1.12) out += CoachFinding(FindingKind.NOTE, "5-min power",
                "Best 5 min is ${pct(r5)} of FTP – either a low VO2max ceiling or you haven't ridden a hard 5 min lately.")
            else if (r5 >= 1.30) out += CoachFinding(FindingKind.STRENGTH, "VO2max ceiling",
                "Best 5 min is ${pct(r5)} of FTP – plenty of headroom above threshold, so threshold and sweet-spot work is likely the bigger lever.")
        }
        if (p1 != null && ftp > 0 && reliableFtp && surgyFocus) {
            val r1 = p1 / ftp
            if (r1 < 1.5) out += CoachFinding(FindingKind.LIMITER, "Anaerobic power",
                "Best 1 min recently is ${pct(r1)} of FTP. For surgy racing, add short anaerobic repeats (e.g. 8×30 s hard / 30 s easy) once a week.")
        }

        // Consistency over the last 8 weeks.
        val weeksWithRiding = (0 until 8).count { w -> rides.count { it.day in (today - 7 * (w + 1) + 1)..(today - 7 * w) } >= 2 }
        val historyDays = today - rides.first().day
        if (historyDays >= 56 && weeksWithRiding <= 5) out += CoachFinding(FindingKind.LIMITER, "Consistency",
            "Only $weeksWithRiding of the last 8 weeks had 2+ rides. Regular weeks beat big catch-up weeks: aim for 3–4 rides every week.")

        // Grey-zone riding for endurance goals.
        val last28 = rides.filter { it.day > today - 28 && it.summary.hasPower }
        val totalH = last28.sumOf { it.summary.movingSec } / 3600.0
        if (totalH >= 6 && longFocus && phase != Phase.PEAK) {
            val z3 = last28.sumOf { it.metrics.powerZoneSec[2] } / 3600.0
            if (z3 / totalH > 0.25) out += CoachFinding(FindingKind.NOTE, "Lots of tempo",
                "${(z3 / totalH * 100).roundToInt()}% of your riding in the last 4 weeks was zone 3. Making easy rides truly easy leaves more in the tank for the key sessions.")
        }

        // Missing intensity in build/peak.
        if (phase == Phase.BUILD || phase == Phase.PEAK) {
            val hard = last28.count { TrainingType.of(it.metrics.sessionType) in setOf(TrainingType.THRESHOLD, TrainingType.VO2MAX, TrainingType.RACING) }
            if (hard == 0 && last28.isNotEmpty()) out += CoachFinding(FindingKind.NOTE, "No hard sessions lately",
                "No threshold, VO2max or race efforts in the last 4 weeks – the ${phase.label.lowercase()} phase is when these pay off most.")
        }
        return out.sortedBy { it.kind.ordinal }
    }

    // ---- This week ----------------------------------------------------------------------------------

    private fun template(phase: Phase): MutableMap<TrainingType, Double> {
        val v = when (phase) {
            Phase.BASE -> listOf(0.80, 0.12, 0.05, 0.03, 0.0)
            Phase.BUILD -> listOf(0.70, 0.10, 0.10, 0.07, 0.03)
            Phase.PEAK -> listOf(0.68, 0.05, 0.09, 0.10, 0.08)
            Phase.TAPER -> listOf(0.72, 0.03, 0.12, 0.13, 0.0)
            Phase.RECOVERY -> listOf(1.0, 0.0, 0.0, 0.0, 0.0)
            Phase.GENERAL -> listOf(0.76, 0.10, 0.08, 0.06, 0.0)
        }
        return TrainingType.entries.zip(v).toMap().toMutableMap()
    }

    private fun focusDelta(focus: GoalFocus): List<Double> = when (focus) {
        //                          END    TEMPO  THR    VO2    RACE
        GoalFocus.GENERAL_FITNESS -> listOf(0.0, 0.0, 0.0, 0.0, 0.0)
        GoalFocus.GRAN_FONDO -> listOf(0.02, 0.04, 0.0, -0.03, -0.03)
        GoalFocus.ULTRA -> listOf(0.08, 0.04, -0.03, -0.05, -0.04)
        GoalFocus.ROAD_RACE -> listOf(-0.05, 0.0, 0.0, 0.02, 0.03)
        GoalFocus.CRITERIUM -> listOf(-0.04, -0.05, 0.0, 0.05, 0.04)
        GoalFocus.TIME_TRIAL -> listOf(-0.03, 0.04, 0.05, -0.02, -0.04)
        GoalFocus.CLIMBING -> listOf(-0.05, 0.02, 0.04, 0.02, -0.03)
        GoalFocus.GRAVEL -> listOf(-0.04, 0.02, 0.0, 0.02, 0.0)
    }

    private fun weekPlan(
        rides: List<DatedRide>, settings: AthleteSettings, phase: Phase, focus: GoalFocus,
        target: TargetEvent?, applied: List<TypeContrast>, load: LoadPlan?, ftp: Double, today: Long, tssPerHour: Double,
        usualHours: Double, capHours: Double,
    ): WeekPlan {
        val rationale = ArrayList<String>()

        // Hours: enough to carry this week's planned load at your usual intensity, within the time you have.
        val baseHours = settings.weeklyHoursAvailable ?: usualHours
        var hours = when (phase) {
            Phase.TAPER -> baseHours * 0.6
            Phase.RECOVERY -> baseHours * 0.5
            else -> (load?.weeklyTss?.div(tssPerHour) ?: baseHours).coerceIn(minOf(capHours, usualHours * 0.8), capHours)
        }
        hours = ((hours * 2).roundToInt() / 2.0).coerceAtLeast(1.0)
        rationale += if (settings.weeklyHoursAvailable != null) "Built around the ${h1(settings.weeklyHoursAvailable)} h a week you have available."
        else "Built around your usual ${h1(usualHours)} h a week (median of the last 6 weeks), growing by up to 15%. Set your available hours in the coach's goal settings to plan around them instead."
        if (load != null && phase !in setOf(Phase.TAPER, Phase.RECOVERY) && load.rampPerWeek < rampFor(phase, load.ctl) - 0.5 && load.tsb >= -25) {
            rationale += "Time is the limit on your load: ${h1(capHours)} h a week at your usual ~${tssPerHour.roundToInt()} TSS/h supports fitness (CTL) of about ${(capHours * tssPerHour / 7).roundToInt()}. More hours, or harder key sessions, would let it rise faster."
        }

        // Mix: standard periodisation for phase + goal...
        val mix = template(phase)
        if (phase != Phase.RECOVERY) {
            focusDelta(focus).forEachIndexed { i, dlt -> val t = TrainingType.entries[i]; mix[t] = (mix.getValue(t) + dlt).coerceAtLeast(0.0) }
            if (phase == Phase.TAPER) mix[TrainingType.RACING] = 0.0
            if (phase == Phase.BASE) mix[TrainingType.RACING] = 0.0
            normalise(mix)
        }
        // ...then move intensity time from one type to another where your history clearly favours it,
        // hour for hour (redistribution only: total intensity is unchanged).
        if (phase != Phase.RECOVERY && phase != Phase.TAPER) {
            val intensityTotal = INTENSITY.sumOf { mix.getValue(it) }
            val weight = aerobicWeight(focus)
            for (c in applied) {
                val k = weight * when (c.evidence) { Evidence.CLEAR -> 0.5; Evidence.POSSIBLE -> 0.25; Evidence.LEANING, Evidence.UNCLEAR -> 0.0 }
                mix[c.better] = mix.getValue(c.better) * (1 + k)
                mix[c.worse] = mix.getValue(c.worse) * (1 - k)
                rationale += "More ${lower(c.better.label)}, less ${lower(c.worse.label)}: for the same training load, time at ${lower(ZoneDose.label(c.better))} has done more for your aerobic fitness than time at ${lower(ZoneDose.label(c.worse))} (${c.evidence.label.lowercase()} evidence)."
            }
            if (applied.isNotEmpty()) {
                val now = INTENSITY.sumOf { mix.getValue(it) }
                if (now > 0) INTENSITY.forEach { mix[it] = mix.getValue(it) * intensityTotal / now }
            } else rationale += "Intensity split follows standard ${phase.label.lowercase()}-phase guidance for ${focus.label.lowercase()} – your history doesn't yet show one kind of intensity beating another for you."
        }

        // Sessions.
        val maxKey = when (phase) { Phase.BASE, Phase.GENERAL -> 2; Phase.BUILD, Phase.PEAK -> 3; Phase.TAPER -> 2; Phase.RECOVERY -> 0 }
        fun typicalMin(t: TrainingType, default: Int): Int {
            val m = rides.filter { it.day > today - 180 && TrainingType.of(it.metrics.sessionType) == t }.map { it.summary.movingSec / 60.0 }
            return if (m.size >= 3) Stats.median(m).roundToInt().coerceIn(45, 150) else default
        }
        val keyTypes = (INTENSITY + TrainingType.RACING).sortedByDescending { mix.getValue(it) }
        val sessions = ArrayList<PlannedSession>()
        var keyCount = 0
        var keyMinutes = 0
        for (t in keyTypes) {
            val share = mix.getValue(t)
            if (share <= 0) continue
            val minutes = when (phase) {
                Phase.TAPER -> 60
                else -> typicalMin(t, when (t) { TrainingType.RACING -> 120; TrainingType.TEMPO_SWEET_SPOT -> 90; else -> 75 })
            }
            var n = (hours * 60 * share / minutes).roundToInt()
            // The build and peak phases need at least one quality session of their leading type.
            if (n == 0 && keyCount == 0 && phase in setOf(Phase.BUILD, Phase.PEAK, Phase.TAPER, Phase.GENERAL, Phase.BASE) && share >= 0.04) n = 1
            n = n.coerceAtMost(maxKey - keyCount)
            val ks = keySession(t, phase, focus, ftp, minutes)
            repeat(n) { sessions += ks }
            keyCount += n; keyMinutes += n * ks.minutes
        }
        val enduranceMin = (hours * 60 - keyMinutes).coerceAtLeast(0.0)
        if (enduranceMin >= 30) {
            val eventHours = target?.hours ?: focus.typicalHours
            val wantsLong = phase != Phase.TAPER && phase != Phase.RECOVERY && (hours >= 4 || eventHours >= 2.5)
            var rest = enduranceMin
            if (wantsLong) {
                val longCap = if (focus == GoalFocus.ULTRA || eventHours >= 7) eventHours * 0.6 else eventHours * 0.85
                // Progress from your recent longest ride (~25 min a week) toward what the event needs,
                // within this week's time: up to ~70% of the easy riding.
                val longest = rides.filter { it.day > today - 42 }.maxOfOrNull { it.summary.movingSec / 3600.0 } ?: 1.5
                val longTarget = minOf(longCap, maxOf(longest + 0.4, 1.5))
                val longMin = minOf(longTarget * 60, enduranceMin * 0.7, 6 * 60.0).coerceAtLeast(90.0).coerceAtMost(enduranceMin)
                val lm = (longMin / 15).toInt() * 15
                sessions += PlannedSession(TrainingType.ENDURANCE, "Long ride", "${h1(lm / 60.0)} h steady in zone 2 (${w(ftp, 0.56)}–${w(ftp, 0.75)} W)" +
                    if (eventHours >= 3) ". Practise event fuelling: 60–90 g carbohydrate per hour." else ".", lm, workout = steady(lm, 56, 75))
                rest -= lm
            }
            if (rest >= 30) {
                val n = ceil(rest / 90.0).toInt().coerceAtLeast(1)
                val each = ((rest / n) / 15).toInt() * 15
                val (title, detail) = if (phase == Phase.RECOVERY) "Recovery spin" to "Very easy, below ${w(ftp, 0.55)} W. Skip it if you feel flat."
                else "Endurance ride" to "Steady zone 2, ${w(ftp, 0.56)}–${w(ftp, 0.75)} W – conversational pace."
                val m = each.coerceAtLeast(30)
                repeat(n) { sessions += PlannedSession(TrainingType.ENDURANCE, title, detail, m, workout = if (phase == Phase.RECOVERY) steady(m, 40, 55) else steady(m, 56, 75)) }
            }
        }
        if (phase == Phase.TAPER) rationale += "Taper week: about 40% less riding, but the key efforts stay so you keep your sharpness."
        if (phase == Phase.RECOVERY) rationale += "Recovery after your event: easy riding only for about a week."

        val plannedTss = load?.weeklyTss ?: (hours * tssPerHour)
        return WeekPlan(
            hours = sessions.sumOf { it.minutes } / 60.0,
            tss = plannedTss,
            mix = mix.filterValues { it > 0.001 },
            sessions = sessions,
            rationale = rationale,
        )
    }

    private fun keySession(t: TrainingType, phase: Phase, focus: GoalFocus, ftp: Double, minutes: Int): PlannedSession {
        fun rep(n: Int, vararg steps: WorkoutStep) = WorkoutBlock(if (n > 1) "Main set" else "Main", n, steps.toList())
        fun on(min: Double, lo: Int, hi: Int = lo) = WorkoutStep((min * 60).roundToInt(), lo, hi)
        val easy = 55
        val (title, detail, main) = when (t) {
            TrainingType.THRESHOLD -> when (phase) {
                Phase.PEAK -> Triple("Threshold", "3×12 min at 100–105% FTP (${w(ftp, 1.0)}–${w(ftp, 1.05)} W), 4 min easy between.",
                    listOf(rep(3, on(12.0, 100, 105), on(4.0, easy))))
                Phase.TAPER -> Triple("Threshold opener", "2×8 min at 100% FTP (${w(ftp, 1.0)} W), 5 min easy between. Stop while it still feels good.",
                    listOf(rep(2, on(8.0, 100), on(5.0, easy))))
                else -> Triple("Threshold", "2×20 min at 95–100% FTP (${w(ftp, 0.95)}–${w(ftp, 1.0)} W), 5 min easy between.",
                    listOf(rep(2, on(20.0, 95, 100), on(5.0, easy))))
            }
            TrainingType.VO2MAX -> when {
                phase == Phase.TAPER -> Triple("VO2max opener", "4×2 min at 115% FTP (${w(ftp, 1.15)} W), 3 min easy between.",
                    listOf(rep(4, on(2.0, 115), on(3.0, 50))))
                focus == GoalFocus.CRITERIUM -> Triple("VO2max / anaerobic", "3 sets of 8×30 s at 130–150% FTP (${w(ftp, 1.3)}–${w(ftp, 1.5)} W) / 30 s easy, 5 min between sets.",
                    (1..3).flatMap { i ->
                        listOfNotNull(WorkoutBlock("Set $i", 8, listOf(on(0.5, 130, 150), on(0.5, 50))), if (i < 3) WorkoutBlock("Recover", 1, listOf(on(5.0, 50))) else null)
                    })
                phase == Phase.PEAK -> Triple("VO2max", "6×3 min at 115–120% FTP (${w(ftp, 1.15)}–${w(ftp, 1.2)} W), 3 min easy between.",
                    listOf(rep(6, on(3.0, 115, 120), on(3.0, 50))))
                else -> Triple("VO2max", "5×4 min at 110–120% FTP (${w(ftp, 1.1)}–${w(ftp, 1.2)} W), 4 min easy between.",
                    listOf(rep(5, on(4.0, 110, 120), on(4.0, 50))))
            }
            TrainingType.TEMPO_SWEET_SPOT -> if (focus == GoalFocus.GRAN_FONDO || focus == GoalFocus.ULTRA)
                Triple("Tempo", "60–90 min at 76–85% FTP (${w(ftp, 0.76)}–${w(ftp, 0.85)} W), ideally late in the ride.",
                    listOf(rep(1, on((minutes - 30.0).coerceIn(60.0, 90.0), 76, 85))))
            else Triple("Sweet spot", "3×15 min at 88–94% FTP (${w(ftp, 0.88)}–${w(ftp, 0.94)} W), 5 min easy between.",
                listOf(rep(3, on(15.0, 88, 94), on(5.0, easy))))
            TrainingType.RACING -> Triple("Race or hard group ride", "Race-like surges: practise positioning, following attacks and recovering at speed.", emptyList())
            TrainingType.ENDURANCE -> Triple("Endurance ride", "Steady zone 2.", listOf(rep(1, on(minutes.toDouble(), 56, 75))))
        }
        if (main.isEmpty() || t == TrainingType.ENDURANCE) return PlannedSession(t, title, detail, minutes, workout = main)
        val workout = withWarmupAndCooldown(minutes, main)
        return PlannedSession(t, title, detail, maxOf(minutes, workoutSeconds(workout) / 60), workout = workout)
    }

    fun workoutSeconds(blocks: List<WorkoutBlock>): Int = blocks.sumOf { b -> b.repeats * b.steps.sumOf { it.seconds } }

    /** 15 min ramped warm-up, the main set, zone 2 to fill the session's time, then a cool-down. */
    private fun withWarmupAndCooldown(minutes: Int, main: List<WorkoutBlock>): List<WorkoutBlock> {
        val warm = WorkoutBlock("Warm-up", 1, listOf(WorkoutStep(900, 50, 70, ramp = true)))
        val rest = minutes * 60 - 900 - workoutSeconds(main)
        val cool = if (rest >= 600) 600 else 300
        val filler = rest - cool
        return buildList {
            add(warm); addAll(main)
            if (filler >= 300) add(WorkoutBlock("Endurance", 1, listOf(WorkoutStep(filler / 60 * 60, 60, 70))))
            add(WorkoutBlock("Cool-down", 1, listOf(WorkoutStep(cool, 50))))
        }
    }

    private fun steady(minutes: Int, lo: Int, hi: Int) = listOf(WorkoutBlock("Steady", 1, listOf(WorkoutStep(minutes * 60, lo, hi))))

    // ---- Scheduling ---------------------------------------------------------------------------------

    /**
     * Puts the week's sessions on days from [startDay]: the long ride (and race-like rides) at the
     * weekend, key sessions as far from each other and from the long ride as possible (never on
     * back-to-back days when avoidable), easy rides in the gaps, and rest days left where nothing fits.
     */
    fun schedule(sessions: List<PlannedSession>, startDay: Long): List<PlannedSession> {
        val days = (startDay until startDay + 7).toList()
        val used = HashMap<Long, Int>()
        val hard = HashSet<Long>()
        val out = ArrayList<PlannedSession>()
        fun weekend(d: Long) = EpochDays.dayOfWeek(d) >= 6
        fun free(d: Long) = (used[d] ?: 0) == 0
        fun gap(d: Long) = hard.minOfOrNull { abs(it - d) } ?: 7L
        fun place(s: PlannedSession, d: Long, isHard: Boolean) { used[d] = (used[d] ?: 0) + 1; if (isHard) hard += d; out += s.copy(epochDay = d) }

        val long = sessions.filter { it.title == "Long ride" }
        val racing = sessions.filter { it.type == TrainingType.RACING }
        val key = sessions.filter { it.type in INTENSITY }
        val easy = sessions - long.toSet() - racing.toSet() - key.toSet()
        for (s in long + racing) {
            val d = days.filter { free(it) }.sortedWith(compareBy({ !weekend(it) }, { if (EpochDays.dayOfWeek(it) == 6) 0 else 1 }, { -gap(it) }, { it })).firstOrNull() ?: days.minBy { used[it] ?: 0 }
            place(s, d, true)
        }
        for (s in key) {
            // Not the first day if avoidable (you may have ridden hard yesterday), then max spacing.
            val d = days.filter { free(it) }.sortedWith(compareBy({ -minOf(gap(it), 3L) }, { it == startDay }, { it })).firstOrNull() ?: days.minBy { used[it] ?: 0 }
            place(s, d, true)
        }
        for (s in easy) {
            // Easy rides fill the gaps; prefer the day after a hard one (recovery) over the day before it.
            val d = days.filter { free(it) }.sortedWith(compareBy({ if ((it - 1) in hard) 0 else if ((it + 1) in hard) 2 else 1 }, { it })).firstOrNull() ?: days.minBy { used[it] ?: 0 }
            place(s, d, false)
        }
        return out.sortedBy { it.epochDay }
    }

    // ---- Notes ----------------------------------------------------------------------------------------

    private fun notes(
        phase: Phase, target: TargetEvent?, daysTo: Long?, justRaced: TargetEvent?, focus: GoalFocus,
        contrasts: List<TypeContrast>, personalised: Boolean, report: FitnessReport, load: LoadPlan?,
        week: WeekPlan, findings: List<CoachFinding>, outlooks: List<EventOutlook>,
    ): List<String> = buildList {
        when {
            justRaced != null -> add("Recovery: ${justRaced.name.ifBlank { "your event" }} was ${dateFmt.format(LocalDate.ofEpochDay(justRaced.epochDay))}. Easy riding this week, then back to training.")
            target != null && daysTo != null -> add("${phase.label} phase – ${weeksDays(daysTo)} to ${target.name.ifBlank { "your event" }} (${target.priority.name}, ${dateFmt.format(LocalDate.ofEpochDay(target.epochDay))}). ${phase.description}.")
            else -> add("No target event – progressive training for ${focus.label.lowercase()}. Add an event to get a periodised plan with a taper.")
        }
        contrasts.firstOrNull { it.evidence.graded }?.let { c ->
            add("What works for you: for the same training load, time at ${lower(ZoneDose.label(c.better))} has done more for your aerobic fitness than time at ${lower(ZoneDose.label(c.worse))} (${c.evidence.label.lowercase()} evidence).")
        }
        earlySignsNote(report)?.let { add(it) }
        if (!personalised && contrasts.none { it.evidence.graded }) {
            val model = report.trainingResponse
            add(if (model == null) "Not enough history yet to tell which training works best for you (needs about 5 months and 60 rides with power and heart rate) – using standard periodisation for now."
            else "Your history doesn't show one kind of intensity clearly beating another – so the plan uses a standard balanced mix for your goal.")
        }
        if (load != null) {
            val tsb = load.tsb
            when {
                tsb < -25 && phase != Phase.TAPER -> add("You're carrying a lot of fatigue (form ${signed(tsb)}): keep the next 2–3 days easy before the next key session.")
                tsb > 15 && phase in setOf(Phase.BASE, Phase.BUILD, Phase.GENERAL) -> add("You're fresh (form ${signed(tsb)}) – a good time for a hard session or an FTP test.")
            }
            add("This week: ~${h1(week.hours)} h and ~${week.tss.roundToInt()} TSS (fitness CTL ${load.ctl.roundToInt()} → ~${(load.ctl + load.rampPerWeek).roundToInt()}).")
        }
        outlooks.firstOrNull { it.event == target }?.let { o ->
            if (o.projectedCtl != null && o.projectedTsb != null)
                add("On the day: projected fitness CTL ${o.projectedCtl.roundToInt()} and form ${signed(o.projectedTsb)} (target ${signed(o.targetTsb.min)} to ${signed(o.targetTsb.max)}).")
        }
        findings.firstOrNull { it.kind == FindingKind.LIMITER }?.let { add("Main limiter: ${lower(it.title)} – ${it.detail}") }
    }

    // ---- helpers --------------------------------------------------------------------------------------

    /** "Tempo / sweet spot" -> "tempo / sweet spot", but "VO2max" stays as is. */
    private fun lower(label: String) = if (label.length > 1 && label[1].isUpperCase()) label else label.replaceFirstChar { it.lowercase() }

    private fun normalise(m: MutableMap<TrainingType, Double>) {
        val s = m.values.sum()
        if (s > 0) m.keys.toList().forEach { m[it] = m.getValue(it) / s }
    }

    private fun w(ftp: Double, f: Double) = (ftp * f / 5).roundToInt() * 5
    private fun h1(h: Double) = if (h == Math.rint(h)) "%.0f".format(h) else "%.1f".format(h)
    private fun pct(r: Double) = "${(r * 100).roundToInt()}%"
    private fun signed(v: Double, decimals: Int = 0): String {
        val x = if (abs(v) < 0.5 * Math.pow(10.0, -decimals.toDouble())) 0.0 else v // no "-0"
        return (if (x >= 0) "+" else "") + "%.${decimals}f".format(x)
    }
    private fun weeksDays(days: Long) = when {
        days == 0L -> "race day"
        days < 14 -> "$days day${if (days == 1L) "" else "s"}"
        else -> "${days / 7} weeks"
    }
}
