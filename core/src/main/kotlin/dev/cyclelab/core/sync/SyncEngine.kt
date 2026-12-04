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
    /** Transient download failures per remote id, across runs. */
    val failureCounts: Map<String, Int> = emptyMap(),
    /** Wellness (HRV, sleep...) has been downloaded back to this day (epoch day, inclusive). */
    val wellnessBackfilledToDay: Long? = null,
    /** Last wellness download problem (wellness is optional, so it never stops ride sync). */
    val wellnessError: String? = null,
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
    /**
     * Every run also re-lists at least this many recent days, so rides uploaded late (a week-long
     * tour without a phone) are still picked up. One cheap listing call; known ids are skipped.
     */
    val recheckDays: Int = 30,
    /** An activity that fails transiently this many runs in a row is given up on, so it can't block sync. */
    val maxAttemptsPerActivity: Int = 5,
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
    /** Checked before each download; return true to stop (e.g. the user deleted everything). */
    private val isCancelled: () -> Boolean = { false },
) {
    private class Abort : RuntimeException()

    private enum class Pass { DONE, OUT_OF_BUDGET, HAD_FAILURES }

    fun run(initial: SyncState, opts: SyncOptions): SyncReport {
        var state = initial.copy(lastError = null)
        var listed = 0; var downloaded = 0; var added = 0; var dup = 0; var notCycling = 0
        var unreadable = 0; var unavailable = 0; var transient = 0; var consecutiveTransient = 0
        var budget = opts.maxDownloads
        var incomplete = false
        val now = today()

        /** Transient failure: retried next run; after too many runs, given up so it can't block sync. */
        fun failTransient(id: String, message: String?) {
            transient++
            val n = (state.failureCounts[id] ?: 0) + 1
            state = if (n >= opts.maxAttemptsPerActivity) {
                unavailable++
                state.copy(unavailableIds = state.unavailableIds + id, failureCounts = state.failureCounts - id)
            } else state.copy(failureCounts = state.failureCounts + (id to n))
            if (++consecutiveTransient >= 3) { state = state.copy(lastError = message); throw Abort() }
        }

        /**
         * Downloads every not-yet-processed activity. Returns false if it stopped early or any
         * download failed transiently - the caller must then not advance its cursor, so the
         * window is listed again next run and nothing is skipped.
         */
        fun process(activities: List<RemoteActivity>, label: String): Pass {
            listed += activities.size
            val transientBefore = transient
            val todo = activities.filter { it.id !in state.processedIds && it.id !in state.unavailableIds }
                .sortedByDescending { it.startLocal } // newest first
            for ((i, a) in todo.withIndex()) {
                if (budget <= 0) return Pass.OUT_OF_BUDGET
                if (isCancelled()) { state = state.copy(lastError = "Sync cancelled"); throw Abort() }
                onProgress("$label: downloading ${i + 1} of ${todo.size}")
                val bytes = try {
                    source.downloadOriginal(a.id).also { consecutiveTransient = 0 }
                } catch (e: HttpStatusException) {
                    when (e.code) {
                        401 -> { state = state.copy(lastError = e.message); throw Abort() }
                        403, 404, 410, 422 -> { unavailable++; state = state.copy(unavailableIds = state.unavailableIds + a.id); null }
                        else -> { failTransient(a.id, e.message); null }
                    }
                } catch (e: IOException) {
                    failTransient(a.id, e.message ?: "Network error")
                    null
                } ?: continue
                budget--; downloaded++
                state = state.copy(failureCounts = state.failureCounts - a.id)
                // Storage I/O failing (disk full) is temporary: retry the ride next run. Anything else
                // thrown while storing means the file itself is bad - never let it crash every sync.
                val outcome = try {
                    import(a.id, bytes)
                } catch (e: IOException) {
                    budget++; downloaded--
                    failTransient(a.id, "Couldn't save ride: ${e.message}")
                    continue
                } catch (e: Exception) {
                    ImportOutcome.UNREADABLE
                }
                when (outcome) {
                    ImportOutcome.ADDED -> added++
                    ImportOutcome.DUPLICATE -> dup++
                    ImportOutcome.NOT_CYCLING -> notCycling++
                    ImportOutcome.UNREADABLE -> unreadable++
                }
                state = state.copy(processedIds = state.processedIds + a.id)
                if (downloaded % 10 == 0) onCheckpoint(state)
            }
            return if (transient == transientBefore) Pass.DONE else Pass.HAD_FAILURES
        }

        fun list(from: LocalDate, to: LocalDate): List<RemoteActivity> = try {
            source.listRides(from, to)
        } catch (e: IOException) {
            state = state.copy(lastError = e.message ?: "Network error")
            throw Abort()
        }

        try {
            // ---- Phase 1: recent -------------------------------------------------------------
            val sinceLast = state.lastRecentSyncDay?.let { LocalDate.ofEpochDay(it - opts.overlapDays) }
            val recheck = now.minusDays((if (sinceLast == null) opts.initialRecentDays else opts.recheckDays).toLong())
            val recentFrom = maxOf(minOf(sinceLast ?: recheck, recheck), opts.historyFrom)
            onProgress("Checking for new rides…")
            // newest = tomorrow: tolerate time-zone differences with the server
            val recent = process(list(recentFrom, now.plusDays(1)), "New rides")
            // History starts below the recent window even if a recent ride failed (it's retried next
            // run), so one bad activity can't hold up the backfill.
            state = state.copy(backfilledToDay = state.backfilledToDay ?: recentFrom.toEpochDay())
            when (recent) {
                Pass.DONE -> state = state.copy(lastRecentSyncDay = now.toEpochDay())
                Pass.OUT_OF_BUDGET -> incomplete = true
                Pass.HAD_FAILURES -> Unit
            }
            onCheckpoint(state)

            // ---- Phase 2: history backfill -------------------------------------------------------
            val floor = opts.historyFrom.toEpochDay()
            while (!incomplete && (state.backfilledToDay ?: Long.MAX_VALUE) > floor) {
                val cursor = state.backfilledToDay!!
                val chunkStart = maxOf(floor, cursor - opts.chunkDays)
                onProgress("History: ${LocalDate.ofEpochDay(chunkStart)} → ${LocalDate.ofEpochDay(cursor)}")
                if (process(list(LocalDate.ofEpochDay(chunkStart), LocalDate.ofEpochDay(cursor)), "History ${LocalDate.ofEpochDay(chunkStart).year}") == Pass.DONE) {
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
