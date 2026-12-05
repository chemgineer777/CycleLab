package dev.cyclelab.core.coach

import dev.cyclelab.core.Synth
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.report.TextReport
import dev.cyclelab.core.fitness.DatedRide
import dev.cyclelab.core.metrics.AthleteThresholds
import dev.cyclelab.core.metrics.ThresholdMetrics
import dev.cyclelab.core.response.ResponseModel
import dev.cyclelab.core.response.ResponseSim
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The coach on fabricated seasons with known answers. */
class CoachTest {
    private companion object { const val RESPONDER_SEED = 5 }
    private val start = LocalDate.of(2025, 1, 6) // Monday
    private val base = AthleteSettings(zoneId = "UTC", weightKg = 72.0)

    private fun at(d: LocalDate) = d.atTime(7, 30).toInstant(ZoneOffset.UTC)
    private fun warm(cp: Double) = 900 to (cp * 0.6).toInt()
    private fun threshold(cp: Double) = listOf(warm(cp), 1200 to (cp * 1.0).toInt(), 300 to (cp * 0.5).toInt(), 1200 to (cp * 1.0).toInt(), warm(cp))
    private fun vo2(cp: Double) = listOf(warm(cp)) + List(5) { listOf(240 to (cp * 1.15).toInt(), 240 to (cp * 0.5).toInt()) }.flatten() + listOf(warm(cp))
    private fun tempo(cp: Double) = listOf(warm(cp), 2700 to (cp * 0.82).toInt(), warm(cp))
    private fun endurance(cp: Double, min: Int = 90) = (0 until min / 5).map { 300 to (cp * listOf(0.6, 0.68, 0.72, 0.65)[it % 4]).toInt() }

    /** 4 rides a week: 2 sessions of the week's kind, a 90-min endurance ride and a weekly test ride. */
    private fun season(weeks: Int, seed: Int, session: (week: Int, rnd: Random) -> String, cpStep: (week: Int, kind: String, rnd: Random) -> Double): List<RideSummary> {
        val rnd = Random(seed)
        var cp = 250.0
        val out = ArrayList<RideSummary>()
        for (w in 0 until weeks) {
            val kind = session(w, rnd)
            for (dow in listOf(1, 3, 5, 6)) {
                val t = at(start.plusWeeks(w.toLong()).plusDays(dow.toLong()))
                val ride = when {
                    dow == 6 -> Synth.testRide(t, cp)
                    dow == 5 -> Synth.ride(t, endurance(cp))
                    else -> Synth.ride(t, when (kind) { "threshold" -> threshold(cp); "vo2" -> vo2(cp); "tempo" -> tempo(cp); else -> endurance(cp) })
                }
                out += RideAnalyzer.summarize(ride)
            }
            cp *= cpStep(w, kind, rnd)
        }
        return out
    }

    private val steady by lazy { season(20, 3, { w, _ -> listOf("threshold", "vo2", "tempo", "endurance")[w % 4] }) { _, _, _ -> 1.003 } }
    private val steadyEnd = start.plusWeeks(20)

    private fun coach(rides: List<RideSummary>, settings: AthleteSettings, today: LocalDate): CoachReport =
        assertNotNull(FitnessAnalyzer.analyze(rides, settings, today = today).coach)

    private fun event(daysFromToday: Long, today: LocalDate, priority: EventPriority = EventPriority.A, focus: GoalFocus = GoalFocus.GRAN_FONDO, hours: Double? = null) =
        TargetEvent("e$daysFromToday$priority", "Test event", today.plusDays(daysFromToday).toEpochDay(), priority, focus, hours)

    // ---- What works for you -------------------------------------------------------------------------

    /**
     * The coach acts on the training-response model, not the block regression (blind review,
     * 2026-12-05). A simulated 3-year threshold responder, where the model grades threshold over VO2max
     * hour for hour: the plan moves intensity time from VO2max to threshold, keeping total intensity.
     */
    @Test fun gradedContrastFromTheModelShiftsIntensityTime() {
        val truth = mapOf(TrainingType.THRESHOLD to 0.6, TrainingType.VO2MAX to 0.0, TrainingType.TEMPO_SWEET_SPOT to 0.0, TrainingType.ENDURANCE to 0.1)
        val model = assertNotNull(ResponseModel.analyze(ResponseSim.season(RESPONDER_SEED, truth, weeks = 156, drift = 0.02)))
        val graded = model.contrasts.filter { it.evidence.graded }
        println(graded.joinToString("\n") { "${it.better} > ${it.worse}: ${"%.3f".format(it.scorePerHourWeek)} ±${"%.3f".format(it.scoreStdErr)} p=${"%.3f".format(it.placeboP)} (${it.evidence})" })
        assertTrue(graded.any { it.better == TrainingType.THRESHOLD && it.worse == TrainingType.VO2MAX }, "the model should grade threshold over VO2max: ${model.contrasts}")
        assertTrue(graded.none { it.better == TrainingType.VO2MAX }, "VO2max never truly beats anything here: $graded")

        val report = FitnessAnalyzer.analyze(steady, base, today = steadyEnd)
        val dated = steady.map { DatedRide(FitnessAnalyzer.dayOf(it, java.time.ZoneOffset.UTC), ThresholdMetrics.compute(it, AthleteThresholds(ftp = report.current.ftp))) }
        val today = steadyEnd.toEpochDay()
        val neutral = CoachAnalyzer.analyze(report.copy(trainingResponse = null), dated, base, today)
        val personal = CoachAnalyzer.analyze(report.copy(trainingResponse = model), dated, base, today)
        println(TextReport.renderCoach(personal))
        assertTrue(!neutral.personalised && personal.personalised)
        val i = listOf(TrainingType.TEMPO_SWEET_SPOT, TrainingType.THRESHOLD, TrainingType.VO2MAX)
        fun share(c: CoachReport, t: TrainingType) = c.week.mix[t] ?: 0.0
        assertTrue(share(personal, TrainingType.THRESHOLD) > share(neutral, TrainingType.THRESHOLD), "threshold up: ${neutral.week.mix} -> ${personal.week.mix}")
        assertTrue(share(personal, TrainingType.VO2MAX) < share(neutral, TrainingType.VO2MAX), "VO2max down: ${neutral.week.mix} -> ${personal.week.mix}")
        assertEquals(i.sumOf { share(neutral, it) }, i.sumOf { share(personal, it) }, 1e-6, "total intensity unchanged")
        assertTrue(personal.notes.any { "What works for you: for the same training load, time at threshold" in it }, personal.notes.joinToString("\n"))
        // An early sign is shown but never acted on.
        val leaning = model.copy(contrasts = model.contrasts.map { if (it.evidence.graded) it.copy(evidence = Evidence.LEANING) else it },
            responses = model.responses.map { if (it.evidence.graded) it.copy(evidence = Evidence.LEANING) else it })
        val early = CoachAnalyzer.analyze(report.copy(trainingResponse = leaning), dated, base, today)
        assertTrue(!early.personalised && early.week.mix == neutral.week.mix, "early signs must not move the plan: ${early.week.mix}")
        assertTrue(early.notes.any { it.startsWith("Early signs: threshold") }, early.notes.joinToString("\n"))
        // In a taper, personal evidence doesn't move the mix.
        val taper = CoachAnalyzer.analyze(report.copy(trainingResponse = model), dated, base.copy(events = listOf(event(4, steadyEnd))), today)
        assertTrue(!taper.personalised)
    }

    /** No relationship between training and fitness: the coach should rarely claim it knows what works (≤ 1 in 6 seasons). */
    @Test fun randomSeasonsRarelyPersonalise() {
        val results = (1..6).map { seed ->
            val rides = season(40, seed, { _, rnd -> listOf("threshold", "vo2", "tempo", "endurance")[rnd.nextInt(4)] }) { _, _, rnd -> 1 + rnd.nextDouble(-0.012, 0.012) }
            coach(rides, base, start.plusWeeks(40))
        }
        val detail = results.mapIndexed { i, c -> "seed ${i + 1}: " + c.responses.joinToString { "${it.type.name}=${"%.2f".format(it.scorePerHourWeek ?: Double.NaN)}(${it.evidence})" } + " contrasts " + c.contrasts.filter { it.evidence.graded } }.joinToString("\n")
        println(detail)
        assertTrue(results.count { it.personalised } <= 1, detail)
        results.filter { !it.personalised }.forEach { c -> assertTrue(c.notes.any { "standard" in it || "Not enough history" in it }, c.notes.toString()) }
    }

    @Test fun shortHistoryFallsBackToStandardPlan() {
        val rides = season(6, 9, { w, _ -> if (w % 2 == 0) "threshold" else "endurance" }) { _, _, _ -> 1.0 }
        val c = coach(rides, base, start.plusWeeks(6))
        assertTrue(!c.personalised)
        assertTrue(c.notes.any { "Not enough history" in it }, c.notes.toString())
        assertTrue(c.week.sessions.isNotEmpty())
    }

    // ---- Phases and events ------------------------------------------------------------------------------

    @Test fun phaseFollowsTheNextAEvent() {
        fun phase(days: Long, p: EventPriority = EventPriority.A) =
            coach(steady, base.copy(events = listOf(event(days, steadyEnd, p))), steadyEnd).phase
        assertEquals(Phase.BASE, phase(150))
        assertEquals(Phase.BUILD, phase(60))
        assertEquals(Phase.PEAK, phase(20))
        assertEquals(Phase.TAPER, phase(5))
        assertEquals(Phase.TAPER, phase(0))
        // A C race doesn't drive the plan; a B race only when it's close.
        assertEquals(Phase.GENERAL, phase(20, EventPriority.C))
        assertEquals(Phase.GENERAL, phase(150, EventPriority.B))
        assertEquals(Phase.PEAK, phase(20, EventPriority.B))
        assertEquals(Phase.GENERAL, coach(steady, base, steadyEnd).phase)
    }

    @Test fun recoveryAfterAnAEvent() {
        val c = coach(steady, base.copy(events = listOf(event(-3, steadyEnd), event(120, steadyEnd, focus = GoalFocus.ROAD_RACE))), steadyEnd)
        assertEquals(Phase.RECOVERY, c.phase)
        assertTrue(c.week.sessions.all { it.type == TrainingType.ENDURANCE }, c.week.sessions.toString())
        assertTrue(c.notes.first().startsWith("Recovery"))
    }

    @Test fun aEventPlanTapersIntoGoodForm() {
        val e = event(70, steadyEnd, hours = 5.0)
        // Riding the same hours as always, fitness can't climb much - and the coach says time is the limit.
        val sameHours = coach(steady, base.copy(events = listOf(e)), steadyEnd)
        assertTrue(sameHours.week.rationale.any { "Time is the limit" in it }, sameHours.week.rationale.toString())
        // With more time available, the build raises fitness and the taper still lands you fresh.
        val c = coach(steady, base.copy(weeklyHoursAvailable = 9.0, events = listOf(e)), steadyEnd)
        val load = assertNotNull(c.load)
        val o = c.upcoming.single()
        println("CTL ${load.ctl} -> ${o.projectedCtl}, TSB ${load.tsb} -> ${o.projectedTsb}; weekly ${load.weeklyTss}")
        assertEquals(Phase.BUILD, c.phase)
        assertEquals(10, o.taperDays)
        assertTrue(o.projectedCtl!! > load.ctl + 5, "should build fitness: ${load.ctl} -> ${o.projectedCtl}")
        assertTrue(o.projectedTsb!! in 0.0..30.0, "should arrive fresh: ${o.projectedTsb}")
        assertTrue(load.rampPerWeek in 0.5..7.0, "ramp ${load.rampPerWeek}")
        // The projection runs up to the event morning, and peaks in fitness before the taper.
        assertEquals(e.epochDay, load.projectedCtl.last().epochDay)
        assertTrue(load.projectedTsb.last().value > load.projectedTsb[load.projectedTsb.size - 12].value)
    }

    @Test fun bEventGetsAMiniTaperInsideTheBuild() {
        val a = event(80, steadyEnd)
        val b = event(30, steadyEnd, EventPriority.B)
        val c = coach(steady, base.copy(events = listOf(a, b)), steadyEnd)
        assertEquals(a, c.targetEvent)
        val ob = c.upcoming.first { it.event == b }
        val tsbBefore = c.load!!.projectedTsb.first { it.epochDay == b.epochDay - 4 }.value
        assertTrue(ob.projectedTsb!! > tsbBefore, "form should rise into the B race: $tsbBefore -> ${ob.projectedTsb}")
        assertTrue("Ease off" in ob.advice)
    }

    @Test fun availableHoursCapThePlan() {
        val c = coach(steady, base.copy(weeklyHoursAvailable = 4.0, events = listOf(event(60, steadyEnd))), steadyEnd)
        val load = c.load!!
        assertTrue(c.week.hours <= 4.0 + 1e-9, "planned ${c.week.hours} h")
        assertTrue(load.weeklyTss <= 4.0 * load.tssPerHour * 1.1 + 1e-6, "weekly TSS ${load.weeklyTss} at ${load.tssPerHour}/h")
        assertTrue(c.week.rationale.any { "4 h a week you have available" in it }, c.week.rationale.toString())
    }

    // ---- Limiters and sessions ---------------------------------------------------------------------------

    @Test fun longEventFlagsShortLongRides() {
        val c = coach(steady, base.copy(events = listOf(event(90, steadyEnd, focus = GoalFocus.GRAN_FONDO, hours = 6.0))), steadyEnd)
        val f = c.findings.firstOrNull { it.title == "Long-ride readiness" }
        assertNotNull(f)
        assertEquals(FindingKind.LIMITER, f.kind, f.detail)
        assertTrue(c.week.sessions.any { it.title == "Long ride" }, c.week.sessions.toString())
        assertTrue(c.notes.any { it.startsWith("Main limiter") })
    }

    @Test fun sessionWattsFollowFtp() {
        val r = FitnessAnalyzer.analyze(steady, base.copy(ftpOverride = 300.0, events = listOf(event(60, steadyEnd, focus = GoalFocus.TIME_TRIAL))), today = steadyEnd)
        val thr = r.coach!!.week.sessions.firstOrNull { it.type == TrainingType.THRESHOLD }
        assertNotNull(thr, r.coach!!.week.sessions.toString())
        assertTrue("285–300 W" in thr.detail, thr.detail)
    }

    @Test fun planIsWellFormed() {
        for (focus in GoalFocus.entries) for (days in listOf(5L, 20L, 60L, 150L)) {
            val c = coach(steady, base.copy(goal = focus, events = listOf(event(days, steadyEnd, focus = focus))), steadyEnd)
            assertEquals(1.0, c.week.mix.values.sum(), 1e-6, "$focus $days: ${c.week.mix}")
            assertTrue(c.week.mix.values.all { it >= 0 }, "$focus $days: ${c.week.mix}")
            assertTrue(c.week.sessions.isNotEmpty() && c.week.sessions.all { it.minutes in 30..400 }, "$focus $days: ${c.week.sessions}")
            assertTrue(c.week.tss.isFinite() && c.week.tss > 0)
            assertTrue(c.notes.none { "NaN" in it || "Infinity" in it }, c.notes.toString())
        }
    }

    @Test fun noRidesNoCoachCrash() {
        val r = FitnessAnalyzer.analyze(emptyList(), base.copy(events = listOf(event(30, steadyEnd))), today = steadyEnd)
        val c = r.coach
        assertNotNull(c)
        assertNull(c.load)
    }

    // ---- Settings storage ----------------------------------------------------------------------------------

    @Test fun settingsRoundTripAndOldFilesStillLoad() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val s = base.copy(goal = GoalFocus.CLIMBING, weeklyHoursAvailable = 8.5, events = listOf(event(40, steadyEnd, EventPriority.B, GoalFocus.CLIMBING, 2.5)))
        assertEquals(s, json.decodeFromString(AthleteSettings.serializer(), json.encodeToString(AthleteSettings.serializer(), s)))
        val old = json.decodeFromString(AthleteSettings.serializer(), """{"ftpOverride":250.0,"zoneId":"UTC"}""")
        assertEquals(GoalFocus.GENERAL_FITNESS, old.goal)
        assertTrue(old.events.isEmpty())
    }
}
