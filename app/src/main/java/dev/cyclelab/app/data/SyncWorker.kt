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
        store.load()
        val settings = store.settings.value
        if (!settings.syncConfigured) return Result.success(workDataOf(KEY_MESSAGE to "intervals.icu isn't connected"))
        val importer = Importer(store)

        val report = withContext(Dispatchers.IO) {
            val engine = SyncEngine(
                source = IntervalsIcuClient(settings.intervalsAthleteId.ifBlank { "0" }, settings.intervalsApiKey),
                // Engine callbacks are blocking; we're on an IO thread so bridging is fine.
                import = { id, bytes -> runBlocking { importer.importBytes(id, bytes) } },
                onProgress = { setProgressAsync(workDataOf(KEY_MESSAGE to it)) },
                onCheckpoint = { st -> runBlocking { store.updateSettings { it.copy(sync = st) } } },
            )
            engine.run(settings.sync, SyncOptions(historyFrom = settings.historyFromDate(), maxDownloads = MAX_PER_RUN))
        }

        // More history to fetch and no error: keep going in a fresh run.
        if (report.incomplete && report.state.lastError == null) enqueue(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)

        val msg = report.state.lastError?.let { "Sync stopped: $it" } ?: "intervals.icu: ${report.describe()}"
        Result.success(workDataOf(KEY_MESSAGE to msg, KEY_ADDED to report.added))
    }

    companion object {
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
    }
}
