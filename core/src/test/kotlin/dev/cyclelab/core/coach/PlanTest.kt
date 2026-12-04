package dev.cyclelab.core.coach

import dev.cyclelab.core.Synth
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.util.EpochDays
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Scheduling, structured workouts and planned-vs-done. */
class PlanTest {
    private val start = LocalDate.of(2025, 1, 6) // Monday
    private val settings = AthleteSettings(zoneId = "UTC", weightKg = 72.0)
    private fun at(d: LocalDate) = d.atTime(7, 30).toInstant(ZoneOffset.UTC)
    private val cp = 250.0
    private fun endurance(min: Int) = (0 until min / 5).map { 300 to (cp * listOf(0.6, 0.68, 0.72, 0.65)[it % 4]).toInt() }
    private fun threshold() = listOf(900 to 150, 1200 to 250, 300 to 125, 1200 to 250, 900 to 150)

    private fun season(weeks: Int): List<RideSummary> = (0 until weeks).flatMap { w ->
        listOf(1, 3, 5, 6).map { dow ->
            val day = start.plusWeeks(w.toLong()).plusDays(dow.toLong())
            RideAnalyzer.summarize(
                when (dow) { 6 -> Synth.testRide(at(day), cp); 3 -> Synth.ride(at(day), threshold()); else -> Synth.ride(at(day), endurance(90)) }
            )
        }
    }
    private val rides by lazy { season(16) }
    private val today = start.plusWeeks(16)

    private fun sess(type: TrainingType, title: String = type.label, min: Int = 60) = PlannedSession(type, title, "", min)

    @Test
    fun scheduleSpreadsKeySessionsAndPutsTheLongRideAtTheWeekend() {
        for (startDow in 0..6) {
            val startDay = start.plusDays(startDow.toLong()).toEpochDay()
            val plan = CoachAnalyzer.schedule(
                listOf(sess(TrainingType.THRESHOLD), sess(TrainingType.VO2MAX), sess(TrainingType.ENDURANCE, "Long ride", 180),
                    sess(TrainingType.ENDURANCE), sess(TrainingType.ENDURANCE)),
                startDay,
            )
            assertEquals(5, plan.size)
            assertTrue(plan.all { it.epochDay!! in startDay until startDay + 7 })
            assertEquals(5, plan.map { it.epochDay }.distinct().size, "one session a day")
            val long = plan.single { it.title == "Long ride" }
            assertEquals(6, EpochDays.dayOfWeek(long.epochDay!!), "long ride on Saturday (start dow $startDow)")
            val hard = plan.filter { it.type in setOf(TrainingType.THRESHOLD, TrainingType.VO2MAX) || it.title == "Long ride" }.map { it.epochDay!! }.sorted()
            assertTrue(hard.zipWithNext().all { (a, b) -> b - a >= 2 }, "no back-to-back hard days: $hard (start dow $startDow)")
        }
    }

    @Test
    fun coachSessionsHaveDaysAndStructuredWorkoutsThatMatchTheirLength() {
        val coach = assertNotNull(FitnessAnalyzer.analyze(rides, settings, today = today).coach)
        val ss = coach.week.sessions
        assertTrue(ss.isNotEmpty())
        val t = today.toEpochDay()
        assertTrue(ss.all { it.epochDay != null && it.epochDay!! in t..t + 7 })
        for (s in ss) {
            if (s.type == TrainingType.RACING) continue
            assertTrue(s.workout.isNotEmpty(), "${s.title} has steps")
            val sec = CoachAnalyzer.workoutSeconds(s.workout)
            assertTrue(abs(sec - s.minutes * 60) <= 60, "${s.title}: ${sec / 60} min of steps vs ${s.minutes} planned")
            assertTrue(s.workout.flatMap { it.steps }.all { it.lowPct in 30..200 && it.highPct >= it.lowPct })
        }
        assertNotNull(coach.readiness)
    }

    @Test
    fun alreadyRiddenTodayMeansThePlanStartsTomorrow() {
        val lastRideDay = LocalDate.ofEpochDay(EpochDays.fromIso(java.time.Instant.ofEpochSecond(rides.last().startEpochSec).toString())!!)
        val coach = FitnessAnalyzer.analyze(rides, settings, today = lastRideDay).coach!!
        assertTrue(coach.week.sessions.all { it.epochDay!! > lastRideDay.toEpochDay() })
    }

    @Test
    fun plannedVsDoneMatchesRidesToSessions() {
        val first = today.minusWeeks(2).toEpochDay() // a Monday; rides are Tue (end), Thu (threshold), Sat (end), Sun (test)
        val plan = PlanSnapshot(first, listOf(
            sess(TrainingType.ENDURANCE, min = 90).copy(epochDay = first + 1),       // Tue: endurance ridden -> done
            sess(TrainingType.THRESHOLD, min = 75).copy(epochDay = first + 2),       // Wed: threshold ridden Thu -> done (±1 day)
            sess(TrainingType.VO2MAX, min = 60).copy(epochDay = first + 4),          // Fri: nothing that day or near -> missed
            sess(TrainingType.TEMPO_SWEET_SPOT, min = 60).copy(epochDay = first + 6), // Sun: test ride is a different kind -> swapped
        ), hours = 4.75, tss = 300.0)
        val plan2 = plan.copy(startDay = first + 7, sessions = plan.sessions.map { it.copy(epochDay = it.epochDay!! + 7) })
        val pc = FitnessAnalyzer.analyze(rides, settings, today = today, plans = listOf(plan, plan2)).coach!!.compliance!!
        assertNull(pc.current)
        assertEquals(2, pc.history.size)
        val w = pc.history.last()
        assertEquals(listOf(SessionStatus.DONE, SessionStatus.DONE, SessionStatus.MISSED, SessionStatus.SWAPPED), w.checks.map { it.status }, w.checks.toString())
        assertEquals(1, w.doneKey); assertEquals(3, w.plannedKey)
        assertEquals(1, w.extraRides) // Saturday's endurance wasn't planned
        assertTrue(w.actualHours > 4)
        assertNotNull(w.ctlChange)
    }

    @Test
    fun aPlanInProgressShowsTodayAndUpcoming() {
        val t = today.toEpochDay()
        val plan = PlanSnapshot(t - 1, listOf(
            sess(TrainingType.VO2MAX).copy(epochDay = t - 1), // Sunday: the test ride isn't VO2max work
            sess(TrainingType.THRESHOLD).copy(epochDay = t),
            sess(TrainingType.ENDURANCE).copy(epochDay = t + 2),
        ), 3.0, 200.0)
        val cur = FitnessAnalyzer.analyze(rides, settings, today = today, plans = listOf(plan)).coach!!.compliance!!.current!!
        assertEquals(listOf(SessionStatus.SWAPPED, SessionStatus.TODAY, SessionStatus.UPCOMING), cur.checks.map { it.status })
        assertTrue(!cur.finished)
    }

    @Test
    fun consistentlyUnderdonePlansShrinkTheNextOne() {
        val t = today.toEpochDay()
        // Four past plans each asking for 20 h; the rider does ~5.5 h a week.
        val plans = (1..4).map { k ->
            val s = t - 7L * k
            PlanSnapshot(s, (0 until 7).map { sess(TrainingType.ENDURANCE, min = 170).copy(epochDay = s + it) }, 20.0, 1000.0)
        }
        val plain = FitnessAnalyzer.analyze(rides, settings, today = today).coach!!
        val adjusted = FitnessAnalyzer.analyze(rides, settings, today = today, plans = plans).coach!!
        assertTrue(adjusted.week.hours <= plain.week.hours, "${plain.week.hours} -> ${adjusted.week.hours}")
        assertTrue(adjusted.week.rationale.any { "sized to what you've been managing" in it } || adjusted.week.hours == plain.week.hours)
        assertTrue(adjusted.compliance!!.notes.first().startsWith("Planned vs done"))
    }
}
