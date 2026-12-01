package dev.cyclelab.core.sync

import com.garmin.fit.DateTime
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPOutputStream

/** Fabricates small but real FIT files with Garmin's encoder. */
object FakeFit {
    private const val FIT_EPOCH_OFFSET = 631065600L
    private val cache = ConcurrentHashMap<Triple<LocalDateTime, Sport, Boolean>, ByteArray>()

    fun activity(start: LocalDateTime, sport: Sport = Sport.CYCLING, gzip: Boolean = false, seconds: Int = 150): ByteArray =
        cache.getOrPut(Triple(start, sport, gzip)) {
            val raw = encode(start, sport, seconds)
            if (gzip) gzip(raw) else raw
        }

    fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(bytes) } }.toByteArray()

    /** The id FitParser assigns this ride - used to check what actually got imported. */
    fun rideIdFor(start: LocalDateTime) = "ride-${start.toEpochSecond(ZoneOffset.UTC)}"

    private fun encode(start: LocalDateTime, sport: Sport, seconds: Int): ByteArray {
        val f = File.createTempFile("fake-icu", ".fit")
        try {
            val st = start.toEpochSecond(ZoneOffset.UTC) - FIT_EPOCH_OFFSET
            val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
            enc.write(FileIdMesg().apply {
                type = com.garmin.fit.File.ACTIVITY; manufacturer = Manufacturer.DEVELOPMENT; product = 0
                serialNumber = 1L; timeCreated = DateTime(st)
            })
            for (t in 0 until seconds) enc.write(RecordMesg().apply {
                timestamp = DateTime(st + t); power = 180 + (t % 40); heartRate = 140.toShort(); cadence = 90.toShort()
                enhancedSpeed = 8f; distance = 8f * t
            })
            enc.write(SessionMesg().apply {
                this.sport = sport
                subSport = if (sport == Sport.CYCLING) SubSport.ROAD else SubSport.GENERIC
                startTime = DateTime(st); timestamp = DateTime(st + seconds)
                totalElapsedTime = seconds.toFloat(); totalTimerTime = seconds.toFloat(); totalDistance = 8f * seconds
            })
            enc.close()
            return f.readBytes()
        } finally {
            f.delete()
        }
    }
}

/** One canned HTTP response. */
data class Resp(val code: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap()) {
    companion object {
        fun ok(bytes: ByteArray) = Resp(200, bytes, mapOf("Content-Type" to "application/octet-stream"))
        fun status(code: Int, msg: String = "error $code", headers: Map<String, String> = emptyMap()) =
            Resp(code, """{"status":$code,"error":"$msg"}""".toByteArray(), headers + ("Content-Type" to "application/json"))
    }
}

/** An activity on the fake server. [script] responses are served first (one per download attempt), then [file]. */
class FakeActivity(
    val id: String,
    val type: String,
    val start: LocalDateTime,
    var file: Resp,
    val script: ArrayDeque<Resp> = ArrayDeque(),
) {
    val date: LocalDate get() = start.toLocalDate()
}

/**
 * A fake intervals.icu speaking the two endpoints CycleLab uses. Records every request so tests can
 * assert on exactly what was listed and downloaded.
 */
class FakeIntervalsIcu(val apiKey: String = "good-key", val athleteId: String = "0") : AutoCloseable {
    val activities = Collections.synchronizedList(ArrayList<FakeActivity>())

    /** Listing windows requested, in order. */
    val listCalls = Collections.synchronizedList(ArrayList<Pair<LocalDate, LocalDate>>())
    /** Every download attempt (any response). */
    val downloadAttempts = Collections.synchronizedList(ArrayList<String>())
    /** Downloads answered with 200. */
    val downloadsOk = Collections.synchronizedList(ArrayList<String>())
    var authFailures = 0

    /** Return non-null to override the listing response (e.g. a captive portal page). */
    @Volatile var listOverride: ((LocalDate, LocalDate) -> Resp?)? = null
    /** When true, `newest` is treated as newest-date T00:00 (exclusive of the rest of that day). */
    @Volatile var strictNewestMidnight = false

    init { System.setProperty("sun.net.httpserver.nodelay", "true") } // avoid 40 ms Nagle/delayed-ACK stalls

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex -> try { handle(ex) } catch (t: Throwable) { t.printStackTrace(); runCatching { send(ex, Resp(599)) } } finally { ex.close() } }
        start()
    }
    val url: String get() = "http://127.0.0.1:${server.address.port}"

    fun add(a: FakeActivity) = activities.add(a)
    fun byId(id: String) = activities.first { it.id == id }

    private val expectedAuth get() = "Basic " + Base64.getEncoder().encodeToString("API_KEY:$apiKey".toByteArray())

    private fun handle(ex: HttpExchange) {
        if (ex.requestHeaders.getFirst("Authorization") != expectedAuth) {
            authFailures++
            send(ex, Resp.status(401, "Unauthorized", mapOf("WWW-Authenticate" to "Basic realm=\"intervals.icu\"")))
            return
        }
        val path = ex.requestURI.path
        val listPath = "/api/v1/athlete/$athleteId/activities"
        val fileRe = Regex("^/api/v1/activity/([^/]+)/file$")
        when {
            path == listPath -> {
                val q = ex.requestURI.query.orEmpty().split('&').mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
                val oldest = LocalDate.parse(q.getValue("oldest"))
                val newest = LocalDate.parse(q.getValue("newest"))
                listCalls += oldest to newest
                listOverride?.invoke(oldest, newest)?.let { send(ex, it); return }
                val hi = if (strictNewestMidnight) newest.atStartOfDay() else newest.atTime(LocalTime.MAX)
                val rows = synchronized(activities) {
                    activities.filter { !it.start.isBefore(oldest.atStartOfDay()) && !it.start.isAfter(hi) }
                        .sortedByDescending { it.start }
                }
                val body = buildJsonArray {
                    rows.forEach { a -> add(buildJsonObject { put("id", a.id); put("type", a.type); put("start_date_local", a.start.toString()); put("name", "Activity ${a.id}") }) }
                }
                send(ex, Resp(200, Json.encodeToString(kotlinx.serialization.json.JsonArray.serializer(), body).toByteArray(), mapOf("Content-Type" to "application/json")))
            }
            fileRe.matches(path) -> {
                val id = fileRe.find(path)!!.groupValues[1]
                downloadAttempts += id
                val a = synchronized(activities) { activities.firstOrNull { it.id == id } }
                val r = when {
                    a == null -> Resp.status(404, "not found")
                    a.script.isNotEmpty() -> a.script.removeFirst()
                    else -> a.file
                }
                if (r.code == 200) downloadsOk += id
                send(ex, r)
            }
            else -> send(ex, Resp.status(404, "no route"))
        }
    }

    private fun send(ex: HttpExchange, r: Resp) {
        r.headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
        ex.sendResponseHeaders(r.code, if (r.body.isEmpty()) -1 else r.body.size.toLong())
        if (r.body.isNotEmpty()) ex.responseBody.use { it.write(r.body) }
    }

    fun resetCounters() { listCalls.clear(); downloadAttempts.clear(); downloadsOk.clear() }

    override fun close() = server.stop(0)
}

/**
 * Runs SyncEngine against a [FakeIntervalsIcu] the way the CLI does: FIT bytes are parsed, rides are
 * de-duplicated by FitParser's ride id, and state is persisted as JSON at every checkpoint and re-read
 * before each run (so every multi-run test also exercises the JSON round trip).
 */
class SyncHarness(val server: FakeIntervalsIcu, var today: LocalDate, apiKey: String = server.apiKey) {
    val sleeps = Collections.synchronizedList(ArrayList<Long>())
    var client = IntervalsIcuClient(server.athleteId, apiKey, server.url, sleeper = { sleeps += it })
    /** FitParser ride id -> remote id that added it. */
    val rides = LinkedHashMap<String, String>()
    val outcomes = LinkedHashMap<String, ImportOutcome>()
    var stateJson: String = json.encodeToString(SyncState.serializer(), SyncState())
    var checkpoints = 0
    val reports = ArrayList<SyncReport>()

    val state: SyncState get() = json.decodeFromString(SyncState.serializer(), stateJson)

    fun run(opts: SyncOptions): SyncReport {
        val engine = SyncEngine(
            source = client,
            import = { id, bytes ->
                val outcome = when (val r = FitParser.parse(bytes)) {
                    is ParseResult.Success -> if (r.ride.id in rides) ImportOutcome.DUPLICATE else { rides[r.ride.id] = id; ImportOutcome.ADDED }
                    is ParseResult.Skipped -> ImportOutcome.NOT_CYCLING
                    is ParseResult.Failed -> ImportOutcome.UNREADABLE
                }
                outcomes[id] = outcome
                outcome
            },
            today = { today },
            nowEpochSec = { today.toEpochDay() * 86400 },
            onCheckpoint = { st -> checkpoints++; stateJson = json.encodeToString(SyncState.serializer(), st) },
        )
        return engine.run(state, opts).also { reports += it }
    }

    companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
