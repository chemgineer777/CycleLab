package dev.cyclelab.core

import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.metrics.RideAnalyzer
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every number on the power curves can be traced back to the ride that set it. */
class PowerCurveSourcesTest {
    private val today = LocalDate.of(2026, 6, 1)
    private fun at(daysAgo: Long) = today.minusDays(daysAgo).atTime(8, 0).toInstant(ZoneOffset.UTC)

    // A punchy ride (best short power), a long steady one (best 20-60 min), both recent; an old monster
    // ride that holds the all-time 5-min record but is outside the last 6 weeks.
    private val punchy = RideAnalyzer.summarize(Synth.ride(at(3), listOf(900 to 150, 300 to 380, 600 to 150, 10 to 900, 900 to 150)))
    private val steady = RideAnalyzer.summarize(Synth.ride(at(10), listOf(600 to 160, 3600 to 255, 600 to 150)))
    private val oldRecord = RideAnalyzer.summarize(Synth.ride(at(200), listOf(900 to 150, 300 to 420, 900 to 150)))
    private val rides = listOf(punchy, steady, oldRecord)

    @Test fun eachPointNamesTheRideThatSetIt() {
        val r = FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "UTC"), today = today)
        val byId = rides.associateBy { it.id }
        for ((curve, sources) in listOf(
            r.powerCurveRecent to r.powerCurveRecentRides,
            r.powerCurvePrevious to r.powerCurvePreviousRides,
            r.powerCurveAllTime to r.powerCurveAllTimeRides,
        )) {
            assertEquals(curve.keys, sources.keys)
            for ((d, w) in curve) assertEquals(w, byId.getValue(sources.getValue(d)).mmp[d], "duration $d")
        }
        assertEquals(punchy.id, r.powerCurveRecentRides[300])
        assertEquals(punchy.id, r.powerCurveRecentRides[5])
        assertEquals(steady.id, r.powerCurveRecentRides[3600])
        assertEquals(oldRecord.id, r.powerCurveAllTimeRides[300])
        assertTrue(r.powerCurvePreviousRides.isEmpty())
    }

    @Test fun excludedRidesNeverHoldARecord() {
        val r = FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "UTC", excludedRideIds = setOf(oldRecord.id)), today = today)
        assertTrue(oldRecord.id !in r.powerCurveAllTimeRides.values)
        assertEquals(punchy.id, r.powerCurveAllTimeRides[300])
    }
}
