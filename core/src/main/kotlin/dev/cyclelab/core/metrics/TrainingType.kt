package dev.cyclelab.core.metrics

import kotlinx.serialization.Serializable

/**
 * Broad kinds of training the coach reasons about. Each ride's [SessionType] falls into one; rides
 * without power ([SessionType.HR_ONLY]) can't be classified and belong to none.
 *
 * Deliberately coarse: there are only ~10 independent 4-week blocks in a year of history, so
 * estimating a separate response for every session type would mostly fit noise.
 */
@Serializable
enum class TrainingType(val label: String, val description: String) {
    ENDURANCE("Endurance", "Zone 1–2 riding, including long rides and recovery spins"),
    TEMPO_SWEET_SPOT("Tempo / sweet spot", "Sustained 76–95% FTP"),
    THRESHOLD("Threshold", "Intervals at 95–106% FTP"),
    VO2MAX("VO2max / anaerobic", "Hard intervals above 106% FTP"),
    RACING("Racing / hard group", "Long, hard, surgy rides");

    companion object {
        fun of(t: SessionType): TrainingType? = when (t) {
            SessionType.RECOVERY, SessionType.ENDURANCE, SessionType.LONG_ENDURANCE -> ENDURANCE
            SessionType.TEMPO, SessionType.SWEET_SPOT -> TEMPO_SWEET_SPOT
            SessionType.THRESHOLD -> THRESHOLD
            SessionType.VO2MAX, SessionType.ANAEROBIC -> VO2MAX
            SessionType.RACE_OR_HARD_GROUP -> RACING
            SessionType.HR_ONLY -> null
        }

        /**
         * A structured session (tempo, sweet spot, threshold or VO2max work) rarely runs past this; the
         * rest of a longer ride is riding around the efforts. A 5-hour ride with 10 minutes of VO2max
         * work is not 5 hours of VO2max training.
         */
        const val SESSION_MAX_HOURS = 2.0

        /**
         * Hours of a ride credited to each kind of training: the ride's own type for up to
         * [SESSION_MAX_HOURS] when it's a structured session, the rest as endurance. Endurance and
         * racing rides count in full. Empty when the ride has no type.
         */
        fun hoursByType(type: TrainingType?, hours: Double): Map<TrainingType, Double> = when (type) {
            null -> emptyMap()
            ENDURANCE, RACING -> mapOf(type to hours)
            else -> if (hours <= SESSION_MAX_HOURS) mapOf(type to hours)
                else mapOf(type to SESSION_MAX_HOURS, ENDURANCE to hours - SESSION_MAX_HOURS)
        }
    }
}
