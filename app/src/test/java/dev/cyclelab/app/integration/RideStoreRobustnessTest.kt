package dev.cyclelab.app.integration

import dev.cyclelab.app.data.Importer
import dev.cyclelab.app.data.RideStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalDateTime

/** RideStore on disk: damaged files, missing FIT files, a large library, storage errors. Plain JVM (no Robolectric). */
class RideStoreRobustnessTest {
    private val dir: File = Files.createTempDirectory("ridestore").toFile()
    private val servers = ArrayList<FakeIntervalsIcu>()

    @After fun cleanUp() { servers.forEach { it.close() }; dir.deleteRecursively() }

    private val base = LocalDateTime.of(2026, 3, 1, 7, 0)
    private fun rides(n: Int, from: LocalDateTime = base) = (0 until n).map { Rides.fake(from.plusDays(it.toLong())) }

    private fun seededStore(n: Int = 50): RideStore = RideStore(dir).also { s ->
        runBlocking {
            s.load()
            s.addRides(rides(n))
            s.flush() // as every real caller (import, sync) does
            s.updateSettings { it.copy(intervalsApiKey = "good-key", historyFrom = "2024-01-01", autoSync = false) }
            s.updateSettings { it.copy(sync = it.sync.copy(processedIds = (1..n).map { i -> "i$i" }.toSet(), backfilledToDay = 19_800)) }
        }
    }

    private fun reopen() = RideStore(dir).also { runBlocking { it.load() } }

    // ---- damaged summaries.json -----------------------------------------------------------------

    /**
     * writeAtomically() renames without fsync, so after a power cut summaries.json can be empty or
     * truncated. load() then silently starts from an empty library, and the next addRides() overwrites
     * the file with just the new ride: the 50 rides (whose FIT files are all still in fit/) are gone
     * for good - and sync won't bring them back, because their ids are in processedIds.
     */
    @Test fun truncatedSummaries_libraryIsNotSilentlyLost() {
        seededStore()
        val f = File(dir, "summaries.json")
        f.writeText(f.readText().let { it.substring(0, it.length / 2) })
        val s = reopen()
        val afterLoad = s.summaries.value.size
        runBlocking { s.addRides(listOf(Rides.fake(base.plusDays(100)))) }
        val afterAdd = reopen().summaries.value.size
        assertTrue(
            "truncated summaries.json: load() saw $afterLoad of 50 rides; after one more ride the file holds $afterAdd " +
                "(${Disk.fitIds(dir).size} FIT files still on disk)",
            afterLoad == 50 && afterAdd == 51,
        )
    }

    @Test fun emptySummariesAfterPowerLoss_libraryIsNotSilentlyLost() {
        seededStore()
        File(dir, "summaries.json").writeText("")
        val s = reopen()
        assertEquals("empty summaries.json -> library silently empty, ${Disk.fitIds(dir).size} FIT files orphaned", 50, s.summaries.value.size)
    }

    // ---- damaged settings.json ------------------------------------------------------------------

    /**
     * A truncated settings.json silently resets everything: API key, history range, autoSync and the
     * whole sync state (=> next sync re-downloads all history). The next checkpoint overwrites the file.
     */
    @Test fun truncatedSettings_keyAndSyncStateSurvive() {
        seededStore()
        val f = File(dir, "settings.json")
        f.writeText(f.readText().dropLast(5))
        val s = reopen()
        val st = s.settings.value
        assertTrue(
            "truncated settings.json -> apiKey='${st.intervalsApiKey}', historyFrom='${st.historyFrom}', autoSync=${st.autoSync}, " +
                "processedIds=${st.sync.processedIds.size} (was 50)",
            st.intervalsApiKey == "good-key" && st.sync.processedIds.size == 50,
        )
    }

    // ---- missing FIT file -----------------------------------------------------------------------

    @Test fun missingFitFile_loadRideReturnsNullWithoutCrashing_otherRidesFine() {
        val s = seededStore(5)
        val ids = s.summaries.value.keys.sorted()
        File(dir, "fit/${ids[0]}.fit").delete()
        val r = reopen()
        assertEquals(5, r.summaries.value.size)
        assertNull(runBlocking { r.loadRide(ids[0]) })
        assertNotNull(runBlocking { r.loadRide(ids[1]) })
    }

    /** The only way to get a lost FIT file back is to import it again - but that's rejected as a duplicate. */
    @Test fun missingFitFile_reimportingTheRideRestoresIt() {
        val s = seededStore(5)
        val (summary, bytes) = Rides.fake(base)
        File(dir, "fit/${summary.id}.fit").delete()
        val src = File(dir, "again.fit").apply { writeBytes(bytes) }
        val res = runBlocking { Importer(s).importFiles(listOf(src)) {} }
        assertNotNull("re-import reported '${res.describe()}' and the ride's FIT file is still missing", runBlocking { s.loadRide(summary.id) })
    }

    // ---- writes before load() -------------------------------------------------------------------

    /**
     * Nothing stops a write before load(): addRides() merges into the empty in-memory map and replaces
     * summaries.json, then load() is a no-op. (AppViewModel can import a shared file while its init
     * load() is still running - MainActivity.handleIncoming calls vm.import() in onCreate.)
     */
    @Test fun addRidesBeforeLoad_doesNotDropExistingRides() {
        seededStore()
        val s = RideStore(dir)
        runBlocking { s.addRides(listOf(Rides.fake(base.plusDays(200)))); s.load() }
        assertEquals("rides left after a write-before-load", 51, s.summaries.value.size)
    }

    // ---- storage errors during sync -------------------------------------------------------------

    /**
     * If storing a downloaded ride fails (disk full, I/O error), Importer.importBytes throws, the
     * engine maps that to UNREADABLE and marks the activity processed: once storage recovers, the sync
     * never downloads those rides again.
     */
    @Test fun storageErrorDuringSync_ridesAreRetriedOnceStorageRecovers() {
        val today = LocalDate.of(2026, 6, 15)
        val server = FakeIntervalsIcu().also { servers += it }
        val starts = (1..6).map { today.minusDays(it * 2L).atTime(8, 0) }
        starts.forEachIndexed { i, st -> server.add(FakeActivity("a$i", "Ride", st, Resp.ok(FakeFit.activity(st)))) }
        val s = RideStore(dir)
        runBlocking {
            s.load()
            s.updateSettings { it.copy(intervalsApiKey = server.apiKey, historyFrom = today.minusDays(40).toString()) }
        }
        val blocker = File(dir, "summaries.json.tmp").apply { mkdirs() } // any write of summaries.json now fails
        val r1 = runBlocking { WorkerWiring.run(s, server.url, today = today) }
        blocker.delete() // storage is back
        val r2 = runBlocking { WorkerWiring.run(s, server.url, today = today) }
        val stored = reopen().summaries.value.keys
        assertEquals(
            "run 1 (storage failing): added=${r1.added} unreadable=${r1.unreadable}; run 2 (storage ok): downloaded=${r2.downloaded} added=${r2.added}; stored=${stored.size}/6",
            starts.map { FakeFit.rideIdFor(it) }.toSet(), stored,
        )
    }

    // ---- a large library ------------------------------------------------------------------------

    /**
     * 2,000 realistic rides. Each ride a sync downloads is stored with its own addRides() call, which
     * re-encodes and rewrites the whole summaries.json - so a 250-ride sync run into a 2,000-ride
     * library writes 250 x the full file.
     */
    @Test fun largeStore_2000Rides_loadTimeJsonSizeAndPerRideWriteCost() {
        val summaries = Rides.realisticSummaries(2000)
        val s = RideStore(dir)
        runBlocking { s.load(); s.addRides(summaries.map { it to ByteArray(16) }) }
        val bytes = File(dir, "summaries.json").length()

        repeat(2) { reopen() } // warm-up
        val t0 = System.nanoTime(); val r = reopen(); val loadMs = (System.nanoTime() - t0) / 1e6
        assertEquals(2000, r.summaries.value.size)

        // A 250-ride sync run stores rides one at a time; summaries.json is now rewritten in batches,
        // so measure the real cost of that run rather than assuming one full rewrite per ride.
        val extra = Rides.realisticSummaries(2250).takeLast(250)
        val writesBefore = File(dir, "summaries.json").lastModified()
        val t1 = System.nanoTime()
        var rewrites = 0
        runBlocking {
            extra.forEach {
                val before = File(dir, "summaries.json").length() to File(dir, "summaries.json").lastModified()
                r.addRides(listOf(it to ByteArray(16)))
                if ((File(dir, "summaries.json").length() to File(dir, "summaries.json").lastModified()) != before) rewrites++
            }
            r.flush(); rewrites++
        }
        val perRideMs = (System.nanoTime() - t1) / 1e6 / extra.size
        val perRunMb = rewrites * bytes / 1e6
        check(writesBefore >= 0)
        println("LARGE STORE: summaries.json=${bytes / 1024} KiB (${bytes / 2000} B/ride), load=${"%.0f".format(loadMs)} ms, " +
            "addRides(1 ride)=${"%.1f".format(perRideMs)} ms, 250-ride sync run rewrites ~${"%.0f".format(perRunMb)} MB, " +
            "~${"%.1f".format(perRideMs * 250 / 1000)} s of JSON rewriting")
        assertTrue("load() of 2,000 rides took $loadMs ms", loadMs < 3000)
        assertTrue(
            "storing one synced ride into a 2,000-ride library costs ${"%.1f".format(perRideMs)} ms and rewrites ${bytes / 1024} KiB; " +
                "a 250-ride run rewrites ~${"%.0f".format(perRunMb)} MB",
            perRunMb < 100,
        )
    }
}
