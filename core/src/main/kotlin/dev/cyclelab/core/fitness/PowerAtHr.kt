package dev.cyclelab.core.fitness

import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.model.hrPowerBins
import kotlinx.serialization.Serializable
import kotlin.math.abs

/**
 * "Power at a fixed heart rate": the power a ride shows at one reference heart rate, held the same
 * across the whole history so it can show fitness change (like HR at reference power, the other way
 * round). Unlike efficiency factor it doesn't need a steady ride: any ride with a few minutes around
 * the reference HR counts, which gives several times more measurements.
 *
 * Per ride, from [RideSummary.hrPowerBins] (60 s smoothed, after the first 10 min): the bins within
 * ±[HALF_BAND] bpm of the reference, each moved to the reference HR along a rider-wide slope (W per
 * bpm, pooled within rides), averaged by time. Needs [MIN_SECONDS] in the band.
 */
object PowerAtHr {
    const val HALF_BAND = 7
    const val MIN_SECONDS = 300
    private const val DEFAULT_SLOPE = 2.5

    @Serializable
    data class Reference(val hr: Double, val wattsPerBpm: Double, val rides: Int)

    /** Centre the band where the most rides have enough time, so the most rides can be measured. */
    fun reference(rides: List<RideSummary>, centre: Int? = null): Reference? {
        val withBins = rides.filter { it.hrPowerBins.isNotEmpty() }
        if (withBins.isEmpty()) return null
        fun count(c: Int) = withBins.count { s -> s.hrPowerBins.filter { abs(it.meanHr - c) <= HALF_BAND }.sumOf { it.seconds } >= MIN_SECONDS }
        val c = centre ?: (100..180).maxByOrNull { count(it) } ?: return null
        val n = count(c)
        if (n == 0) return null
        // Pooled within-ride slope of power on HR inside the band.
        var sxy = 0.0; var sxx = 0.0
        for (s in withBins) {
            val bins = s.hrPowerBins.filter { abs(it.meanHr - c) <= HALF_BAND }
            val w = bins.sumOf { it.seconds }.toDouble()
            if (bins.size < 2 || w < MIN_SECONDS) continue
            val mh = bins.sumOf { it.meanHr * it.seconds } / w
            val mp = bins.sumOf { it.meanPower * it.seconds } / w
            for (b in bins) { sxy += b.seconds * (b.meanHr - mh) * (b.meanPower - mp); sxx += b.seconds * (b.meanHr - mh) * (b.meanHr - mh) }
        }
        val slope = if (sxx > 0) (sxy / sxx).coerceIn(0.5, 6.0) else DEFAULT_SLOPE
        return Reference(c.toDouble(), slope, n)
    }

    fun value(s: RideSummary, ref: Reference): Double? {
        val bins = s.hrPowerBins.filter { abs(it.meanHr - ref.hr) <= HALF_BAND }
        val w = bins.sumOf { it.seconds }
        if (w < MIN_SECONDS) return null
        return bins.sumOf { (it.meanPower + ref.wattsPerBpm * (ref.hr - it.meanHr)) * it.seconds } / w
    }
}
