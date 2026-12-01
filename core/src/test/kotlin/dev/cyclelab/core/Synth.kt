package dev.cyclelab.core

import dev.cyclelab.core.model.DeviceReportedProfile
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideStreams
import java.time.Instant
import kotlin.math.exp
import kotlin.random.Random

/**
 * Synthetic rider with known physiology, so tests can check the analysis recovers the truth:
 *
 *   HR = hrBase + bpmPerWatt * P_smoothed(60 s) + driftPerHour * hours + bpmPerDegC * (T - 15) + noise
 */
data class Physiology(
    val hrBase: Double = 60.0,
    val bpmPerWatt: Double = 0.38,
    val driftPerHour: Double = 4.0,
    val bpmPerDegC: Double = 0.6,
    val noiseBpm: Double = 1.0,
)

/** (duration seconds, watts) */
typealias Seg = Pair<Int, Int>

object Synth {
    fun ride(
        start: Instant,
        segments: List<Seg>,
        phys: Physiology = Physiology(),
        tempStart: Double = 15.0,
        tempEnd: Double = 15.0,
        powerNoise: Int = 8,
        seed: Int = start.epochSecond.toInt(),
        pauseAtSec: Int? = null,
        pauseLenSec: Int = 300,
    ): Ride {
        val rnd = Random(seed)
        val n = segments.sumOf { it.first }
        val power = IntArray(n)
        var i = 0
        for ((dur, w) in segments) repeat(dur) {
            power[i++] = if (w == 0) 0 else (w + rnd.nextInt(-powerNoise, powerNoise + 1)).coerceAtLeast(0)
        }
        val elapsed = IntArray(n) { idx -> if (pauseAtSec != null && idx >= pauseAtSec) idx + pauseLenSec else idx }
        val temp = FloatArray(n) { idx -> (tempStart + (tempEnd - tempStart) * idx / n).toFloat() }
        val k = 1 - exp(-1 / 60.0)
        var ew = power[0].toDouble()
        val hr = IntArray(n) { idx ->
            ew += (power[idx] - ew) * k
            val h = phys.hrBase + phys.bpmPerWatt * ew + phys.driftPerHour * elapsed[idx] / 3600.0 +
                phys.bpmPerDegC * (temp[idx] - 15.0) + rnd.nextDouble(-phys.noiseBpm, phys.noiseBpm)
            h.toInt().coerceIn(40, 220)
        }
        val cad = IntArray(n) { if (power[it] > 0) 88 else 0 }
        return Ride(
            id = "ride-${start.epochSecond}",
            startTime = start,
            sport = "CYCLING", subSport = "ROAD", indoor = false,
            streams = RideStreams(elapsed, power, hr, cad, FloatArray(n) { 8f }, FloatArray(n) { 100f }, temp),
            totalDistanceM = n * 8.0, totalAscentM = 0.0, totalElapsedSec = elapsed.last(),
            device = DeviceReportedProfile(weightKg = 72.0),
        )
    }

    /** Critical-power model maximal power for a duration. */
    fun cpPower(cp: Double, wPrime: Double, sec: Int) = (cp + wPrime / sec).toInt()

    /** A test ride with maximal 3/5/10/20-minute efforts consistent with the CP model. */
    fun testRide(start: Instant, cp: Double, wPrime: Double = 20000.0, phys: Physiology = Physiology()): Ride {
        val easy = (cp * 0.55).toInt()
        val segs = mutableListOf<Seg>(900 to easy)
        for (d in listOf(180, 300, 600, 1200)) { segs += d to cpPower(cp, wPrime, d); segs += 600 to easy }
        return ride(start, segs, phys, powerNoise = 0)
    }
}
