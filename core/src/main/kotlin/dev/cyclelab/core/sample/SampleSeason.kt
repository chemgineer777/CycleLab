package dev.cyclelab.core.sample

import com.garmin.fit.DateTime
import com.garmin.fit.Fit
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import com.garmin.fit.UserProfileMesg
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Generates a plausible season of rides as real FIT files, for demos and end-to-end testing.
 *
 * The simulated rider has known physiology: FTP responds to training (rises in build blocks
 * with threshold/VO2 work, sags in endurance-only or off weeks), HR drifts ~4 bpm/h, heat adds
 * ~0.5 bpm/deg C, and winter rides are often indoors.
 */
object SampleSeason {
    private const val FIT_EPOCH_OFFSET = 631065600L

    fun write(dir: File, weeks: Int = 40, startMonday: LocalDate = LocalDate.now().minusWeeks(weeks.toLong()).with(java.time.DayOfWeek.MONDAY), seed: Int = 7): Int {
        dir.mkdirs()
        val rnd = Random(seed)
        var ftp = 235.0
        var count = 0
        for (w in 0 until weeks) {
            val phase = (w / 4) % 3 // 0 = base, 1 = threshold build, 2 = VO2 build
            val recovery = w % 4 == 3
            val season = sin(PI * (w + startMonday.dayOfYear / 7.0 - 10) / 26.0) // ~ -1 winter .. +1 summer
            for (dow in listOf(1, 3, 5, 6)) {
                if (recovery && dow == 3) continue
                val day = startMonday.plusWeeks(w.toLong()).plusDays(dow.toLong())
                val outdoorTemp = 13.0 + 11.0 * season + rnd.nextDouble(-4.0, 4.0)
                val indoor = outdoorTemp < 6.0 && dow != 6
                val temp = if (indoor) 21.0 + rnd.nextDouble(-1.0, 1.0) else outdoorTemp
                val segs: List<Pair<Int, Double>> = when {
                    recovery -> listOf(3000 to 0.55)
                    dow == 6 -> (0 until (32 + rnd.nextInt(16))).map { 300 to listOf(0.62, 0.70, 0.66, 0.74, 0.60)[it % 5] } // long ride
                    dow == 5 && !indoor -> groupRide(rnd)
                    phase == 1 && dow in setOf(1, 3) -> listOf(900 to 0.6) + List(3) { listOf(600 to 0.98, 300 to 0.55) }.flatten() + listOf(900 to 0.6)
                    phase == 2 && dow in setOf(1, 3) -> listOf(900 to 0.6) + List(5) { listOf(180 to 1.15, 180 to 0.5) }.flatten() + listOf(1200 to 0.6)
                    else -> (0 until 14).map { 300 to listOf(0.62, 0.68, 0.72, 0.66)[it % 4] }
                }
                val start = day.atTime(if (dow == 6) 8 else 17, 30).toInstant(ZoneOffset.UTC)
                writeRide(File(dir, "sample_${day}_${dow}.fit"), start.epochSecond, segs, ftp, temp, indoor, rnd)
                count++
            }
            ftp *= when {
                recovery -> 1.0
                phase == 1 -> 1.010
                phase == 2 -> 1.014
                else -> 0.997
            }
        }
        return count
    }

    private fun groupRide(rnd: Random): List<Pair<Int, Double>> = buildList {
        add(900 to 0.6)
        repeat(30) {
            add((20 + rnd.nextInt(60)) to (1.2 + rnd.nextDouble(0.6)))
            add((60 + rnd.nextInt(200)) to (0.55 + rnd.nextDouble(0.35)))
        }
        add(300 to (1.05 + rnd.nextDouble(0.15))) // final climb
        add(900 to 0.55)
    }

    private fun writeRide(file: File, startUnix: Long, segs: List<Pair<Int, Double>>, ftp: Double, temp: Double, indoor: Boolean, rnd: Random) {
        val startFit = startUnix - FIT_EPOCH_OFFSET
        val enc = FileEncoder(file, Fit.ProtocolVersion.V2_0)
        enc.write(FileIdMesg().apply {
            type = com.garmin.fit.File.ACTIVITY; manufacturer = Manufacturer.DEVELOPMENT; product = 0
            serialNumber = 1L; timeCreated = DateTime(startFit)
        })
        enc.write(UserProfileMesg().apply { weight = 72f })
        val k = 1 - exp(-1 / 60.0)
        var ew = 0.0
        var t = 0
        var dist = 0.0
        for ((dur, frac) in segs) {
            repeat(dur) {
                val p = (ftp * frac + rnd.nextDouble(-12.0, 12.0)).coerceAtLeast(0.0)
                ew += (p - ew) * k
                val tempNow = temp + if (indoor) t / 3600.0 else 3.0 * t / 10800.0
                val hr = 58 + 0.36 * ew + 4.0 * t / 3600.0 + 0.5 * (tempNow - 15) + rnd.nextDouble(-1.5, 1.5)
                val speed = if (indoor) 9.0 else 4.0 + p / 40.0
                dist += speed
                enc.write(RecordMesg().apply {
                    timestamp = DateTime(startFit + t)
                    power = p.toInt()
                    heartRate = hr.toInt().coerceIn(50, 210).toShort()
                    cadence = (85 + rnd.nextInt(10)).toShort()
                    enhancedSpeed = speed.toFloat()
                    distance = dist.toFloat()
                    temperature = tempNow.toInt().toByte()
                })
                t++
            }
        }
        enc.write(SessionMesg().apply {
            sport = Sport.CYCLING
            subSport = if (indoor) SubSport.VIRTUAL_ACTIVITY else SubSport.ROAD
            startTime = DateTime(startFit)
            timestamp = DateTime(startFit + t)
            totalElapsedTime = t.toFloat(); totalTimerTime = t.toFloat(); totalDistance = dist.toFloat()
        })
        enc.close()
    }
}
