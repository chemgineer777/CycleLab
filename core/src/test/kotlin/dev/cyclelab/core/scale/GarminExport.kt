package dev.cyclelab.core.scale

import com.garmin.fit.DateTime
import com.garmin.fit.DeviceSettingsMesg
import com.garmin.fit.Fit
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.LapMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.MonitoringMesg
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import com.garmin.fit.UserProfileMesg
import dev.cyclelab.core.fabricated.Fab
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Builds a fabricated Garmin Connect bulk export:
 *
 *   DI_CONNECT/DI-Connect-Uploaded-Files/UploadedFiles_0-_Part1.zip   (hundreds of .fit plus a few .tcx/.gpx)
 *   DI_CONNECT/DI-Connect-Fitness/<user>_summarizedActivities.json   (unrelated JSON)
 *   DI_CONNECT/DI-Connect-Wellness/... , DI_CONNECT/DI-Connect-User/...  (unrelated JSON)
 */
object GarminExport {
    const val FIT_EPOCH_OFFSET = 631065600L

    data class Manifest(
        /** Distinct cycling activities (by start second) that must come out of the export. */
        val uniqueRides: Int,
        /** Cycling files including byte-identical re-uploads. */
        val rideFiles: Int,
        /** Additional cycling files: the same ride recorded by a second device (watch + bike computer). */
        val secondDeviceCopies: Int,
        val otherSportFiles: Int,
        val nonActivityFits: Int,
        val corruptFits: Int,
        val ignoredTextFiles: Int,
        val zipBytes: Long,
    ) {
        val fitPayloads get() = rideFiles + secondDeviceCopies + otherSportFiles + nonActivityFits + corruptFits
    }

    /** One cycling ride as a FIT file with 1 Hz (or smart, [step] s) recording. */
    fun cyclingFit(start: Instant, seconds: Int, ftp: Double, rnd: Random, subSport: SubSport = SubSport.ROAD, step: Int = 1, serial: Long = 4242L, powerScale: Double = 1.0): ByteArray {
        val k = 1 - exp(-1 / 60.0)
        var ew = ftp * 0.6
        val recs = ArrayList<Fab.R>(seconds / step + 1)
        var t = 0
        while (t < seconds) {
            val frac = if ((t / 600) % 3 == 1) 0.85 else 0.65
            val p = (ftp * frac + rnd.nextDouble(-15.0, 15.0)).roundToInt().coerceAtLeast(0)
            ew += (p - ew) * (1 - exp(-step / 60.0))
            val hr = (60 + 0.36 * ew + 3.5 * t / 3600.0 + rnd.nextDouble(-1.0, 1.0)).roundToInt()
            recs += Fab.R(t.toLong(), (p * powerScale).roundToInt(), hr, 88, 8.5f, 18)
            t += step
        }
        return writeActivity(recs, start, listOf(Sport.CYCLING to subSport), serial)
    }

    /** Running / walking / swimming / strength: HR, speed and cadence, no power. */
    fun otherSportFit(start: Instant, seconds: Int, sport: Sport, subSport: SubSport, rnd: Random, withPower: Boolean = false): ByteArray {
        val recs = (0 until seconds step 2).map { t ->
            Fab.R(t.toLong(), if (withPower) 250 + rnd.nextInt(30) else null, 140 + rnd.nextInt(10), 80, 3.2f, 20)
        }
        return writeActivity(recs, start, listOf(sport to subSport), 777L)
    }

    /**
     * Activity file with one session per (sport, subSport) leg; the legs split the records evenly in time, as a
     * multisport (triathlon / brick) file does.
     */
    fun writeActivity(records: List<Fab.R>, start: Instant, legs: List<Pair<Sport, SubSport>>, serial: Long = 4242L): ByteArray {
        val f = Files.createTempFile("exp", ".fit").toFile()
        val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
        val startFit = start.epochSecond - FIT_EPOCH_OFFSET
        enc.write(FileIdMesg().apply {
            type = com.garmin.fit.File.ACTIVITY; manufacturer = Manufacturer.GARMIN; product = 3121
            serialNumber = serial; timeCreated = DateTime(startFit)
        })
        enc.write(UserProfileMesg().apply { weight = 72f })
        for (r in records) {
            enc.write(RecordMesg().apply {
                timestamp = DateTime(startFit + r.t)
                r.power?.let { power = it }
                r.hr?.let { heartRate = it.toShort() }
                r.cad?.let { cadence = it.toShort() }
                r.speed?.let { enhancedSpeed = it }
                r.temp?.let { temperature = it.toByte() }
            })
        }
        val last = records.maxOfOrNull { it.t } ?: 0L
        val legLen = (last + 1) / legs.size
        legs.forEachIndexed { i, (sp, sub) ->
            val a = i * legLen
            val b = if (i == legs.lastIndex) last else (i + 1) * legLen - 1
            enc.write(LapMesg().apply {
                sport = sp; startTime = DateTime(startFit + a); timestamp = DateTime(startFit + b)
                totalElapsedTime = (b - a).toFloat(); totalTimerTime = (b - a).toFloat()
            })
            enc.write(SessionMesg().apply {
                sport = sp; subSport = sub
                startTime = DateTime(startFit + a); timestamp = DateTime(startFit + b)
                totalElapsedTime = (b - a).toFloat(); totalTimerTime = (b - a).toFloat()
                totalDistance = ((b - a) * 8.0).toFloat()
                firstLapIndex = i; numLaps = 1
            })
        }
        enc.close()
        return f.readBytes().also { f.delete() }
    }

    /** Daily wellness/monitoring file (type MONITORING_B): heart rate and steps every minute, no records. */
    fun monitoringFit(day: LocalDate): ByteArray {
        val f = Files.createTempFile("mon", ".fit").toFile()
        val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
        val t0 = day.atStartOfDay().toEpochSecond(ZoneOffset.UTC) - FIT_EPOCH_OFFSET
        enc.write(FileIdMesg().apply { type = com.garmin.fit.File.MONITORING_B; manufacturer = Manufacturer.GARMIN; product = 3121; serialNumber = 777L; timeCreated = DateTime(t0) })
        for (m in 0 until 24 * 60) enc.write(MonitoringMesg().apply {
            timestamp = DateTime(t0 + m * 60L); heartRate = (55 + (m % 30)).toShort(); cycles = (m * 10).toFloat()
        })
        enc.close()
        return f.readBytes().also { f.delete() }
    }

    fun settingsFit(): ByteArray {
        val f = Files.createTempFile("set", ".fit").toFile()
        val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
        enc.write(FileIdMesg().apply { type = com.garmin.fit.File.SETTINGS; manufacturer = Manufacturer.GARMIN; product = 3121; serialNumber = 777L; timeCreated = DateTime(1_000_000_000L) })
        enc.write(UserProfileMesg().apply { weight = 72f; restingHeartRate = 48 })
        enc.write(DeviceSettingsMesg().apply { utcOffset = 0L })
        enc.close()
        return f.readBytes().also { f.delete() }
    }

    fun deviceFit(): ByteArray {
        val f = Files.createTempFile("dev", ".fit").toFile()
        val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
        enc.write(FileIdMesg().apply { type = com.garmin.fit.File.DEVICE; manufacturer = Manufacturer.GARMIN; product = 3121; serialNumber = 777L; timeCreated = DateTime(1_000_000_000L) })
        enc.close()
        return f.readBytes().also { f.delete() }
    }

    /**
     * Writes the export tree under [root] and returns what's in it. [rides] cycling activities over ~[rides]/4 weeks,
     * [rideSeconds] long each (1 Hz).
     */
    fun build(root: File, rides: Int = 200, rideSeconds: Int = 3600, seed: Int = 3, extraLargeRides: Boolean = false): Manifest {
        val rnd = Random(seed)
        val connect = File(root, "DI_CONNECT").apply { mkdirs() }
        File(connect, "DI-Connect-Fitness").apply { mkdirs() }.resolve("someone@example.com_0_summarizedActivities.json")
            .writeText("""[{"summarizedActivitiesExport":[{"activityId":1,"name":"Morning Ride","activityType":"road_biking"}]}]""")
        File(connect, "DI-Connect-Wellness").apply { mkdirs() }.resolve("2025-01-01_2025-04-11_123_sleepData.json").writeText("""[{"sleepStartTimestampGMT":"2025-01-01T23:00:00.0"}]""")
        File(connect, "DI-Connect-User").apply { mkdirs() }.resolve("user_profile.json").writeText("""{"userName":"x","weight":72000.0}""")
        File(connect, "DI-Connect-Metrics").apply { mkdirs() }.resolve("MetricsMaxMetData_20250101_20250411_123.json").writeText("""[{"vo2MaxValue":55.0,"sport":"CYCLING"}]""")
        val upl = File(connect, "DI-Connect-Uploaded-Files").apply { mkdirs() }
        val zipFile = File(upl, "UploadedFiles_0-_Part1.zip")

        var rideFiles = 0; var second = 0; var other = 0; var nonAct = 0; var corrupt = 0; var text = 0
        ZipOutputStream(zipFile.outputStream().buffered()).use { z ->
            fun put(name: String, bytes: ByteArray) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() }
            val firstDay = LocalDate.of(2025, 1, 6)
            var keep: ByteArray? = null
            for (i in 0 until rides) {
                val day = firstDay.plusDays((i * 7L) / 4)
                val start = day.atTime(17, 0).toInstant(ZoneOffset.UTC).plusSeconds(i.toLong())
                val secs = if (extraLargeRides && i % 3 == 0) rideSeconds * 3 else rideSeconds
                val bytes = cyclingFit(start, secs, 250.0 + i * 0.05, rnd, subSport = if (i % 5 == 0) SubSport.VIRTUAL_ACTIVITY else SubSport.ROAD)
                put("someone@example.com_${100000 + i}.fit", bytes); rideFiles++
                // ~5 % byte-identical re-uploads (uploaded via phone and via Garmin Express)
                if (i % 20 == 7) { put("someone@example.com_${900000 + i}.fit", bytes); rideFiles++ }
                if (i == 3) keep = bytes
                if (i % 10 == 2) {
                    put("someone@example.com_${200000 + i}.fit", otherSportFit(start.plusSeconds(86400 / 2), 2400, Sport.RUNNING, SubSport.GENERIC, rnd)); other++
                    put("someone@example.com_${300000 + i}.fit", otherSportFit(start.plusSeconds(86400 / 3), 1800, Sport.SWIMMING, SubSport.LAP_SWIMMING, rnd)); other++
                    put("someone@example.com_${400000 + i}.fit", otherSportFit(start.plusSeconds(86400 / 4), 3000, Sport.WALKING, SubSport.GENERIC, rnd)); other++
                    put("someone@example.com_${500000 + i}.fit", otherSportFit(start.plusSeconds(86400 / 5), 2700, Sport.TRAINING, SubSport.STRENGTH_TRAINING, rnd)); other++
                    // running power (Stryd / Garmin running power): has power, must still be skipped
                    put("someone@example.com_${600000 + i}.fit", otherSportFit(start.plusSeconds(86400 / 6), 2400, Sport.RUNNING, SubSport.TRAIL, rnd, withPower = true)); other++
                }
                if (i % 25 == 4) { put("someone@example.com_${700000 + i}_WELLNESS.fit", monitoringFit(day)); nonAct++ }
            }
            put("someone@example.com_settings.fit", settingsFit()); nonAct++
            put("someone@example.com_device.fit", deviceFit()); nonAct++
            put("someone@example.com_1.tcx", "<TrainingCenterDatabase/>".toByteArray()); text++
            put("someone@example.com_2.gpx", "<gpx/>".toByteArray()); text++
            put("someone@example.com_3.TCX", "<TrainingCenterDatabase/>".toByteArray()); text++
            // corrupt files
            val k = keep!!
            put("someone@example.com_c1.fit", ByteArray(0)); corrupt++
            put("someone@example.com_c2.fit", Random(1).nextBytes(5000)); corrupt++
            put("someone@example.com_c3.fit", k.copyOf(30)); corrupt++ // header + a few bytes
            put("someone@example.com_c4.fit", "<html>Error 500</html>".toByteArray()); corrupt++
            put("someone@example.com_c5.fit", k.copyOf(14) + Random(2).nextBytes(20000)); corrupt++ // valid header, garbage body
            put("someone@example.com_c6.fit", k.copyOf().also { b -> for (j in 200 until b.size step 997) b[j] = (b[j] + 1).toByte() }); corrupt++ // bit rot
        }
        val unique = rides
        return Manifest(unique, rideFiles, second, other, nonAct, corrupt, text, zipFile.length())
    }

    fun zipDirectory(dir: File, out: File) {
        ZipOutputStream(out.outputStream().buffered()).use { z ->
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                z.putNextEntry(ZipEntry(f.relativeTo(dir).path)); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
            }
        }
    }

    @Suppress("unused")
    private fun gz(b: ByteArray) = ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
}
