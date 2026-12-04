package dev.cyclelab.core.coach

import dev.cyclelab.core.fitness.DatedRide
import dev.cyclelab.core.fitness.PmcPoint
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.util.Num
import dev.cyclelab.core.util.Stats
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Planned vs done: matches each adopted week plan ([PlanSnapshot]) to the rides actually ridden.
 *
 * A session counts as done by a ride of the same kind of training on its day or a day either side;
 * a ride of a different kind on its day is a swap; a past day with nothing is missed.
 */
object PlanTracker {
    private const val MAX_HISTORY = 12

    fun evaluate(plans: List<PlanSnapshot>, rides: List<DatedRide>, pmc: List<PmcPoint>, today: Long): PlanCompliance {
        val sorted = plans.distinctBy { it.startDay }.sortedBy { it.startDay }
        val ctlAt = pmc.associate { it.epochDay to it.ctl }
        val weeks = sorted.mapIndexedNotNull { i, p ->
            if (p.startDay > today) return@mapIndexedNotNull null
            // A newer plan adopted mid-week takes over from its first day.
            val end = minOf(p.endDay, sorted.getOrNull(i + 1)?.startDay?.minus(1) ?: Long.MAX_VALUE)
            if (end < p.startDay) return@mapIndexedNotNull null
            evaluateWeek(p, end, rides, ctlAt, today)
        }
        val current = weeks.lastOrNull { !it.finished }
        val history = weeks.filter { it.finished }.reversed().take(MAX_HISTORY)
        return PlanCompliance(current, history, notes(history))
    }

    private fun evaluateWeek(p: PlanSnapshot, end: Long, rides: List<DatedRide>, ctlAt: Map<Long, Double>, today: Long): PlanWeek {
        val sessions = p.sessions.filter { (it.epochDay ?: p.startDay) <= end }
        val inWindow = rides.filter { it.day in p.startDay..minOf(end, today) }
        val used = HashSet<String>()
        val checks = arrayOfNulls<SessionCheck>(sessions.size)
        fun label(r: DatedRide) = "${r.metrics.sessionType.label} · ${(r.summary.movingSec / 60.0).roundToInt()} min"

        // Pass 1: same kind of training, same day first, then a day either side.
        for (offset in listOf(0L, 1L)) for ((i, s) in sessions.withIndex()) {
            if (checks[i] != null) continue
            val day = s.epochDay
            val r = inWindow.firstOrNull { r ->
                r.summary.id !in used && TrainingType.of(r.metrics.sessionType) == s.type &&
                    (day == null || abs(r.day - day) == offset)
            } ?: continue
            used += r.summary.id
            checks[i] = SessionCheck(s, SessionStatus.DONE, r.summary.id, label(r))
        }
        // Pass 2: something else ridden that day.
        for ((i, s) in sessions.withIndex()) {
            if (checks[i] != null) continue
            val day = s.epochDay ?: continue
            val r = inWindow.firstOrNull { it.summary.id !in used && it.day == day } ?: continue
            used += r.summary.id
            checks[i] = SessionCheck(s, SessionStatus.SWAPPED, r.summary.id, label(r))
        }
        val finished = end < today
        val result = sessions.mapIndexed { i, s ->
            checks[i] ?: SessionCheck(s, when {
                finished -> SessionStatus.MISSED
                s.epochDay == null -> SessionStatus.UPCOMING
                s.epochDay < today -> SessionStatus.MISSED
                s.epochDay == today -> SessionStatus.TODAY
                else -> SessionStatus.UPCOMING
            })
        }
        val ctlStart = ctlAt[p.startDay - 1]
        val ctlEnd = ctlAt[end]
        return PlanWeek(
            startDay = p.startDay, endDay = end, finished = finished,
            plannedHours = sessions.sumOf { it.minutes } / 60.0,
            actualHours = inWindow.sumOf { it.summary.movingSec } / 3600.0,
            plannedTss = p.tss * (end - p.startDay + 1) / 7.0,
            actualTss = inWindow.sumOf { it.metrics.tss },
            plannedKey = sessions.count { it.type != TrainingType.ENDURANCE },
            doneKey = result.count { it.status == SessionStatus.DONE && it.session.type != TrainingType.ENDURANCE },
            checks = result,
            extraRides = inWindow.count { it.summary.id !in used },
            ctlChange = if (finished && ctlStart != null && ctlEnd != null) ctlEnd - ctlStart else null,
        )
    }

    private fun notes(history: List<PlanWeek>): List<String> = buildList {
        val recent = history.take(8)
        if (recent.size < 3) return@buildList
        val sessionsPct = (recent.sumOf { w -> w.checks.count { it.status == SessionStatus.DONE } }.toDouble() /
            recent.sumOf { it.checks.size }.coerceAtLeast(1) * 100).roundToInt()
        val hoursPct = (recent.sumOf { it.actualHours } / recent.sumOf { it.plannedHours }.coerceAtLeast(0.1) * 100).roundToInt()
        add("Planned vs done, last ${recent.size} weeks: $sessionsPct% of sessions as planned and $hoursPct% of the planned hours.")
        val followed = history.filter { it.completion >= 0.8 && it.ctlChange != null }
        val notFollowed = history.filter { it.completion < 0.8 && it.ctlChange != null }
        if (followed.size >= 3 && notFollowed.size >= 3) {
            val a = followed.map { it.ctlChange!! }.average()
            val b = notFollowed.map { it.ctlChange!! }.average()
            add("Weeks you followed the plan (80%+ of sessions) changed fitness by ${Num.signed(a, 1)} CTL on average, against ${Num.signed(b, 1)} in the other weeks.")
        }
    }

    /**
     * If the last few finished plans consistently asked for more time than you rode (under 75% of
     * planned hours), the hours you actually manage (+10% room to grow); otherwise null.
     */
    fun achievableHours(c: PlanCompliance): Double? {
        val recent = c.history.take(4)
        if (recent.size < 3) return null
        val ratio = Stats.median(recent.map { it.hoursRatio })
        if (ratio >= 0.75) return null
        return (Stats.median(recent.map { it.actualHours }) * 1.1).coerceAtLeast(2.0)
    }
}
