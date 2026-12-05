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
    }
}
