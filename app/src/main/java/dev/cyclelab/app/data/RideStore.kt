package dev.cyclelab.app.data

import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.sync.SyncState
import dev.cyclelab.core.coach.PlanSnapshot
import dev.cyclelab.core.wellness.WellnessDay
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
    /** Bumped when rides are deleted or the account changes: a sync started earlier must not save over it. */
    val syncEpoch: Int = 0,
    /** Week plans adopted from the coach (newest last), for "planned vs done". */
    val plans: List<PlanSnapshot> = emptyList(),
) {
    val syncConfigured: Boolean get() = intervalsApiKey.isNotBlank()
    fun historyFromDate(): java.time.LocalDate =
        runCatching { java.time.LocalDate.parse(historyFrom) }.getOrNull() ?: java.time.LocalDate.now().minusYears(5)
}

@Serializable
private data class SummaryFile(val rides: List<RideSummary>)

/**
 * On-device storage.
 *
 * - `fit/<rideId>.fit` - original files: the source of truth.
 * - `summaries.json` - parsed summaries (what trends/insights need), a cache of `fit/`. Writes are
 *   batched; anything missing from it on load (crash before a flush, corruption) is rebuilt from
 *   `fit/`, so the library can't silently vanish.
 * - `settings.json` - settings, sync progress and adopted week plans.
 * - `wellness.json` - daily HRV / resting HR / sleep / weight from intervals.icu (a cache of what
 *   intervals.icu holds: losing it only means downloading it again).
 *
 * Every JSON write is fsynced and mirrored to a `.bak` copy, used if the main file won't parse.
 */
class RideStore(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true; allowSpecialFloatingPointValues = true; encodeDefaults = true }
    private val summariesFile = File(dir, "summaries.json")
    private val settingsFile = File(dir, "settings.json")
    private val wellnessFile = File(dir, "wellness.json")
    private val fitDir = File(dir, "fit").apply { mkdirs() }
    private val mutex = Mutex()

    private val _summaries = MutableStateFlow<Map<String, RideSummary>>(emptyMap())
    val summaries: StateFlow<Map<String, RideSummary>> = _summaries.asStateFlow()

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _wellness = MutableStateFlow<List<WellnessDay>>(emptyList())
    /** Daily wellness, oldest first; empty for anyone who doesn't record it. */
    val wellness: StateFlow<List<WellnessDay>> = _wellness.asStateFlow()

    @Volatile private var loaded = false
    private var unflushed = 0
    private var lastFlushMs = 0L

    /** Idempotent: the UI, imports and the background sync worker can all call it. */
    suspend fun load() = withContext(Dispatchers.IO) { mutex.withLock { ensureLoadedLocked() } }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val fromJson = readJson(summariesFile, SummaryFile.serializer())?.rides.orEmpty().associateBy { it.id }
        // Rebuild anything on disk the JSON doesn't know about (unflushed batch, damaged file).
        val missing = fitDir.listFiles().orEmpty()
            .filter { it.name.endsWith(".fit") && it.name.removeSuffix(".fit") !in fromJson }
        val recovered = missing.mapNotNull { f ->
            (runCatching { FitParser.parse(f) }.getOrNull() as? ParseResult.Success)?.ride
                ?.let { RideAnalyzer.summarize(it) }
                ?.takeIf { it.id == f.name.removeSuffix(".fit") }
        }
        _summaries.value = fromJson + recovered.associateBy { it.id }
        if (recovered.isNotEmpty()) flushLocked()
        lastFlushMs = System.currentTimeMillis()
        readJson(settingsFile, AppSettings.serializer())?.let { _settings.value = it }
        readJson(wellnessFile, ListSerializer(WellnessDay.serializer()))?.let { _wellness.value = it }
    }

    /** Replaces the stored wellness days (the caller merges). */
    suspend fun saveWellness(days: List<WellnessDay>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            if (days != _wellness.value) writeJson(wellnessFile, json.encodeToString(ListSerializer(WellnessDay.serializer()), days))
            _wellness.value = days
        }
    }

    private fun <T> readJson(file: File, ser: kotlinx.serialization.KSerializer<T>): T? {
        for (f in listOf(file, File(dir, file.name + ".bak"))) {
            if (!f.exists()) continue
            runCatching { json.decodeFromString(ser, f.readText()) }.onSuccess { return it }
        }
        return null
    }

    /** Rides analysed by an older version of the app. */
    fun outdatedCount(): Int = _summaries.value.values.count { it.analysisVersion < RideAnalyzer.ANALYSIS_VERSION }

    data class ReanalysisResult(val updated: Int, val removed: Int, val unchanged: Int) {
        fun describe(): String = buildString {
            append("Updated $updated ride${if (updated == 1) "" else "s"} to the latest analysis")
            if (removed > 0) append(" · $removed file${if (removed == 1) "" else "s"} set aside (not a bike ride)")
        }
    }

    /**
     * Re-runs per-ride analysis, from the stored FIT files, for every ride analysed by an older
     * app version - so fixes reach rides imported before them, with nothing to re-upload.
     *
     * Parsing happens outside the lock (imports and sync keep working); results are applied
     * only to rides that still exist and are still outdated. A file the new rules say isn't a bike
     * ride is moved to `fit/excluded/` rather than deleted. A file that can't be read keeps its
     * old summary.
     */
    suspend fun reanalyzeOutdated(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): ReanalysisResult = withContext(Dispatchers.IO) {
        load()
        val outdated = _summaries.value.values.filter { it.analysisVersion < RideAnalyzer.ANALYSIS_VERSION }.map { it.id }
        var updated = 0; var removed = 0; var unchanged = 0; var done = 0
        for (chunk in outdated.chunked(16)) {
            val results = coroutineScope {
                chunk.map { id ->
                    async(Dispatchers.Default) {
                        val f = File(fitDir, "$id.fit")
                        val res = if (f.exists()) runCatching { FitParser.parse(f) }.getOrNull() else null
                        Triple(id, res, (res as? ParseResult.Success)?.ride?.let { RideAnalyzer.summarize(it) })
                    }
                }.awaitAll()
            }
            mutex.withLock {
                var map = _summaries.value
                for ((id, res, fresh) in results) {
                    val cur = map[id] ?: continue // deleted meanwhile
                    if (cur.analysisVersion >= RideAnalyzer.ANALYSIS_VERSION) continue
                    when {
                        fresh != null -> {
                            if (fresh.id != id) { // e.g. a multisport file now starts at its bike leg
                                File(fitDir, "$id.fit").renameTo(File(fitDir, "${fresh.id}.fit"))
                                map = map - id
                            }
                            map = map + (fresh.id to fresh); updated++
                        }
                        res is ParseResult.Skipped -> {
                            val excluded = File(fitDir, "excluded").apply { mkdirs() }
                            File(fitDir, "$id.fit").renameTo(File(excluded, "$id.fit"))
                            map = map - id; removed++
                        }
                        else -> { map = map + (id to cur.copy(analysisVersion = RideAnalyzer.ANALYSIS_VERSION)); unchanged++ }
                    }
                }
                _summaries.value = map
                flushLocked()
            }
            done += chunk.size
            onProgress(done, outdated.size)
        }
        ReanalysisResult(updated, removed, unchanged)
    }

    fun hasRide(id: String): Boolean = id in _summaries.value && File(fitDir, "$id.fit").exists()

    /**
     * Saves new rides (summary + original FIT bytes). Existing ids are replaced. FIT files are
     * written immediately; the summary file is rewritten in batches (call [flush] when done).
     */
    suspend fun addRides(rides: List<Pair<RideSummary, ByteArray>>) = withContext(Dispatchers.IO) {
        if (rides.isEmpty()) return@withContext
        mutex.withLock {
            ensureLoadedLocked()
            for ((s, bytes) in rides) writeDurably(File(fitDir, "${s.id}.fit"), bytes)
            _summaries.value = _summaries.value + rides.associate { it.first.id to it.first }
            unflushed += rides.size
            if (unflushed >= FLUSH_EVERY_RIDES || System.currentTimeMillis() - lastFlushMs > FLUSH_EVERY_MS) flushLocked()
        }
    }

    /** Writes pending summaries to disk. */
    suspend fun flush() = withContext(Dispatchers.IO) { mutex.withLock { if (loaded && unflushed > 0) flushLocked() } }

    private fun flushLocked() {
        writeJson(summariesFile, json.encodeToString(SummaryFile.serializer(), SummaryFile(_summaries.value.values.sortedBy { it.startEpochSec })))
        unflushed = 0
        lastFlushMs = System.currentTimeMillis()
    }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            val s = transform(_settings.value)
            if (s != _settings.value) writeJson(settingsFile, json.encodeToString(AppSettings.serializer(), s))
            _settings.value = s
        }
    }

    /** Re-parses the stored FIT file for full 1 Hz streams (ride detail charts). */
    suspend fun loadRide(id: String): Ride? = withContext(Dispatchers.IO) {
        val f = File(fitDir, "$id.fit")
        if (!f.exists()) return@withContext null
        (FitParser.parse(f) as? ParseResult.Success)?.ride
    }

    /** Deletes every ride and resets sync progress; bumps the sync epoch so a running sync's saves are discarded. */
    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            fitDir.listFiles()?.forEach { it.delete() }
            _summaries.value = emptyMap()
            flushLocked()
            // Per-ride choices (excluded / power ignored) refer to rides that no longer exist, and plans
            // were judged against them. Wellness is re-downloaded with the rides.
            val keep = _settings.value.let {
                it.copy(sync = SyncState(), syncEpoch = it.syncEpoch + 1, plans = emptyList(),
                    athlete = it.athlete.copy(excludedRideIds = emptySet(), powerIgnoredRideIds = emptySet()))
            }
            writeJson(wellnessFile, "[]")
            _wellness.value = emptyList()
            writeJson(settingsFile, json.encodeToString(AppSettings.serializer(), keep))
            _settings.value = keep
        }
    }

    /** Main file plus a `.bak` mirror, each written to a temp file, fsynced, then renamed into place. */
    private fun writeJson(target: File, text: String) {
        val bytes = text.toByteArray()
        writeDurably(File(dir, target.name + ".bak"), bytes)
        writeDurably(target, bytes)
    }

    private fun writeDurably(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        java.io.FileOutputStream(tmp).use { out -> out.write(bytes); out.flush(); out.fd.sync() }
        java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        private const val FLUSH_EVERY_RIDES = 25
        private const val FLUSH_EVERY_MS = 10_000L
    }
}
