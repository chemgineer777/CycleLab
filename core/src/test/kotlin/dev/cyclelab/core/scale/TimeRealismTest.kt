package dev.cyclelab.core.scale

import com.garmin.fit.ActivityMesg
import com.garmin.fit.DateTime
import com.garmin.fit.Fit
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import dev.cyclelab.core.Synth
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.RideSummary
import java.nio.file.Files
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Day / week bucketing for rides near midnight, across DST changes, and for a rider who travels. */
class TimeRealismTest {
    private fun ride(local: LocalDateTime, zone: ZoneId, minutes: Int = 60, watts: Int = 200): RideSummary =
        RideAnalyzer.summarize(Synth.ride(local.atZone(zone).toInstant(), listOf(minutes * 60 to watts)))

    /** Local start times right before/after midnight on and around the DST changes of [zone]. */
    private fun dstRides(zone: ZoneId, springForward: LocalDate, fallBack: LocalDate): List<Pair<LocalDate, RideSummary>> {
        val out = ArrayList<Pair<LocalDate, RideSummary>>()
        for (d in listOf(springForward, fallBack)) for (off in -1L..1L) {
            val day = d.plusDays(off)
            out += day to ride(day.atTime(23, 50), zone)
            out += day to ride(day.atTime(0, 10), zone)
        }
        // starts inside the repeated / skipped hour itself
        out += fallBack to ride(fallBack.atTime(1, 30), zone)
        return out
    }

    private fun checkZone(zoneId: String, springForward: LocalDate, fallBack: LocalDate) {
        val zone = ZoneId.of(zoneId)
        val rides = dstRides(zone, springForward, fallBack)
        val rep = FitnessAnalyzer.analyze(rides.map { it.second }, AthleteSettings(zoneId = zoneId, ftpOverride = 250.0), today = fallBack.plusDays(3))
        val byId = rep.rides.associateBy { it.id }
        val wrong = rides.filter { (day, s) -> byId.getValue(s.id).epochDay != day.toEpochDay() }
            .map { (day, s) -> "$day ${java.time.Instant.ofEpochSecond(s.startEpochSec).atZone(zone).toLocalTime()} -> ${LocalDate.ofEpochDay(byId.getValue(s.id).epochDay)}" }
        assertTrue(wrong.isEmpty(), "$zoneId: rides bucketed on the wrong local day: $wrong")
        // PMC: one point per calendar day, contiguous, including both 23 h and 25 h days
        val days = rep.pmc.map { it.epochDay }
        assertEquals((days.first()..days.last()).toList(), days, "$zoneId: PMC days must be contiguous and unique")
        // per-day TSS equals the sum of rides on that local day
        for ((day, rs) in rides.groupBy { it.first }) {
            val tss = rep.pmc.first { it.epochDay == day.toEpochDay() }.tss
            val expected = rs.sumOf { (_, s) -> byId.getValue(s.id).tss }
            assertEquals(expected, tss, 1e-6, "$zoneId $day TSS")
        }
        // weeks start on local Mondays and sum to the ride count
        assertTrue(rep.weekly.all { LocalDate.ofEpochDay(it.weekStartEpochDay).dayOfWeek == DayOfWeek.MONDAY })
        assertEquals(rides.size, rep.weekly.sumOf { it.rides })
        for (w in rep.weekly) {
            val expected = rides.count { (d, _) -> d.toEpochDay() in w.weekStartEpochDay until w.weekStartEpochDay + 7 }
            assertEquals(expected, w.rides, "$zoneId week of ${LocalDate.ofEpochDay(w.weekStartEpochDay)}")
        }
    }

    @Test fun londonMidnightAndDst() = checkZone("Europe/London", LocalDate.of(2025, 3, 30), LocalDate.of(2025, 10, 26))

    @Test fun losAngelesMidnightAndDst() = checkZone("America/Los_Angeles", LocalDate.of(2025, 3, 9), LocalDate.of(2025, 11, 2))

    /** Sunday 23:50 vs Monday 00:10 in London summer time must land in different weeks. */
    @Test fun weekBoundaryAtLocalMidnight() {
        val z = ZoneId.of("Europe/London")
        val sun = ride(LocalDateTime.of(2025, 6, 29, 23, 50), z)
        val mon = ride(LocalDateTime.of(2025, 6, 30, 0, 10), z)
        val rep = FitnessAnalyzer.analyze(listOf(sun, mon), AthleteSettings(zoneId = z.id, ftpOverride = 250.0), today = LocalDate.of(2025, 7, 1))
        assertEquals(listOf(LocalDate.of(2025, 6, 23), LocalDate.of(2025, 6, 30)), rep.weekly.map { LocalDate.ofEpochDay(it.weekStartEpochDay) })
    }

    // ---- travel -------------------------------------------------------------------------------

    /** FIT activity file whose Activity message carries the device's local time (as every Garmin activity does). */
    private fun fitWithLocalTime(local: LocalDateTime, zone: ZoneId, seconds: Int = 5400): ByteArray {
        val start = local.atZone(zone).toInstant()
        val f = Files.createTempFile("tz", ".fit").toFile()
        val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
        val startFit = start.epochSecond - GarminExport.FIT_EPOCH_OFFSET
        enc.write(FileIdMesg().apply { type = com.garmin.fit.File.ACTIVITY; manufacturer = Manufacturer.GARMIN; product = 3121; serialNumber = 1L; timeCreated = DateTime(startFit) })
        for (t in 0 until seconds) enc.write(RecordMesg().apply { timestamp = DateTime(startFit + t); power = 200; heartRate = 140; cadence = 90 })
        val endFit = startFit + seconds - 1
        enc.write(SessionMesg().apply {
            sport = Sport.CYCLING; subSport = SubSport.ROAD; startTime = DateTime(startFit); timestamp = DateTime(endFit)
            totalElapsedTime = seconds.toFloat(); totalTimerTime = seconds.toFloat()
        })
        val offset = zone.rules.getOffset(start).totalSeconds
        enc.write(ActivityMesg().apply {
            timestamp = DateTime(endFit); totalTimerTime = seconds.toFloat(); numSessions = 1
            localTimestamp = endFit + offset
        })
        enc.close()
        return f.readBytes().also { f.delete() }
    }

    /**
     * A London-based rider on a trip: an evening ride in California and an early ride in Tokyo. The FIT files record
     * local time, but rides are bucketed by the single settings zone, so the California Tuesday-evening ride lands on
     * Wednesday and the Tokyo Saturday-morning ride on Friday. The app also passes the phone's *current* zone, so the
     * whole history re-buckets while travelling (next test).
     */
    @Test fun travellerRidesBucketOnTheirLocalDay() {
        val rides = listOf(
            LocalDate.of(2025, 4, 8) to fitWithLocalTime(LocalDateTime.of(2025, 4, 8, 18, 30), ZoneId.of("America/Los_Angeles")),
            LocalDate.of(2025, 4, 12) to fitWithLocalTime(LocalDateTime.of(2025, 4, 12, 6, 30), ZoneId.of("Asia/Tokyo")),
            LocalDate.of(2025, 4, 14) to fitWithLocalTime(LocalDateTime.of(2025, 4, 14, 7, 0), ZoneId.of("Europe/London")),
        ).map { (d, b) -> d to RideAnalyzer.summarize((FitParser.parse(b) as ParseResult.Success).ride) }
        val rep = FitnessAnalyzer.analyze(rides.map { it.second }, AthleteSettings(zoneId = "Europe/London", ftpOverride = 250.0), today = LocalDate.of(2025, 4, 15))
        val got = rides.map { (d, s) -> "$d -> ${LocalDate.ofEpochDay(rep.rides.first { it.id == s.id }.epochDay)}" }
        assertTrue(rides.all { (d, s) -> rep.rides.first { it.id == s.id }.epochDay == d.toEpochDay() }, "rides not on their local day: $got")
    }

    /** The same London history analysed while the phone is in Los Angeles: past rides must not move to other days. */
    @Test fun historyDoesNotMoveWhenThePhoneChangesZone() {
        val london = ZoneId.of("Europe/London")
        val rides = (0 until 28).map { i ->
            val d = LocalDate.of(2025, 5, 5).plusDays(i.toLong())
            (FitParser.parse(fitWithLocalTime(d.atTime(7, 0), london)) as ParseResult.Success).ride.let(RideAnalyzer::summarize)
        }
        val home = FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "Europe/London", ftpOverride = 250.0), today = LocalDate.of(2025, 6, 2))
        val away = FitnessAnalyzer.analyze(rides, AthleteSettings(zoneId = "America/Los_Angeles", ftpOverride = 250.0), today = LocalDate.of(2025, 6, 2))
        val moved = home.rides.zip(away.rides).count { (a, b) -> a.epochDay != b.epochDay }
        val weeksHome = home.weekly.map { it.rides }; val weeksAway = away.weekly.map { it.rides }
        assertEquals(0, moved, "$moved of ${rides.size} past rides moved day when the zone setting changed; weekly ride counts $weeksHome -> $weeksAway")
    }
}
