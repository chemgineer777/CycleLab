package dev.cyclelab.core.response

import dev.cyclelab.core.metrics.PowerMath
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.model.RideSummary

/**
 * The training dose the response model uses (owner's choice, Dec 2026): time in each power zone,
 * from 30-second power, weighted by how hard the zone is. Zones are fractions of the FTP in use on
 * that ride. The model reuses the [TrainingType] slots, each standing for one zone:
 * ENDURANCE = aerobic (< 76% FTP, including coasting and spins), TEMPO_SWEET_SPOT = 76–95%,
 * THRESHOLD = 95–106%, VO2MAX = 106–120%, RACING = anaerobic (> 120%).
 *
 * Weights: one hour in a zone counts as [WEIGHT] hours of aerobic riding ("20 minutes of threshold is
 * worth hours of aerobic riding"). On the owner's 5 years this predicted unseen weeks better than whole
 * rides by session label (+9.9% vs +8.5%), and in 100 random seasons it raised fewer false alarms for
 * riders who train by feel. Tried and rejected: the same zone time unweighted (+5.5%), only time inside
 * sustained ≥2 min efforts (+2.6%, weighted +6.7%), 5 or 3 buckets of whole rides by content (+7.6%,
 * +6.9%) and dropping rides without power (+7.0%). Rides without power have no zone time; their hours
 * stay in the model's no-power control column.
 */
object ZoneDose {
    /** Lower bound of each zone as a fraction of FTP. */
    val LOWER: Map<TrainingType, Double> = mapOf(
        TrainingType.ENDURANCE to 0.0, TrainingType.TEMPO_SWEET_SPOT to 0.76, TrainingType.THRESHOLD to 0.95,
        TrainingType.VO2MAX to 1.06, TrainingType.RACING to 1.20,
    )

    /** Aerobic-equivalent hours per hour in each zone. */
    val WEIGHT: Map<TrainingType, Double> = mapOf(
        TrainingType.ENDURANCE to 1.0, TrainingType.TEMPO_SWEET_SPOT to 4.0, TrainingType.THRESHOLD to 8.0,
        TrainingType.VO2MAX to 12.0, TrainingType.RACING to 15.0,
    )

    /** What each slot means when it holds zone time. */
    fun label(t: TrainingType): String = when (t) {
        TrainingType.ENDURANCE -> "Aerobic"
        TrainingType.TEMPO_SWEET_SPOT -> "Tempo / sweet spot"
        TrainingType.THRESHOLD -> "Threshold"
        TrainingType.VO2MAX -> "VO2max"
        TrainingType.RACING -> "Anaerobic"
    }

    fun range(t: TrainingType): String = when (t) {
        TrainingType.ENDURANCE -> "below 76% FTP"
        TrainingType.TEMPO_SWEET_SPOT -> "76–95% FTP"
        TrainingType.THRESHOLD -> "95–106% FTP"
        TrainingType.VO2MAX -> "106–120% FTP"
        TrainingType.RACING -> "above 120% FTP"
    }

    /**
     * Real hours in each zone on this ride (30 s power histogram), or null without power or FTP.
     * Time not covered by the histogram (coasting, short pauses) counts as aerobic.
     */
    fun hours(s: RideSummary, ftp: Double?): Map<TrainingType, Double>? {
        val h = s.powerHist30s
        if (h.isEmpty() || ftp == null || ftp <= 0) return null
        val zones = DoubleArray(5)
        val order = TrainingType.entries
        h.forEachIndexed { i, sec ->
            val frac = (i + 0.5) * PowerMath.HIST_BIN_W / ftp
            var z = 0
            for (k in order.indices) if (frac >= LOWER.getValue(order[k])) z = k
            zones[z] += sec / 3600.0
        }
        val hard = zones[1] + zones[2] + zones[3] + zones[4]
        zones[0] = (s.movingSec / 3600.0 - hard).coerceAtLeast(0.0)
        return order.indices.associate { order[it] to zones[it] }
    }
}
