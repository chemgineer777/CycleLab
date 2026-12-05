package dev.cyclelab.core.coach

import dev.cyclelab.core.fitness.TrendPoint
import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.metrics.TrainingType
import kotlinx.serialization.Serializable

// ---- What the athlete tells the coach (stored in AthleteSettings) -----------------------------

/** What you're generally training for, or what kind of event a [TargetEvent] is. */
@Serializable
enum class GoalFocus(val label: String, val description: String) {
    GENERAL_FITNESS("General fitness", "Get fitter and healthier, no specific event"),
    GRAN_FONDO("Gran fondo / sportive", "Long road events, 3–7 h, steady with climbs"),
    ULTRA("Ultra / bikepacking", "Very long days, 7 h+, pacing and durability matter most"),
    ROAD_RACE("Road race", "Mass-start racing: repeated surges on top of a big engine"),
    CRITERIUM("Criterium / short race", "Short, very surgy: VO2max and anaerobic repeatability"),
    TIME_TRIAL("Time trial / triathlon", "Steady maximal power for 20–90 min"),
    CLIMBING("Climbing / hill climbs", "Sustained climbs: threshold and VO2max power per kg"),
    GRAVEL("Gravel / mountain bike", "Long and variable: endurance plus repeated hard efforts");

    /** Typical event length when none is entered. */
    val typicalHours: Double get() = when (this) {
        GENERAL_FITNESS -> 2.0; GRAN_FONDO -> 5.0; ULTRA -> 10.0; ROAD_RACE -> 3.0; CRITERIUM -> 1.0
        TIME_TRIAL -> 1.0; CLIMBING -> 2.0; GRAVEL -> 4.0
    }
}

/** A = the season's main goal (full taper); B = important (short taper); C = training race (ride through). */
@Serializable
enum class EventPriority(val label: String) { A("A – main goal"), B("B – important"), C("C – training race") }

@Serializable
data class TargetEvent(
    val id: String,
    val name: String,
    val epochDay: Long,
    val priority: EventPriority = EventPriority.A,
    val focus: GoalFocus = GoalFocus.GRAN_FONDO,
    /** Expected riding time; null = typical for [focus]. */
    val durationHours: Double? = null,
) {
    val hours: Double get() = durationHours?.takeIf { it in 0.2..72.0 } ?: focus.typicalHours
}

// ---- What the coach says (part of FitnessReport) ----------------------------------------------

@Serializable
enum class Phase(val label: String, val description: String) {
    BASE("Base", "Build aerobic engine and durability: mostly endurance, a little tempo and threshold"),
    BUILD("Build", "Raise threshold and VO2max with 2–3 key sessions a week on top of endurance"),
    PEAK("Peak", "Race-specific sharpening: event-like efforts, volume held, recovery protected"),
    TAPER("Taper", "Cut volume ~40–50% and keep short, sharp efforts so you arrive fresh"),
    RECOVERY("Recovery", "Easy riding after a key event before training resumes"),
    GENERAL("Progressive training", "No target event: steady progression toward your goal");
}

/** How well one kind of training has worked for you, across the fitness markers that matter for your goal. */
@Serializable
data class TypeResponse(
    val type: TrainingType,
    /**
     * From the training-response model: change in aerobic fitness on steady rides (efficiency, HR at
     * a fixed power, drift, power fade; in SDs of ride-to-ride variation) per extra hour a week of
     * this training, sustained for ~6 weeks. Null until the model has enough history.
     */
    val scorePerHourWeek: Double?,
    val scoreStdErr: Double? = null,
    /** The same effect on efficiency alone (% per extra h/week), when efficiency is measured. */
    val efficiencyPctPerHourWeek: Double? = null,
    /** Evidence for this type on its own. The plan only acts on [CoachReport.contrasts]. */
    val evidence: Evidence,
    /** Hours of this training in the last 12 weeks. */
    val recentHours: Double,
)

@Serializable
enum class FindingKind { LIMITER, STRENGTH, NOTE }

@Serializable
data class CoachFinding(val kind: FindingKind, val title: String, val detail: String)

@Serializable
data class PlannedSession(
    val type: TrainingType,
    val title: String,
    val detail: String,
    val minutes: Int,
    /** Suggested day (epoch day); null for plans saved before sessions were scheduled. */
    val epochDay: Long? = null,
    /** Structured steps (for sending to a head unit); empty = ride it by feel from [detail]. */
    val workout: List<WorkoutBlock> = emptyList(),
)

/** One step of a structured workout, as % of FTP. A ramp goes from [lowPct] to [highPct]. */
@Serializable
data class WorkoutStep(val seconds: Int, val lowPct: Int, val highPct: Int = lowPct, val ramp: Boolean = false)

/** Steps repeated [repeats] times, e.g. "5x (4 min hard, 4 min easy)". */
@Serializable
data class WorkoutBlock(val label: String, val repeats: Int, val steps: List<WorkoutStep>)

/**
 * The plan for one 7-day window as it stood when it was adopted, kept so it can be compared with
 * what you actually rode ("planned vs done"). The live plan changes daily as rides arrive; this doesn't.
 */
@Serializable
data class PlanSnapshot(
    val startDay: Long,
    val sessions: List<PlannedSession>,
    val hours: Double,
    val tss: Double,
    /** True once these sessions were sent to the intervals.icu calendar (and on to Garmin). */
    val sentToCalendar: Boolean = false,
) {
    val endDay: Long get() = startDay + 6
}

@Serializable
enum class SessionStatus(val label: String) { DONE("Done"), SWAPPED("Different ride"), MISSED("Missed"), UPCOMING("Coming up"), TODAY("Today") }

@Serializable
data class SessionCheck(
    val session: PlannedSession,
    val status: SessionStatus,
    /** The ride that fulfilled it, if any. */
    val rideId: String? = null,
    val rideLabel: String? = null,
)

/** One planned week against what was ridden. */
@Serializable
data class PlanWeek(
    val startDay: Long,
    val endDay: Long,
    val finished: Boolean,
    val plannedHours: Double,
    val actualHours: Double,
    val plannedTss: Double,
    val actualTss: Double,
    val plannedKey: Int,
    val doneKey: Int,
    val checks: List<SessionCheck>,
    /** Rides in the window that no planned session accounts for. */
    val extraRides: Int,
    /** CTL at the end of the week minus at the start (null while in progress). */
    val ctlChange: Double? = null,
) {
    /** Share of planned sessions done as planned (0-1). */
    val completion: Double get() = if (checks.isEmpty()) 0.0 else checks.count { it.status == SessionStatus.DONE } / checks.size.toDouble()
    val hoursRatio: Double get() = if (plannedHours > 0) actualHours / plannedHours else 0.0
}

@Serializable
data class PlanCompliance(
    /** The week in progress, if a plan is active. */
    val current: PlanWeek?,
    /** Finished weeks, newest first. */
    val history: List<PlanWeek>,
    /** Summary lines (how consistently plans are followed, and whether it showed in fitness). */
    val notes: List<String>,
)

@Serializable
data class WeekPlan(
    val hours: Double,
    val tss: Double,
    /** Planned share of time per kind of training. */
    val mix: Map<TrainingType, Double>,
    val sessions: List<PlannedSession>,
    /** Why the plan looks the way it does. */
    val rationale: List<String>,
)

@Serializable
data class EventOutlook(
    val event: TargetEvent,
    val daysToGo: Long,
    /** Projected fitness / form on the morning of the event if you follow the plan. */
    val projectedCtl: Double?,
    val projectedTsb: Double?,
    val targetTsb: ClosedRangeDto,
    val taperDays: Int,
    val advice: String,
)

/** Serializable closed range. */
@Serializable
data class ClosedRangeDto(val min: Double, val max: Double) {
    operator fun contains(v: Double) = v in min..max
}

@Serializable
data class LoadPlan(
    val ctl: Double,
    val atl: Double,
    val tsb: Double,
    /** Planned CTL change per week (TSS/day per week). */
    val rampPerWeek: Double,
    val weeklyTss: Double,
    /** Typical TSS per hour of your riding (recent). */
    val tssPerHour: Double,
    /** Projected daily CTL and TSB from today to the target event (or 8 weeks). */
    val projectedCtl: List<TrendPoint>,
    val projectedTsb: List<TrendPoint>,
)

@Serializable
data class CoachReport(
    val goal: GoalFocus,
    val phase: Phase,
    /** The event the plan is built around, if any. */
    val targetEvent: TargetEvent?,
    val daysToTarget: Long?,
    /** The coach's summary, most important first. */
    val notes: List<String>,
    val responses: List<TypeResponse>,
    /** True when a graded contrast between two intensity types changed this week's mix. */
    val personalised: Boolean,
    val load: LoadPlan?,
    val week: WeekPlan,
    val findings: List<CoachFinding>,
    val upcoming: List<EventOutlook>,
    val caveats: List<String>,
    /** Readiness this morning (form and, where recorded, HRV / resting HR / sleep). */
    val readiness: dev.cyclelab.core.wellness.Readiness? = null,
    /** Planned vs done for adopted plans. */
    val compliance: PlanCompliance? = null,
    /** Intensity types compared hour for hour by the training-response model; graded ones shape the mix. */
    val contrasts: List<dev.cyclelab.core.response.TypeContrast> = emptyList(),
)
