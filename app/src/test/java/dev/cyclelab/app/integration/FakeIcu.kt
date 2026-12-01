// Copied from core/src/test/kotlin/dev/cyclelab/core/sync/{FakeIntervalsIcu,FakeSeason}.kt (core test
// classes aren't visible to app tests). Changes: package, an [FakeIntervalsIcu.onDownload] hook, no SyncHarness.
package dev.cyclelab.app.integration

import com.garmin.fit.DateTime
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import kotlin.concurrent.thread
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
    private val cache = ConcurrentHashMap<List<Any>, ByteArray>()

    fun activity(start: LocalDateTime, sport: Sport = Sport.CYCLING, gzip: Boolean = false, seconds: Int = 150): ByteArray =
        cache.getOrPut(listOf(start, sport, gzip, seconds)) {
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
    /** Called (on the server thread) before answering each download: (remote id, attempt number). May block. */
    @Volatile var onDownload: ((String, Int) -> Unit)? = null
    /** When true, `newest` is treated as newest-date T00:00 (exclusive of the rest of that day). */
    @Volatile var strictNewestMidnight = false

    /**
     * Minimal HTTP/1.1 server (com.sun.net.httpserver isn't on the Android unit-test compile classpath):
     * one thread per connection, GET only, `Connection: close` after each response.
     */
    private class Exchange(val socket: Socket, val requestURI: URI, val requestHeaders: Map<String, String>)

    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    @Volatile private var closed = false
    private val acceptor = thread(isDaemon = true, name = "fake-icu") {
        while (!closed) {
            val sock = try { server.accept() } catch (_: Exception) { break }
            thread(isDaemon = true) {
                sock.use { s ->
                    val ex = try { readRequest(s) } catch (_: Exception) { null } ?: return@use
                    try { handle(ex) } catch (t: Throwable) { t.printStackTrace(); runCatching { send(ex, Resp(599)) } }
                }
            }
        }
    }
    val url: String get() = "http://127.0.0.1:${server.localPort}"

    private fun readRequest(s: Socket): Exchange? {
        s.tcpNoDelay = true
        val input = s.getInputStream()
        fun line(): String {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0 || c == '\n'.code) break
                if (c != '\r'.code) sb.append(c.toChar())
            }
            return sb.toString()
        }
        val requestLine = line().takeIf { it.isNotBlank() } ?: return null
        val headers = HashMap<String, String>()
        while (true) {
            val h = line()
            if (h.isEmpty()) break
            val i = h.indexOf(':')
            if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
        }
        return Exchange(s, URI(requestLine.split(' ')[1]), headers)
    }

    fun add(a: FakeActivity) = activities.add(a)
    fun byId(id: String) = activities.first { it.id == id }

    private val expectedAuth get() = "Basic " + Base64.getEncoder().encodeToString("API_KEY:$apiKey".toByteArray())

    private fun handle(ex: Exchange) {
        if (ex.requestHeaders["authorization"] != expectedAuth) {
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
                onDownload?.invoke(id, downloadAttempts.size)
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

    private fun send(ex: Exchange, r: Resp) {
        val head = buildString {
            append("HTTP/1.1 ${r.code} X\r\n")
            r.headers.forEach { (k, v) -> append("$k: $v\r\n") }
            append("Content-Length: ${r.body.size}\r\nConnection: close\r\n\r\n")
        }
        val out = ex.socket.getOutputStream()
        out.write(head.toByteArray())
        out.write(r.body)
        out.flush()
    }

    fun resetCounters() { listCalls.clear(); downloadAttempts.clear(); downloadsOk.clear() }

    override fun close() { closed = true; server.close() }
}

/**
 * Runs SyncEngine against a [FakeIntervalsIcu] the way the CLI does: FIT bytes are parsed, rides are
 * de-duplicated by FitParser's ride id, and state is persisted as JSON at every checkpoint and re-read
 * before each run (so every multi-run test also exercises the JSON round trip).
 */

/**
 * ~2.7 years of fabricated intervals.icu activities relative to [today], plus awkward cases:
 * rides exactly on every backfill window boundary (first and last second of the day), on
 * [historyFrom] and the day before it, gzipped and plain FIT, non-cycling types, an e-bike, a "Ride"
 * that is really a run, a corrupt file, a duplicate, Strava-sourced 403/422, a 429 with Retry-After.
 */
class FakeSeason(val today: LocalDate, val historyFrom: LocalDate = today.minusDays(730), chunkDays: Int = 120, initialRecentDays: Int = 30) {
    val activities = ArrayList<FakeActivity>()
    private var next = 1000
    private val types = listOf("Ride", "VirtualRide", "GravelRide")

    fun ride(
        start: LocalDateTime,
        type: String = "Ride",
        gzip: Boolean = next % 2 == 0,
        id: String = "i${next++}",
        sport: Sport = Sport.CYCLING,
        file: Resp = Resp.ok(FakeFit.activity(start, sport, gzip)),
    ): FakeActivity = FakeActivity(id, type, start, file).also { activities += it }

    init {
        // Regular rides every 3 days, back to ~2.7 years ago (some before historyFrom).
        var d = 0L
        while (d <= 1000) {
            ride(today.minusDays(d).atTime(6 + (d % 12).toInt(), (d * 7 % 60).toInt()), type = types[(d / 3 % 3).toInt()])
            d += 3
        }
        // Rides on every window boundary, first and last second of the day.
        val recentFrom = today.minusDays(initialRecentDays.toLong())
        var b = recentFrom
        while (b.isAfter(historyFrom)) {
            ride(b.atTime(0, 0, 30)); ride(b.atTime(23, 59, 10))
            b = b.minusDays(chunkDays.toLong())
        }
        ride(historyFrom.atTime(0, 0, 5)); ride(historyFrom.atTime(23, 59, 59))
        ride(historyFrom.minusDays(1).atTime(23, 59, 59)) // out of range by one second
        ride(today.plusDays(1).atTime(0, 30)) // server time zone ahead of ours
    }

    // ---- special cases -------------------------------------------------------------------------
    val run = FakeActivity("i2001", "Run", today.minusDays(40).atTime(18, 1), Resp.ok(FakeFit.activity(today.minusDays(40).atTime(18, 1), Sport.RUNNING))).also { activities += it }
    val ebike = FakeActivity("i2002", "EBikeRide", today.minusDays(41).atTime(18, 2), Resp.ok(FakeFit.activity(today.minusDays(41).atTime(18, 2)))).also { activities += it }
    val rideThatIsARun = FakeActivity("i2003", "Ride", today.minusDays(200).atTime(18, 3), Resp.ok(FakeFit.activity(today.minusDays(200).atTime(18, 3), Sport.RUNNING, gzip = true))).also { activities += it }
    val corrupt = FakeActivity("i2004", "Ride", today.minusDays(300).atTime(18, 4), Resp.ok("this is not a FIT file at all".repeat(20).toByteArray())).also { activities += it }
    val duplicateOf: FakeActivity = activities.first { it.id == "i1010" }
    val duplicate = FakeActivity("i2005", "Ride", duplicateOf.start,
        Resp.ok(FakeFit.activity(duplicateOf.start, gzip = !(duplicateOf.id.removePrefix("i").toInt() % 2 == 0)))).also { activities += it }
    val strava403 = FakeActivity("i2006", "Ride", today.minusDays(10).atTime(18, 6), Resp.status(403, "Strava activities are not available via the API")).also { activities += it }
    val strava422 = FakeActivity("i2007", "Ride", today.minusDays(500).atTime(18, 7), Resp.status(422, "Strava activity")).also { activities += it }
    val rateLimited = FakeActivity("i2008", "Ride", today.minusDays(5).atTime(18, 8), Resp.ok(FakeFit.activity(today.minusDays(5).atTime(18, 8))),
        ArrayDeque(listOf(Resp.status(429, "slow down", mapOf("Retry-After" to "2"))))).also { activities += it }
    val gravel = FakeActivity("i2010", "GravelRide", today.minusDays(600).atTime(18, 10), Resp.ok(FakeFit.activity(today.minusDays(600).atTime(18, 10), gzip = true))).also { activities += it }
    val mtb = FakeActivity("i2011", "MountainBikeRide", today.minusDays(610).atTime(18, 11), Resp.ok(FakeFit.activity(today.minusDays(610).atTime(18, 11)))).also { activities += it }

    val cyclingTypes = setOf("Ride", "VirtualRide", "GravelRide", "MountainBikeRide")

    fun inRange(a: FakeActivity, from: LocalDate = historyFrom, to: LocalDate = today.plusDays(1)) = !a.date.isBefore(from) && !a.date.isAfter(to)

    /** Remote ids the sync should attempt to download. */
    fun expectedAttempts(from: LocalDate = historyFrom, to: LocalDate = today.plusDays(1)) =
        activities.filter { it.type in cyclingTypes && inRange(it, from, to) }.map { it.id }.toSet()

    /** FitParser ride ids that should end up imported. */
    fun expectedRides(from: LocalDate = historyFrom, to: LocalDate = today.plusDays(1)) =
        activities.filter { it.type in cyclingTypes && inRange(it, from, to) && it.id !in setOf("i2003", "i2004", "i2005", "i2006", "i2007") }
            .map { FakeFit.rideIdFor(it.start) }.toSet()

    fun installOn(server: FakeIntervalsIcu) = activities.forEach(server::add)
}
