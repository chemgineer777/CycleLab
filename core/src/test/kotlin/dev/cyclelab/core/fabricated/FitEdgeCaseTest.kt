package dev.cyclelab.core.fabricated

import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import dev.cyclelab.core.fabricated.Fab.R
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.metrics.AthleteThresholds
import dev.cyclelab.core.metrics.PowerMath
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.metrics.SessionType
import dev.cyclelab.core.metrics.ThresholdMetrics
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.report.TextReport
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** FIT-level edge cases, written with Garmin's FileEncoder and read back through FitParser. */
class FitEdgeCaseTest {
    private val t0 = Instant.parse("2026-06-01T08:00:00Z")

    private fun recs(
        power: IntArray?, hr: IntArray?, temp: Int? = 18, step: Int = 1, offset: Long = 0,
    ): List<R> {
        val n = power?.size ?: hr!!.size
        return (0 until n step step).map { i ->
            R(offset + i, power?.get(i), hr?.get(i), cad = if (power == null || power[i] > 0) 90 else 0, speed = 8f, temp = temp)
        }
    }

    private fun parseOk(bytes: ByteArray): Ride {
        val r = FitParser.parse(bytes)
        if (r !is ParseResult.Success) fail("expected Success, got $r")
        return r.ride
    }

    private fun summaryJsonOk(s: RideSummary, label: String) {
        val bad = Fab.specialFloatPaths(Fab.json.parseToJsonElement(Fab.json.encodeToString(RideSummary.serializer(), s)))
        assertTrue(bad.isEmpty(), "$label: NaN/Infinity in RideSummary: $bad")
    }

    private fun analyzeOk(summaries: List<RideSummary>, label: String) {
        val rep = FitnessAnalyzer.analyze(summaries, AthleteSettings(zoneId = "UTC", weightKg = 72.0), today = LocalDate.of(2026, 6, 30))
        Fab.assertNoSpecialFloats(rep, label)
        val txt = TextReport.render(rep)
        assertFalse(txt.contains("NaN"), "$label: text report contains NaN")
    }

    // ---- sensors ----------------------------------------------------------------------------

    @Test fun hrOnlyRideHasNoPowerAndHrTss() {
        val hr = IntArray(3600) { 150 }
        val ride = parseOk(Fab.writeFit(recs(null, hr), t0))
        assertNull(ride.streams.power)
        val s = RideAnalyzer.summarize(ride)
        assertFalse(s.hasPower); assertTrue(s.hasHr)
        assertNull(s.normalizedPower); assertTrue(s.mmp.isEmpty())
        val m = ThresholdMetrics.compute(s, AthleteThresholds(ftp = 250.0, thresholdHr = 160.0))
        assertEquals(SessionType.HR_ONLY, m.sessionType)
        // 1 h at 150/160 of LTHR: (150/160)^2 * 100 = 87.9
        assertEquals(87.9, m.tss, 2.0)
        assertEquals(3600, m.hrZoneSec.sum())
        summaryJsonOk(s, "hr-only")
        analyzeOk(listOf(s), "hr-only")
    }

    @Test fun powerWithoutHr() {
        val p = Fab.profile(1800 to 180, 1800 to 220)
        val ride = parseOk(Fab.writeFit(recs(p, null), t0))
        assertNull(ride.streams.heartRate)
        val s = RideAnalyzer.summarize(ride)
        assertTrue(s.hasPower); assertFalse(s.hasHr)
        assertNull(s.efficiencyFactor); assertNull(s.decouplingPct); assertNull(s.hrModel); assertNull(s.avgHr)
        assertEquals(220, s.mmp[1200])
        summaryJsonOk(s, "power-no-hr")
        analyzeOk(listOf(s), "power-no-hr")
    }

    /**
     * BUG: when the power meter drops out (power field absent), the parser holds the last reading
     * for the rest of the outage. Here the last reading before a 30-minute dropout is the end of a
     * 600 W sprint, so the ride gets a fabricated 30 minutes at 600 W.
     * Ride.kt documents "power missing -> 0".
     */
    @Test fun powerMeterDropoutIsNotHeldAtLastValue() {
        val p = Fab.profile(1800 to 200, 10 to 600)
        val hr = Fab.physioHr(IntArray(3610 + 0) { if (it < 1810) p[it] else 150 }, drift = 0.0)
        val records = recs(p, hr.copyOf(1810)) +
            (1810 until 3610).map { i -> R(i.toLong(), power = null, hr = hr[i], cad = 85, speed = 8f, temp = 18) }
        val ride = parseOk(Fab.writeFit(records, t0))
        val s = RideAnalyzer.summarize(ride)
        val best20 = s.mmp[1200]!!
        assertTrue(best20 < 300, "best 20-min power after a 30-min power-meter dropout = $best20 W (the 600 W sprint value was held for the whole dropout)")
    }

    /**
     * HR strap dropout (HR field absent for an hour): the parser holds the last bpm (contrary to the "hr missing -> 0"
     * contract in Ride.kt), but with varied power the drift regression still recovers the truth - kept as a regression test.
     */
    @Test fun hrStrapDropoutDoesNotBiasDrift() {
        val p = IntArray(3 * 3600) { listOf(170, 210, 240, 190)[(it / 300) % 4] }
        val hr = Fab.physioHr(p, drift = 6.0, rnd = Random(3))
        val records = (0 until p.size).map { i ->
            R(i.toLong(), power = p[i], hr = if (i in 3600 until 7200) null else hr[i], cad = 90, speed = 8f, temp = 18)
        }
        val ride = parseOk(Fab.writeFit(records, t0))
        val streamHr = ride.streams.heartRate!!
        val m = RideAnalyzer.summarize(ride).hrModel
        assertTrue(
            streamHr[5000] == 0 || (m != null && kotlin.math.abs(m.bpmPerHour - 6.0) < 1.5),
            "HR during the dropout = ${streamHr[5000]} bpm (held), drift estimate = ${m?.bpmPerHour} bpm/h (truth 6)",
        )
    }

    @Test fun hrSpikesAbove230AreDropped() {
        val p = IntArray(3600) { 200 }
        val hr = Fab.physioHr(p, drift = 0.0).also { h -> for (i in 600 until 3600 step 97) h[i] = 250 }
        val s = RideAnalyzer.summarize(parseOk(Fab.writeFit(recs(p, hr), t0)))
        assertTrue(s.maxHr!! < 150, "max HR ${s.maxHr}")
    }

    /**
     * BUG: brief optical/strap artefacts below the 230 bpm cut-off (e.g. 1-2 s at 226 bpm, as happens with
     * cadence lock / static) become the ride max, and two such rides set the athlete's max HR, which drives
     * HR zones and HR-TSS. True max here is ~182.
     */
    @Test fun spikyHrDoesNotSetMaxHr() {
        val summaries = (0 until 8).map { k ->
            val p = Fab.profile(1200 to 180, 300 to 330, 1200 to 180) // hard 5 min -> HR ~ 182
            val hr = Fab.physioHr(p, base = 70.0, bpw = 0.34, drift = 0.0, rnd = Random(k))
            if (k % 3 == 0) { hr[400] = 226; hr[401] = 226; hr[1900] = 224 }
            RideAnalyzer.summarize(parseOk(Fab.writeFit(recs(p, hr), t0.plusSeconds(86400L * k))))
        }
        val rep = FitnessAnalyzer.analyze(summaries, AthleteSettings(zoneId = "UTC"), today = LocalDate.of(2026, 6, 10))
        assertTrue(rep.current.maxHr!! <= 195.0, "estimated max HR = ${rep.current.maxHr} from 1-2 s spikes (true ~182)")
    }

    // ---- recording modes ----------------------------------------------------------------------

    @Test fun smartRecordingOneIn5s() {
        val p = Fab.profile(600 to 150, 1200 to 280, 600 to 120, 1200 to 260)
        val hr = Fab.physioHr(p)
        val ride = parseOk(Fab.writeFit(recs(p, hr, step = 5), t0))
        assertEquals(p.size - 4, ride.streams.size, "1 Hz resample of 1-in-5 s records")
        val s = RideAnalyzer.summarize(ride)
        val np1Hz = Fab.referenceNp(p)
        assertEquals(np1Hz, s.normalizedPower!!, np1Hz * 0.01)
        assertEquals(280, s.mmp[1200])
        assertNotNull(s.hrModel)
    }

    /** A 4-minute ride recorded 1-in-5 s has only 48 records and is rejected as "too few records". */
    @Test fun shortSmartRecordedRideIsNotSkipped() {
        val p = IntArray(240) { 220 }
        val res = FitParser.parse(Fab.writeFit(recs(p, IntArray(240) { 140 }, step = 5), t0))
        assertIs<ParseResult.Success>(res, "4-minute smart-recorded ride: $res")
    }

    @Test fun autoPauseWithManyShortAndLongGaps() {
        // 2 h of riding split into 30 chunks of 240 s; after each chunk either a short stop (8 s gap,
        // filled) or a long stop (5 min gap, removed).
        val records = ArrayList<R>()
        var t = 0L
        var expectedMoving = 0
        val rnd = Random(9)
        for (c in 0 until 30) {
            for (i in 0 until 240) {
                val w = 180 + rnd.nextInt(-20, 21)
                records += R(t + i, w, 130 + c / 2, 90, 8f, 20)
            }
            expectedMoving += 240
            t += 239
            if (c == 29) break
            if (c % 5 == 4) { t += 300 } else { t += 8; expectedMoving += 7 }
        }
        val ride = parseOk(Fab.writeFit(records, t0))
        val s = RideAnalyzer.summarize(ride)
        assertEquals(expectedMoving, s.movingSec)
        assertEquals(t.toInt(), s.elapsedSec)
        assertEquals(t.toInt(), ride.streams.elapsedSec.last())
        assertNotNull(s.hrModel)
        summaryJsonOk(s, "auto-pause")
    }

    @Test fun rideCrossingMidnightBucketsByStartDayInZone() {
        val start = Instant.parse("2026-03-10T23:20:00Z")
        val p = IntArray(80 * 60) { 190 }
        val s = RideAnalyzer.summarize(parseOk(Fab.writeFit(recs(p, Fab.physioHr(p)), start)))
        assertEquals(4800, s.movingSec)
        val utc = FitnessAnalyzer.analyze(listOf(s), AthleteSettings(zoneId = "UTC"), today = LocalDate.of(2026, 3, 12))
        assertEquals(LocalDate.of(2026, 3, 10).toEpochDay(), utc.rides.single().epochDay)
        val tokyo = FitnessAnalyzer.analyze(listOf(s), AthleteSettings(zoneId = "Asia/Tokyo"), today = LocalDate.of(2026, 3, 12))
        assertEquals(LocalDate.of(2026, 3, 11).toEpochDay(), tokyo.rides.single().epochDay)
    }

    // ---- structural damage ----------------------------------------------------------------------

    @Test fun noSessionMessage() {
        val p = IntArray(1800) { 200 }
        val ride = parseOk(Fab.writeFit(recs(p, Fab.physioHr(p)), t0, withSession = false))
        assertEquals(t0, ride.startTime)
        assertEquals("CYCLING", ride.sport)
        assertNull(ride.totalDistanceM)
        assertEquals(1800, ride.streams.size)
    }

    /**
     * BUG (misclassification): a run whose Session message is missing (e.g. battery died) is imported as a
     * cycling ride, although the file's Sport message says RUNNING. Missing session => sport assumed CYCLING.
     */
    @Test fun runWithoutSessionIsNotImportedAsCycling() {
        val p = IntArray(1800) { 250 } // running power
        val res = FitParser.parse(Fab.writeFit(recs(p, Fab.physioHr(p)), t0, withSession = false, sportMesg = Sport.RUNNING))
        assertFalse(res is ParseResult.Success, "a RUNNING file without a Session message was imported as ${(res as? ParseResult.Success)?.ride?.sport}")
    }

    @Test fun outOfOrderAndDuplicateRecords() {
        val p = IntArray(3600) { 150 + (it / 60) % 7 * 20 }
        val hr = Fab.physioHr(p)
        val ordered = recs(p, hr)
        val shuffled = ordered.chunked(60).shuffled(Random(5)).flatten().toMutableList()
        // duplicate every 100th record (same timestamp, same values)
        shuffled += ordered.filterIndexed { i, _ -> i % 100 == 0 }
        val a = RideAnalyzer.summarize(parseOk(Fab.writeFit(ordered, t0)))
        val ride = parseOk(Fab.writeFit(shuffled, t0))
        val b = RideAnalyzer.summarize(ride)
        assertEquals(3600, b.movingSec)
        assertEquals(t0, ride.startTime)
        assertEquals(a.normalizedPower!!, b.normalizedPower!!, 1e-9)
        assertEquals(a.mmp, b.mmp)
        for (i in listOf(0, 61, 1234, 3599)) assertEquals(p[i], ride.streams.power!![i])
    }

    @Test fun truncatedFileKeepsWhatDecoded() {
        val p = IntArray(3600) { 200 }
        val bytes = Fab.writeFit(recs(p, Fab.physioHr(p)), t0)
        for (cut in listOf(50, 200, bytes.size / 2)) {
            val res = FitParser.parse(bytes.copyOf(bytes.size - cut))
            when (res) {
                is ParseResult.Success -> {
                    assertTrue(res.ride.streams.size in 1000..3600, "cut $cut: ${res.ride.streams.size}")
                    summaryJsonOk(RideAnalyzer.summarize(res.ride), "truncated $cut")
                }
                else -> fail("cut $cut bytes: $res - a truncated file with thousands of intact records should be kept")
            }
        }
    }

    /** BUG (crash): a truncated .fit.gz throws EOFException out of FitParser.parse instead of returning Failed. */
    @Test fun truncatedGzipDoesNotThrow() {
        val p = IntArray(3600) { 200 }
        val gz = ByteArrayOutputStream().also { bos -> GZIPOutputStream(bos).use { it.write(Fab.writeFit(recs(p, Fab.physioHr(p)), t0)) } }.toByteArray()
        assertIs<ParseResult.Success>(FitParser.parse(gz))
        val res = runCatching { FitParser.parse(gz.copyOf(gz.size / 2)) }
        assertTrue(res.isSuccess, "FitParser.parse threw ${res.exceptionOrNull()} for a truncated .fit.gz")
        val notGzip = byteArrayOf(0x1f, 0x8b.toByte(), 1, 2, 3, 4, 5, 6, 7, 8, 9, 10)
        assertTrue(runCatching { FitParser.parse(notGzip) }.isSuccess, "FitParser.parse threw for gzip-magic garbage")
    }

    // ---- ride shapes --------------------------------------------------------------------------

    @Test fun indoorErgRideAtConstantPower() {
        val rnd = Random(11)
        val p = IntArray(3600) { 200 + rnd.nextInt(-2, 3) }
        val hr = Fab.physioHr(p, drift = 5.0)
        val ride = parseOk(Fab.writeFit(recs(p, hr, temp = null), t0, subSport = SubSport.VIRTUAL_ACTIVITY))
        assertTrue(ride.indoor)
        val s = RideAnalyzer.summarize(ride)
        val m = assertNotNull(s.hrModel)
        assertNull(m.bpmPerWatt, "power not identifiable on ERG")
        assertEquals(5.0, m.bpmPerHour, 1.0)
        assertEquals(200.0, s.normalizedPower!!, 1.5)
        val tm = ThresholdMetrics.compute(s, AthleteThresholds(ftp = 280.0))
        assertEquals(SessionType.ENDURANCE, tm.sessionType)
        assertEquals(100.0 * (200.0 / 280) * (200.0 / 280), tm.tss, 1.0)
    }

    @Test fun sevenAndAHalfHourRide() {
        val n = 27000
        val rnd = Random(2)
        val p = IntArray(n) { (180 + 40 * kotlin.math.sin(it / 900.0) + rnd.nextInt(-15, 16)).toInt() }
        val hr = Fab.physioHr(p, drift = 3.0)
        val bytes = Fab.writeFit(recs(p, hr), t0)
        val t = System.nanoTime()
        val s = RideAnalyzer.summarize(parseOk(bytes))
        val secs = (System.nanoTime() - t) / 1e9
        assertTrue(secs < 20, "parse+summarize took $secs s")
        assertEquals(n, s.movingSec)
        assertNotNull(s.mmp[10800])
        assertEquals(p.sum() / 1000.0, s.workKj!!, 0.01)
        assertTrue(s.durability.maxOf { it.afterKj } >= 4500)
        assertEquals(n / 60.0, s.fatigueSegments.last().endMin, 1.0)
        assertEquals(3.0, s.hrModel!!.bpmPerHour, 0.6)
        val tm = ThresholdMetrics.compute(s, AthleteThresholds(ftp = 300.0))
        assertEquals(SessionType.LONG_ENDURANCE, tm.sessionType)
        assertEquals(n, tm.powerZoneSec.sum())
        summaryJsonOk(s, "7.5 h")
    }

    @Test fun threeMinuteRide() {
        val p = IntArray(180) { 300 }
        val s = RideAnalyzer.summarize(parseOk(Fab.writeFit(recs(p, Fab.physioHr(p)), t0)))
        assertEquals(180, s.movingSec)
        assertEquals(300, s.mmp[180]); assertNull(s.mmp[240])
        assertNull(s.hrModel); assertNull(s.decouplingPct); assertTrue(s.fatigueSegments.isEmpty())
        summaryJsonOk(s, "3-min")
        analyzeOk(listOf(s), "3-min")
    }

    @Test fun coastingHeavyDescentRide() {
        // 60 min: mostly coasting (0 W, 0 rpm) with short pedalling bursts
        val p = IntArray(3600) { if ((it / 45) % 4 == 0) 250 else 0 }
        val hr = Fab.physioHr(p, base = 80.0, drift = 0.0)
        val s = RideAnalyzer.summarize(parseOk(Fab.writeFit(recs(p, hr), t0)))
        assertTrue(s.hasPower)
        assertEquals(p.average(), s.avgPower!!, 0.01)
        assertEquals(Fab.referenceNp(p), s.normalizedPower!!, 0.5)
        summaryJsonOk(s, "descent")
        val tm = ThresholdMetrics.compute(s, AthleteThresholds(ftp = 250.0))
        assertEquals(3600, tm.powerZoneSec.sum())
        assertTrue(tm.tss.isFinite())
    }

    @Test fun temperatureMissingEntirely() {
        val p = IntArray(5400) { listOf(160, 220)[(it / 600) % 2] }
        val ride = parseOk(Fab.writeFit(recs(p, Fab.physioHr(p), temp = null), t0))
        assertNull(ride.streams.temperature)
        val s = RideAnalyzer.summarize(ride)
        assertNull(s.avgTempC); assertNull(s.hrModel!!.bpmPerDegC); assertNull(s.hrModel!!.meanTempC)
        summaryJsonOk(s, "no-temp")
    }

    @Test fun allFitShapesThroughSeasonAnalysis() {
        val shapes = listOf(
            recs(null, IntArray(3600) { 140 }),
            recs(IntArray(3600) { 200 }, null),
            recs(IntArray(180) { 300 }, IntArray(180) { 150 }),
            recs(IntArray(3600) { if ((it / 45) % 4 == 0) 250 else 0 }, IntArray(3600) { 120 }, temp = null),
        )
        val summaries = shapes.mapIndexed { i, r -> RideAnalyzer.summarize(parseOk(Fab.writeFit(r, t0.plusSeconds(86400L * i)))) }
        analyzeOk(summaries, "mixed shapes")
        // sanity: PowerMath histogram covers all seconds
        assertEquals(3600, PowerMath.histogram(DoubleArray(3600) { 3000.0 }).sum())
    }
}
