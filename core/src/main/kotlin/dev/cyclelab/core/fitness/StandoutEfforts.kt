package dev.cyclelab.core.fitness

import kotlinx.serialization.Serializable

/**
 * A best effort far above anything else ridden in the months around it. Real breakthroughs happen,
 * but a single ride standing this far clear is more often a power meter reading high (a missed zero
 * offset, a different bike). One such ride sets eFTP and 5-min power for weeks and can carry a
 * "what worked" finding on its own, so the report names it and the rider decides ("Ignore power data").
 */
@Serializable
data class StandoutEffort(
    val rideId: String,
    val epochDay: Long,
    val durationSec: Int,
    val watts: Int,
    /** The best any other ride managed for this duration within ±[StandoutEfforts.WINDOW_DAYS]. */
    val nextBestWatts: Int,
) {
    val marginPct: Double get() = (watts.toDouble() / nextBestWatts - 1) * 100
}

object StandoutEfforts {
    /** Durations that set eFTP and the 5-min marker. */
    val DURATIONS = listOf(300, 1200, 3600)
    const val WINDOW_DAYS = 180
    /** Ahead of every other ride in the window by this much (15%). */
    const val MARGIN = 0.15
    /** Other rides with this duration needed in the window before a ride can stand out. */
    const val MIN_OTHERS = 10

    /** Input per ride: id, day and its best power for each duration (seconds → W). */
    data class Effort(val rideId: String, val day: Long, val mmp: Map<Int, Int>)

    fun find(rides: List<Effort>): List<StandoutEffort> {
        val sorted = rides.sortedBy { it.day }
        val out = ArrayList<StandoutEffort>()
        for (dur in DURATIONS) {
            val withDur = sorted.filter { (it.mmp[dur] ?: 0) > 0 }
            var lo = 0; var hi = 0
            for (i in withDur.indices) {
                val r = withDur[i]
                while (withDur[lo].day < r.day - WINDOW_DAYS) lo++
                while (hi < withDur.size && withDur[hi].day <= r.day + WINDOW_DAYS) hi++
                if (hi - lo - 1 < MIN_OTHERS) continue
                var best = 0
                for (j in lo until hi) if (j != i) best = maxOf(best, withDur[j].mmp.getValue(dur))
                val w = r.mmp.getValue(dur)
                if (best > 0 && w >= best * (1 + MARGIN)) out += StandoutEffort(r.rideId, r.day, dur, w, best)
            }
        }
        // One entry per ride: the duration where it stands out most.
        return out.groupBy { it.rideId }.values.map { es -> es.maxBy { it.marginPct } }.sortedBy { it.epochDay }
    }
}
