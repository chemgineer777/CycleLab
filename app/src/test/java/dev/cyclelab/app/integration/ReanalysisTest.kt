package dev.cyclelab.app.integration

import com.garmin.fit.Sport
import dev.cyclelab.app.data.RideStore
import dev.cyclelab.core.metrics.RideAnalyzer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime

/**
 * Upgrading the app re-analyses rides stored by an older version, from their FIT files:
 * nothing to re-upload, and per-ride fixes reach old rides.
 */
class ReanalysisTest {
    private val dir: File = Files.createTempDirectory("reanalysis").toFile()
    private val base = LocalDateTime.of(2026, 3, 1, 8, 0)

    /** A store as an older app version left it: stale numbers, analysisVersion 0. */
    private fun oldStore(n: Int): Pair<RideStore, List<String>> {
        val s = RideStore(dir)
        val rides = (0 until n).map { Rides.fake(base.plusDays(it.toLong()), seconds = 900) }
        val stale = rides.map { (sum, bytes) -> sum.copy(analysisVersion = 0, maxHr = 999, normalizedPower = 1.0) to bytes }
        runBlocking { s.load(); s.addRides(stale); s.flush() }
        return s to rides.map { it.first.id }
    }

    private fun reopen() = RideStore(dir).also { runBlocking { it.load() } }

    @Test fun outdatedRidesAreRecomputedFromTheirFitFiles() {
        val (_, ids) = oldStore(5)
        val s = reopen()
        assertEquals(5, s.outdatedCount())
        val progress = ArrayList<Pair<Int, Int>>()
        val r = runBlocking { s.reanalyzeOutdated { d, t -> progress += d to t } }
        assertEquals(5, r.updated)
        assertEquals(0, s.outdatedCount())
        for (id in ids) {
            val sum = s.summaries.value.getValue(id)
            assertEquals(RideAnalyzer.ANALYSIS_VERSION, sum.analysisVersion)
            assertTrue("stale max HR replaced (${sum.maxHr})", (sum.maxHr ?: 0) in 1..230)
            assertTrue("stale NP replaced (${sum.normalizedPower})", (sum.normalizedPower ?: 0.0) > 50)
        }
        assertEquals(5 to 5, progress.last())
        // Persisted: a fresh store sees the updated summaries and has nothing left to do.
        val again = reopen()
        assertEquals(0, again.outdatedCount())
        assertEquals(ids.toSet(), again.summaries.value.keys)
    }

    @Test fun secondRunIsANoOp() {
        oldStore(3)
        val s = reopen()
        runBlocking { s.reanalyzeOutdated() }
        val r = runBlocking { s.reanalyzeOutdated() }
        assertEquals(RideStore.ReanalysisResult(0, 0, 0), r)
    }

    @Test fun fileThatIsNotARideIsSetAsideNotDeleted() {
        val (s0, _) = oldStore(2)
        // An old version imported a run as a ride.
        val runStart = base.plusDays(10)
        val runBytes = FakeFit.activity(runStart, sport = Sport.RUNNING, seconds = 900)
        val bike = Rides.fake(runStart, seconds = 900).first // same start time -> same id
        runBlocking { s0.addRides(listOf(bike.copy(analysisVersion = 0) to runBytes)); s0.flush() }
        val s = reopen()
        val r = runBlocking { s.reanalyzeOutdated() }
        assertEquals(1, r.removed)
        assertFalse(bike.id in s.summaries.value)
        assertTrue("the original file is kept", File(dir, "fit/excluded/${bike.id}.fit").exists())
        // ...and isn't resurrected by the load-time rebuild from fit/.
        assertFalse(bike.id in reopen().summaries.value)
    }

    @Test fun rideWhoseFitFileIsMissingKeepsItsSummary() {
        val (_, ids) = oldStore(3)
        File(dir, "fit/${ids[0]}.fit").delete()
        val s = reopen()
        val r = runBlocking { s.reanalyzeOutdated() }
        assertEquals(2, r.updated)
        assertEquals(1, r.unchanged)
        assertEquals(3, s.summaries.value.size)
        assertEquals("not retried every launch", 0, s.outdatedCount())
    }

    @Test fun rideDeletedDuringReanalysisStaysDeleted() {
        oldStore(20)
        val s = reopen()
        runBlocking {
            s.reanalyzeOutdated { done, _ -> if (done == 16) runBlocking { s.deleteAll() } }
        }
        assertTrue("deleted rides not resurrected: ${s.summaries.value.size}", s.summaries.value.isEmpty())
    }
}
