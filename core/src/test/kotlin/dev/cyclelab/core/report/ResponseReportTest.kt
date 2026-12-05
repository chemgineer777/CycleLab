package dev.cyclelab.core.report

import dev.cyclelab.core.Synth
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.RideSummary
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResponseReportTest {
    private val settings = AthleteSettings(zoneId = "UTC", weightKg = 72.0)
    private val start = LocalDate.of(2025, 1, 6)

    private fun season(weeks: Int, gapWeeks: IntRange? = null): FitnessReport {
        var cp = 250.0
        val out = ArrayList<RideSummary>()
        for (w in 0 until weeks) {
            if (gapWeeks != null && w in gapWeeks) continue
            val threshold = (w / 4) % 2 == 1
            for (dow in listOf(1, 3, 5, 6)) {
                val t = start.plusWeeks(w.toLong()).plusDays(dow.toLong()).atTime(7, 30).toInstant(ZoneOffset.UTC)
                val ride = when (dow) {
                    6 -> Synth.testRide(t, cp)
                    1, 3 -> if (threshold) Synth.ride(t, listOf(900 to (cp * .6).toInt(), 1200 to cp.toInt(), 300 to (cp * .5).toInt(), 1200 to cp.toInt()))
                            else Synth.ride(t, (0 until 18).map { 300 to (cp * 0.65).toInt() })
                    else -> Synth.ride(t, (0 until 18).map { 300 to (cp * 0.68).toInt() })
                }
                out += RideAnalyzer.summarize(ride)
            }
            cp *= if (threshold) 1.01 else 0.998
        }
        return FitnessAnalyzer.analyze(out, settings, today = start.plusWeeks(weeks.toLong()))
    }

    @Test fun noRides_noReport() {
        assertNull(ResponseReportBuilder.build(FitnessAnalyzer.analyze(emptyList(), settings, today = start)))
    }

    @Test fun showsTheNumbersBehindEveryClaim() {
        val r = assertNotNull(ResponseReportBuilder.build(season(40)))
        assertEquals(160, r.rides)
        assertTrue(r.verdict.isNotBlank())
        assertTrue(r.markers.isNotEmpty())
        r.markers.forEach { m ->
            // Overlapping weekly-stepped 4-week blocks: about one in four is independent.
            assertEquals(maxOf(3, m.blocks * 7 / m.horizonDays), m.independentBlocks, m.name)
            m.correlations.forEach { c ->
                assertTrue(c.p in 0.0..1.0 && c.pAdjusted in 0.0..1.0, "${m.name} ${c.feature} p=${c.p}")
                assertTrue(c.pAdjusted >= c.p - 1e-12, "Bonferroni never lowers p")
            }
            m.typeEffects.forEach { assertTrue(it.ci95 >= 0 && !it.perHourPct.isNaN()) }
        }
        assertTrue(r.trust.any { "independent blocks" in it.title })
        assertTrue(r.trust.any { "Association" in it.title })
    }

    /** A ride far above everything around it is named, with what to do about it. */
    @Test fun namesAStandoutRide() {
        val f = season(40)
        val ride = f.rides[80]
        val r = assertNotNull(ResponseReportBuilder.build(f.copy(standoutEfforts = listOf(
            dev.cyclelab.core.fitness.StandoutEffort(ride.id, ride.epochDay, 1200, 400, 330)))))
        val note = r.trust.single { "far above" in it.title }
        assertTrue("20-min 400 W" in note.detail && "Ignore power data" in note.detail, note.detail)
        // All rides here have power, so there's no "riding without power" note.
        assertTrue(r.trust.none { "has no power" in it.title })
    }

    @Test fun flagsBreaksInTraining() {
        val r = assertNotNull(ResponseReportBuilder.build(season(40, gapWeeks = 20..22)))
        assertTrue(r.trust.any { "break" in it.title }, r.trust.joinToString { it.title })
    }

    @Test fun shortHistory_saysSoInsteadOfGuessing() {
        val r = assertNotNull(ResponseReportBuilder.build(season(6)))
        assertTrue("isn't enough history" in r.verdict, r.verdict)
    }

    @Test fun html_isSelfContainedAndEscaped() {
        val r = assertNotNull(ResponseReportBuilder.build(season(40)))
        val html = ResponseReportHtml.render(r.copy(verdict = "Tempo <b>&</b> \"you\""), generatedDay = 20_000)
        assertTrue(html.startsWith("<!doctype html>") && html.trimEnd().endsWith("</html>"))
        assertTrue("Tempo &lt;b&gt;&amp;&lt;/b&gt; &quot;you&quot;" in html)
        assertFalse("<script" in html, "no scripts")
        assertFalse(Regex("(src|href)=\"?https?:").containsMatchIn(html), "no network resources")
        assertFalse("NaN" in html || "Infinity" in html)
        assertTrue("<svg" in html, "eFTP chart")
        // Markers with nothing clear collapse to one line, the numbers tucked away.
        val plain = ResponseReportHtml.render(r, generatedDay = 20_000)
        r.markers.filter { m -> m.blocks >= 8 && !m.madeByHardEfforts && m.typeEffects.all { !it.evidence.graded } && m.correlations.none { it.significant } }
            .forEach { m -> assertTrue("Nothing stands out for ${m.name} yet" in plain, m.name) }
        // eFTP and 5-min power are trends only: the intervals produce them, so they never judge training.
        r.markers.filter { it.blocks >= 8 && it.madeByHardEfforts }.forEach { m ->
            assertTrue("${m.name} comes from your hardest efforts" in plain, m.name)
            assertTrue(m.typeEffects.isEmpty() && m.correlations.none { it.significant }, m.name)
        }
        assertTrue(r.markers.any { it.madeByHardEfforts })
    }

    /** The ride-by-ride model shows in the report (and so in the app), briefly when it finds nothing. */
    @Test fun includesTheTrainingResponseModel() {
        val r = assertNotNull(ResponseReportBuilder.build(season(40)))
        val m = assertNotNull(r.model, "40 weeks of power + HR rides is enough for the model")
        assertTrue(m.responses.isNotEmpty())
        val html = ResponseReportHtml.render(r, generatedDay = 20_000)
        val section = html.substringAfter("id=model>").substringBefore("</section>")
        assertTrue("What the model learned" in section)
        assertFalse("NaN" in html || "Infinity" in html)
        if (m.responses.none { it.evidence.graded }) {
            // Nothing found: one sentence up front, every number folded away.
            assertTrue("Nothing clear yet" in section, section)
            val earlyLines = if (m.responses.any { it.evidence == dev.cyclelab.core.insights.Evidence.LEANING }) 8 else 0
            assertTrue(section.substringBefore("<details>").count { it == '<' } < 12 + earlyLines, "brief: $section")
            m.responses.forEach { val l = dev.cyclelab.core.response.ZoneDose.label(it.type); assertTrue(l in section.substringAfter("<details>"), l) }
        }
        // A finding gets the chart; only graded rows and early signs are charted.
        val graded = m.copy(responses = m.responses.mapIndexed { i, t -> if (i == 0) t.copy(evidence = dev.cyclelab.core.insights.Evidence.CLEAR) else t })
        val shown = ResponseReportHtml.render(r.copy(model = graded), generatedDay = 20_000).substringAfter("id=model>").substringBefore("</section>")
        assertFalse("Nothing clear yet" in shown)
        assertEquals(1 + graded.responses.drop(1).count { it.evidence == dev.cyclelab.core.insights.Evidence.LEANING }, Regex("class=frow").findAll(shown).count())
        // Early signs are labelled as such.
        val early = m.copy(responses = m.responses.mapIndexed { i, t -> if (i == 0) t.copy(evidence = dev.cyclelab.core.insights.Evidence.LEANING, scorePerHourWeek = 0.2) else t.copy(evidence = dev.cyclelab.core.insights.Evidence.UNCLEAR) })
        val earlyHtml = ResponseReportHtml.render(r.copy(model = early), generatedDay = 20_000)
        assertTrue("Early sign</span> ${dev.cyclelab.core.response.ZoneDose.label(early.responses[0].type)} went with better rides" in earlyHtml, earlyHtml.substringAfter("id=model>").substringBefore("</section>"))
        // Short history: one line saying what it needs.
        val short = ResponseReportHtml.render(assertNotNull(ResponseReportBuilder.build(season(6))), generatedDay = 20_000)
        assertTrue("Not enough history yet" in short.substringAfter("id=model>").substringBefore("</section>"))
    }
}
