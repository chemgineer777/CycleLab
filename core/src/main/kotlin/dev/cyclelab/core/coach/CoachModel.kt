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
    /** Goal-weighted marker change (%) per extra hour of this training in a 4-week block. */
    val perHourPct: Double?,
    /** Same, per 100 TSS (per unit of fatigue). */
    val per100TssPct: Double?,
    val evidence: Evidence,
    /** Hours of this training in the last 12 weeks. */
    val recentHours: Double,
    /** Per-marker detail: marker name -> % per hour. */
    val byMarker: Map<String, Double> = emptyMap(),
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
    /** True when at least one kind of training has clear or possible evidence. */
    val personalised: Boolean,
    val load: LoadPlan?,
    val week: WeekPlan,
    val findings: List<CoachFinding>,
    val upcoming: List<EventOutlook>,
    val caveats: List<String>,
)
