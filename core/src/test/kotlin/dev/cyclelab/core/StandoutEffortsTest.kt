package dev.cyclelab.core

import dev.cyclelab.core.fitness.StandoutEfforts
import dev.cyclelab.core.fitness.StandoutEfforts.Effort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StandoutEffortsTest {
    /** Two rides a week for a year, 20-min power wandering 300-320 W. */
    private fun year(): MutableList<Effort> = (0 until 104).map { i ->
        Effort("ride-$i", 20_000L + i * 3 + i / 2, mapOf(300 to 360 + i % 7 * 3, 1200 to 300 + i % 11 * 2, 3600 to 270 + i % 5))
    }.toMutableList()

    @Test fun ordinaryHistory_flagsNothing() {
        assertEquals(emptyList(), StandoutEfforts.find(year()))
    }

    /** One ride 20% above every other ride around it: the signature of a power meter reading high. */
    @Test fun oneRideFarAboveTheRest_isNamed() {
        val rides = year()
        rides[60] = rides[60].copy(mmp = mapOf(300 to 430, 1200 to 380, 3600 to 300))
        val found = StandoutEfforts.find(rides)
        assertEquals(listOf("ride-60"), found.map { it.rideId })
        assertEquals(1200, found.single().durationSec, "reported where it stands out most")
        assertTrue(found.single().marginPct > 15)
    }

    /** Steady progress, even a big one over months, is not a standout. */
    @Test fun gradualImprovement_isNotFlagged() {
        val rides = (0 until 104).map { i -> Effort("ride-$i", 20_000L + i * 3, mapOf(1200 to 280 + i)) }
        assertEquals(emptyList(), StandoutEfforts.find(rides))
    }

    @Test fun tooFewRidesAround_noVerdict() {
        val rides = (0 until 8).map { i -> Effort("ride-$i", 20_000L + i * 3, mapOf(1200 to if (i == 4) 400 else 300)) }
        assertEquals(emptyList(), StandoutEfforts.find(rides))
    }
}
