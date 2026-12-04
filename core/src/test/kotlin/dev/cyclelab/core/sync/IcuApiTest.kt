package dev.cyclelab.core.sync

import com.sun.net.httpserver.HttpServer
import dev.cyclelab.core.coach.PlannedSession
import dev.cyclelab.core.coach.WorkoutBlock
import dev.cyclelab.core.coach.WorkoutStep
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.util.EpochDays
import dev.cyclelab.core.wellness.WellnessDay
import dev.cyclelab.core.wellness.WellnessSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetSocketAddress
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IcuApiTest {
    private val d = EpochDays.fromIso("2026-12-07")!!

    @Test
    fun parsesWellness_missingFieldsStayNull_andJunkIsDropped() {
        val body = """[
          {"id":"2026-12-01","restingHR":48,"hrv":62.5,"sleepSecs":27000,"sleepScore":81,"weight":71.2,"ctl":55.1},
          {"id":"2026-12-02","restingHR":null,"hrv":null,"sleepSecs":25200},
          {"id":"2026-12-03","ctl":54.0},
          {"id":"2026-12-04","restingHR":0,"weight":0},
          {"id":"bad","restingHR":50}
        ]"""
        val w = IcuApi.parseWellness(body)
        assertEquals(2, w.size)
        val first = w[0]
        assertEquals(EpochDays.fromIso("2026-12-01"), first.epochDay)
        assertEquals(48.0, first.restingHr); assertEquals(62.5, first.hrvMs); assertEquals(7.5, first.sleepHours)
        assertEquals(81.0, first.sleepScore); assertEquals(71.2, first.weightKg)
        assertNull(w[1].hrvMs); assertNull(w[1].restingHr); assertEquals(7.0, w[1].sleepHours)
    }

    private val vo2 = PlannedSession(
        TrainingType.VO2MAX, "VO2max", "5×4 min at 110–120% FTP", 75, d,
        listOf(
            WorkoutBlock("Warm-up", 1, listOf(WorkoutStep(900, 50, 70, ramp = true))),
            WorkoutBlock("Main set", 5, listOf(WorkoutStep(240, 110, 120), WorkoutStep(240, 50))),
            WorkoutBlock("Cool-down", 1, listOf(WorkoutStep(600, 50))),
        ),
    )

    @Test
    fun workoutTextUsesTheIntervalsIcuStepFormat() {
        val t = IcuApi.workoutText(vo2)
        assertTrue("Warm-up\n- 15m ramp 50-70%" in t, t)
        assertTrue("Main set 5x\n- 4m 110-120%\n- 4m 50%" in t, t)
        assertTrue("Cool-down\n- 10m 50%" in t, t)
        assertTrue(t.endsWith(IcuApi.MARKER))
        assertEquals("1h30m", IcuApi.duration(5400)); assertEquals("30s", IcuApi.duration(30)); assertEquals("2h", IcuApi.duration(7200))
        assertEquals("1m30s", IcuApi.duration(90))
        val e = IcuApi.toEvent(vo2, 0)
        assertEquals((900 + 5 * 480 + 600), e.movingTimeSec)
        assertEquals("cyclelab-2026-12-07-0", e.externalId)
        val json = Json.parseToJsonElement(IcuApi.eventsJson(listOf(e))) as JsonArray
        val o = json.first().jsonObject
        assertEquals("WORKOUT", o["category"]!!.jsonPrimitive.content)
        assertEquals("2026-12-07T00:00:00", o["start_date_local"]!!.jsonPrimitive.content)
        assertEquals("Ride", o["type"]!!.jsonPrimitive.content)
    }

    private class FakeCalendar(initial: List<CalendarEvent>) : CalendarTarget {
        val events = initial.toMutableList()
        val created = ArrayList<NewCalendarEvent>()
        override fun listEvents(oldestDay: Long, newestDay: Long) = events.filter { it.epochDay in oldestDay..newestDay }
        override fun deleteEvent(id: String) { events.removeAll { it.id == id } }
        override fun createEvents(events: List<NewCalendarEvent>) { created += events }
    }

    @Test
    fun publishReplacesOnlyCycleLabsOwnUpcomingWorkouts() {
        val cal = FakeCalendar(listOf(
            CalendarEvent("1", d, "Old VO2", "WORKOUT", "cyclelab-2026-12-07-0", null),
            CalendarEvent("2", d + 1, "Old endurance", "WORKOUT", null, "Ride easy\n\n${IcuApi.MARKER}"),
            CalendarEvent("3", d + 2, "Club ride", "WORKOUT", null, "My own plan"),
            CalendarEvent("4", d - 1, "Yesterday", "WORKOUT", "cyclelab-2026-12-06-0", null),
        ))
        val easy = PlannedSession(TrainingType.ENDURANCE, "Endurance ride", "Z2", 90, d + 3)
        val past = easy.copy(epochDay = d - 2)
        val r = PlanPublisher.publish(cal, listOf(vo2, easy, past), fromDay = d)
        assertEquals(2, r.added); assertEquals(2, r.replaced)
        assertEquals(setOf("3", "4"), cal.events.map { it.id }.toSet(), "your own workout and past ones untouched")
        assertEquals(listOf(d, d + 3), cal.created.map { it.epochDay })
    }

    @Test
    fun clientSpeaksTheRealEndpoints() {
        val seen = Collections.synchronizedList(ArrayList<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().decodeToString()
            seen += "${ex.requestMethod} ${ex.requestURI}" + if (body.isNotEmpty()) " $body" else ""
            assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("API_KEY:k".toByteArray()), ex.requestHeaders.getFirst("Authorization"))
            val resp = when {
                ex.requestURI.path.endsWith("/wellness") -> """[{"id":"2026-12-01","restingHR":50}]"""
                ex.requestURI.path.endsWith("/events") && ex.requestMethod == "GET" ->
                    """[{"id":77,"start_date_local":"2026-12-08T00:00:00","name":"x","category":"WORKOUT","external_id":"cyclelab-a"}]"""
                else -> "{}"
            }.toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong()); ex.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val c = IntervalsIcuClient("0", "k", baseUrl = "http://127.0.0.1:${server.address.port}")
            val w = c.listWellness(d - 7, d)
            assertEquals(50.0, w.single().restingHr)
            val ev = c.listEvents(d, d + 13)
            assertEquals("77", ev.single().id); assertTrue(ev.single().isOurs)
            c.deleteEvent("77")
            c.createEvents(listOf(IcuApi.toEvent(vo2, 0)))
            assertEquals("GET /api/v1/athlete/0/wellness?oldest=2026-11-30&newest=2026-12-07", seen[0])
            assertEquals("GET /api/v1/athlete/0/events?oldest=2026-12-07&newest=2026-12-20&category=WORKOUT", seen[1])
            assertEquals("DELETE /api/v1/athlete/0/events/77", seen[2])
            assertTrue(seen[3].startsWith("POST /api/v1/athlete/0/events/bulk ["), seen[3])
        } finally { server.stop(0) }
    }

    private class FakeWellness(val failAfter: Int = Int.MAX_VALUE) : WellnessSource {
        val calls = ArrayList<LongRange>()
        override fun listWellness(oldestDay: Long, newestDay: Long): List<WellnessDay> {
            if (calls.size >= failAfter) throw IOException("boom")
            calls += oldestDay..newestDay
            return (oldestDay..newestDay).map { WellnessDay(it, restingHr = 50.0) }
        }
    }

    @Test
    fun wellnessSyncFetchesRecentThenBackfillsAndResumesAfterAFailure() {
        val today = d
        val from = today - 3 * 365
        val src = FakeWellness(failAfter = 2)
        val r1 = WellnessSync.run(src, emptyList(), SyncState(), today, from)
        assertEquals("boom", r1.state.wellnessError)
        assertEquals(today - 14 - 365, r1.state.wellnessBackfilledToDay) // recent + one year, then the failure
        val r2 = WellnessSync.run(FakeWellness(), r1.days, r1.state, today, from)
        assertNull(r2.state.wellnessError)
        assertEquals(from, r2.state.wellnessBackfilledToDay)
        assertEquals((from..today + 1).toList(), r2.days.map { it.epochDay }, "every day once, no gaps or duplicates")
        // Once complete, a run only re-reads the last two weeks.
        val src3 = FakeWellness()
        WellnessSync.run(src3, r2.days, r2.state, today, from)
        assertEquals(listOf((today - 14)..(today + 1)), src3.calls)
    }

    @Test
    fun calendarEventParsing() {
        val ev = IcuApi.parseEvents("""[{"id":1,"start_date_local":"2026-12-08T06:00:00","name":"A","category":"WORKOUT"},{"name":"no id"}]""")
        assertEquals(1, ev.size)
        assertEquals(d + 1, assertNotNull(ev.first()).epochDay)
        assertTrue(!ev.first().isOurs)
    }
}
