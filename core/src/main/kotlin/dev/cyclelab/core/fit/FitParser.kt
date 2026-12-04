package dev.cyclelab.core.fit

import com.garmin.fit.ActivityMesg
import com.garmin.fit.AntplusDeviceType
import com.garmin.fit.BleDeviceType
import com.garmin.fit.Decode
import com.garmin.fit.DeviceInfoMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.SourceType
import com.garmin.fit.FileIdMesg
import com.garmin.fit.FitRuntimeException
import com.garmin.fit.MaxMetDataMesg
import com.garmin.fit.MesgBroadcaster
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.SportMesg
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import com.garmin.fit.UserProfileMesg
import com.garmin.fit.ZonesTargetMesg
import dev.cyclelab.core.model.DeviceReportedProfile
import dev.cyclelab.core.model.PowerSource
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideStreams
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.time.Instant
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

sealed interface ParseResult {
    data class Success(val ride: Ride) : ParseResult
    /** Valid FIT, but not a cycling activity (run, monitoring file, settings file...). */
    data class Skipped(val reason: String) : ParseResult
    data class Failed(val reason: String) : ParseResult
}

/**
 * Decodes Garmin FIT activity files using Garmin's official FIT SDK.
 */
object FitParser {
    /** Gaps between records up to this long are filled (smart recording); longer gaps are pauses. */
    const val MAX_FILL_GAP_SEC = 10

    /** A sensor silent for longer than this (while records continue) is treated as dropped out. */
    private const val DROPOUT_SEC = 5

    /** FIT epoch (1989-12-31T00:00:00Z) offset from the Unix epoch, in seconds. */
    private const val FIT_EPOCH_OFFSET = 631065600L

    private val CYCLING_SPORTS = setOf(Sport.CYCLING)
    private val INDOOR_SUBSPORTS = setOf(SubSport.INDOOR_CYCLING, SubSport.VIRTUAL_ACTIVITY, SubSport.SPIN)

    fun parse(file: File): ParseResult = file.inputStream().use { parse(it.readBytes()) }

    /** Accepts raw FIT bytes, or gzip-compressed FIT (".fit.gz", as some services serve). */
    fun parse(bytes: ByteArray): ParseResult {
        return try {
            val raw = if (bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            } else bytes
            decode(raw)
        } catch (e: Exception) {
            ParseResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private class Rec(
        val t: Long, val power: Int?, val hr: Int?, val cad: Int?,
        val speed: Float?, val alt: Float?, val temp: Float?,
    )

    private fun decode(bytes: ByteArray): ParseResult {
        // isFileFit() consumes decoder state, so check with a throwaway instance.
        if (!Decode().isFileFit(ByteArrayInputStream(bytes))) return ParseResult.Failed("Not a FIT file")
        val decode = Decode()

        val records = ArrayList<Rec>(8192)
        var profileWeight: Double? = null
        var zonesFtp: Int? = null
        var zonesMaxHr: Int? = null
        var zonesLthr: Int? = null
        var vo2: Double? = null
        var sportMesgSport: Sport? = null
        val sessions = ArrayList<SessionMesg>()
        var fileType: com.garmin.fit.File? = null
        var utcOffset: Int? = null
        var powerMeter: PowerSource? = null
        var trainer: PowerSource? = null

        val b = MesgBroadcaster(decode)
        b.addListener { m: RecordMesg ->
            val ts = m.timestamp?.timestamp ?: return@addListener
            records += Rec(
                t = ts,
                power = m.power,
                hr = m.heartRate?.toInt(),
                cad = m.cadence?.toInt(),
                speed = m.enhancedSpeed ?: m.speed,
                alt = m.enhancedAltitude ?: m.altitude,
                temp = m.temperature?.toFloat(),
            )
        }
        b.addListener { m: SessionMesg -> sessions += m }
        b.addListener { m: DeviceInfoMesg ->
            // Which sensor measured power: a power meter, or (indoors) a smart trainer. The first
            // one with an identity wins; device_info messages repeat through the ride.
            // Explicitly nullable: the SDK's boxed getters return null when a field is absent, and
            // comparing the platform type directly would unbox it and throw.
            val antplus: Short? = m.antplusDeviceType
            val antGeneric: Short? = m.antDeviceType
            val ble: Short? = m.bleDeviceType
            val ant: Short? = antplus ?: antGeneric?.takeIf { m.sourceType == SourceType.ANTPLUS }
            val isMeter = ant == AntplusDeviceType.BIKE_POWER || ble == BleDeviceType.BIKE_POWER
            val isTrainer = ant == AntplusDeviceType.FITNESS_EQUIPMENT
            if (isMeter && powerMeter == null) powerMeter = powerSource(m)
            if (isTrainer && trainer == null) trainer = powerSource(m)
        }
        b.addListener { m: FileIdMesg -> if (fileType == null) fileType = m.type }
        b.addListener { m: ActivityMesg ->
            // Garmin writes the device's local time here; the difference is the ride's UTC offset.
            val local = m.localTimestamp; val utc = m.timestamp?.timestamp
            if (local != null && utc != null && kotlin.math.abs(local - utc) <= 14 * 3600) utcOffset = (local - utc).toInt()
        }
        b.addListener { m: SportMesg -> if (sportMesgSport == null) sportMesgSport = m.sport }
        b.addListener { m: UserProfileMesg -> m.weight?.let { if (it in 30f..200f) profileWeight = it.toDouble() } }
        b.addListener { m: ZonesTargetMesg ->
            zonesFtp = m.functionalThresholdPower ?: zonesFtp
            zonesMaxHr = m.maxHeartRate?.toInt() ?: zonesMaxHr
            zonesLthr = m.thresholdHeartRate?.toInt() ?: zonesLthr
        }
        b.addListener { m: MaxMetDataMesg ->
            val v = m.vo2Max?.toDouble()
            if (v != null && v in 20.0..95.0 && (m.sport == null || m.sport == Sport.CYCLING)) vo2 = v
        }

        try {
            decode.read(BufferedInputStream(ByteArrayInputStream(bytes)), b, b)
        } catch (e: FitRuntimeException) {
            // A file that simply ends early (battery died, interrupted save) keeps what decoded. A
            // full-length file that fails is damaged in the middle: its data can't be trusted, and a
            // partial copy must not stand in for a good upload of the same ride.
            if (records.isEmpty()) return ParseResult.Failed("Corrupt FIT file: ${e.message}")
            if (isFullLength(bytes)) return ParseResult.Failed("Damaged FIT file (checksum/decode error): ${e.message}")
        }
        if (isFullLength(bytes) && !runCatching { Decode().checkFileIntegrity(ByteArrayInputStream(bytes)) }.getOrDefault(false)) {
            return ParseResult.Failed("Damaged FIT file (checksum mismatch)")
        }

        fileType?.let { if (it != com.garmin.fit.File.ACTIVITY) return ParseResult.Skipped("Not an activity file (${it.name.lowercase()})") }

        // Multisport files (triathlon, brick) hold one session per leg: keep only the cycling legs.
        val cyclingSessions = sessions.filter { it.sport in CYCLING_SPORTS }
        if (sessions.isNotEmpty() && cyclingSessions.isEmpty()) return ParseResult.Skipped("Sport is ${sessions.first().sport}")
        if (cyclingSessions.isNotEmpty() && cyclingSessions.size < sessions.size) {
            val ranges = cyclingSessions.mapNotNull { cs ->
                val st = cs.startTime?.timestamp ?: return@mapNotNull null
                st..(cs.timestamp?.timestamp ?: (st + (cs.totalElapsedTime ?: 0f).toLong()))
            }
            records.retainAll { r -> ranges.any { r.t in it } }
        }
        val s = cyclingSessions.firstOrNull() ?: sessions.firstOrNull()
        // Session is authoritative; files without one (crashed recording) may still carry a Sport message.
        val sport = s?.sport ?: sportMesgSport
        if (sport != null && sport !in CYCLING_SPORTS) return ParseResult.Skipped("Sport is $sport")
        // Real length is checked after resampling: smart recording can mean few records for a long ride.
        if (records.size < 10) return ParseResult.Skipped("Too few data records (${records.size})")

        records.sortBy { it.t }
        val streams = resample(records)
        if (streams.size < 60) return ParseResult.Skipped("Ride shorter than a minute")

        val startFit = s?.startTime?.timestamp ?: records.first().t
        val start = Instant.ofEpochSecond(startFit + FIT_EPOCH_OFFSET)
        val subSport = s?.subSport
        return ParseResult.Success(
            Ride(
                id = "ride-${start.epochSecond}",
                startTime = start,
                sport = (sport ?: Sport.CYCLING).name,
                subSport = (subSport ?: SubSport.GENERIC).name,
                indoor = subSport in INDOOR_SUBSPORTS,
                streams = streams,
                totalDistanceM = cyclingSessions.mapNotNull { it.totalDistance?.toDouble() }.takeIf { it.isNotEmpty() }?.sum() ?: s?.totalDistance?.toDouble(),
                totalAscentM = cyclingSessions.mapNotNull { it.totalAscent?.toDouble() }.takeIf { it.isNotEmpty() }?.sum() ?: s?.totalAscent?.toDouble(),
                utcOffsetSec = utcOffset,
                powerSource = powerMeter ?: trainer,
                totalElapsedSec = (records.last().t - records.first().t).toInt(),
                device = DeviceReportedProfile(
                    weightKg = profileWeight,
                    ftp = zonesFtp ?: s?.thresholdPower,
                    maxHr = zonesMaxHr,
                    thresholdHr = zonesLthr,
                    vo2Max = vo2,
                ),
            )
        )
    }

    /** A sensor's identity: manufacturer plus serial (or ANT+ device number when there's no serial). */
    private fun powerSource(m: DeviceInfoMesg): PowerSource? {
        val makerCode: Int? = m.manufacturer
        val maker = makerCode?.let { Manufacturer.getStringFromValue(it) }?.takeIf { it.isNotBlank() }
            ?.lowercase()?.split('_')?.joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
        val serialNo: Long? = m.serialNumber
        val antNumber: Int? = m.antDeviceNumber
        val serial = serialNo?.takeIf { it > 0 }?.toString()
        val antNo = antNumber?.takeIf { it > 0 }?.toString()
        val key = serial ?: antNo ?: return null
        val name = listOfNotNull(maker ?: "Power meter", m.productName?.takeIf { it.isNotBlank() }).joinToString(" ")
        return PowerSource(id = "${maker ?: makerCode ?: "?"}:$key", name = "$name ($key)")
    }

    /** True when the file is as long as its header says (so a decode error isn't just truncation). */
    private fun isFullLength(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val headerSize = bytes[0].toInt() and 0xff
        val dataSize = (bytes[4].toLong() and 0xff) or ((bytes[5].toLong() and 0xff) shl 8) or
            ((bytes[6].toLong() and 0xff) shl 16) or ((bytes[7].toLong() and 0xff) shl 24)
        return bytes.size >= headerSize + dataSize + 2
    }

    /** Resample to 1 Hz: hold values across short gaps (smart recording), drop long gaps (pauses). */
    private fun resample(recs: List<Rec>): RideStreams {
        val t0 = recs.first().t
        val n = run {
            var c = 1
            for (i in 1 until recs.size) {
                val gap = (recs[i].t - recs[i - 1].t).toInt()
                c += if (gap in 1..MAX_FILL_GAP_SEC) gap else if (gap <= 0) 0 else 1
            }
            c
        }
        val elapsed = IntArray(n)
        val power = IntArray(n); val hr = IntArray(n); val cad = IntArray(n)
        val speed = FloatArray(n) { Float.NaN }; val alt = FloatArray(n) { Float.NaN }; val temp = FloatArray(n) { Float.NaN }
        var anyP = false; var anyHr = false; var anyCad = false; var anySpd = false; var anyAlt = false; var anyTemp = false

        // Carry last-seen values across brief omissions, but a sensor that stops reporting (power
        // meter / strap dropout: records keep coming without the field) reads as no data, not as
        // its last value - otherwise a sprint right before a dropout would be held for minutes.
        var lp = 0; var lh = 0; var lc = 0; var ls = Float.NaN; var la = Float.NaN; var lt = Float.NaN
        var lastPowerT = Long.MIN_VALUE / 2; var lastHrT = Long.MIN_VALUE / 2; var lastCadT = Long.MIN_VALUE / 2
        var idx = 0
        fun emit(r: Rec, elapsedOff: Int) {
            elapsed[idx] = elapsedOff
            power[idx] = lp; hr[idx] = lh; cad[idx] = lc; speed[idx] = ls; alt[idx] = la; temp[idx] = lt
            idx++
        }
        for (i in recs.indices) {
            val r = recs[i]
            if (i > 0) {
                val gap = (r.t - recs[i - 1].t).toInt()
                if (gap <= 0) {
                    // duplicate timestamp: update the last sample in place
                    idx--
                } else if (gap in 2..MAX_FILL_GAP_SEC) {
                    // fill the missing seconds holding the previous values
                    for (k in 1 until gap) emit(r, (recs[i - 1].t - t0).toInt() + k)
                }
                // gap > MAX_FILL_GAP_SEC: pause - emit nothing for the gap
            }
            r.power?.let { if (it in 0..2500) { lp = it; lastPowerT = r.t; if (it > 0) anyP = true } }
            r.hr?.let { if (it in 30..230) { lh = it; lastHrT = r.t; anyHr = true } }
            r.cad?.let { if (it in 0..220) { lc = it; lastCadT = r.t; if (it > 0) anyCad = true } }
            if (r.t - lastPowerT > DROPOUT_SEC) lp = 0
            if (r.t - lastHrT > DROPOUT_SEC * 2) lh = 0
            if (r.t - lastCadT > DROPOUT_SEC) lc = 0
            r.speed?.let { if (it in 0f..40f) { ls = it; anySpd = true } }
            r.alt?.let { if (it in -500f..9000f) { la = it; anyAlt = true } }
            r.temp?.let { if (it in -40f..60f) { lt = it; anyTemp = true } }
            emit(r, (r.t - t0).toInt())
        }
        val size = idx
        return RideStreams(
            elapsedSec = elapsed.copyOf(size),
            power = if (anyP) power.copyOf(size) else null,
            heartRate = if (anyHr) hr.copyOf(size) else null,
            cadence = if (anyCad) cad.copyOf(size) else null,
            speed = if (anySpd) speed.copyOf(size) else null,
            altitude = if (anyAlt) alt.copyOf(size) else null,
            temperature = if (anyTemp) temp.copyOf(size) else null,
        )
    }

    /**
     * Walks a Garmin Connect bulk export (or any folder / zip) and yields every FIT payload found,
     * including FIT files nested inside zip archives (the export wraps uploads in zips).
     */
    fun findFitPayloads(root: File, onPayload: (name: String, bytes: ByteArray) -> Unit) {
        root.walkTopDown().filter { it.isFile }.forEach { f ->
            val name = f.name.lowercase()
            when {
                name.endsWith(".fit") || name.endsWith(".fit.gz") -> onPayload(f.path, f.readBytes())
                name.endsWith(".zip") -> f.inputStream().use { scanZip(it, f.path, onPayload) }
            }
        }
    }

    fun scanZip(input: InputStream, label: String, onPayload: (name: String, bytes: ByteArray) -> Unit) {
        val zip = ZipInputStream(BufferedInputStream(input))
        while (true) {
            val e = zip.nextEntry ?: break
            if (e.isDirectory) continue
            val name = e.name.lowercase()
            when {
                name.endsWith(".fit") || name.endsWith(".fit.gz") -> onPayload("$label!${e.name}", zip.readBytes())
                // Stream nested zips instead of buffering them: Garmin export parts can be hundreds of MB.
                name.endsWith(".zip") -> scanZip(object : java.io.FilterInputStream(zip) { override fun close() {} }, "$label!${e.name}", onPayload)
            }
        }
    }
}
