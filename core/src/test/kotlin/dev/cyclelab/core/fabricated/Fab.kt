package dev.cyclelab.core.fabricated

import com.garmin.fit.DateTime
import com.garmin.fit.Fit
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import com.garmin.fit.SportMesg
import com.garmin.fit.SubSport
import com.garmin.fit.UserProfileMesg
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.model.DeviceReportedProfile
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideStreams
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.time.Instant
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.test.assertTrue

/** Fabrication helpers: FIT files written with Garmin's encoder, and in-memory rides with known physiology. */
object Fab {
    const val FIT_EPOCH_OFFSET = 631065600L

    /** One FIT record; [t] is seconds from the ride start. Null fields are left out of the record. */
    data class R(
        val t: Long,
        val power: Int? = null,
        val hr: Int? = null,
        val cad: Int? = null,
        val speed: Float? = null,
        val temp: Int? = null,
    )

    fun writeFit(
        records: List<R>,
        start: Instant,
        sport: Sport = Sport.CYCLING,
        subSport: SubSport = SubSport.ROAD,
        withSession: Boolean = true,
        sportMesg: Sport? = null,
        weightKg: Float? = 72f,
    ): ByteArray {
        val f = Files.createTempFile("fab", ".fit").toFile()
        val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
        val startFit = start.epochSecond - FIT_EPOCH_OFFSET
        enc.write(FileIdMesg().apply {
            type = com.garmin.fit.File.ACTIVITY
            manufacturer = Manufacturer.GARMIN
            product = 1
            serialNumber = 4242L
            timeCreated = DateTime(startFit)
        })
        sportMesg?.let { s -> enc.write(SportMesg().apply { this.sport = s }) }
        weightKg?.let { w -> enc.write(UserProfileMesg().apply { weight = w }) }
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
        if (withSession) {
            val last = records.maxOfOrNull { it.t } ?: 0L
            enc.write(SessionMesg().apply {
                this.sport = sport
                this.subSport = subSport
                startTime = DateTime(startFit)
                timestamp = DateTime(startFit + last)
                totalElapsedTime = last.toFloat()
                totalTimerTime = last.toFloat()
                totalDistance = (last * 8.0).toFloat()
            })
        }
        enc.close()
        return f.readBytes().also { f.delete() }
    }

    /** Build a 1 Hz power profile from (seconds, watts) segments. */
    fun profile(vararg segs: Pair<Int, Int>): IntArray = segs.flatMap { (d, w) -> List(d) { w } }.toIntArray()

    /** HR = base + bpw * P_smoothed(60 s) + drift * hours + heat * (T - 15) + uniform noise. */
    fun physioHr(
        power: IntArray,
        elapsed: IntArray = IntArray(power.size) { it },
        temp: DoubleArray? = null,
        base: Double = 60.0,
        bpw: Double = 0.38,
        drift: Double = 4.0,
        heat: Double = 0.0,
        noise: Double = 1.0,
        rnd: Random = Random(1),
    ): IntArray {
        val k = 1 - exp(-1 / 60.0)
        var ew = power[0].toDouble()
        return IntArray(power.size) { i ->
            ew += (power[i] - ew) * k
            val t = temp?.get(i) ?: 15.0
            (base + bpw * ew + drift * elapsed[i] / 3600.0 + heat * (t - 15.0) + rnd.nextDouble(-noise, noise))
                .roundToInt().coerceIn(40, 220)
        }
    }

    fun ride(
        start: Instant,
        power: IntArray?,
        hr: IntArray?,
        temp: DoubleArray? = null,
        elapsed: IntArray? = null,
        indoor: Boolean = false,
        weightKg: Double? = 72.0,
    ): Ride {
        val n = power?.size ?: hr!!.size
        val el = elapsed ?: IntArray(n) { it }
        val cad = power?.let { p -> IntArray(n) { if (p[it] > 0) 90 else 0 } } ?: IntArray(n) { 85 }
        return Ride(
            id = "ride-${start.epochSecond}",
            startTime = start,
            sport = "CYCLING", subSport = if (indoor) "INDOOR_CYCLING" else "ROAD", indoor = indoor,
            streams = RideStreams(el, power, hr, cad, FloatArray(n) { 8f }, FloatArray(n) { 100f },
                temp?.let { t -> FloatArray(n) { t[it].toFloat() } }),
            totalDistanceM = n * 8.0, totalAscentM = 0.0, totalElapsedSec = el.last(),
            device = DeviceReportedProfile(weightKg = weightKg),
        )
    }

    /** Coggan NP written from scratch (explicit window loop, no prefix sums). */
    fun referenceNp(p: IntArray): Double {
        var acc = 0.0
        var cnt = 0
        for (i in 29 until p.size) {
            var s = 0.0
            for (j in i - 29..i) s += p[j]
            acc += (s / 30.0).pow(4)
            cnt++
        }
        return (acc / cnt).pow(0.25)
    }

    // ---- NaN / Infinity detection -------------------------------------------------------------

    val json = Json { allowSpecialFloatingPointValues = true; encodeDefaults = true }

    /** JSON paths whose value is NaN or +/-Infinity. */
    fun specialFloatPaths(e: JsonElement, path: String = "$", out: MutableList<String> = ArrayList()): List<String> {
        when (e) {
            is JsonObject -> e.forEach { (k, v) -> specialFloatPaths(v, "$path.$k", out) }
            is JsonArray -> e.forEachIndexed { i, v -> specialFloatPaths(v, "$path[$i]", out) }
            is JsonPrimitive -> if (!e.isString && e.content in setOf("NaN", "Infinity", "-Infinity")) out += "$path=${e.content}"
        }
        return out
    }

    fun reportSpecialFloats(r: FitnessReport): List<String> =
        specialFloatPaths(json.parseToJsonElement(json.encodeToString(FitnessReport.serializer(), r)))

    fun assertNoSpecialFloats(r: FitnessReport, label: String) {
        val bad = reportSpecialFloats(r)
        assertTrue(bad.isEmpty(), "$label: ${bad.size} NaN/Infinity values in the serialized report, e.g. ${bad.take(6)}")
    }
}
