package dev.cyclelab.core.response

import dev.cyclelab.core.metrics.PowerMath
import dev.cyclelab.core.metrics.TrainingType.*
import dev.cyclelab.core.model.RideSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ZoneDoseTest {
    /** 30-s power histogram with [sec] seconds at each wattage. */
    private fun ride(movingSec: Int, sec: Map<Int, Int>): RideSummary {
        val hist = MutableList(sec.keys.max() / PowerMath.HIST_BIN_W + 1) { 0 }
        sec.forEach { (w, s) -> hist[w / PowerMath.HIST_BIN_W] += s }
        return RideSummary(id = "r", startEpochSec = 0, subSport = "ROAD", indoor = false, movingSec = movingSec, elapsedSec = movingSec,
            hasPower = true, hasHr = true, powerHist30s = hist)
    }

    @Test fun splitsTimeByZoneOfFtp() {
        // FTP 300: 150 W aerobic, 250 W sweet spot (83%), 300 W threshold, 340 W VO2max (113%), 400 W anaerobic.
        val r = ride(7200, mapOf(150 to 3600, 250 to 1800, 300 to 900, 340 to 600, 400 to 300))
        val h = ZoneDose.hours(r, 300.0)!!
        assertEquals(0.5, h.getValue(TEMPO_SWEET_SPOT), 1e-9)
        assertEquals(0.25, h.getValue(THRESHOLD), 1e-9)
        assertEquals(600 / 3600.0, h.getValue(VO2MAX), 1e-9)
        assertEquals(300 / 3600.0, h.getValue(RACING), 1e-9)
        // Aerobic = the rest of the moving time (here exactly the 150 W hour).
        assertEquals(1.0, h.getValue(ENDURANCE), 1e-9)
    }

    @Test fun weightsMakeTwentyMinutesOfThresholdWorthMoreThanAnHourAerobic() {
        val rr = ResponseRide(day = 0, type = THRESHOLD, hours = 1.0, tss = 70.0,
            zoneHours = mapOf(ENDURANCE to 40 / 60.0, TEMPO_SWEET_SPOT to 0.0, THRESHOLD to 20 / 60.0, VO2MAX to 0.0, RACING to 0.0))
        val d = rr.dose()!!
        assertEquals(20 / 60.0 * 8, d.getValue(THRESHOLD), 1e-9)
        assertEquals(40 / 60.0, d.getValue(ENDURANCE), 1e-9)
        assertEquals(20 / 60.0, rr.realHours()!!.getValue(THRESHOLD), 1e-9)
    }

    @Test fun noPowerOrFtpMeansNoZoneTime() {
        assertNull(ZoneDose.hours(ride(3600, mapOf(200 to 3600)).copy(powerHist30s = emptyList()), 300.0))
        assertNull(ZoneDose.hours(ride(3600, mapOf(200 to 3600)), null))
    }
}
