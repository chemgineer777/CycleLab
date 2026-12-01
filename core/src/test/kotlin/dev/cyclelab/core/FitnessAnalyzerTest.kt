package dev.cyclelab.core

import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.RideSummary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FitnessAnalyzerTest {
    private val utc = AthleteSettings(zoneId = "UTC", weightKg = 72.0)

    @Test fun criticalPowerFitRecoversModel() {
        val curve = listOf(180, 240, 300, 600, 900, 1200, 1800).associateWith { Synth.cpPower(280.0, 20000.0, it) }
        val est = FitnessAnalyzer.fitCp(curve, 0)!!
        assertEquals(280.0, est.cp!!, 2.0)
        assertEquals(20000.0, est.wPrimeJ!!, 800.0)
    }

    @Test fun studentTPValuesMatchTables() {
        // two-sided 5% critical values from t tables
        for ((t, df) in listOf(12.706 to 1.0, 2.228 to 10.0, 2.042 to 30.0, 1.984 to 100.0)) {
            assertEquals(0.05, dev.cyclelab.core.insights.InsightsAnalyzer.twoSidedP(t, df), 0.001, "t=$t df=$df")
        }
        assertEquals(1.0, dev.cyclelab.core.insights.InsightsAnalyzer.twoSidedP(0.0, 10.0), 1e-9)
    }

    @Test fun ctlConvergesToDailyLoad() {
        val start = LocalDate.of(2026, 1, 1)
        val rides = (0 until 200).map { d ->
            RideAnalyzer.summarize(Synth.ride(start.plusDays(d.toLong()).atTime(8, 0).toInstant(ZoneOffset.UTC), listOf(3600 to 200), powerNoise = 0))
        }
        // 1 h at IF 0.8 = 64 TSS/day
        val r = FitnessAnalyzer.analyze(rides, utc.copy(ftpOverride = 250.0), today = start.plusDays(199))
        assertEquals(64.0, r.current.ctl!!, 1.0)
        assertEquals(64.0, r.current.atl!!, 0.5)
    }

    /**
     * A simulated season: FTP climbs during blocks with VO2max work and drifts down during
     * endurance-only blocks; one test ride a week reveals current CP. The insights should
     * discover that VO2 work preceded eFTP gains, and the trends should track the true FTP.
     */
    @Test fun seasonSimulationFindsWhatWorked() {
        val rnd = Random(42)
        val start = LocalDate.of(2025, 1, 6) // a Monday
        var cp = 240.0
        val summaries = ArrayList<RideSummary>()
        val weeks = 52
        for (w in 0 until weeks) {
            val build = (w / 4) % 2 == 1 // alternate 4-week blocks
            for (dow in listOf(1, 3, 5, 6)) {
                val day = start.plusWeeks(w.toLong()).plusDays(dow.toLong())
                val t = day.atTime(7, 30).toInstant(ZoneOffset.UTC)
                val temp = 5.0 + 20.0 * kotlin.math.sin(Math.PI * w / weeks) + rnd.nextDouble(-3.0, 3.0)
                val ride = when {
                    dow == 6 -> Synth.testRide(t, cp)
                    build && dow in listOf(1, 3) -> Synth.ride(t, listOf(900 to (cp * 0.6).toInt()) +
                        List(5) { listOf(240 to (cp * 1.15).toInt(), 240 to (cp * 0.5).toInt()) }.flatten() +
                        listOf(900 to (cp * 0.6).toInt()), tempStart = temp, tempEnd = temp + 2)
                    else -> Synth.ride(t, (0 until 18).map { 300 to (cp * listOf(0.6, 0.68, 0.72, 0.65)[it % 4]).toInt() },
                        tempStart = temp, tempEnd = temp + 4)
                }
                summaries += RideAnalyzer.summarize(ride)
            }
            cp *= if (build) 1.012 else 0.997
        }
        val end = start.plusWeeks(weeks.toLong())
        val r = FitnessAnalyzer.analyze(summaries, utc, today = end)

        // eFTP tracks the simulated CP (rolling-best lags a little behind a rising CP)
        val lastEftp = r.cpHistory.last().eftp
        assertEquals(cp, lastEftp, cp * 0.04)
        assertTrue(r.vo2MaxEstimate.isNotEmpty())

        // Fatigue: synthetic drift is 4 bpm/h
        assertEquals(4.0, r.fatigue.medianDriftBpmPerHour!!, 1.5)

        // Heat: true effect is +0.6 bpm per deg C at fixed power
        val hrPerC = assertNotNull(r.temperature.hrPerDegC)
        assertEquals(0.6, hrPerC, 0.35)

        // What worked: VO2max sessions should be positively associated with eFTP change
        val eftp = r.insights.markers.first { it.marker == "eFTP" }
        assertTrue(eftp.windows >= 30, "windows = ${eftp.windows}")
        // (the rolling-best eFTP marker lags during detraining, so the association is moderate, not perfect)
        val vo2 = eftp.correlations.first { it.feature == "VO2max sessions" }
        val endurance = eftp.correlations.first { it.feature == "Endurance sessions" }
        assertTrue(vo2.spearman > 0.25, "VO2 correlation = ${vo2.spearman}")
        assertTrue(vo2.spearman > endurance.spearman)
        assertTrue(vo2.responseTopThirdPct > vo2.responseBottomThirdPct)
        assertTrue(r.insights.headlines.isNotEmpty())
        println(r.insights.headlines.joinToString("\n"))
    }
}
