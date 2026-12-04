package dev.cyclelab.app.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.cyclelab.app.CycleLabApp
import dev.cyclelab.core.sync.IntervalsIcuClient
import dev.cyclelab.core.sync.SyncEngine
import dev.cyclelab.core.sync.SyncOptions
import dev.cyclelab.core.sync.CalendarTarget
import dev.cyclelab.core.sync.WellnessSync
import dev.cyclelab.core.wellness.WellnessSource
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Downloads new rides (and, until it's complete, older history) from intervals.icu.
 *
 * Runs periodically in the background, when the app opens, and on "Sync now" / pull-to-refresh.
 * A long history backfill is split across runs (background work has a ~10 min budget): each run
 * downloads up to [MAX_PER_RUN] rides, checkpoints, and queues a follow-up run.
 */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = syncLock.withLock {
        val store = (applicationContext as CycleLabApp).store
        try {
            store.load()
            val settings = store.settings.value
            if (!settings.syncConfigured) return Result.success(workDataOf(KEY_MESSAGE to "intervals.icu isn't connected"))
            // If rides are deleted or the account changes mid-run, everything this run would save is stale.
            val epoch = settings.syncEpoch
            fun stale() = store.settings.value.syncEpoch != epoch
            val importer = Importer(store)

            val report = withContext(Dispatchers.IO) {
                val engine = SyncEngine(
                    source = sourceFactory(settings),
                    // Engine callbacks are blocking; we're on an IO thread so bridging is fine.
                    import = { id, bytes -> runBlocking { importer.importBytes(id, bytes) } },
                    onProgress = { setProgressAsync(workDataOf(KEY_MESSAGE to it)) },
                    onCheckpoint = { st -> runBlocking { store.updateSettings { if (it.syncEpoch != epoch) it else it.copy(sync = st) } } },
                    isCancelled = { stale() || isStopped },
                )
                engine.run(settings.sync, SyncOptions(historyFrom = settings.historyFromDate(), maxDownloads = MAX_PER_RUN))
            }
            store.flush()
            if (stale()) return Result.success(workDataOf(KEY_MESSAGE to "Sync restarted after your changes"))

            // Wellness (HRV, resting HR, sleep): optional, so a failure here never fails the sync.
            val wellnessSource = wellnessFactory(settings)
            if (wellnessSource != null && report.state.lastError == null) {
                val w = withContext(Dispatchers.IO) {
                    WellnessSync.run(wellnessSource, store.wellness.value, store.settings.value.sync, LocalDate.now().toEpochDay(), settings.historyFromDate().toEpochDay())
                }
                if (stale()) return Result.success(workDataOf(KEY_MESSAGE to "Sync restarted after your changes"))
                if (w.state.wellnessError == null) store.saveWellness(w.days)
                store.updateSettings { if (it.syncEpoch != epoch) it else it.copy(sync = w.state) }
            }

            // More history to fetch and no error: keep going in a fresh run.
            if (report.incomplete && report.state.lastError == null) enqueue(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)

            val msg = report.state.lastError?.let { "Sync stopped: $it" } ?: "intervals.icu: ${report.describe()}"
            Result.success(workDataOf(KEY_MESSAGE to msg, KEY_ADDED to report.added))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never fail silently: report it (the next scheduled run retries).
            runCatching { store.flush() }
            Result.success(workDataOf(KEY_MESSAGE to "Sync failed: ${e.message ?: e.javaClass.simpleName}"))
        }
    }

    companion object {
        /** Where rides come from. Replaceable in tests (e.g. a fake intervals.icu server). */
        @Volatile var sourceFactory: (dev.cyclelab.app.data.AppSettings) -> dev.cyclelab.core.sync.ActivitySource = { s ->
            IntervalsIcuClient(s.intervalsAthleteId.ifBlank { "0" }, s.intervalsApiKey)
        }

        /** Where wellness comes from; null = don't fetch any. By default the ride source, if it can. */
        @Volatile var wellnessFactory: (dev.cyclelab.app.data.AppSettings) -> WellnessSource? = { s ->
            sourceFactory(s) as? WellnessSource
        }

        /** Where planned workouts are sent. Replaceable in tests. */
        @Volatile var calendarFactory: (dev.cyclelab.app.data.AppSettings) -> CalendarTarget = { s ->
            IntervalsIcuClient(s.intervalsAthleteId.ifBlank { "0" }, s.intervalsApiKey)
        }

        const val UNIQUE_NOW = "icu-sync"
        private const val UNIQUE_PERIODIC = "icu-sync-periodic"
        const val KEY_MESSAGE = "message"
        const val KEY_ADDED = "added"
        private const val MAX_PER_RUN = 250

        /** One process-wide lock so periodic and on-demand runs never overlap. */
        private val syncLock = Mutex()

        private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Sync now (no-op if a sync is already queued or running). */
        fun syncNow(context: Context) = enqueue(context, ExistingWorkPolicy.KEEP)

        private fun enqueue(context: Context, policy: ExistingWorkPolicy) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraints).build()
            WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NOW, policy, req)
        }

        fun schedulePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun cancelPeriodic(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_PERIODIC)

        /** Stop an in-flight sync (its saves are discarded anyway once the epoch changes). */
        fun cancelRunning(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NOW)
    }
}
