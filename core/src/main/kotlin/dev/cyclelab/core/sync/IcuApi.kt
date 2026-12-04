package dev.cyclelab.core.sync

import dev.cyclelab.core.coach.PlannedSession
import dev.cyclelab.core.coach.WorkoutBlock
import dev.cyclelab.core.coach.WorkoutStep
import dev.cyclelab.core.util.EpochDays
import dev.cyclelab.core.wellness.WellnessDay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/** An event already on the intervals.icu calendar. */
data class CalendarEvent(
    val id: String,
    val epochDay: Long,
    val name: String,
    val category: String,
    val externalId: String?,
    val description: String?,
) {
    /** Put there by CycleLab (so it's ours to replace); anything else on the calendar is left alone. */
    val isOurs: Boolean get() = externalId?.startsWith(IcuApi.EXTERNAL_PREFIX) == true || description?.contains(IcuApi.MARKER) == true
}

/** A planned workout to add to the calendar. */
data class NewCalendarEvent(val epochDay: Long, val name: String, val description: String, val movingTimeSec: Int, val externalId: String)

/** A training calendar we can write planned workouts to (intervals.icu, which passes them on to Garmin Connect). */
interface CalendarTarget {
    fun listEvents(oldestDay: Long, newestDay: Long): List<CalendarEvent>
    fun deleteEvent(id: String)
    fun createEvents(events: List<NewCalendarEvent>)
}

/**
 * The parts of the intervals.icu API that are plain data: JSON parsing/building and the workout
 * text format. Pure Kotlin, so it ports to iOS; the HTTP lives in [IntervalsIcuClient].
 */
object IcuApi {
    const val EXTERNAL_PREFIX = "cyclelab-"
    const val MARKER = "Planned by CycleLab"
    private val json = Json { ignoreUnknownKeys = true }

    /** `/api/v1/athlete/{id}/wellness` - one object per day, id = "YYYY-MM-DD". */
    fun parseWellness(body: String): List<WellnessDay> {
        val arr = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonArray
            ?: throw IllegalArgumentException("Unexpected wellness response: ${body.take(80)}")
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val day = (o["id"] as? JsonPrimitive)?.contentOrNull?.let { EpochDays.fromIso(it) } ?: return@mapNotNull null
            fun num(key: String) = (o[key] as? JsonPrimitive)?.doubleOrNull
            WellnessDay(
                epochDay = day,
                hrvMs = num("hrv"),
                restingHr = num("restingHR"),
                sleepHours = num("sleepSecs")?.div(3600.0),
                sleepScore = num("sleepScore"),
                weightKg = num("weight"),
            ).sanitised()
        }.filter { !it.isEmpty }
    }

    /** `/api/v1/athlete/{id}/events` listing. */
    fun parseEvents(body: String): List<CalendarEvent> {
        val arr = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonArray
            ?: throw IllegalArgumentException("Unexpected events response: ${body.take(80)}")
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            fun str(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
            val id = str("id") ?: return@mapNotNull null
            val day = str("start_date_local")?.let { EpochDays.fromIso(it) } ?: return@mapNotNull null
            CalendarEvent(id, day, str("name").orEmpty(), str("category").orEmpty(), str("external_id"), str("description"))
        }
    }

    /** Body for `POST /api/v1/athlete/{id}/events/bulk`. */
    fun eventsJson(events: List<NewCalendarEvent>): String = buildJsonArray {
        events.forEach { e ->
            add(buildJsonObject {
                put("category", "WORKOUT")
                put("type", "Ride")
                put("start_date_local", EpochDays.toIso(e.epochDay) + "T00:00:00")
                put("name", e.name)
                put("description", e.description)
                put("moving_time", e.movingTimeSec)
                put("external_id", e.externalId)
            })
        }
    }.toString()

    /** A session as an intervals.icu workout: a note, then steps it turns into a structured workout. */
    fun workoutText(s: PlannedSession): String = buildString {
        append(s.detail)
        for (b in s.workout) {
            append("\n\n")
            append(if (b.repeats > 1) "${b.label} ${b.repeats}x" else b.label)
            for (st in b.steps) append("\n- ").append(stepText(st))
        }
        append("\n\n").append(MARKER)
    }

    fun stepText(st: WorkoutStep): String {
        val pct = if (st.highPct != st.lowPct) "${st.lowPct}-${st.highPct}%" else "${st.lowPct}%"
        return duration(st.seconds) + (if (st.ramp) " ramp " else " ") + pct
    }

    /** 5400 -> "1h30m", 240 -> "4m", 30 -> "30s". */
    fun duration(sec: Int): String {
        val h = sec / 3600; val m = sec % 3600 / 60; val s = sec % 60
        return buildString {
            if (h > 0) append("${h}h")
            if (m > 0) append("${m}m")
            if (s > 0 || isEmpty()) append("${s}s")
        }
    }

    fun toEvent(s: PlannedSession, index: Int): NewCalendarEvent {
        val day = requireNotNull(s.epochDay) { "Session has no day" }
        val seconds = s.workout.sumOf { b: WorkoutBlock -> b.repeats * b.steps.sumOf { it.seconds } }.takeIf { it > 0 } ?: (s.minutes * 60)
        return NewCalendarEvent(day, s.title, workoutText(s), seconds, "$EXTERNAL_PREFIX${EpochDays.toIso(day)}-$index")
    }
}

data class PublishResult(val added: Int, val replaced: Int)

/**
 * Sends the plan's upcoming sessions to the calendar. Sessions CycleLab sent before for those days
 * are removed first (so re-sending after the plan changes doesn't leave duplicates); everything
 * else on the calendar - your own workouts, races, notes - is never touched.
 */
object PlanPublisher {
    fun publish(target: CalendarTarget, sessions: List<PlannedSession>, fromDay: Long): PublishResult {
        val upcoming = sessions.filter { (it.epochDay ?: -1) >= fromDay }.sortedBy { it.epochDay }
        if (upcoming.isEmpty()) return PublishResult(0, 0)
        val last = maxOf(upcoming.last().epochDay!!, fromDay + 13)
        val ours = target.listEvents(fromDay, last).filter { it.isOurs && it.epochDay >= fromDay }
        ours.forEach { target.deleteEvent(it.id) }
        target.createEvents(upcoming.mapIndexed { i, s -> IcuApi.toEvent(s, i) })
        return PublishResult(upcoming.size, ours.size)
    }
}
