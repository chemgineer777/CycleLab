package dev.cyclelab.core.scale

import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import dev.cyclelab.core.fabricated.Fab
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.metrics.RideAnalyzer
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A fabricated Garmin Connect bulk export run through FitParser.findFitPayloads + parse, as the CLI and app do. */
class GarminExportTest {
    private data class Out(val name: String, val res: ParseResult)

    private fun scan(root: File): List<Out> {
        val out = ArrayList<Out>()
        FitParser.findFitPayloads(root) { name, bytes -> out += Out(name, FitParser.parse(bytes)) }
        return out
    }

    private fun describe(outs: List<Out>): String {
        val ok = outs.count { it.res is ParseResult.Success }
        val skipped = outs.mapNotNull { (it.res as? ParseResult.Skipped)?.reason?.replace(Regex("\\(\\d+\\)"), "(n)") }.groupingBy { it }.eachCount()
        val failed = outs.mapNotNull { o -> (o.res as? ParseResult.Failed)?.let { o.name.substringAfterLast('!') + ": " + it.reason.take(70) } }
        return "payloads=${outs.size} success=$ok skipped=$skipped failed=$failed"
    }

    @Test fun unzippedExportTreeCountsAndReasons() {
        val root = Files.createTempDirectory("export").toFile()
        val m = GarminExport.build(root, rides = 200)
        val outs = scan(root)
        val d = describe(outs)
        println("manifest=$m\n$d")
        assertEquals(m.fitPayloads, outs.size, "every .fit in the export (and nothing else) is offered: $d")
        assertTrue(outs.none { it.name.lowercase().endsWith(".tcx") || it.name.lowercase().endsWith(".gpx") || it.name.endsWith(".json") })
        val ids = outs.mapNotNull { (it.res as? ParseResult.Success)?.ride?.id }
        // byte-identical re-uploads dedupe by id
        assertEquals(m.uniqueRides, ids.distinct().size, "distinct cycling rides: $d")
        // non-cycling: none imported
        val otherNames = outs.filter { Regex("_[2-6]\\d{5}\\.fit$").containsMatchIn(it.name) }
        assertEquals(m.otherSportFiles, otherNames.size)
        assertTrue(otherNames.all { it.res is ParseResult.Skipped }, "other sports must be skipped: " + otherNames.filter { it.res !is ParseResult.Skipped }.map { it.name.takeLast(30) + " " + it.res })
        // corrupt files fail (or keep what decoded) without throwing
        val corrupt = outs.filter { Regex("_c\\d\\.fit$").containsMatchIn(it.name) }
        assertEquals(m.corruptFits, corrupt.size)
    }

    @Test fun zippedWholeExportGivesSameResult() {
        val root = Files.createTempDirectory("export").toFile()
        GarminExport.build(root, rides = 60)
        val zip = File(Files.createTempDirectory("exportzip").toFile(), "garmin_export.zip")
        GarminExport.zipDirectory(root, zip)
        val a = scan(root).map { it.res.javaClass.simpleName + ((it.res as? ParseResult.Success)?.ride?.id ?: "") }.sorted()
        val b = scan(zip).map { it.res.javaClass.simpleName + ((it.res as? ParseResult.Success)?.ride?.id ?: "") }.sorted()
        assertEquals(a, b)
    }

    /**
     * Monitoring, settings and device FIT files are not activities. The reason shown should say so, not
     * "Too few data records (0)", which reads as a broken ride.
     */
    @Test fun nonActivityFitFilesAreSkippedWithAMeaningfulReason() {
        val reasons = listOf(
            "monitoring" to GarminExport.monitoringFit(java.time.LocalDate.of(2025, 3, 1)),
            "settings" to GarminExport.settingsFit(),
            "device" to GarminExport.deviceFit(),
        ).map { (k, b) -> k to FitParser.parse(b) }
        println(reasons)
        reasons.forEach { (k, r) -> assertIs<ParseResult.Skipped>(r, k) }
        val bad = reasons.filter { (_, r) -> "record" in (r as ParseResult.Skipped).reason.lowercase() }
        assertTrue(bad.isEmpty(), "non-activity files reported as short rides: $bad")
    }

    /**
     * A triathlon recorded as one multisport FIT file (swim, bike, run sessions). The bike leg is a real ride; the
     * parser only looks at the first session (swim) and skips the whole file.
     */
    @Test fun triathlonMultisportFileKeepsTheBikeLeg() {
        val rnd = Random(5)
        val start = Instant.parse("2025-06-15T07:00:00Z")
        val n = 3 * 3600
        val recs = (0 until n).map { t ->
            val bike = t in 3600 until 7200
            Fab.R(t.toLong(), if (bike) 220 + rnd.nextInt(20) else null, 150 + rnd.nextInt(5), if (bike) 90 else 80, 8f, 20)
        }
        val bytes = GarminExport.writeActivity(recs, start, listOf(Sport.SWIMMING to SubSport.OPEN_WATER, Sport.CYCLING to SubSport.ROAD, Sport.RUNNING to SubSport.STREET))
        val r = FitParser.parse(bytes)
        println("triathlon -> $r")
        assertIs<ParseResult.Success>(r, "bike leg of a triathlon should be imported")
        val streams = r.ride.streams
        assertTrue(streams.size in 3000..3700, "only the bike leg (~3600 s) should be kept, got ${streams.size} s")
    }

    /**
     * Brick session (bike then run) in one multisport file: first session is cycling, so the whole file is imported
     * as one ride, and the 1 h run (no power, high HR) is counted as cycling: moving time doubles, EF/decoupling wrong.
     */
    @Test fun brickBikeThenRunDoesNotCountTheRunAsCycling() {
        val rnd = Random(6)
        val start = Instant.parse("2025-06-22T07:00:00Z")
        val recs = (0 until 7200).map { t ->
            val bike = t < 3600
            Fab.R(t.toLong(), if (bike) 220 + rnd.nextInt(20) else null, if (bike) 140 + rnd.nextInt(5) else 160 + rnd.nextInt(5), if (bike) 90 else 85, 8f, 20)
        }
        val bytes = GarminExport.writeActivity(recs, start, listOf(Sport.CYCLING to SubSport.ROAD, Sport.RUNNING to SubSport.STREET))
        val r = FitParser.parse(bytes)
        assertIs<ParseResult.Success>(r)
        val s = RideAnalyzer.summarize(r.ride)
        println("brick -> moving ${s.movingSec}s avgP=${s.avgPower} avgHr=${s.avgHr} decoupling=${s.decouplingPct}")
        assertTrue(s.movingSec <= 3700, "the run leg was imported as cycling: moving ${s.movingSec} s (bike leg 3600 s), decoupling ${s.decouplingPct}")
    }

    /**
     * The same ride recorded by a watch and a bike computer (both uploaded to Garmin Connect, both in the export).
     * The start times differ by a few seconds, so id-based dedupe (start second) keeps both and double-counts TSS.
     */
    @Test fun sameRideFromTwoDevicesIsCountedOnce() {
        val start = Instant.parse("2025-05-10T08:00:00Z")
        val edge = GarminExport.cyclingFit(start, 5400, 250.0, Random(1), serial = 1111)
        val watch = GarminExport.cyclingFit(start.plusSeconds(4), 5400 - 4, 250.0, Random(2), serial = 2222)
        val ids = listOf(edge, watch).map { (FitParser.parse(it) as ParseResult.Success).ride.id }
        val summaries = listOf(edge, watch).map { RideAnalyzer.summarize((FitParser.parse(it) as ParseResult.Success).ride) }
        val rep = dev.cyclelab.core.fitness.FitnessAnalyzer.analyze(summaries, dev.cyclelab.core.fitness.AthleteSettings(zoneId = "UTC", ftpOverride = 250.0), java.time.LocalDate.of(2025, 5, 11))
        println("two-device ids=$ids rides=${rep.rides.size} dayTss=${rep.pmc.first { it.epochDay == java.time.LocalDate.of(2025, 5, 10).toEpochDay() }.tss}")
        assertEquals(1, rep.rides.size, "one ride recorded on two devices is analysed as ${rep.rides.size} rides (ids $ids)")
    }

    /**
     * A bit-rotted copy of a ride decodes partially (CRC error after the records). It has the same id as the good
     * upload, and whichever is processed last wins: the corrupted copy must not silently replace the intact one.
     */
    @Test fun bitRottedDuplicateDoesNotReplaceTheGoodCopy() {
        val start = Instant.parse("2025-05-10T08:00:00Z")
        val good = GarminExport.cyclingFit(start, 3600, 250.0, Random(1))
        val rotten = good.copyOf().also { b -> for (j in 200 until b.size step 997) b[j] = (b[j] + 1).toByte() }
        val g = FitParser.parse(good)
        val r = FitParser.parse(rotten)
        println("good=${g.javaClass.simpleName} rotten=$r")
        if (r is ParseResult.Success) {
            val sg = RideAnalyzer.summarize((g as ParseResult.Success).ride)
            val sr = RideAnalyzer.summarize(r.ride)
            println("good: moving=${sg.movingSec} np=${sg.normalizedPower} max=${sg.maxPower}; rotten: moving=${sr.movingSec} np=${sr.normalizedPower} max=${sr.maxPower}")
            assertTrue(sr.id != sg.id || sr.movingSec >= sg.movingSec * 0.95, "rotten copy shares id ${sr.id} but lost data: moving ${sr.movingSec} vs ${sg.movingSec}")
        }
    }
}
