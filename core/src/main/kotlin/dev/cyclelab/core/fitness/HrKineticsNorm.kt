package dev.cyclelab.core.fitness

import dev.cyclelab.core.model.HrEvent
import dev.cyclelab.core.util.Stats

/**
 * Per-ride heart-rate kinetics, made comparable across rides: each event's HR change depends on the
 * size of the power change and where HR started, so a rider-wide regression takes those out and each
 * ride gets its value at the rider's typical step and starting HR.
 */
object HrKineticsNorm {
    /** Events needed across the history to fit the adjustment. */
    const val MIN_EVENTS = 30

    data class RideValues(
        /** HR rise 3 min into an effort, bpm, at the typical step and starting HR (lower = fitter). */
        val onsetRiseBpm: Double?,
        /** HR drop in the first 60 s after an effort, bpm, at the typical step and HR (higher = fitter). */
        val recoveryDropBpm: Double?,
    )

    fun byRide(rides: List<DatedRide>): Map<String, RideValues> {
        val onsets = rides.flatMap { r -> r.summary.hrEvents.filter { it.kind == HrEvent.Kind.ONSET }.map { r.summary.id to it } }
        val recs = rides.flatMap { r -> r.summary.hrEvents.filter { it.kind == HrEvent.Kind.RECOVERY && it.dropBpm60 != null }.map { r.summary.id to it } }
        val onset = adjusted(onsets) { it.toHr - it.fromHr }
        val rec = adjusted(recs) { it.dropBpm60!! }
        return (onset.keys + rec.keys).associateWith { RideValues(onset[it], rec[it]) }
    }

    /** y ~ step + starting HR across all events; per ride, the mean of y moved to the median step and HR. */
    private fun adjusted(events: List<Pair<String, HrEvent>>, y: (HrEvent) -> Double): Map<String, Double> {
        if (events.size < MIN_EVENTS) return emptyMap()
        val step = events.map { it.second.effortW - it.second.easyW }
        val from = events.map { it.second.fromHr }
        val ys = events.map { y(it.second) }
        val reg = Stats.ols(events.indices.map { doubleArrayOf(step[it], from[it]) }, ys) ?: return emptyMap()
        val refStep = step.sorted()[step.size / 2]
        val refFrom = from.sorted()[from.size / 2]
        val b1 = reg.coefficients[1]; val b2 = reg.coefficients[2]
        return events.indices.groupBy { events[it].first }.mapValues { (_, idx) ->
            idx.map { i -> ys[i] - b1 * (step[i] - refStep) - b2 * (from[i] - refFrom) }.average()
        }
    }
}
