package dev.cyclelab.app.integration

import android.util.Log
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.cyclelab.app.AppViewModel
import dev.cyclelab.app.CycleLabApp
import dev.cyclelab.app.data.Importer
import dev.cyclelab.app.data.RideStore
import dev.cyclelab.app.data.SyncWorker
import dev.cyclelab.core.sync.SyncState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Runs the real [SyncWorker.doWork] (via TestListenableWorkerBuilder) against a fake intervals.icu,
 * with the app's real RideStore in Robolectric's filesDir.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncWorkerIntegrationTest {
    private lateinit var app: CycleLabApp
    private lateinit var server: FakeIntervalsIcu
    private val today = LocalDate.now()
    private lateinit var season: FakeSeason

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as CycleLabApp
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app, Configuration.Builder().setMinimumLoggingLevel(Log.WARN).build(), WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS,
        )
        server = FakeIntervalsIcu()
        season = FakeSeason(today)
        season.installOn(server)
        IcuRedirect.install()
        IcuRedirect.to(server.url)
    }

    @After fun tearDown() {
        IcuRedirect.to(null)
        server.close()
    }

    private fun connect(key: String = server.apiKey, historyFrom: LocalDate = season.historyFrom) = runBlocking {
        app.store.load()
        app.store.updateSettings { it.copy(intervalsApiKey = key, intervalsAthleteId = "0", historyFrom = historyFrom.toString(), autoSync = false) }
    }

    private fun runWorker(): ListenableWorker.Result = runBlocking { TestListenableWorkerBuilder<SyncWorker>(app).build().doWork() }

    private fun queuedContinuation(): Boolean =
        WorkManager.getInstance(app).getWorkInfosForUniqueWork(SyncWorker.UNIQUE_NOW).get().any { !it.state.isFinished }

    /** Runs the worker the way WorkManager would: again while it queued a follow-up run. */
    private fun runUntilDone(maxRuns: Int = 12): List<ListenableWorker.Result> {
        val results = ArrayList<ListenableWorker.Result>()
        while (results.size < maxRuns) {
            results += runWorker()
            val more = queuedContinuation()
            WorkManager.getInstance(app).cancelUniqueWork(SyncWorker.UNIQUE_NOW).result.get()
            if (!more) break
        }
        return results
    }

    private fun msg(r: ListenableWorker.Result) = r.outputData.getString(SyncWorker.KEY_MESSAGE).orEmpty()

    /** Remote id -> FitParser ride id for activities that should be stored. */
    private fun rideIdOf(remoteId: String) = server.byId(remoteId).let { FakeFit.rideIdFor(it.start) }

    // ---------------------------------------------------------------------------------------------

    @Test fun firstSync_twoYears_realWorker_completeOnDisk_andRestartDoesNotRedownload() {
        connect()
        val results = runUntilDone()
        val expected = season.expectedRides()
        assertTrue("> MAX_PER_RUN rides: needs a follow-up run (runs=${results.size})", results.size >= 2)
        assertTrue(msg(results.first()), msg(results.first()).contains("history still downloading"))
        assertFalse(msg(results.last()), msg(results.last()).contains("history"))

        val store = app.store
        assertEquals(expected, store.summaries.value.keys)
        assertEquals(expected, Disk.fitIds(app.filesDir))
        val onDisk = Disk.summaryIds(app.filesDir)
        assertEquals("no duplicate rows in summaries.json", onDisk.size, onDisk.toSet().size)
        assertEquals(expected, onDisk.toSet())
        // every remote activity downloaded (200) at most once
        val dupDownloads = server.downloadsOk.groupingBy { it }.eachCount().filterValues { it > 1 }
        assertEquals("re-downloaded: $dupDownloads", emptyMap<String, Int>(), dupDownloads)
        assertTrue(store.settings.value.sync.historyComplete(season.historyFrom))

        // "App restart": a new RideStore over the same directory sees identical data and state.
        val restarted = RideStore(app.filesDir)
        runBlocking { restarted.load() }
        assertEquals(store.summaries.value, restarted.summaries.value)
        assertEquals(store.settings.value, restarted.settings.value)
        // ...and resumes without downloading anything again.
        server.resetCounters()
        val rep = runBlocking { WorkerWiring.run(restarted, server.url) }
        assertEquals(0, rep.added)
        assertEquals(emptyList<String>(), server.downloadsOk.toList())
        // The real worker on the app's store too.
        val again = runWorker()
        assertEquals(emptyList<String>(), server.downloadsOk.toList())
        assertTrue(msg(again), msg(again).contains("No new rides"))
    }

    @Test fun twoWorkersAtOnce_neverDownloadTwice_andStoreComplete() {
        connect()
        val results = runBlocking {
            listOf(
                async(Dispatchers.Default) { TestListenableWorkerBuilder<SyncWorker>(app).build().doWork() },
                async(Dispatchers.Default) { TestListenableWorkerBuilder<SyncWorker>(app).build().doWork() },
            ).awaitAll()
        }
        WorkManager.getInstance(app).cancelUniqueWork(SyncWorker.UNIQUE_NOW).result.get()
        runUntilDone()
        val dupDownloads = server.downloadsOk.groupingBy { it }.eachCount().filterValues { it > 1 }
        assertEquals("downloaded twice by overlapping runs: $dupDownloads", emptyMap<String, Int>(), dupDownloads)
        assertEquals(season.expectedRides(), app.store.summaries.value.keys)
        assertEquals(season.expectedRides(), Disk.summaryIds(app.filesDir).toSet())
        assertTrue(results.all { it is ListenableWorker.Result.Success })
    }

    /**
     * "Delete all rides" while a sync is downloading. deleteAll() resets the sync state so that the
     * next sync downloads everything again - but the running worker's next checkpoint writes its own
     * (pre-delete) processedIds back. The rides downloaded before the delete are then never
     * downloaded again: the library ends up with a permanent hole.
     */
    @Test fun deleteAllDuringSync_laterSyncsRestoreEverything() {
        connect()
        val reached = CountDownLatch(1); val release = CountDownLatch(1)
        server.onDownload = { _, n -> if (n == 40) { reached.countDown(); release.await(30, TimeUnit.SECONDS) } }
        val worker = CompletableFuture.supplyAsync { runWorker() }
        assertTrue(reached.await(60, TimeUnit.SECONDS))
        runBlocking { app.store.deleteAll() }
        assertEquals(SyncState(), app.store.settings.value.sync)
        release.countDown()
        worker.get(120, TimeUnit.SECONDS)
        server.onDownload = null

        // Right after the run: every remote id the sync state calls processed+imported must be in the store.
        val processed = app.store.settings.value.sync.processedIds
        val stored = app.store.summaries.value.keys
        val processedButMissing = processed.filter { id ->
            id in season.activities.map { it.id } && FakeFit.rideIdFor(server.byId(id).start) in season.expectedRides() &&
                rideIdOf(id) !in stored
        }
        WorkManager.getInstance(app).cancelUniqueWork(SyncWorker.UNIQUE_NOW).result.get()
        runUntilDone()
        val missing = season.expectedRides() - app.store.summaries.value.keys
        assertTrue(
            "after deleteAll mid-sync, ${processedButMissing.size} rides are marked processed but not stored; " +
                "after syncing to completion ${missing.size} rides are still missing (e.g. ${missing.take(3)})",
            processedButMissing.isEmpty() && missing.isEmpty(),
        )
    }

    /**
     * Changing the API key/athlete while a sync runs: AppViewModel.updateSync resets the sync state,
     * but the running worker checkpoints the OLD account's state over it (processedIds, and
     * backfilledToDay/lastRecentSyncDay - which make the new account's history look already done).
     */
    @Test fun credentialsChangedDuringSync_resetIsNotOverwrittenByRunningWorker() {
        connect()
        val vm = AppViewModel(app)
        awaitMain(what = "vm loaded") { vm.loaded.value }
        val reached = CountDownLatch(1); val release = CountDownLatch(1)
        server.onDownload = { _, n -> if (n == 15) { reached.countDown(); release.await(30, TimeUnit.SECONDS) } }
        val worker = CompletableFuture.supplyAsync { runWorker() }
        assertTrue(reached.await(60, TimeUnit.SECONDS))
        vm.updateSync("i999", "other-account-key", season.historyFrom.toString(), autoSync = false, syncAfter = false)
        awaitMain(what = "settings saved") { app.store.settings.value.intervalsApiKey == "other-account-key" }
        assertEquals(SyncState(), app.store.settings.value.sync)
        release.countDown()
        worker.get(120, TimeUnit.SECONDS)
        server.onDownload = null

        val s = app.store.settings.value
        assertEquals("other-account-key", s.intervalsApiKey)
        assertTrue(
            "new account inherited old account's sync state: ${s.sync.processedIds.size} processed ids, " +
                "backfilledToDay=${s.sync.backfilledToDay}, lastRecentSyncDay=${s.sync.lastRecentSyncDay}",
            s.sync.processedIds.isEmpty() && s.sync.backfilledToDay == null && s.sync.lastRecentSyncDay == null,
        )
    }

    /** Importing a Garmin export while the worker syncs: nothing lost, disk == memory, state intact. */
    @Test fun fileImportDuringSync_noLostRidesNoCorruption() {
        connect()
        val dir = File(app.cacheDir, "export").apply { mkdirs() }
        // 150 older rides (before historyFrom, so only the import has them) + 30 the server also has (different bytes).
        val older = (1..150).map { season.historyFrom.minusDays(2L * it + 3).atTime(7, 15) }
        val overlap = season.activities.filter { it.type == "Ride" && season.inRange(it) && it.id.removePrefix("i").toInt() in 1000..1999 }.take(30).map { it.start }
        (older + overlap).forEachIndexed { i, st -> File(dir, "export_$i.fit").writeBytes(FakeFit.activity(st, seconds = 151)) }
        val importer = Importer(app.store)
        server.onDownload = { _, n -> if (n % 20 == 0) Thread.sleep(20) } // interleave more
        val (workerResults, importResult) = runBlocking {
            val w = async(Dispatchers.Default) { runUntilDone() }
            val i = async(Dispatchers.Default) { importer.importFiles(dir.listFiles()!!.sortedBy { it.name }) {} }
            w.await() to i.await()
        }
        server.onDownload = null
        val expected = season.expectedRides() + older.map { FakeFit.rideIdFor(it) }
        assertEquals(expected - app.store.summaries.value.keys, emptySet<String>())
        assertEquals(expected, app.store.summaries.value.keys)
        assertEquals(expected, Disk.summaryIds(app.filesDir).toSet())
        assertEquals(expected, Disk.fitIds(app.filesDir))
        assertEquals(180, importResult.added + importResult.duplicates)
        assertTrue(workerResults.isNotEmpty())
        val restarted = RideStore(app.filesDir).also { runBlocking { it.load() } }
        assertEquals(app.store.settings.value.sync, restarted.settings.value.sync)
        assertTrue(restarted.settings.value.sync.historyComplete(season.historyFrom))
    }
}
