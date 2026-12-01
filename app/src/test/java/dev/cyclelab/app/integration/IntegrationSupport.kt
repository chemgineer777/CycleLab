package dev.cyclelab.app.integration

import android.os.Looper
import dev.cyclelab.app.data.Importer
import dev.cyclelab.app.data.RideStore
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.sample.SampleSeason
import dev.cyclelab.core.sync.IntervalsIcuClient
import dev.cyclelab.core.sync.SyncEngine
import dev.cyclelab.core.sync.SyncOptions
import dev.cyclelab.core.sync.SyncReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.IOException
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.net.URLStreamHandlerFactory
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * SyncWorker builds `IntervalsIcuClient(id, key)` with the hard-coded https://intervals.icu base URL
 * (no injection point), so to run the *real* worker we route that host to a local fake server at the
 * JVM's URL layer. Test-only; the target lives in a system property so it survives Robolectric
 * re-loading this class in a new sandbox (the factory itself can only be installed once per JVM).
 */
object IcuRedirect {
    private const val PROP = "cyclelab.test.icuUrl"

    private class Factory : URLStreamHandlerFactory {
        override fun createURLStreamHandler(protocol: String): URLStreamHandler? = if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(u: URL): URLConnection {
                val target = System.getProperty(PROP)
                if (u.host == "intervals.icu" && target != null) return URL(target.trimEnd('/') + u.file).openConnection()
                throw IOException("network disabled in tests: $u")
            }
        }
    }

    fun install() {
        try { URL.setURLStreamHandlerFactory(Factory()) } catch (_: Error) { /* already installed (earlier sandbox) */ }
    }

    fun to(url: String?) { if (url == null) System.clearProperty(PROP) else System.setProperty(PROP, url) }
}

/**
 * Exactly what SyncWorker.doWork composes (RideStore + Importer + SyncEngine, checkpoints into
 * settings), minus WorkManager and with an injectable base URL / day / budget.
 */
object WorkerWiring {
    suspend fun run(
        store: RideStore,
        baseUrl: String,
        maxPerRun: Int = 250,
        today: LocalDate = LocalDate.now(),
        beforeImport: (String) -> Unit = {},
    ): SyncReport {
        store.load()
        val settings = store.settings.value
        check(settings.syncConfigured)
        val importer = Importer(store)
        return withContext(Dispatchers.IO) {
            val engine = SyncEngine(
                source = IntervalsIcuClient(settings.intervalsAthleteId.ifBlank { "0" }, settings.intervalsApiKey, baseUrl, sleeper = {}),
                import = { id, bytes -> beforeImport(id); runBlocking { importer.importBytes(id, bytes) } },
                today = { today },
                onCheckpoint = { st -> runBlocking { store.updateSettings { it.copy(sync = st) } } },
            )
            engine.run(settings.sync, SyncOptions(historyFrom = settings.historyFromDate(), maxDownloads = maxPerRun))
                // as SyncWorker does: summaries are written in batches; a failed flush is reported, not thrown
                .also { runCatching { store.flush() } }
        }
    }
}

object Disk {
    private val json = Json { ignoreUnknownKeys = true }

    /** Ride ids as written in summaries.json (parsed independently of RideStore). */
    fun summaryIds(dir: File): List<String> {
        val root = json.parseToJsonElement(File(dir, "summaries.json").readText()).jsonObject
        return root["rides"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
    }

    fun settings(dir: File): JsonObject = json.parseToJsonElement(File(dir, "settings.json").readText()).jsonObject

    fun fitIds(dir: File): Set<String> = File(dir, "fit").listFiles().orEmpty().filter { it.name.endsWith(".fit") }.map { it.name.removeSuffix(".fit") }.toSet()
}

object Rides {
    fun summaryFor(bytes: ByteArray): RideSummary = RideAnalyzer.summarize((FitParser.parse(bytes) as ParseResult.Success).ride)

    fun fake(start: LocalDateTime, seconds: Int = 150, gzip: Boolean = false): Pair<RideSummary, ByteArray> =
        FakeFit.activity(start, gzip = gzip, seconds = seconds).let { summaryFor(it) to it }

    /** [n] realistic summaries (full 1-3 h rides from SampleSeason, re-dated so every id is unique). */
    fun realisticSummaries(n: Int): List<RideSummary> {
        val dir = Files.createTempDirectory("sample").toFile()
        try {
            SampleSeason.write(dir, weeks = 12)
            val base = dir.listFiles()!!.sortedBy { it.name }.mapNotNull { (FitParser.parse(it) as? ParseResult.Success)?.ride }
                .map { RideAnalyzer.summarize(it) }
            val t0 = 1_600_000_000L
            return (0 until n).map { i -> base[i % base.size].copy(id = "ride-${t0 + i * 86_400L}", startEpochSec = t0 + i * 86_400L) }
        } finally {
            dir.deleteRecursively()
        }
    }
}

/** Runs the Robolectric main looper until [cond] holds (coroutines on Dispatchers.Main need it). */
fun awaitMain(timeoutMs: Long = 20_000, what: String = "condition", cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (!cond()) {
        shadowOf(Looper.getMainLooper()).idle()
        if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what")
        Thread.sleep(5)
    }
    shadowOf(Looper.getMainLooper()).idle()
}

/** Idles the main looper for [ms] (lets in-flight emissions arrive). */
fun settleMain(ms: Long = 300) {
    val end = System.currentTimeMillis() + ms
    while (System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
}
