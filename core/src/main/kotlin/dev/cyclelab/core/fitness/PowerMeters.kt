package dev.cyclelab.core.fitness

import dev.cyclelab.core.util.EpochDays
import dev.cyclelab.core.util.Num
import dev.cyclelab.core.util.Stats
import kotlinx.serialization.Serializable
import kotlin.math.abs

@Serializable
data class PowerMeterInfo(
    val id: String,
    val name: String,
    val rides: Int,
    val firstDay: Long,
    val lastDay: Long,
    /** Steady rides usable for the comparison. */
    val steadyRides: Int,
    /** This meter's power for the same heart rate, relative to your main meter around the same time (1.05 = reads 5% high). */
    val ratioVsOthers: Double? = null,
    /** The meter reads clearly differently from the others (≥ [PowerMeterGuard.FLAG_RATIO]). */
    val flagged: Boolean = false,
    val rideIds: List<String> = emptyList(),
    /** The meter with the most rides: the reference the others are compared with. */
    val main: Boolean = false,
)

@Serializable
data class PowerMeterReport(val meters: List<PowerMeterInfo>, val warnings: List<String>)

/**
 * Power-meter swap / calibration guard.
 *
 * Every power meter reads a little differently, and a new one, a battery swap or a missed zero
 * offset can shift every number by 5-10%. That would look like a sudden fitness change in eFTP,
 * the power curve and "what worked". Heart rate doesn't care which meter is fitted, so for each
 * other meter we compare its steady rides' efficiency (power per heartbeat, already normalised for
 * indoor/outdoor, intensity and heat) against rides on your main meter (the most used) within ±60
 * days - close enough in time that fitness hasn't changed much.
 */
object PowerMeterGuard {
    const val FLAG_RATIO = 0.20
    private const val WINDOW_DAYS = 60
    private const val MIN_RIDES = 4

    fun analyze(rides: List<DatedRide>, steadyEf: List<Pair<DatedRide, Double>>): PowerMeterReport? {
        val withMeter = rides.filter { it.summary.powerMeterId != null && it.summary.hasPower }
        val groups = withMeter.groupBy { it.summary.powerMeterId!! }
        if (groups.size < 2) return null
        val efByMeter = steadyEf.filter { it.first.summary.powerMeterId != null }.groupBy { it.first.summary.powerMeterId!! }
        // Two meters disagreeing can't say which is wrong, so each is judged against your main one
        // (the meter with the most rides).
        val main = groups.maxBy { it.value.size }.key
        val mainEf = efByMeter[main].orEmpty()

        val meters = groups.map { (id, rs) ->
            val mine = efByMeter[id].orEmpty()
            var ratio: Double? = null
            if (id != main && mine.size >= MIN_RIDES) {
                val myDays = mine.map { it.first.day }
                val others = mainEf.filter { (r, _) -> myDays.any { abs(it - r.day) <= WINDOW_DAYS } }
                // Only the part of this meter's history that overlaps the others in time.
                val otherDays = others.map { it.first.day }
                val mineNear = mine.filter { (r, _) -> otherDays.any { abs(it - r.day) <= WINDOW_DAYS } }
                if (others.size >= MIN_RIDES && mineNear.size >= MIN_RIDES) {
                    ratio = Stats.median(mineNear.map { it.second }) / Stats.median(others.map { it.second })
                }
            }
            PowerMeterInfo(
                id = id, name = rs.first().summary.powerMeterName ?: id, rides = rs.size,
                firstDay = rs.minOf { it.day }, lastDay = rs.maxOf { it.day }, steadyRides = mine.size,
                ratioVsOthers = ratio, flagged = ratio != null && abs(ratio - 1) >= FLAG_RATIO,
                rideIds = rs.map { it.summary.id }, main = id == main,
            )
        }.sortedBy { it.firstDay }

        val warnings = meters.filter { it.flagged }.map { m ->
            val pct = (m.ratioVsOthers!! - 1) * 100
            "${m.name} reads about ${Num.fixed(abs(pct), 0)}% ${if (pct > 0) "higher" else "lower"} than your main power meter " +
                "(${meters.first { it.main }.name}) for the same heart rate (${m.rides} rides, ${EpochDays.dayMonth(m.firstDay)} – ${EpochDays.dayMonth(m.lastDay)}). " +
                "Power-based numbers from it (eFTP, power curve, TSS) may be off by that much. Check its zero offset / calibration, " +
                "or ignore its power so those rides count from heart rate only."
        }
        return PowerMeterReport(meters, warnings)
    }
}
