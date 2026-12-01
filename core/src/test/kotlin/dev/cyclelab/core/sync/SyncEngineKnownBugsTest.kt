package dev.cyclelab.core.sync

import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import java.io.IOException
import java.net.ServerSocket
import java.time.LocalDate
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Each test here reproduces a real bug found with the fake intervals.icu server and FAILS against the
 * current code. They assert the correct behaviour, so they turn green once the bug is fixed.
 */
class SyncEngineKnownBugsTest {
    private val today: LocalDate = LocalDate.now()
    private val server = FakeIntervalsIcu()
    private val season = FakeSeason(today).also { it.installOn(server) }
    private val h = SyncHarness(server, today)
    private val opts = SyncOptions(historyFrom = season.historyFrom)

    @AfterTest fun stop() = server.close()

    /** A gzip header followed by garbage (or a gzip stream cut short) - e.g. a damaged original on the server. */
    private val corruptGzip = byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0, 0, 3) + "not deflate data".repeat(10).toByteArray()

    // ---- HIGH: corrupt .fit.gz crashes the whole sync, forever ------------------------------------

    @Test fun fitParserReturnsFailedForCorruptGzip() {
        // FitParser.parse only wraps decode() in try/catch; GZIPInputStream is outside it, so a bad
        // gzip throws ZipException/EOFException instead of returning ParseResult.Failed.
        val res = runCatching { FitParser.parse(corruptGzip) }
        assertTrue(res.isSuccess, "FitParser.parse threw ${res.exceptionOrNull()}")
        assertIs<ParseResult.Failed>(res.getOrThrow())
        val truncated = FakeFit.activity(today.atTime(1, 2), gzip = true).let { it.copyOf(it.size / 2) }
        assertTrue(runCatching { FitParser.parse(truncated) }.isSuccess, "truncated .fit.gz throws")
    }

    @Test fun corruptGzipDownloadIsMarkedUnreadableInsteadOfCrashingTheSync() {
        val bad = season.ride(today.minusDays(100).atTime(18, 20), file = Resp.ok(corruptGzip)).also(server::add)
        repeat(2) { attempt ->
            val r = runCatching { h.run(opts) }
            assertTrue(r.isSuccess, "run #${attempt + 1} threw ${r.exceptionOrNull()} - every future sync dies on ${bad.id}")
        }
        assertEquals(ImportOutcome.UNREADABLE, h.outcomes[bad.id])
        assertTrue(h.state.historyComplete(season.historyFrom))
    }

    // ---- HIGH: one activity that always fails blocks history (and, if recent, all backfill) forever ----

    @Test fun permanentlyFailingActivityDoesNotBlockHistoryBackfillForever() {
        // intervals.icu answers 500 for this one activity every time (broken original on their side).
        val poison = season.ride(today.minusDays(7).atTime(19, 0), file = Resp.status(500, "Internal Server Error")).also(server::add)
        var last: SyncReport? = null
        for (day in 0..60L) { h.today = today.plusDays(day); last = h.run(opts) }
        val st = last!!.state
        assertTrue(
            st.historyComplete(season.historyFrom),
            "after 61 daily runs history is still stuck: backfilledToDay=${st.backfilledToDay?.let(LocalDate::ofEpochDay)}, " +
                "lastRecentSyncDay=${st.lastRecentSyncDay?.let(LocalDate::ofEpochDay)}, poison ${poison.id} attempted " +
                "${server.downloadAttempts.count { it == poison.id }} times, ${h.rides.size}/${season.expectedRides().size} rides imported",
        )
    }

    // ---- MEDIUM: late uploads dated more than overlapDays before the last sync are lost forever --------

    @Test fun rideUploadedLateOutsideOverlapIsEventuallyFetched() {
        h.run(opts)
        // Week-long tour without a phone: the head unit syncs to Garmin -> intervals.icu 10 days late.
        h.today = today.plusDays(1)
        val late = season.ride(today.minusDays(10).atTime(9, 30)).also(server::add)
        for (day in 1..30L) { h.today = today.plusDays(day); h.run(opts) }
        assertTrue(FakeFit.rideIdFor(late.start) in h.rides,
            "ride dated ${late.date} uploaded after the ${today} sync was never listed again (${late.id} attempts: ${server.downloadAttempts.count { it == late.id }})")
    }

    // ---- MEDIUM: a 200 with an HTML body (captive portal / maintenance page) crashes run() -----------

    @Test fun htmlListingResponseIsReportedAsErrorNotThrown() {
        server.listOverride = { _, _ -> Resp(200, "<html><body>Down for maintenance</body></html>".toByteArray(), mapOf("Content-Type" to "text/html")) }
        val r = runCatching { h.run(opts) }
        assertTrue(r.isSuccess, "SyncEngine.run threw ${r.exceptionOrNull()}")
        assertNotNull(r.getOrThrow().state.lastError)
    }

    // ---- LOW/MEDIUM: a 200 with a non-array JSON body is taken as "no rides" and the window is skipped ----

    @Test fun nonArrayJsonListingDoesNotSilentlySkipAWindow() {
        var poisoned = 0
        server.listOverride = { oldest, _ ->
            // One history window answers {"error":...} once (e.g. an upstream proxy error body with status 200).
            if (oldest == today.minusDays(270) && poisoned++ == 0) Resp(200, """{"error":"upstream timeout"}""".toByteArray()) else null
        }
        repeat(3) { h.run(opts) }
        val missing = season.expectedRides() - h.rides.keys
        assertTrue(missing.isEmpty(), "${missing.size} rides in ${today.minusDays(270)}..${today.minusDays(150)} silently skipped")
    }

    // ---- LOW: first "recent" pass ignores historyFrom ------------------------------------------------

    @Test fun nothingBeforeHistoryFromIsDownloaded() {
        val from = today.minusDays(10)
        h.run(SyncOptions(historyFrom = from))
        val early = server.downloadAttempts.map(server::byId).filter { it.date.isBefore(from) }
        assertTrue(early.isEmpty(), "historyFrom=$from but downloaded ${early.size} older rides, e.g. ${early.take(3).map { "${it.id}@${it.date}" }}")
    }

    // ---- MEDIUM: truncated download is accepted as a complete file ----------------------------------

    @Test fun truncatedDownloadIsAnErrorNotAShortFile() {
        val full = FakeFit.activity(today.atTime(6, 6))
        ServerSocket(0).use { ss ->
            thread(isDaemon = true) {
                ss.accept().use { s ->
                    val inp = s.getInputStream().bufferedReader()
                    while (inp.readLine().orEmpty().isNotEmpty()) { /* drain request headers */ }
                    val out = s.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${full.size}\r\n\r\n".toByteArray())
                    out.write(full, 0, full.size / 2) // connection drops half way
                    out.flush()
                }
            }
            val client = IntervalsIcuClient("0", "k", "http://127.0.0.1:${ss.localPort}", sleeper = {})
            val got = runCatching { client.downloadOriginal("i1") }
            if (got.isSuccess) {
                val bytes = got.getOrThrow()
                val parsed = FitParser.parse(bytes)
                fail("Truncated body (${bytes.size}/${full.size} bytes) returned as success; FitParser says $parsed - " +
                    "engine would mark it processed and never re-download")
            }
            assertIs<IOException>(got.exceptionOrNull())
        }
    }
}
