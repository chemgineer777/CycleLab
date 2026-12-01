package dev.cyclelab.app.data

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

/**
 * Optional automatic sync via intervals.icu.
 *
 * Why: Garmin's own Activity API is only available to approved business partners, but
 * intervals.icu (free) can sync from Garmin Connect automatically and exposes a personal
 * API key. We list your rides there and download each one's original FIT file.
 *
 * Get the key and athlete id at intervals.icu -> Settings -> Developer Settings.
 * Note: activities intervals.icu received from Strava are not downloadable (Strava's terms);
 * connect Garmin Connect directly in intervals.icu.
 */
class IntervalsIcuClient(private val athleteId: String, apiKey: String) {
    data class Activity(val id: String, val type: String, val startLocal: String)

    private val auth = "Basic " + Base64.getEncoder().encodeToString("API_KEY:$apiKey".toByteArray())
    private val json = Json { ignoreUnknownKeys = true }

    private fun get(path: String): ByteArray {
        val conn = URL("https://intervals.icu$path").openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", auth)
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val msg = conn.errorStream?.bufferedReader()?.readText()?.take(200).orEmpty()
                throw IOException(if (code == 401 || code == 403) "intervals.icu rejected the API key ($code)" else "HTTP $code $msg")
            }
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    /** Cycling activities between the two dates (inclusive). */
    fun listRides(oldest: LocalDate, newest: LocalDate): List<Activity> {
        val body = get("/api/v1/athlete/$athleteId/activities?oldest=$oldest&newest=$newest").decodeToString()
        val arr = json.parseToJsonElement(body) as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val type = o["type"]?.jsonPrimitive?.contentOrNull ?: ""
            Activity(id, type, o["start_date_local"]?.jsonPrimitive?.contentOrNull ?: "")
        }.filter { it.type.contains("Ride") && !it.type.contains("EBike", ignoreCase = true) }
    }

    /** Original uploaded file (FIT, possibly gzip-compressed - the parser handles both). */
    fun downloadOriginal(activityId: String): ByteArray = get("/api/v1/activity/$activityId/file")
}
