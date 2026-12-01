package dev.cyclelab.app.integration

import dev.cyclelab.app.data.RideStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate

/**
 * Budget/continuation: many short runs (SyncWorker's MAX_PER_RUN pattern, smaller budget), a fresh
 * RideStore per run (process restart), days passing and new rides arriving between runs, and a
 * process killed mid-run. Uses the worker's exact wiring (see [WorkerWiring]).
 */
class SyncContinuationTest {
    private val dir: File = Files.createTempDirectory("cont").toFile()
    private val server = FakeIntervalsIcu()
    private val day0 = LocalDate.of(2026, 11, 20)
    private val season = FakeSeason(day0).also { it.installOn(server) }

    @After fun cleanUp() { server.close(); dir.deleteRecursively() }

    private fun freshStore() = RideStore(dir).also { runBlocking { it.load() } }

    private fun connect() = runBlocking {
        freshStore().updateSettings { it.copy(intervalsApiKey = server.apiKey, historyFrom = season.historyFrom.toString(), autoSync = false) }
    }

    @Test fun smallBudget_manyRestartedRuns_newRidesArriving_noGapsNoDuplicates() {
        connect()
        var today = day0
        val late = ArrayList<String>()
        var runs = 0
        while (runs < 40) {
            runs++
            val rep = runBlocking { WorkerWiring.run(freshStore(), server.url, maxPerRun = 37, today = today) }
            // a day passes; a new ride, plus one uploaded late for a week ago
            today = today.plusDays(1)
            if (runs <= 5) {
                val st = today.atTime(7, 30); val lateSt = today.minusDays(7).atTime(12, 0)
                server.add(FakeActivity("new$runs", "Ride", st, Resp.ok(FakeFit.activity(st))))
                server.add(FakeActivity("late$runs", "Ride", lateSt, Resp.ok(FakeFit.activity(lateSt))))
                late += FakeFit.rideIdFor(st); late += FakeFit.rideIdFor(lateSt)
            }
            if (!rep.incomplete && runs > 5) break
        }
        val store = freshStore()
        val expected = season.expectedRides() + late
        assertEquals("missing", emptySet<String>(), expected - store.summaries.value.keys)
        assertEquals(expected, store.summaries.value.keys)
        assertEquals(expected, Disk.fitIds(dir))
        val ids = Disk.summaryIds(dir)
        assertEquals(ids.size, ids.toSet().size)
        val twice = server.downloadsOk.groupingBy { it }.eachCount().filterValues { it > 1 }
        assertEquals("downloaded more than once", emptyMap<String, Int>(), twice)
        assertTrue("took $runs runs", runs in 8..40)
    }

    /** Process killed mid-run (an Error escapes the engine): at most one checkpoint interval is re-downloaded, nothing is lost. */
    @Test fun processKilledMidRun_resumesWithNothingLost() {
        connect()
        var imports = 0
        val killed = runCatching {
            runBlocking { WorkerWiring.run(freshStore(), server.url, maxPerRun = 250, today = day0) { if (++imports == 25) throw Error("process killed") } }
        }
        assertTrue(killed.isFailure)
        val storedBeforeResume = freshStore().summaries.value.keys
        assertTrue(storedBeforeResume.size in 20..24) // 24 imports, minus duplicates/non-rides among them
        server.resetCounters()
        var n = 0
        while (n++ < 10 && runBlocking { WorkerWiring.run(freshStore(), server.url, maxPerRun = 250, today = day0) }.incomplete) Unit
        val store = freshStore()
        assertEquals(season.expectedRides(), store.summaries.value.keys)
        assertEquals(season.expectedRides(), Disk.fitIds(dir))
        val refetched = server.downloadsOk.filter { FakeFit.rideIdFor(server.byId(it).start) in storedBeforeResume }
        assertTrue("re-downloaded ${refetched.size} rides stored before the kill (checkpoint every 10)", refetched.size in 1..9)
    }
}
