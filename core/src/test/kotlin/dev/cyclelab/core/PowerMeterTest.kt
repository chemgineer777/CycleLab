package dev.cyclelab.core

import com.garmin.fit.AntplusDeviceType
import com.garmin.fit.DateTime
import com.garmin.fit.DeviceInfoMesg
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.SourceType
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideStreams
import dev.cyclelab.core.model.RideSummary
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PowerMeterTest {
    private fun fitWithDevices(devices: List<DeviceInfoMesg>, withPower: Boolean = true): ByteArray {
        val f = File.createTempFile("pmtest", ".fit")
        try {
            val enc = FileEncoder(f, com.garmin.fit.Fit.ProtocolVersion.V2_0)
            val st = 1_100_000_000L
            enc.write(FileIdMesg().apply { type = com.garmin.fit.File.ACTIVITY; manufacturer = Manufacturer.GARMIN; product = 1; serialNumber = 9L; timeCreated = DateTime(st) })
            devices.forEach { enc.write(it) }
            for (t in 0 until 300) enc.write(RecordMesg().apply {
                timestamp = DateTime(st + t); if (withPower) power = 200; heartRate = 130.toShort(); cadence = 90.toShort()
            })
            enc.write(SessionMesg().apply { sport = Sport.CYCLING; subSport = SubSport.ROAD; startTime = DateTime(st); timestamp = DateTime(st + 300); totalElapsedTime = 300f; totalTimerTime = 300f })
            enc.close()
            return f.readBytes()
        } finally { f.delete() }
    }

    private fun device(type: Short, serial: Long?, maker: Int = Manufacturer.SRM, name: String? = null) = DeviceInfoMesg().apply {
        deviceIndex = 1.toShort(); sourceType = SourceType.ANTPLUS; antplusDeviceType = type; manufacturer = maker
        serial?.let { serialNumber = it }; antDeviceNumber = 4242; name?.let { productName = it }
    }

    @Test
    fun parserRecordsWhichPowerMeterWasUsed() {
        val hrm = device(AntplusDeviceType.HEART_RATE, 1L)
        val bytes = fitWithDevices(listOf(hrm, device(AntplusDeviceType.BIKE_POWER, 778899L, name = "Origin")))
        val ride = assertIs<ParseResult.Success>(FitParser.parse(bytes)).ride
        val ps = assertNotNull(ride.powerSource)
        assertTrue(ps.id.endsWith(":778899"), ps.id)
        assertTrue("778899" in ps.name && "Srm" in ps.name, ps.name)
        val s = RideAnalyzer.summarize(ride)
        assertEquals(ps.id, s.powerMeterId)
        assertEquals(4, RideAnalyzer.ANALYSIS_VERSION)

        // Indoors with only a smart trainer, the trainer is the power source; with no serial, the ANT+ number identifies it.
        val trainer = FitParser.parse(fitWithDevices(listOf(device(AntplusDeviceType.FITNESS_EQUIPMENT, null, Manufacturer.WAHOO_FITNESS)))) as ParseResult.Success
        assertTrue(trainer.ride.powerSource!!.id.endsWith(":4242"))
        // No power meter info at all: unknown, not invented.
        assertNull((FitParser.parse(fitWithDevices(listOf(hrm))) as ParseResult.Success).ride.powerSource)
        // Device info with hardly any fields (as many sensors write it) must never break parsing.
        val bare = DeviceInfoMesg().apply { deviceIndex = 2.toShort() }
        assertIs<ParseResult.Success>(FitParser.parse(fitWithDevices(listOf(bare, hrm))))
        // A meter listed but no power recorded: not stored on the summary.
        val noPower = (FitParser.parse(fitWithDevices(listOf(device(AntplusDeviceType.BIKE_POWER, 5L)), withPower = false)) as ParseResult.Success).ride
        assertNull(RideAnalyzer.summarize(noPower).powerMeterId)
    }

    private val start = LocalDate.of(2025, 3, 3)

    /** Steady rides with the true physiology; the meter reports [scale] × the true power. */
    private fun steadyRide(day: LocalDate, meter: String, scale: Double, seed: Int): RideSummary {
        val segs = (0 until 18).map { 300 to listOf(160, 175, 170, 165)[it % 4] }
        val r = Synth.ride(day.atTime(8, 0).toInstant(ZoneOffset.UTC), segs, seed = seed)
        val p = r.streams.power!!.map { (it * scale).toInt() }.toIntArray()
        val s = r.streams
        val scaled = Ride(r.id, r.startTime, r.sport, r.subSport, r.indoor,
            RideStreams(s.elapsedSec, p, s.heartRate, s.cadence, s.speed, s.altitude, s.temperature),
            r.totalDistanceM, r.totalAscentM, r.totalElapsedSec, r.device, r.utcOffsetSec)
        return RideAnalyzer.summarize(scaled).copy(powerMeterId = meter, powerMeterName = meter)
    }

    private fun season(bScale: Double): List<RideSummary> =
        (0 until 70).map { i ->
            val day = start.plusDays(i * 2L)
            // Meter A on most rides; meter B (another bike) every third ride, overlapping in time.
            if (i % 3 == 0) steadyRide(day, "B", bScale, i) else steadyRide(day, "A", 1.0, i)
        }

    @Test
    fun aMeterReadingHighForTheSameHeartRateIsFlagged() {
        val rep = assertNotNull(FitnessAnalyzer.analyze(season(1.25), AthleteSettings(zoneId = "UTC", ftpOverride = 250.0), today = start.plusDays(140)).powerMeters)
        val b = rep.meters.single { it.id == "B" }
        assertTrue(b.flagged, b.toString())
        assertTrue(abs(b.ratioVsOthers!! - 1.25) < 0.04, "ratio ${b.ratioVsOthers}")
        assertTrue(rep.warnings.single().contains("higher"))
        assertEquals(b.rides, b.rideIds.size)
    }

    @Test
    fun aSmallDifferenceIsReportedButNotFlagged() {
        val rep = FitnessAnalyzer.analyze(season(1.08), AthleteSettings(zoneId = "UTC", ftpOverride = 250.0), today = start.plusDays(140)).powerMeters!!
        val b = rep.meters.single { it.id == "B" }
        assertTrue(!b.flagged && abs(b.ratioVsOthers!! - 1.08) < 0.03, b.toString())
        assertTrue(rep.warnings.isEmpty())
    }

    @Test
    fun metersThatAgreeAreNotFlagged_andOneMeterGivesNoReport() {
        val ok = FitnessAnalyzer.analyze(season(1.0), AthleteSettings(zoneId = "UTC", ftpOverride = 250.0), today = start.plusDays(140)).powerMeters!!
        assertTrue(ok.meters.none { it.flagged }, ok.meters.toString())
        assertTrue(ok.warnings.isEmpty())
        val single = season(1.0).map { it.copy(powerMeterId = "A") }
        assertNull(FitnessAnalyzer.analyze(single, AthleteSettings(zoneId = "UTC", ftpOverride = 250.0), today = start.plusDays(140)).powerMeters)
    }
}
