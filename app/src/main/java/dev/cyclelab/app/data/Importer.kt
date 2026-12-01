package dev.cyclelab.app.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.sync.ImportOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File

data class ImportResult(val added: Int, val skipped: Int, val failed: Int, val duplicates: Int) {
    fun describe(): String = buildString {
        append("Imported $added ride${if (added == 1) "" else "s"}")
        if (duplicates > 0) append(", $duplicates already imported")
        if (skipped > 0) append(", $skipped non-cycling skipped")
        if (failed > 0) append(", $failed unreadable")
    }
}

/**
 * Imports FIT files, gzipped FIT files and zip archives (including a full Garmin Connect
 * data export) into the [RideStore]. Parsing runs in parallel batches.
 */
class Importer(private val store: RideStore) {
    private class Counter { var added = 0; var skipped = 0; var failed = 0; var duplicates = 0; var seen = 0 }

    suspend fun importUris(resolver: ContentResolver, uris: List<Uri?>, onProgress: (String) -> Unit): ImportResult =
        withContext(Dispatchers.IO) {
            val c = Counter()
            val batch = ArrayList<Pair<String, ByteArray>>()
            for (uri in uris) {
                // One unreadable item (missing file, revoked permission) must not sink the others.
                if (uri == null) { c.failed++; continue }
                try {
                    val name = displayName(resolver, uri) ?: uri.lastPathSegment ?: "file"
                    val raw = resolver.openInputStream(uri)
                    if (raw == null) { c.failed++; continue }
                    BufferedInputStream(raw).use { input ->
                        // Detect zips by content: shared files often arrive without a usable name.
                        if (isZip(input) || name.lowercase().endsWith(".zip")) {
                            // scanZip's callback isn't suspending; we're on an IO thread, so block per batch.
                            FitParser.scanZip(input, name) { n, bytes ->
                                batch += n to bytes
                                if (batch.size >= 16) { runBlocking { processBatch(batch, c) }; batch.clear(); onProgress("Imported ${c.added} rides (${c.seen} files read)…") }
                            }
                        } else {
                            batch += name to input.readBytes()
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    c.failed++
                }
            }
            processBatch(batch, c)
            store.flush()
            ImportResult(c.added, c.skipped, c.failed, c.duplicates)
        }

    suspend fun importFiles(files: List<File>, onProgress: (String) -> Unit): ImportResult = withContext(Dispatchers.IO) {
        val c = Counter()
        files.chunked(16).forEach { chunk ->
            processBatch(chunk.map { it.name to it.readBytes() }, c)
            onProgress("Imported ${c.added} rides…")
        }
        store.flush()
        ImportResult(c.added, c.skipped, c.failed, c.duplicates)
    }

    /** Parses and stores one downloaded file (intervals.icu sync). */
    suspend fun importBytes(name: String, bytes: ByteArray): ImportOutcome {
        val c = Counter()
        processBatch(listOf(name to bytes), c)
        return when {
            c.added > 0 -> ImportOutcome.ADDED
            c.duplicates > 0 -> ImportOutcome.DUPLICATE
            c.skipped > 0 -> ImportOutcome.NOT_CYCLING
            else -> ImportOutcome.UNREADABLE
        }
    }

    private suspend fun processBatch(batch: List<Pair<String, ByteArray>>, c: Counter) = coroutineScope {
        if (batch.isEmpty()) return@coroutineScope
        store.load() // an import can arrive (shared file, cold start) before the UI has loaded the store
        val results = batch.map { (_, bytes) ->
            async(Dispatchers.Default) {
                when (val r = FitParser.parse(bytes)) {
                    is ParseResult.Success ->
                        // Re-importing a ride whose FIT file went missing restores it.
                        if (store.hasRide(r.ride.id)) "dup" to null
                        else "ok" to (RideAnalyzer.summarize(r.ride) to bytes)
                    is ParseResult.Skipped -> "skip" to null
                    is ParseResult.Failed -> "fail" to null
                }
            }
        }.awaitAll()
        c.seen += batch.size
        val toAdd = ArrayList<Pair<RideSummary, ByteArray>>()
        for ((status, payload) in results) when (status) {
            "ok" -> toAdd += payload!!
            "dup" -> c.duplicates++
            "skip" -> c.skipped++
            else -> c.failed++
        }
        val unique = toAdd.distinctBy { it.first.id }
        c.duplicates += toAdd.size - unique.size
        c.added += unique.size
        store.addRides(unique)
    }

    private fun isZip(input: BufferedInputStream): Boolean {
        input.mark(4)
        val head = ByteArray(4)
        var n = 0
        while (n < 4) { val r = input.read(head, n, 4 - n); if (r < 0) break; n += r }
        input.reset()
        return n == 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() && head[2] == 3.toByte() && head[3] == 4.toByte()
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
            if (cur.moveToFirst()) cur.getString(0) else null
        }
    }.getOrNull()
}
