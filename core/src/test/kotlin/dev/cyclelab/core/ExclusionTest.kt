package dev.cyclelab.core

import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.report.TextReport
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** User choices: exclude a ride, ignore a ride's power; and the HR-trend reference power. */
class ExclusionTest {
    private val start = LocalDate.of(2026, 3, 2)
    private fun at(d: LocalDate) = d.atTime(8, 0).toInstant(ZoneOffset.UTC)
    private val cp = 280.0
    private val settings = AthleteSettings(zoneId = "UTC", weightKg = 72.0, thresholdHrOverride = 165.0)
    private val today = start.plusWeeks(9)

    /** 8 weeks: a test ride and two varied endurance rides a week, plus one ride with a broken power meter. */
    private fun season(): Pair<List<RideSummary>, String> {
        val out = ArrayList<RideSummary>()
        for (w in 0 until 8) {
            val wk = start.plusWeeks(w.toLong())
            out += RideAnalyzer.summarize(Synth.testRide(at(wk.plusDays(5)), cp))
            for (d in listOf(1L, 3L)) out += RideAnalyzer.summarize(
                // realistic endurance variation (±30 W), enough to model HR against power
                Synth.ride(at(wk.plusDays(d)), (0 until 18).map { 300 to (cp * listOf(0.55, 0.68, 0.78, 0.62)[it % 4]).toInt() }))
        }
        // Mis-calibrated power meter: an ordinary 90-min ride reading 600 W.
        val bad = RideAnalyzer.summarize(Synth.ride(at(start.plusWeeks(6).plusDays(2)), listOf(5400 to 600)))
        out += bad
        return out to bad.id
    }

    @Test fun outlierRideInflatesPowerWithoutExclusion() {
        val (rides, _) = season()
        val r = FitnessAnalyzer.analyze(rides, settings, today = today)
        assertTrue(r.powerCurveAllTime.getValue(1200) >= 590, "sanity: the outlier dominates the curve")
    }

    @Test fun excludedRideLeavesEveryCalculationButStaysListed() {
        val (rides, badId) = season()
        val base = FitnessAnalyzer.analyze(rides.filter { it.id != badId }, settings, today = today)
        val r = FitnessAnalyzer.analyze(rides, settings.copy(excludedRideIds = setOf(badId)), today = today)
        val row = r.rides.single { it.id == badId }
        assertTrue(row.excluded)
        assertEquals(rides.size, r.rides.size, "still listed so it can be restored")
        // Identical to never having had the ride, everywhere.
        assertEquals(base.powerCurveAllTime, r.powerCurveAllTime)
        assertEquals(base.current.ftp, r.current.ftp, 1e-9)
        assertEquals(base.current.vo2MaxEstimate!!, r.current.vo2MaxEstimate!!, 1e-9)
        assertEquals(base.pmc.last().ctl, r.pmc.last().ctl, 1e-9)
        assertEquals(base.weekly.sumOf { it.rides }, r.weekly.sumOf { it.rides })
        assertFalse(TextReport.render(r).contains("NaN"))
    }

    @Test fun ignoringPowerKeepsTheRideAsHeartRateOnly() {
        val (rides, badId) = season()
        val none = FitnessAnalyzer.analyze(rides.filter { it.id != badId }, settings, today = today)
        val r = FitnessAnalyzer.analyze(rides, settings.copy(powerIgnoredRideIds = setOf(badId)), today = today)
        val row = r.rides.single { it.id == badId }
        assertTrue(row.powerIgnored)
        assertFalse(row.excluded)
        assertNull(row.normalizedPower)
        assertTrue(row.tss > 30, "still counts toward training load from heart rate (tss=${row.tss})")
        // Power-based results as if the bad data never existed...
        assertEquals(none.powerCurveAllTime, r.powerCurveAllTime)
        assertEquals(none.current.ftp, r.current.ftp, 1e-9)
        // ...but the ride's training load is kept.
        assertTrue(r.pmc.last().ctl > none.pmc.last().ctl)
    }

    @Test fun referencePowerIsAnAerobicShareOfFtp() {
        val (rides, badId) = season()
        val r = FitnessAnalyzer.analyze(rides, settings.copy(excludedRideIds = setOf(badId)), today = today)
        val expected = Math.round(0.65 * r.current.ftp / 5.0) * 5.0
        assertEquals(expected, r.referencePower!!, 1e-9)
        assertEquals("≈65% of your FTP", r.referencePowerBasis)
        assertTrue(r.hrAtReferencePower.isNotEmpty())
    }

    @Test fun referencePowerCanBeSetAndIsFixedAcrossHistory() {
        val (rides, badId) = season()
        val r = FitnessAnalyzer.analyze(rides, settings.copy(excludedRideIds = setOf(badId), hrReferencePower = 170.0), today = today)
        assertEquals(170.0, r.referencePower)
        assertEquals("set in Settings", r.referencePowerBasis)
    }

    @Test fun referencePowerFallsBackWhenFewRidesAreNearIt() {
        // FTP set high relative to how this rider actually rides steady: 65% of 420 W = 275 W, but steady rides sit ~180 W.
        val (rides, badId) = season()
        val r = FitnessAnalyzer.analyze(rides, settings.copy(excludedRideIds = setOf(badId), ftpOverride = 420.0), today = today)
        assertEquals("your typical steady-ride power", r.referencePowerBasis)
        assertNotNull(r.referencePower)
    }

    @Test fun everyRideExcludedDoesNotCrash() {
        val (rides, _) = season()
        val r = FitnessAnalyzer.analyze(rides, settings.copy(excludedRideIds = rides.map { it.id }.toSet()), today = today)
        assertTrue(r.rides.all { it.excluded })
        assertTrue(r.pmc.isEmpty())
        TextReport.render(r)
    }
}
