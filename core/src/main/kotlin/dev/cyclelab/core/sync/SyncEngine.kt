package dev.cyclelab.core.sync

import kotlinx.serialization.Serializable
import java.io.IOException
import java.time.LocalDate

/** Persisted sync progress. */
@Serializable
data class SyncState(
    /** Remote ids already processed (imported, duplicate, not cycling, or unparseable). */
    val processedIds: Set<String> = emptySet(),
    /** Remote ids that can never be downloaded (e.g. Strava-sourced on intervals.icu). */
    val unavailableIds: Set<String> = emptySet(),
    /** Day (epoch day) the last complete "recent" sync ran. */
    val lastRecentSyncDay: Long? = null,
    /** History has been fully listed and downloaded back to this day (epoch day, inclusive). */
    val backfilledToDay: Long? = null,
    val lastRunEpochSec: Long? = null,
    val lastError: String? = null,
) {
    fun historyComplete(historyFrom: LocalDate) = backfilledToDay != null && backfilledToDay <= historyFrom.toEpochDay()
}

enum class ImportOutcome { ADDED, DUPLICATE, NOT_CYCLING, UNREADABLE }

data class SyncOptions(
    /** Oldest date to backfill to. */
    val historyFrom: LocalDate,
    /** On the very first sync, how far back the "recent" pass reaches. */
    val initialRecentDays: Int = 30,
    /** Re-check this many days before the last sync, to catch late uploads/edits. */
    val overlapDays: Int = 3,
    /** Backfill window per listing request. */
    val chunkDays: Int = 120,
    /** Stop after this many downloads (background workers have time limits); resume next run. */
    val maxDownloads: Int = Int.MAX_VALUE,
)

data class SyncReport(
    val state: SyncState,
    val listed: Int,
    val downloaded: Int,
    val added: Int,
    val duplicates: Int,
    val notCycling: Int,
    val unreadable: Int,
    val unavailable: Int,
    val transientFailures: Int,
    /** True when the run stopped because of [SyncOptions.maxDownloads] or repeated errors - more to do. */
    val incomplete: Boolean,
    val historyComplete: Boolean,
) {
    fun describe(): String = buildString {
        append(if (added == 0) "No new rides" else "$added new ride${if (added == 1) "" else "s"}")
        if (duplicates > 0) append(", $duplicates already had")
        if (unavailable > 0) append(", $unavailable not downloadable")
        if (unreadable > 0) append(", $unreadable unreadable")
        if (transientFailures > 0) append(", $transientFailures failed (will retry)")
        if (!historyComplete) append(if (incomplete) " · history still downloading" else " · history pending")
    }
}

/**
 * Two-phase sync:
 *  1. **Recent** - everything since the last sync (minus a small overlap), so new rides show up fast.
 *  2. **History backfill** - walks backwards in [SyncOptions.chunkDays] windows to
 *     [SyncOptions.historyFrom], checkpointing after each window so an interrupted backfill resumes
 *     where it left off. Once complete, later runs only do phase 1.
 *
 * [import] stores a downloaded file; [onCheckpoint] persists state (called often - make it cheap).
 */
class SyncEngine(
    private val source: ActivitySource,
    private val import: (id: String, bytes: ByteArray) -> ImportOutcome,
    private val today: () -> LocalDate = { LocalDate.now() },
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000 },
    private val onProgress: (String) -> Unit = {},
    private val onCheckpoint: (SyncState) -> Unit = {},
) {
    private class Abort : RuntimeException()

    fun run(initial: SyncState, opts: SyncOptions): SyncReport {
        var state = initial.copy(lastError = null)
        var listed = 0; var downloaded = 0; var added = 0; var dup = 0; var notCycling = 0
        var unreadable = 0; var unavailable = 0; var transient = 0; var consecutiveTransient = 0
        var budget = opts.maxDownloads
        var incomplete = false
        val now = today()

        /**
         * Downloads every not-yet-processed activity. Returns false if it stopped early or any
         * download failed transiently - the caller must then not advance its cursor, so the
         * window is listed again next run and nothing is skipped.
         */
        fun process(activities: List<RemoteActivity>, label: String): Boolean {
            listed += activities.size
            val transientBefore = transient
            val todo = activities.filter { it.id !in state.processedIds && it.id !in state.unavailableIds }
                .sortedByDescending { it.startLocal } // newest first
            for ((i, a) in todo.withIndex()) {
                if (budget <= 0) return false
                onProgress("$label: downloading ${i + 1} of ${todo.size}")
                val bytes = try {
                    source.downloadOriginal(a.id).also { consecutiveTransient = 0 }
                } catch (e: HttpStatusException) {
                    when (e.code) {
                        401 -> { state = state.copy(lastError = e.message); throw Abort() }
                        403, 404, 410, 422 -> { unavailable++; state = state.copy(unavailableIds = state.unavailableIds + a.id); null }
                        else -> { transient++; if (++consecutiveTransient >= 3) { state = state.copy(lastError = e.message); throw Abort() }; null }
                    }
                } catch (e: IOException) {
                    transient++
                    if (++consecutiveTransient >= 3) { state = state.copy(lastError = e.message ?: "Network error"); throw Abort() }
                    null
                } ?: continue
                budget--; downloaded++
                when (import(a.id, bytes)) {
                    ImportOutcome.ADDED -> added++
                    ImportOutcome.DUPLICATE -> dup++
                    ImportOutcome.NOT_CYCLING -> notCycling++
                    ImportOutcome.UNREADABLE -> unreadable++
                }
                state = state.copy(processedIds = state.processedIds + a.id)
                if (downloaded % 10 == 0) onCheckpoint(state)
            }
            return transient == transientBefore
        }

        fun list(from: LocalDate, to: LocalDate): List<RemoteActivity> = try {
            source.listRides(from, to)
        } catch (e: IOException) {
            state = state.copy(lastError = e.message ?: "Network error")
            throw Abort()
        }

        try {
            // ---- Phase 1: recent -------------------------------------------------------------
            val recentFrom = state.lastRecentSyncDay?.let { LocalDate.ofEpochDay(it - opts.overlapDays) }
                ?: now.minusDays(opts.initialRecentDays.toLong())
            onProgress("Checking for new rides…")
            // newest = tomorrow: tolerate time-zone differences with the server
            if (process(list(recentFrom, now.plusDays(1)), "New rides")) {
                state = state.copy(
                    lastRecentSyncDay = now.toEpochDay(),
                    backfilledToDay = state.backfilledToDay ?: recentFrom.toEpochDay(),
                )
            } else incomplete = true
            onCheckpoint(state)

            // ---- Phase 2: history backfill -------------------------------------------------------
            val floor = opts.historyFrom.toEpochDay()
            while (!incomplete && (state.backfilledToDay ?: Long.MAX_VALUE) > floor) {
                val cursor = state.backfilledToDay!!
                val chunkStart = maxOf(floor, cursor - opts.chunkDays)
                onProgress("History: ${LocalDate.ofEpochDay(chunkStart)} → ${LocalDate.ofEpochDay(cursor)}")
                if (process(list(LocalDate.ofEpochDay(chunkStart), LocalDate.ofEpochDay(cursor)), "History ${LocalDate.ofEpochDay(chunkStart).year}")) {
                    state = state.copy(backfilledToDay = chunkStart)
                } else incomplete = true
                onCheckpoint(state)
            }
        } catch (_: Abort) {
            incomplete = true
        }
        state = state.copy(lastRunEpochSec = nowEpochSec())
        onCheckpoint(state)
        return SyncReport(state, listed, downloaded, added, dup, notCycling, unreadable, unavailable, transient,
            incomplete, state.historyComplete(opts.historyFrom))
    }
}
