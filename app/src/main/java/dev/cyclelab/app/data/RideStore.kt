package dev.cyclelab.app.data

import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.sync.SyncState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class AppSettings(
    val athlete: AthleteSettings = AthleteSettings(),
    val intervalsAthleteId: String = "0",
    val intervalsApiKey: String = "",
    /** Sync automatically in the background (every ~6 h) and when the app opens. */
    val autoSync: Boolean = true,
    /** How far back to download history (ISO date); blank = 5 years. */
    val historyFrom: String = "",
    val sync: SyncState = SyncState(),
) {
    val syncConfigured: Boolean get() = intervalsApiKey.isNotBlank()
    fun historyFromDate(): java.time.LocalDate =
        runCatching { java.time.LocalDate.parse(historyFrom) }.getOrNull() ?: java.time.LocalDate.now().minusYears(5)
}

@Serializable
private data class SummaryFile(val rides: List<RideSummary>)

/**
 * On-device storage: original FIT files (for the per-ride charts) plus one JSON file of
 * parsed ride summaries (everything the trends/insights need, so the app never re-parses
 * hundreds of FIT files on launch).
 */
class RideStore(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true; allowSpecialFloatingPointValues = true; encodeDefaults = true }
    private val summariesFile = File(dir, "summaries.json")
    private val settingsFile = File(dir, "settings.json")
    private val fitDir = File(dir, "fit").apply { mkdirs() }
    private val mutex = Mutex()

    private val _summaries = MutableStateFlow<Map<String, RideSummary>>(emptyMap())
    val summaries: StateFlow<Map<String, RideSummary>> = _summaries.asStateFlow()

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    @Volatile private var loaded = false

    /** Idempotent: the UI and the background sync worker can both call it. */
    suspend fun load() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (loaded) return@withLock
            loaded = true
            if (summariesFile.exists()) {
                runCatching { json.decodeFromString(SummaryFile.serializer(), summariesFile.readText()) }
                    .onSuccess { f -> _summaries.value = f.rides.associateBy { it.id } }
            }
            if (settingsFile.exists()) {
                runCatching { json.decodeFromString(AppSettings.serializer(), settingsFile.readText()) }
                    .onSuccess { _settings.value = it }
            }
        }
    }

    /** Saves new rides (summary + original FIT bytes). Existing ids are replaced. */
    suspend fun addRides(rides: List<Pair<RideSummary, ByteArray>>) = withContext(Dispatchers.IO) {
        if (rides.isEmpty()) return@withContext
        mutex.withLock {
            for ((s, bytes) in rides) File(fitDir, "${s.id}.fit").writeBytes(bytes)
            val updated = _summaries.value + rides.associate { it.first.id to it.first }
            writeAtomically(summariesFile, json.encodeToString(SummaryFile.serializer(), SummaryFile(updated.values.sortedBy { it.startEpochSec })))
            _summaries.value = updated
        }
    }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val s = transform(_settings.value)
            writeAtomically(settingsFile, json.encodeToString(AppSettings.serializer(), s))
            _settings.value = s
        }
    }

    /** Re-parses the stored FIT file for full 1 Hz streams (ride detail charts). */
    suspend fun loadRide(id: String): Ride? = withContext(Dispatchers.IO) {
        val f = File(fitDir, "$id.fit")
        if (!f.exists()) return@withContext null
        (FitParser.parse(f) as? ParseResult.Success)?.ride
    }

    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            fitDir.listFiles()?.forEach { it.delete() }
            summariesFile.delete()
            _summaries.value = emptyMap()
            val keep = _settings.value.copy(sync = SyncState())
            writeAtomically(settingsFile, json.encodeToString(AppSettings.serializer(), keep))
            _settings.value = keep
        }
    }

    private fun writeAtomically(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) { target.delete(); tmp.renameTo(target) }
    }
}
