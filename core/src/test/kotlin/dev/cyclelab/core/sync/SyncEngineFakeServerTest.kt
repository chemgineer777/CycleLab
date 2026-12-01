package dev.cyclelab.core.sync

import java.io.IOException
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end tests of SyncEngine + IntervalsIcuClient against a fake intervals.icu HTTP server
 * serving fabricated FIT files. All of these pass; see SyncEngineKnownBugsTest for the failures.
 */
class SyncEngineFakeServerTest {
    private val today: LocalDate = LocalDate.now()
    private val server = FakeIntervalsIcu()
    private val season = FakeSeason(today).also { it.installOn(server) }
    private val h = SyncHarness(server, today)
    private val opts = SyncOptions(historyFrom = season.historyFrom)

    @AfterTest fun stop() = server.close()

    private fun assertNoDoubleDownloads() {
        val dupes = server.downloadsOk.groupingBy { it }.eachCount().filterValues { it > 1 }
        assertTrue(dupes.isEmpty(), "downloaded more than once: $dupes")
    }

    private fun assertImportedExactly(expected: Set<String>) {
        val missing = expected - h.rides.keys
        val extra = h.rides.keys - expected
        assertTrue(missing.isEmpty(), "missed ${missing.size} rides: ${missing.take(10)}")
        assertTrue(extra.isEmpty(), "imported out-of-range rides: ${extra.take(10)}")
    }

    @Test fun firstSyncGetsRecentAndBackfillsAllHistoryInOneRun() {
        val r = h.run(opts)
        assertFalse(r.incomplete); assertTrue(r.historyComplete); assertNull(r.state.lastError)
        assertImportedExactly(season.expectedRides())
        assertEquals(season.expectedAttempts(), server.downloadAttempts.toSet(), "attempted exactly the in-range cycling ids")
        assertNoDoubleDownloads()
        // Run / EBikeRide filtered from the listing, never downloaded; nothing before historyFrom fetched.
        assertFalse("i2001" in server.downloadAttempts); assertFalse("i2002" in server.downloadAttempts)
        assertTrue(server.downloadAttempts.none { id -> !season.inRange(server.byId(id)) })
        // Special outcomes.
        assertEquals(ImportOutcome.NOT_CYCLING, h.outcomes["i2003"])
        assertEquals(ImportOutcome.UNREADABLE, h.outcomes["i2004"])
        assertEquals(ImportOutcome.DUPLICATE, h.outcomes["i2005"])
        assertEquals(ImportOutcome.ADDED, h.outcomes["i2008"])
        assertEquals(setOf("i2006", "i2007"), r.state.unavailableIds)
        assertEquals(2, r.unavailable); assertEquals(1, r.duplicates); assertEquals(1, r.notCycling); assertEquals(1, r.unreadable)
        // 429 Retry-After: 2 honoured through the injected sleeper.
        assertEquals(listOf(2000L), h.sleeps)
        // Request count: 1 recent listing + ceil((730-30)/120) = 6 history windows.
        assertEquals(7, server.listCalls.size, "listing calls: ${server.listCalls}")
        assertEquals(today.minusDays(30) to today.plusDays(1), server.listCalls.first())
        assertEquals(season.historyFrom, server.listCalls.last().first)
        assertEquals(season.historyFrom.toEpochDay(), r.state.backfilledToDay)
        assertEquals(today.toEpochDay(), r.state.lastRecentSyncDay)
    }

    @Test fun backfillWindowsAreContiguousAndOverlapByTheBoundaryDay() {
        h.run(opts)
        val windows = server.listCalls.drop(1)
        assertEquals(today.minusDays(30), windows.first().second, "history starts where recent pass started")
        windows.zipWithNext().forEach { (newer, older) -> assertEquals(newer.first, older.second, "gap/overlap between $newer and $older") }
        windows.forEach { (o, n) -> assertTrue(n.toEpochDay() - o.toEpochDay() <= 120) }
    }

    @Test fun boundaryRidesNotSkippedEvenIfServerTreatsNewestAsMidnight() {
        server.strictNewestMidnight = true
        val r = h.run(opts)
        assertTrue(r.historyComplete)
        // The 00:30 ride "tomorrow" is outside [.., tomorrow 00:00] - it must arrive on the next day's run.
        val tomorrow = FakeFit.rideIdFor(today.plusDays(1).atTime(0, 30))
        assertImportedExactly(season.expectedRides() - tomorrow)
        h.today = today.plusDays(1); h.run(opts)
        assertImportedExactly(season.expectedRides())
        assertNoDoubleDownloads()
    }

    @Test fun idleRerunIsOneListingAndNoDownloads() {
        h.run(opts); server.resetCounters()
        val r = h.run(opts)
        // Every run re-lists the last 30 days (recheckDays) to catch late uploads: still one call.
        assertEquals(listOf(today.minusDays(30) to today.plusDays(1)), server.listCalls.toList())
        assertTrue(server.downloadAttempts.isEmpty())
        assertEquals(0, r.added); assertFalse(r.incomplete); assertTrue(r.historyComplete)
    }

    @Test fun rerunDownloadsOnlyNewRides() {
        h.run(opts); server.resetCounters()
        h.today = today.plusDays(2)
        val new1 = season.ride(today.plusDays(2).atTime(9, 0)).also(server::add)
        val new2 = season.ride(today.plusDays(1).atTime(17, 45), type = "VirtualRide").also(server::add)
        season.ride(today.plusDays(2).atTime(12, 0), type = "Run", sport = com.garmin.fit.Sport.RUNNING).also(server::add)
        val r = h.run(opts)
        assertEquals(setOf(new1.id, new2.id), server.downloadAttempts.toSet())
        assertEquals(2, r.added)
        assertEquals(1, server.listCalls.size)
        assertEquals(today.plusDays(2).toEpochDay(), r.state.lastRecentSyncDay)
    }

    @Test fun lateUploadInsideOverlapIsPickedUp() {
        h.run(opts)
        h.today = today.plusDays(1)
        val late = season.ride(today.minusDays(2).atTime(20, 15)).also(server::add) // dated before last sync, within 3-day overlap
        h.run(opts)
        assertTrue(FakeFit.rideIdFor(late.start) in h.rides)
    }

    @Test fun transientFailureMidBackfillIsRetriedNextRunAndNotLost() {
        val flaky = season.ride(today.minusDays(450).atTime(18, 9), type = "VirtualRide").also(server::add)
        flaky.script.add(Resp.status(500, "Internal Server Error"))
        val r1 = h.run(opts)
        assertTrue(r1.incomplete); assertFalse(r1.historyComplete); assertEquals(1, r1.transientFailures)
        assertTrue(r1.state.backfilledToDay!! > flaky.date.toEpochDay(), "cursor must not pass the failed ride")
        assertNull(r1.state.lastError)
        val r2 = h.run(opts)
        assertTrue(r2.historyComplete); assertFalse(r2.incomplete)
        assertEquals(ImportOutcome.ADDED, h.outcomes[flaky.id])
        assertImportedExactly(season.expectedRides() + FakeFit.rideIdFor(flaky.start))
        assertNoDoubleDownloads()
    }

    @Test fun maxDownloadsBudgetAcrossManyRunsCompletesWithNoGaps() {
        val budget = SyncOptions(historyFrom = season.historyFrom, maxDownloads = 9)
        var runs = 0
        var day = today
        val added = mutableSetOf<String>()
        while (runs < 200) {
            if (runs % 3 == 2) {
                day = day.plusDays(1); h.today = day
                if (runs % 2 == 0) added += FakeFit.rideIdFor(season.ride(day.atTime(7, 7)).also(server::add).start)
            }
            val r = h.run(budget); runs++
            assertTrue(r.downloaded <= 9)
            if (r.historyComplete && !r.incomplete) break
        }
        val expected = season.activities.filter { it.type in season.cyclingTypes && !it.date.isBefore(season.historyFrom) && !it.date.isAfter(day.plusDays(1)) }
            .filter { it.id !in setOf("i2003", "i2004", "i2005", "i2006", "i2007") }.map { FakeFit.rideIdFor(it.start) }.toSet()
        assertImportedExactly(expected)
        assertTrue(added.all { it in h.rides })
        assertNoDoubleDownloads()
        val needed = (server.downloadsOk.size + 8) / 9
        assertTrue(runs <= needed + 2, "took $runs runs for ${server.downloadsOk.size} downloads")
        // Listing calls stay proportional to runs + windows, no storms.
        assertTrue(server.listCalls.size <= runs * 2 + 8, "${server.listCalls.size} listings in $runs runs")
    }

    @Test fun badKeyStopsImmediatelyAndReportsError() {
        val bad = SyncHarness(server, today, apiKey = "wrong-key")
        val r = bad.run(opts)
        assertTrue(r.incomplete); assertFalse(r.historyComplete)
        assertNotNull(r.state.lastError); assertTrue("401" in r.state.lastError!!, r.state.lastError)
        assertEquals(1, server.authFailures); assertTrue(server.downloadAttempts.isEmpty())
        assertNull(r.state.lastRecentSyncDay); assertNull(r.state.backfilledToDay)
        assertTrue(bad.sleeps.isEmpty(), "401 must not be retried")
    }

    @Test fun keyRevokedMidSyncAbortsWithoutAdvancingCursors() {
        h.run(opts)
        h.today = today.plusDays(1)
        val a = season.ride(today.plusDays(1).atTime(6, 0)).also(server::add)
        val b = season.ride(today.atTime(23, 0)).also(server::add)
        b.script.add(Resp.status(401, "revoked"))
        server.resetCounters()
        val before = h.state
        val r = h.run(opts)
        assertNotNull(r.state.lastError); assertTrue(r.incomplete)
        assertEquals(before.lastRecentSyncDay, r.state.lastRecentSyncDay)
        assertEquals(listOf(a.id, b.id), server.downloadAttempts.toList(), "stops at the 401")
        assertTrue(a.id in r.state.processedIds)
        // Next run with the key fixed picks up b.
        val r2 = h.run(opts)
        assertNull(r2.state.lastError); assertTrue(b.id in r2.state.processedIds)
    }

    @Test fun movingHistoryFromEarlierAfterCompletionResumesBackfill() {
        assertTrue(h.run(opts).historyComplete)
        server.resetCounters()
        val earlier = season.historyFrom.minusDays(200)
        val r = h.run(SyncOptions(historyFrom = earlier))
        assertTrue(r.historyComplete); assertEquals(earlier.toEpochDay(), r.state.backfilledToDay)
        val expectedNew = season.expectedAttempts(earlier, season.historyFrom.minusDays(1))
        assertEquals(expectedNew, server.downloadAttempts.toSet(), "only the newly in-range rides")
        assertEquals(1 + 2, server.listCalls.size) // recent + ceil(200/120)
        assertImportedExactly(season.expectedRides(earlier))
    }

    @Test fun syncStateSurvivesJsonRoundTrip() {
        h.run(SyncOptions(historyFrom = season.historyFrom, maxDownloads = 50))
        val st = h.state
        assertTrue(st.processedIds.isNotEmpty()); assertNotNull(st.lastRecentSyncDay)
        val full = st.copy(unavailableIds = setOf("i2006"), backfilledToDay = 123L, lastRunEpochSec = 99L, lastError = "boom \"quoted\" ü")
        val json = SyncHarness.json
        assertEquals(full, json.decodeFromString(SyncState.serializer(), json.encodeToString(SyncState.serializer(), full)))
        // Old/partial files and unknown keys still load.
        assertEquals(SyncState(), json.decodeFromString(SyncState.serializer(), "{}"))
        assertEquals(SyncState(lastRecentSyncDay = 5), json.decodeFromString(SyncState.serializer(), """{"lastRecentSyncDay":5,"future":true}"""))
    }

    @Test fun checkpointedStateLetsAnInterruptedRunResume() {
        // Simulate a crash: run with a budget, then throw away everything except the last checkpoint.
        h.run(SyncOptions(historyFrom = season.historyFrom, maxDownloads = 25))
        val saved = h.stateJson
        val fresh = SyncHarness(server, today).apply { stateJson = saved; rides.putAll(h.rides) }
        val r = fresh.run(opts)
        assertTrue(r.historyComplete)
        assertEquals(season.expectedRides(), fresh.rides.keys)
    }
}

/** IntervalsIcuClient against the fake server, with an injected sleeper. */
class IntervalsIcuClientFakeServerTest {
    private val today = LocalDate.now()
    private val server = FakeIntervalsIcu()
    private val sleeps = ArrayList<Long>()
    private val client = IntervalsIcuClient("0", server.apiKey, server.url + "/", sleeper = { sleeps += it })

    @AfterTest fun stop() = server.close()

    private fun act(id: String, type: String = "Ride", vararg script: Resp) =
        FakeActivity(id, type, today.atTime(10, id.hashCode().mod(60)), Resp.ok(FakeFit.activity(today.atTime(10, id.hashCode().mod(60)))), ArrayDeque(script.toList())).also(server::add)

    @Test fun listsOnlyCyclingTypes() {
        listOf("Ride", "VirtualRide", "GravelRide", "MountainBikeRide", "TrackRide", "EBikeRide", "EMountainBikeRide", "Run", "Walk", "Swim", "NordicSki")
            .forEachIndexed { i, t -> server.add(FakeActivity("i$i", t, today.atTime(8, i), Resp.status(404))) }
        val got = client.listRides(today, today).map { it.type }.toSet()
        assertEquals(setOf("Ride", "VirtualRide", "GravelRide", "MountainBikeRide", "TrackRide"), got)
        assertEquals(today to today, server.listCalls.single())
    }

    @Test fun downloadReturnsGzipBytesUntouched() {
        val gz = FakeFit.activity(today.atTime(5, 0), gzip = true)
        server.add(FakeActivity("i9", "Ride", today.atTime(5, 0), Resp.ok(gz)))
        assertTrue(gz.contentEquals(client.downloadOriginal("i9")))
    }

    @Test fun honoursRetryAfterOn429() {
        act("i1", "Ride", Resp.status(429, headers = mapOf("Retry-After" to "7")))
        client.downloadOriginal("i1")
        assertEquals(listOf(7000L), sleeps); assertEquals(2, server.downloadAttempts.size)
    }

    @Test fun backsOffExponentiallyThenGivesUpOn503() {
        act("i1", "Ride", *Array(4) { Resp.status(503) })
        val e = assertFailsWith<HttpStatusException> { client.downloadOriginal("i1") }
        assertEquals(503, e.code)
        assertEquals(listOf(2000L, 4000L, 8000L), sleeps)
        assertEquals(4, server.downloadAttempts.size)
    }

    @Test fun retryAfterIsCappedAt30Seconds() {
        // Documented behaviour: a server asking for 1 hour gets retried after 30 s (and up to 3 times).
        act("i1", "Ride", Resp.status(429, headers = mapOf("Retry-After" to "3600")))
        client.downloadOriginal("i1")
        assertEquals(listOf(30_000L), sleeps)
    }

    @Test fun http500IsNotRetriedByClientButSurfacesAsIOException() {
        act("i1", "Ride", Resp.status(500))
        val e = assertFailsWith<HttpStatusException> { client.downloadOriginal("i1") }
        assertEquals(500, e.code); assertTrue(sleeps.isEmpty())
        assertTrue(e is IOException)
    }

    @Test fun badKeyIs401WithoutRetry() {
        val bad = IntervalsIcuClient("0", "nope", server.url, sleeper = { sleeps += it })
        val e = assertFailsWith<HttpStatusException> { bad.listRides(today, today) }
        assertEquals(401, e.code); assertTrue(sleeps.isEmpty())
    }
}

/** Pure unit tests of SyncEngine with an in-memory ActivitySource (no HTTP). */
class SyncEngineUnitTest {
    private val today = LocalDate.of(2026, 6, 15)

    private class MemSource(val acts: List<RemoteActivity>) : ActivitySource {
        val lists = ArrayList<Pair<LocalDate, LocalDate>>()
        val downloads = ArrayList<String>()
        val failures = HashMap<String, ArrayDeque<IOException>>()
        var listFailure: IOException? = null
        override fun listRides(oldest: LocalDate, newest: LocalDate): List<RemoteActivity> {
            lists += oldest to newest
            listFailure?.let { throw it }
            return acts.filter { LocalDate.parse(it.startLocal.take(10)) in oldest..newest }
        }
        override fun downloadOriginal(id: String): ByteArray {
            downloads += id
            failures[id]?.removeFirstOrNull()?.let { throw it }
            return id.toByteArray()
        }
    }

    private fun acts(vararg daysAgo: Long) = daysAgo.mapIndexed { i, d -> RemoteActivity("r$i", "Ride", today.minusDays(d).atTime(10, 0).toString()) }

    private fun engine(src: ActivitySource) =
        SyncEngine(src, { _, _ -> ImportOutcome.ADDED }, today = { today }, nowEpochSec = { 0 })

    @Test fun threeConsecutiveTransientFailuresAbortAndKeepCursors() {
        val src = MemSource(acts(1, 2, 3, 4))
        listOf("r0", "r1", "r2").forEach { src.failures[it] = ArrayDeque(listOf(IOException("reset"))) }
        val r = engine(src).run(SyncState(), SyncOptions(historyFrom = today.minusDays(100)))
        assertEquals(listOf("r0", "r1", "r2"), src.downloads)
        assertNotNull(r.state.lastError); assertTrue(r.incomplete)
        assertNull(r.state.lastRecentSyncDay); assertNull(r.state.backfilledToDay)
    }

    @Test fun nonConsecutiveTransientFailuresDoNotAbortButHoldTheCursor() {
        val src = MemSource(acts(1, 2, 3, 4, 5))
        listOf("r0", "r2", "r4").forEach { src.failures[it] = ArrayDeque(listOf(HttpStatusException(500, "boom"))) }
        val r = engine(src).run(SyncState(), SyncOptions(historyFrom = today.minusDays(100)))
        // Transient failures are retried at the next scheduled run, not by an immediate re-queue
        // (so "incomplete", which means "out of budget, continue now", stays false).
        assertNull(r.state.lastError); assertFalse(r.incomplete); assertEquals(3, r.transientFailures)
        assertEquals(setOf("r1", "r3"), r.state.processedIds)
        assertNull(r.state.lastRecentSyncDay)
        val r2 = engine(src).run(r.state, SyncOptions(historyFrom = today.minusDays(100)))
        assertEquals(setOf("r0", "r1", "r2", "r3", "r4"), r2.state.processedIds); assertTrue(r2.historyComplete)
    }

    @Test fun unavailableCodesAreRememberedAndDoNotUseBudget() {
        val src = MemSource(acts(1, 2, 3, 4))
        listOf(403, 404, 410, 422).forEachIndexed { i, c -> src.failures["r$i"] = ArrayDeque(listOf(HttpStatusException(c, "x"))) }
        val r = engine(src).run(SyncState(), SyncOptions(historyFrom = today.minusDays(10), maxDownloads = 1))
        assertEquals(setOf("r0", "r1", "r2", "r3"), r.state.unavailableIds)
        assertFalse(r.incomplete); assertTrue(r.historyComplete)
        val again = engine(src).run(r.state.copy(lastRecentSyncDay = null), SyncOptions(historyFrom = today.minusDays(10)))
        assertEquals(4, src.downloads.size, "unavailable ids are not retried: ${src.downloads}")
        assertEquals(0, again.downloaded)
    }

    @Test fun budgetExactlyMatchingWorkAdvancesCursor() {
        val src = MemSource(acts(1, 2, 3))
        val r = engine(src).run(SyncState(), SyncOptions(historyFrom = today.minusDays(30), maxDownloads = 3))
        assertFalse(r.incomplete); assertTrue(r.historyComplete); assertEquals(3, r.downloaded)
    }

    @Test fun listingFailureAbortsWithError() {
        val src = MemSource(acts(1)).apply { listFailure = IOException("Connection refused") }
        val r = engine(src).run(SyncState(), SyncOptions(historyFrom = today.minusDays(300)))
        assertEquals("Connection refused", r.state.lastError); assertTrue(r.incomplete); assertEquals(1, src.lists.size)
    }

    @Test fun emptyHistoryCostsOneListingPerWindowOnlyOnce() {
        val src = MemSource(emptyList())
        val opts = SyncOptions(historyFrom = today.minusDays(5 * 365))
        val s1 = engine(src).run(SyncState(), opts).state
        assertEquals(1 + (5 * 365 - 30 + 119) / 120, src.lists.size)
        src.lists.clear()
        engine(src).run(s1, opts)
        assertEquals(1, src.lists.size)
    }

    @Test fun recentWindowAfterLongAbsenceCoversTheWholeGap() {
        val src = MemSource(acts(0, 50, 100, 150))
        val st = SyncState(lastRecentSyncDay = today.minusDays(160).toEpochDay(), backfilledToDay = today.minusDays(400).toEpochDay())
        val r = engine(src).run(st, SyncOptions(historyFrom = today.minusDays(400)))
        assertEquals(listOf(today.minusDays(163) to today.plusDays(1)), src.lists)
        assertEquals(setOf("r0", "r1", "r2", "r3"), r.state.processedIds)
    }
}
