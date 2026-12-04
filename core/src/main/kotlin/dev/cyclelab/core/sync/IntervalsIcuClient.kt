package dev.cyclelab.core.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.util.Base64

/** An activity as listed by a remote service. */
data class RemoteActivity(val id: String, val type: String, val startLocal: String)

/** Anything we can list rides from and download original FIT files from. */
interface ActivitySource {
    /** Cycling activities with a local start date in [oldest, newest] (inclusive). */
    fun listRides(oldest: LocalDate, newest: LocalDate): List<RemoteActivity>
    fun downloadOriginal(id: String): ByteArray
}

class HttpStatusException(val code: Int, message: String) : IOException(message)

/**
 * intervals.icu client.
 *
 * Garmin's own Activity API is only for approved business partners; intervals.icu (free) syncs
 * from Garmin Connect automatically and gives every user a personal API key (Settings ->
 * Developer Settings). Auth is HTTP basic with username "API_KEY"; athlete id "0" means "me".
 * Activities intervals.icu received from Strava can't be downloaded (Strava's API terms).
 */
class IntervalsIcuClient(
    private val athleteId: String,
    apiKey: String,
    private val baseUrl: String = "https://intervals.icu",
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) : ActivitySource, dev.cyclelab.core.wellness.WellnessSource, CalendarTarget {
    private val auth = "Basic " + Base64.getEncoder().encodeToString("API_KEY:$apiKey".toByteArray())
    private val json = Json { ignoreUnknownKeys = true }

    private fun get(path: String): ByteArray = request("GET", path, null)

    private fun request(method: String, path: String, body: String?): ByteArray {
        var attempt = 0
        while (true) {
            val conn = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
            conn.requestMethod = method
            conn.setRequestProperty("Authorization", auth)
            conn.setRequestProperty("Accept", "*/*")
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.encodeToByteArray()) }
            }
            try {
                val code = conn.responseCode
                if (code in 200..299) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    // A dropped connection can look like a short, successful body - don't accept it.
                    val expected = conn.contentLengthLong
                    if (expected >= 0 && bytes.size.toLong() != expected) {
                        throw IOException("Download interrupted (${bytes.size} of $expected bytes)")
                    }
                    return bytes
                }
                // Rate limited or temporarily unavailable: back off and retry a few times.
                if ((code == 429 || code == 502 || code == 503) && attempt < 3) {
                    val wait = conn.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(1, 30) ?: (2L shl attempt)
                    attempt++
                    sleeper(wait * 1000)
                    continue
                }
                val body = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrNull().orEmpty().take(200)
                throw HttpStatusException(
                    code,
                    when (code) {
                        401, 403 -> "intervals.icu rejected the request ($code) - check the API key and athlete id"
                        else -> "intervals.icu returned HTTP $code $body".trim()
                    },
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    override fun listRides(oldest: LocalDate, newest: LocalDate): List<RemoteActivity> {
        val body = get("/api/v1/athlete/$athleteId/activities?oldest=$oldest&newest=$newest").decodeToString()
        // Anything but a JSON array (maintenance page, proxy error) is an error, never "no rides":
        // treating it as empty would let the sync skip that window for good.
        val arr = try {
            json.parseToJsonElement(body)
        } catch (e: Exception) {
            throw IOException("Unexpected response from intervals.icu: ${body.take(80)}")
        } as? JsonArray ?: throw IOException("Unexpected response from intervals.icu: ${body.take(80)}")
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val type = o["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            RemoteActivity(id, type, o["start_date_local"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }.filter { isCycling(it.type) }
    }

    /** Daily wellness (HRV, resting HR, sleep, weight) that intervals.icu imports from Garmin. */
    override fun listWellness(oldestDay: Long, newestDay: Long): List<dev.cyclelab.core.wellness.WellnessDay> {
        val body = get("/api/v1/athlete/$athleteId/wellness?oldest=${dev.cyclelab.core.util.EpochDays.toIso(oldestDay)}&newest=${dev.cyclelab.core.util.EpochDays.toIso(newestDay)}").decodeToString()
        return try { IcuApi.parseWellness(body) } catch (e: IllegalArgumentException) { throw IOException(e.message) }
    }

    override fun listEvents(oldestDay: Long, newestDay: Long): List<CalendarEvent> {
        val body = get("/api/v1/athlete/$athleteId/events?oldest=${dev.cyclelab.core.util.EpochDays.toIso(oldestDay)}&newest=${dev.cyclelab.core.util.EpochDays.toIso(newestDay)}&category=WORKOUT").decodeToString()
        return try { IcuApi.parseEvents(body) } catch (e: IllegalArgumentException) { throw IOException(e.message) }
    }

    override fun deleteEvent(id: String) {
        request("DELETE", "/api/v1/athlete/$athleteId/events/$id", null)
    }

    override fun createEvents(events: List<NewCalendarEvent>) {
        if (events.isNotEmpty()) request("POST", "/api/v1/athlete/$athleteId/events/bulk", IcuApi.eventsJson(events))
    }

    /** Original uploaded file (FIT, usually gzip-compressed - the parser handles both). */
    override fun downloadOriginal(id: String): ByteArray = get("/api/v1/activity/$id/file")

    companion object {
        /** Ride, VirtualRide, GravelRide, MountainBikeRide, TrackRide... but not e-bikes. */
        fun isCycling(type: String) = type.contains("Ride") && !type.contains("EBike", ignoreCase = true) &&
            !type.contains("EMountainBike", ignoreCase = true)
    }
}
