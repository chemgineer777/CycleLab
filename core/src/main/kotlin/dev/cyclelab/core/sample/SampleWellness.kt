package dev.cyclelab.core.sample

import dev.cyclelab.core.wellness.WellnessDay
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Synthetic wellness for the demo season: HRV around 62 ms and resting HR around 48 bpm, both
 * slowly improving, with dips after the hard Tuesday/Thursday sessions and the odd short night
 * that drags the next morning down. Plain Kotlin (portable), so it works anywhere the engine does.
 */
object SampleWellness {
    fun days(fromDay: Long, toDay: Long, seed: Int = 7): List<WellnessDay> {
        val rnd = Random(seed)
        val n = (toDay - fromDay).toDouble().coerceAtLeast(1.0)
        return (fromDay..toDay).map { d ->
            val progress = (d - fromDay) / n
            // 1970-01-01 was a Thursday: (d + 3) mod 7 = 0 on Mondays.
            val dow = ((d + 3).mod(7L)).toInt()
            val afterHard = dow == 2 || dow == 4 // morning after Tuesday / Thursday intervals
            val shortNight = rnd.nextDouble() < 0.12
            val sleep = (if (shortNight) 5.2 else 7.4) + rnd.nextDouble(-0.5, 0.5)
            val hrv = 58 + 8 * progress + 3 * sin(2 * PI * progress * 3) - (if (afterHard) 6 else 0) - (if (shortNight) 7 else 0) + rnd.nextDouble(-4.0, 4.0)
            val rhr = 50 - 3 * progress + (if (afterHard) 2 else 0) + (if (shortNight) 3 else 0) + rnd.nextDouble(-1.5, 1.5)
            WellnessDay(
                epochDay = d,
                hrvMs = (hrv * 10).roundToInt() / 10.0,
                restingHr = rhr.roundToInt().toDouble(),
                sleepHours = (sleep * 10).roundToInt() / 10.0,
                sleepScore = (55 + sleep * 4 + rnd.nextDouble(-6.0, 6.0)).roundToInt().toDouble().coerceIn(1.0, 100.0),
                weightKg = ((72.5 - 1.5 * progress + rnd.nextDouble(-0.4, 0.4)) * 10).roundToInt() / 10.0,
            )
        }
    }
}
