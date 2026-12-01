package dev.cyclelab.core

import dev.cyclelab.core.metrics.AthleteThresholds
import dev.cyclelab.core.metrics.PowerMath
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.metrics.SessionType
import dev.cyclelab.core.metrics.ThresholdMetrics
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RideAnalyzerTest {
    private val t0 = Instant.parse("2026-06-01T08:00:00Z")

    @Test fun normalizedPowerOfConstantPowerIsThatPower() {
        val p = IntArray(3600) { 200 }
        assertEquals(200.0, PowerMath.normalizedPower(p), 1e-9)
    }

    @Test fun normalizedPowerExceedsAverageForVariableRide() {
        // 1 min on / 1 min off: NP should be well above the 150 W average
        val p = IntArray(3600) { if ((it / 60) % 2 == 0) 300 else 0 }
        val np = PowerMath.normalizedPower(p)
        assertTrue(np > 200 && np < 300, "NP was $np")
    }

    @Test fun oneHourAtFtpIs100Tss() {
        val s = RideAnalyzer.summarize(Synth.ride(t0, listOf(3600 to 250), powerNoise = 0))
        val m = ThresholdMetrics.compute(s, AthleteThresholds(ftp = 250.0))
        assertEquals(100.0, m.tss, 0.5)
        assertEquals(1.0, m.intensityFactor!!, 0.005)
    }

    @Test fun meanMaxCurveFindsBestEfforts() {
        val s = RideAnalyzer.summarize(Synth.ride(t0, listOf(600 to 150, 300 to 350, 600 to 150), powerNoise = 0))
        assertEquals(350, s.mmp[300])
        assertEquals(350, s.mmp[60])
        assertTrue(s.mmp[600]!! in 250..251)
    }

    @Test fun hrModelRecoversDriftAndHeatEffect() {
        // 3 h of varied endurance power, warming from 12 to 26 C. Truth: +4 bpm/h, +0.6 bpm/C, 0.38 bpm/W.
        val segs = (0 until 36).map { 300 to listOf(170, 200, 230, 190)[it % 4] }
        val ride = Synth.ride(t0, segs, Physiology(driftPerHour = 4.0, bpmPerDegC = 0.6), tempStart = 12.0, tempEnd = 26.0)
        val m = RideAnalyzer.summarize(ride).hrModel
        assertNotNull(m)
        assertEquals(0.38, m.bpmPerWatt!!, 0.04)
        // Time and temperature rise together in this ride, so they are partly confounded -
        // the sum of their effects is well determined even if the split is noisier.
        val combinedPerHour = m.bpmPerHour + m.bpmPerDegC!! * (14.0 / 3.0)
        assertEquals(4.0 + 0.6 * 14.0 / 3.0, combinedPerHour, 0.6)
        assertTrue(m.r2 > 0.9)
    }

    @Test fun hrModelRecoversDriftWithConstantTemperature() {
        val segs = (0 until 30).map { 300 to listOf(160, 210, 240, 180)[it % 4] }
        val m = RideAnalyzer.summarize(Synth.ride(t0, segs, Physiology(driftPerHour = 5.0))).hrModel!!
        assertEquals(5.0, m.bpmPerHour, 0.6)
        assertNull(m.bpmPerDegC) // no temperature range -> not identifiable
        assertEquals(5.0 / 0.38, m.powerFadeWattsPerHour!!, 2.5)
    }

    @Test fun decouplingNearZeroWithoutDriftAndPositiveWithDrift() {
        val segs = listOf(3 * 3600 to 200)
        val none = RideAnalyzer.summarize(Synth.ride(t0, segs, Physiology(driftPerHour = 0.0))).decouplingPct!!
        val some = RideAnalyzer.summarize(Synth.ride(t0, segs, Physiology(driftPerHour = 6.0))).decouplingPct!!
        assertEquals(0.0, none, 1.0)
        assertTrue(some > 3.0, "decoupling was $some")
    }

    @Test fun durabilityShowsBestEffortsAfterWork() {
        // 2 h at 200 W (1440 kJ) then a 5-min effort at 330 W
        val s = RideAnalyzer.summarize(Synth.ride(t0, listOf(7200 to 200, 300 to 330, 300 to 120), powerNoise = 0))
        val after1000 = s.durability.first { it.afterKj == 1000 && it.durationSec == 300 }
        assertEquals(330, after1000.watts)
        assertTrue(s.durability.none { it.afterKj > s.workKj!! })
    }

    @Test fun pausesAreRemovedButElapsedTimeKept() {
        val ride = Synth.ride(t0, listOf(3600 to 200), pauseAtSec = 1800, pauseLenSec = 600)
        val s = RideAnalyzer.summarize(ride)
        assertEquals(3600, s.movingSec)
        assertTrue(s.fatigueSegments.last().endMin > 65)
    }

    @Test fun classifiesSessions() {
        val ftp = AthleteThresholds(ftp = 250.0)
        fun type(vararg segs: Seg) = ThresholdMetrics.compute(RideAnalyzer.summarize(Synth.ride(t0, segs.toList(), powerNoise = 0)), ftp).sessionType

        assertEquals(SessionType.VO2MAX, type(900 to 150, 240 to 280, 240 to 120, 240 to 280, 240 to 120, 240 to 280, 900 to 150))
        assertEquals(SessionType.THRESHOLD, type(900 to 150, 1200 to 245, 300 to 120, 600 to 250, 600 to 150))
        assertEquals(SessionType.SWEET_SPOT, type(900 to 150, 1500 to 225, 900 to 150))
        assertEquals(SessionType.ENDURANCE, type(7200 to 170))
        assertEquals(SessionType.LONG_ENDURANCE, type(4 * 3600 to 165))
        assertEquals(SessionType.RECOVERY, type(2400 to 120))
    }

    @Test fun zoneSecondsAddUp() {
        val s = RideAnalyzer.summarize(Synth.ride(t0, listOf(1800 to 100, 1800 to 240), powerNoise = 0))
        val m = ThresholdMetrics.compute(s, AthleteThresholds(ftp = 250.0, thresholdHr = 160.0))
        assertEquals(3600, m.powerZoneSec.sum())
        assertEquals(1800, m.powerZoneSec[0]) // 100 W = 40% FTP -> Z1
        assertEquals(1800, m.powerZoneSec[3]) // 240 W = 96% FTP -> Z4
        assertEquals(3600, m.hrZoneSec.sum())
    }
}
