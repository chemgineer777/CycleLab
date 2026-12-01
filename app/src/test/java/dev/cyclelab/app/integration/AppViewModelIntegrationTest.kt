package dev.cyclelab.app.integration

import android.net.Uri
import android.util.Log
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.cyclelab.app.AppViewModel
import dev.cyclelab.app.CycleLabApp
import dev.cyclelab.app.data.Importer
import dev.cyclelab.app.data.RideStore
import dev.cyclelab.app.data.SyncWorker
import dev.cyclelab.core.sync.SyncState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** AppViewModel + test WorkManager + the real SyncWorker against a fake intervals.icu. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppViewModelIntegrationTest {
    private lateinit var app: CycleLabApp
    private val servers = ArrayList<FakeIntervalsIcu>()
    private val today = LocalDate.now()
    private val wm get() = WorkManager.getInstance(app)
    private val periodic = "icu-sync-periodic"

    @get:Rule val testName = TestName()

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as CycleLabApp
        if (testName.methodName.startsWith("viewModelConstruction")) {
            // work-testing's synchronous executors: WorkInfo flows can emit inline, on the calling thread.
            WorkManagerTestInitHelper.initializeTestWorkManager(
                app, Configuration.Builder().setExecutor(SynchronousExecutor()).setMinimumLoggingLevel(Log.WARN).build(),
            )
        } else {
            // Device-like: WorkManager's own background executors (workers and WorkInfo flows run off the main thread).
            WorkManagerTestInitHelper.initializeTestWorkManager(
                app, Configuration.Builder().setMinimumLoggingLevel(Log.WARN).build(), WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS,
            )
        }
        IcuRedirect.install()
    }

    @After fun tearDown() { IcuRedirect.to(null); servers.forEach { it.close() } }

    private fun smallServer(n: Int = 5): FakeIntervalsIcu = FakeIntervalsIcu().also { s ->
        servers += s
        (1..n).forEach { i -> val st = today.minusDays(i * 2L).atTime(9, i); s.add(FakeActivity("s$i", "Ride", st, Resp.ok(FakeFit.activity(st)))) }
        IcuRedirect.to(s.url)
    }

    private fun connect(key: String = "good-key", autoSync: Boolean = false, historyFrom: LocalDate = today.minusDays(20), athleteId: String = "0") = runBlocking {
        app.store.load()
        app.store.updateSettings { it.copy(intervalsApiKey = key, intervalsAthleteId = athleteId, historyFrom = historyFrom.toString(), autoSync = autoSync) }
    }

    private fun unique(name: String) = wm.getWorkInfosForUniqueWork(name).get()

    /** Lets the pending one-time sync run (constraints met) and waits for it to finish. */
    private fun driveSync(): WorkInfo {
        val pending = unique(SyncWorker.UNIQUE_NOW).filter { !it.state.isFinished }
        assertEquals("one pending sync", 1, pending.size)
        val id: UUID = pending.single().id
        WorkManagerTestInitHelper.getTestDriver(app)!!.setAllConstraintsMet(id)
        awaitMain(what = "sync $id finished") { wm.getWorkInfoById(id).get()!!.state.isFinished }
        return wm.getWorkInfoById(id).get()!!
    }

    private fun newVm(): AppViewModel = AppViewModel(app).also { vm -> awaitMain(what = "vm loaded") { vm.loaded.value } }

    // ---- messages -------------------------------------------------------------------------------

    @Test fun syncMessages_eachResultShownOnce_oldResultsNotReplayed() {
        val server = smallServer()
        connect()
        // A sync that finished before the app opened.
        SyncWorker.syncNow(app)
        assertEquals(WorkInfo.State.SUCCEEDED, driveSync().state)
        val vm = newVm()
        settleMain(500)
        assertNull("result from before the app opened was replayed", vm.message.value)

        // A new ride, synced while the app is open: shown once.
        val st = today.atTime(6, 0)
        server.add(FakeActivity("new1", "Ride", st, Resp.ok(FakeFit.activity(st))))
        vm.syncNow()
        driveSync()
        awaitMain(what = "message") { vm.message.value != null }
        assertEquals("intervals.icu: 1 new ride", vm.message.value)
        vm.messageShown()

        // More WorkInfo emissions without a new finished sync (enqueue + cancel) don't replay it.
        vm.syncNow()
        wm.cancelUniqueWork(SyncWorker.UNIQUE_NOW).result.get()
        settleMain(500)
        assertNull(vm.message.value)

        // Next sync: its own message.
        vm.syncNow()
        driveSync()
        awaitMain(what = "message 2") { vm.message.value != null }
        assertEquals("intervals.icu: No new rides", vm.message.value)
        vm.messageShown()

        // App re-opened (new ViewModel): nothing replayed.
        val vm2 = newVm()
        settleMain(500)
        assertNull(vm2.message.value)
        assertNull(vm.message.value)
    }

    /**
     * If the worker throws (here: settings.json can't be written at the first checkpoint) WorkManager
     * marks it FAILED. AppViewModel only looks at SUCCEEDED results, so the user sees nothing at all -
     * the progress text just disappears.
     */
    @Test fun failedSync_isReportedToTheUser() {
        smallServer()
        connect()
        val vm = newVm()
        File(app.filesDir, "settings.json.tmp").mkdirs() // settings writes now fail
        vm.syncNow()
        val info = driveSync()
        settleMain(500)
        File(app.filesDir, "settings.json.tmp").delete()
        assertNotNull("worker ended ${info.state}; syncProgress=${vm.syncProgress.value}; no message shown", vm.message.value)
    }

    /**
     * AppViewModel declares `shownSyncResults` *after* the init block that starts collecting
     * WorkManager's flow. If the first WorkInfo emission is delivered before the constructor finishes
     * (Dispatchers.Main.immediate + a synchronous emission, as with work-testing's synchronous executors), the
     * collector hits a null HashSet: an uncaught NPE on the main thread (a crash on a device), and sync
     * results are never shown again for that ViewModel.
     */
    @Test fun viewModelConstruction_neverThrowsFromSyncResultCollector() {
        smallServer()
        connect()
        SyncWorker.syncNow(app)
        driveSync() // a finished sync in the unique chain (as in syncMessages_*, where this NPE showed up)
        val main = Thread.currentThread()
        val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())
        val previous = main.uncaughtExceptionHandler
        main.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e -> errors += e }
        try {
            repeat(40) { AppViewModel(app); settleMain(25) }
            settleMain(300)
        } finally {
            main.uncaughtExceptionHandler = previous
        }
        assertEquals(
            "uncaught exceptions from AppViewModel's init collectors: ${errors.map { it.javaClass.simpleName + ": " + it.message?.take(120) }.distinct()} (x${errors.size}/40)",
            0, errors.size,
        )
    }

    /** Through real (test) WorkManager: the worker's follow-up runs chain until history is complete; each run reports once. */
    @Test fun fullHistory_throughWorkManagerChain_completesAndReportsEachRun() {
        val server = FakeIntervalsIcu().also { servers += it }
        val season = FakeSeason(today).also { it.installOn(server) }
        IcuRedirect.to(server.url)
        connect(historyFrom = season.historyFrom)
        val vm = newVm()
        vm.syncNow()
        val messages = ArrayList<String>()
        var runs = 0
        while (unique(SyncWorker.UNIQUE_NOW).any { !it.state.isFinished } && runs < 10) {
            runs++
            assertEquals(WorkInfo.State.SUCCEEDED, driveSync().state)
            awaitMain(what = "message $runs") { vm.message.value != null }
            messages += vm.message.value!!
            vm.messageShown()
        }
        assertTrue("runs=$runs", runs >= 2)
        assertTrue(messages.toString(), messages.first().contains("history still downloading") && !messages.last().contains("history"))
        assertEquals(season.expectedRides(), app.store.summaries.value.keys)
        assertTrue(app.store.settings.value.sync.historyComplete(season.historyFrom))
        assertEquals(null, vm.syncProgress.value)
    }

    // ---- settings -------------------------------------------------------------------------------

    private fun seededSyncState() = SyncState(processedIds = setOf("i1", "i2"), backfilledToDay = 19_000, lastRecentSyncDay = 20_000)

    @Test fun updateSync_newCredentialsResetState_unchangedValuesKeepIt() {
        connect(athleteId = "i42")
        runBlocking { app.store.updateSettings { it.copy(sync = seededSyncState()) } }
        val vm = newVm()
        val s = app.store.settings.value
        vm.updateSync(" i42 ", "good-key ", "2025-01-01", autoSync = false, syncAfter = false)
        awaitMain(what = "saved") { app.store.settings.value.historyFrom == "2025-01-01" }
        assertEquals("same account (whitespace only): keep state", seededSyncState(), app.store.settings.value.sync)
        vm.updateSync("i42", "another-key", s.historyFrom, autoSync = false, syncAfter = false)
        awaitMain(what = "saved key") { app.store.settings.value.intervalsApiKey == "another-key" }
        assertEquals(SyncState(), app.store.settings.value.sync)
        runBlocking { app.store.updateSettings { it.copy(sync = seededSyncState()) } }
        vm.updateSync("i43", "another-key", s.historyFrom, autoSync = false, syncAfter = false)
        awaitMain(what = "saved id") { app.store.settings.value.intervalsAthleteId == "i43" }
        assertEquals(SyncState(), app.store.settings.value.sync)
    }

    /**
     * The athlete-id field's hint is "0 = the key's owner"; leaving it blank stores "0". But updateSync
     * compares the stored "0" with the raw "" -> "credentials changed" -> the whole sync state is
     * wiped and the next sync re-downloads the entire history.
     */
    @Test fun updateSync_blankAthleteIdWhenStoredIsZero_keepsSyncState() {
        connect(athleteId = "0")
        runBlocking { app.store.updateSettings { it.copy(sync = seededSyncState()) } }
        val vm = newVm()
        vm.updateSync("", "good-key", "2025-02-02", autoSync = false, syncAfter = false)
        awaitMain(what = "saved") { app.store.settings.value.historyFrom == "2025-02-02" }
        assertEquals("0", app.store.settings.value.intervalsAthleteId)
        assertEquals("same account (blank id == \"0\") but sync state was reset", seededSyncState(), app.store.settings.value.sync)
    }

    @Test fun historyFromMovedEarlier_resumesBackfill_withoutRedownloading() {
        val server = FakeIntervalsIcu().also { servers += it }
        val season = FakeSeason(today)
        season.installOn(server)
        val firstFrom = today.minusDays(365)
        connect(historyFrom = firstFrom)
        fun syncToEnd() = runBlocking { var n = 0; while (n++ < 20 && WorkerWiring.run(app.store, server.url, maxPerRun = 100).incomplete) Unit }
        syncToEnd()
        assertEquals(season.expectedRides(from = firstFrom), app.store.summaries.value.keys)
        val firstDownloads = server.downloadsOk.toSet()

        val vm = newVm()
        vm.updateSync("0", "good-key", season.historyFrom.toString(), autoSync = false, syncAfter = false)
        awaitMain(what = "saved") { app.store.settings.value.historyFrom == season.historyFrom.toString() }
        assertTrue("history no longer complete", !app.store.settings.value.sync.historyComplete(season.historyFrom))
        server.resetCounters()
        syncToEnd()
        assertEquals(season.expectedRides(), app.store.summaries.value.keys)
        val again = server.downloadsOk.toSet() intersect firstDownloads
        assertEquals("re-downloaded after moving historyFrom earlier", emptySet<String>(), again)
        assertTrue(server.downloadsOk.all { server.byId(it).date.isBefore(firstFrom.plusDays(1)) || it == "i2008" })
    }

    @Test fun autoSync_toggleSchedulesAndCancelsPeriodicWork() {
        connect(autoSync = true)
        val vm = newVm()
        assertTrue("periodic scheduled on open", unique(periodic).any { it.state == WorkInfo.State.ENQUEUED })
        assertTrue("sync on open", unique(SyncWorker.UNIQUE_NOW).any { it.state == WorkInfo.State.ENQUEUED })

        vm.updateSync("0", "good-key", "", autoSync = false, syncAfter = false)
        awaitMain(what = "periodic cancelled") { unique(periodic).all { it.state == WorkInfo.State.CANCELLED } }

        vm.updateSync("0", "good-key", "", autoSync = true, syncAfter = false)
        awaitMain(what = "periodic re-scheduled") { unique(periodic).any { it.state == WorkInfo.State.ENQUEUED } }

        vm.updateSync("0", "", "", autoSync = true, syncAfter = false) // disconnect
        awaitMain(what = "periodic cancelled on disconnect") { unique(periodic).all { it.state == WorkInfo.State.CANCELLED } }
    }

    @Test fun autoSyncOff_appOpenDoesNotSync() {
        connect(autoSync = false)
        newVm()
        settleMain(300)
        assertTrue(unique(SyncWorker.UNIQUE_NOW).isEmpty())
        assertTrue(unique(periodic).none { it.state == WorkInfo.State.ENQUEUED })
    }

    // ---- duplicates: Garmin export vs intervals.icu -------------------------------------------------

    private fun garminExportZip(starts: List<java.time.LocalDateTime>): File {
        // Garmin's export nests the FIT files in an inner zip.
        val inner = java.io.ByteArrayOutputStream().also { bo ->
            ZipOutputStream(bo).use { z ->
                starts.forEachIndexed { i, st ->
                    z.putNextEntry(ZipEntry("user_$i.fit")); z.write(FakeFit.activity(st, seconds = 157)); z.closeEntry()
                }
            }
        }.toByteArray()
        return File(app.cacheDir, "export.zip").apply {
            ZipOutputStream(outputStream()).use { z ->
                z.putNextEntry(ZipEntry("DI_CONNECT/DI-Connect-Uploaded-Files/UploadedFiles_0-_Part1.zip")); z.write(inner); z.closeEntry()
            }
        }
    }

    @Test fun sameRide_viaGarminExportThenSync_storedOnce() {
        val server = smallServer(8)
        connect()
        val starts = server.activities.map { it.start }.take(5)
        val zip = garminExportZip(starts)
        val res = runBlocking { Importer(app.store).importUris(app.contentResolver, listOf(Uri.fromFile(zip))) {} }
        assertEquals(res.describe(), 5, res.added)
        val exportBytes = starts.associate { FakeFit.rideIdFor(it) to File(app.filesDir, "fit/${FakeFit.rideIdFor(it)}.fit").readBytes() }
        val rep = runBlocking { WorkerWiring.run(app.store, server.url) }
        assertEquals(3, rep.added)
        assertEquals(5, rep.duplicates)
        assertEquals(server.activities.map { FakeFit.rideIdFor(it.start) }.toSet(), app.store.summaries.value.keys)
        assertEquals(8, Disk.summaryIds(app.filesDir).size)
        exportBytes.forEach { (id, b) -> assertArrayEquals("first copy kept for $id", b, File(app.filesDir, "fit/$id.fit").readBytes()) }
    }

    @Test fun sameRide_viaSyncThenGarminExport_storedOnce() {
        val server = smallServer(8)
        connect()
        runBlocking { WorkerWiring.run(app.store, server.url) }
        assertEquals(8, app.store.summaries.value.size)
        val zip = garminExportZip(server.activities.map { it.start } + listOf(today.minusDays(400).atTime(10, 0)))
        val res = runBlocking { Importer(app.store).importUris(app.contentResolver, listOf(Uri.fromFile(zip))) {} }
        assertEquals(res.describe(), 1, res.added)
        assertEquals(res.describe(), 8, res.duplicates)
        assertEquals(9, Disk.summaryIds(app.filesDir).size)
    }

    /**
     * "Open with CycleLab" on a FIT file the user already has, from a cold start: MainActivity.onCreate
     * calls vm.import() right after the ViewModel's init started store.load(). The Importer takes its
     * duplicate snapshot (store.summaries) before load() finishes, so the ride is re-parsed, re-written
     * and reported as newly imported.
     */
    @Test fun coldStartImport_ofExistingRide_isReportedAsDuplicate() {
        // A 2,000-ride library on disk, including the ride being shared.
        val (shared, sharedBytes) = Rides.fake(today.minusDays(3).atTime(17, 30))
        RideStore(app.filesDir).also { s ->
            runBlocking { s.load(); s.addRides(Rides.realisticSummaries(2000).map { it to ByteArray(16) } + (shared to sharedBytes)) }
        }
        val file = File(app.cacheDir, "Morning_Ride.fit").apply { writeBytes(sharedBytes) }
        val vm = AppViewModel(app)
        vm.import(listOf(Uri.fromFile(file)))
        awaitMain(what = "import message") { vm.message.value != null }
        assertEquals(2001, app.store.summaries.value.size)
        assertTrue("cold-start import said: '${vm.message.value}'", vm.message.value!!.contains("1 already imported"))
    }
}
