package dev.cyclelab.core

import com.garmin.fit.DateTime
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.MaxMetDataMesg
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import com.garmin.fit.UserProfileMesg
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FitParserTest {
    /** Writes a real FIT file with Garmin's encoder: 20 min, 1 s records, a 2-minute pause, smart-recording gaps. */
    private fun writeFit(file: File, sport: Sport = Sport.CYCLING) {
        val enc = FileEncoder(file, com.garmin.fit.Fit.ProtocolVersion.V2_0)
        val start = DateTime(1_100_000_000L) // FIT epoch seconds
        enc.write(FileIdMesg().apply {
            type = com.garmin.fit.File.ACTIVITY
            manufacturer = Manufacturer.GARMIN
            product = 1
            serialNumber = 12345L
            timeCreated = start
        })
        enc.write(UserProfileMesg().apply { weight = 71.5f })
        var t = 0L
        var written = 0
        var paused = false
        while (written < 1200) {
            if (written >= 600 && !paused) { t += 120; paused = true } // pause: 2 min with no records
            val r = RecordMesg()
            r.timestamp = DateTime(start.timestamp + t)
            r.power = if (!paused) 200 else 250
            r.heartRate = (120 + written / 20).toShort()
            r.cadence = 90.toShort()
            r.enhancedSpeed = 8.5f
            r.temperature = 18.toByte()
            enc.write(r)
            // smart recording: every 4th record skips 2 s
            val step = if (written % 4 == 3) 3 else 1
            t += step
            written += step
        }
        enc.write(MaxMetDataMesg().apply { vo2Max = 54.5f; this.sport = Sport.CYCLING })
        enc.write(SessionMesg().apply {
            this.sport = sport
            subSport = SubSport.ROAD
            startTime = start
            timestamp = DateTime(start.timestamp + t)
            totalTimerTime = 1200f
            totalElapsedTime = (t).toFloat()
            totalDistance = 10200f
        })
        enc.close()
    }

    @Test fun roundTripsARealFitFile() {
        val f = Files.createTempFile("ride", ".fit").toFile()
        writeFit(f)
        val res = FitParser.parse(f)
        assertIs<ParseResult.Success>(res)
        val ride = res.ride
        val s = ride.streams
        // 1200 s of recording, gaps filled to 1 Hz, the 120 s pause removed
        assertTrue(s.size in 1198..1201, "size was ${s.size}")
        assertTrue(s.elapsedSec.last() >= 1300, "pause should be kept in elapsed time")
        assertEquals(200, s.power!![100])
        assertEquals(250, s.power!![1000])
        assertEquals(18f, s.temperature!![500])
        assertEquals(71.5, ride.device.weightKg!!, 0.01)
        assertEquals(54.5, ride.device.vo2Max!!, 0.01)
        assertEquals("CYCLING", ride.sport)
    }

    @Test fun skipsNonCyclingActivities() {
        val f = Files.createTempFile("run", ".fit").toFile()
        writeFit(f, Sport.RUNNING)
        assertIs<ParseResult.Skipped>(FitParser.parse(f))
    }

    @Test fun rejectsGarbage() {
        assertIs<ParseResult.Failed>(FitParser.parse(ByteArray(500) { it.toByte() }))
    }

    @Test fun findsFitFilesInsideNestedZips() {
        val dir = Files.createTempDirectory("export").toFile()
        val fit = File(dir, "a.fit").also { writeFit(it) }
        val inner = ByteArrayOutputStream().also { bos ->
            ZipOutputStream(bos).use { z -> z.putNextEntry(ZipEntry("x/123_ACTIVITY.fit")); z.write(fit.readBytes()); z.closeEntry() }
        }.toByteArray()
        File(dir, "DI_CONNECT").mkdirs()
        ZipOutputStream(File(dir, "DI_CONNECT/UploadedFiles_0-_Part1.zip").outputStream()).use { z ->
            z.putNextEntry(ZipEntry("nested.zip")); z.write(inner); z.closeEntry()
        }
        val found = mutableListOf<String>()
        FitParser.findFitPayloads(dir) { name, bytes ->
            found += name
            assertIs<ParseResult.Success>(FitParser.parse(bytes))
        }
        assertEquals(2, found.size)
    }
}
