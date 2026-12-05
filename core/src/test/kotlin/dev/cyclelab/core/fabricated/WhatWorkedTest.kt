package dev.cyclelab.core.fabricated

import dev.cyclelab.core.Synth
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.RideSummary
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/** "What worked" sanity: does the insights engine find a real signal, and stay quiet when there is none? */
class WhatWorkedTest {
    private val settings = AthleteSettings(zoneId = "UTC", weightKg = 72.0)
    private val start = LocalDate.of(2025, 1, 6) // Monday

    private fun at(d: LocalDate) = d.atTime(7, 30).toInstant(ZoneOffset.UTC)
    private fun warm(cp: Double) = 900 to (cp * 0.6).toInt()
    private fun threshold(cp: Double) = listOf(warm(cp), 1200 to (cp * 1.0).toInt(), 300 to (cp * 0.5).toInt(), 1200 to (cp * 1.0).toInt(), warm(cp))
    private fun vo2(cp: Double) = listOf(warm(cp)) + List(5) { listOf(240 to (cp * 1.15).toInt(), 240 to (cp * 0.5).toInt()) }.flatten() + listOf(warm(cp))
    private fun tempo(cp: Double) = listOf(warm(cp), 2700 to (cp * 0.82).toInt(), warm(cp))
    private fun endurance(cp: Double) = (0 until 18).map { 300 to (cp * listOf(0.6, 0.68, 0.72, 0.65)[it % 4]).toInt() }

    private fun season(weeks: Int, seed: Int, session: (week: Int, rnd: Random) -> String, cpStep: (week: Int, kind: String, rnd: Random) -> Double): FitnessReport {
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
        return FitnessAnalyzer.analyze(out, settings, today = start.plusWeeks(weeks.toLong()))
    }

    private fun correlationHeadlines(r: FitnessReport) = r.insights.headlines.filter { "were followed by" in it }
    private fun sessionHeadlines(r: FitnessReport) = r.insights.headlines.filter { "in the 4 weeks after" in it }

    /**
     * Alternating 4-week blocks: threshold blocks raise CP 1.2 %/week, VO2max blocks let it decay 0.3 %/week.
     *
     * BUG: the eFTP correlation headline points at "Z3 hours (tempo)" (rho ~0.75) while threshold sessions / Z4 hours
     * get rho ~0.1. Two causes: (1) the eFTP marker is a 60-day rolling best, so it cannot fall during the VO2 blocks and
     * reveals each block's gain one test later, i.e. inside the next block; (2) zone hours are computed against that same
     * lagging eFTP, so endurance riding spills into Z3 exactly when eFTP is below true fitness - a feature that leaks the
     * marker's own upcoming rise. Only the session-type headline ("after threshold sessions") gets it right.
     */
    @Test fun thresholdBlocksDriveGains() {
        val r = season(52, 1, { w, _ -> if ((w / 4) % 2 == 1) "threshold" else "vo2" }) { _, kind, _ -> if (kind == "threshold") 1.012 else 0.997 }
        val eftp = r.insights.markers.first { it.marker == "eFTP" }
        val corr = eftp.correlations.associateBy { it.feature }
        val thr = corr.getValue("Threshold sessions").spearman
        val z4 = corr.getValue("Z4 hours (threshold)").spearman
        val vo2 = corr.getValue("VO2max sessions").spearman
        val z5 = corr.getValue("Z5+ hours (VO2max and above)").spearman
        // A few stray minutes of Z3 per block is now filtered as too small to mean anything.
        val z3 = corr["Z3 hours (tempo)"]?.spearman ?: 0.0
        val summary = "rho: threshold sessions=${"%.2f".format(thr)} Z4h=${"%.2f".format(z4)} VO2 sessions=${"%.2f".format(vo2)} Z5+h=${"%.2f".format(z5)} Z3h=${"%.2f".format(z3)}; " +
            "eFTP headlines=${r.insights.headlines.filter { it.startsWith("eFTP") }}"
        println(summary)
        assertTrue(thr > 0.3 && z4 > 0.3, "threshold work should be positively associated with eFTP gains: $summary")
        assertTrue(thr > vo2 && z4 > z5, "threshold work should rank above VO2 work: $summary")
        // The ranking is still there to see, but eFTP never makes a "what worked" claim: the threshold
        // sessions themselves produce the efforts eFTP is measured from (blind review, 2026-12-05).
        assertTrue(r.insights.headlines.none { it.startsWith("eFTP") }, "eFTP headlines: ${r.insights.headlines}")
        assertTrue(eftp.madeByHardEfforts && eftp.typeEffects.isEmpty() && eftp.correlations.none { it.significant })
    }

    /**
     * BUG: with no relationship between training and fitness (random session mix, independent random-walk CP), the
     * engine still issues confident headlines: correlation headlines fire at |rho| >= 0.3 with no significance test
     * (windows overlap 4:1, so ~10 independent blocks), and a session-type headline fires whenever any type has a
     * positive lift - which by construction is almost always.
     */
    @Test fun randomSeasonHasNoConfidentHeadlines() {
        val seeds = 1..6
        val results = seeds.map { seed ->
            val r = season(40, seed, { _, rnd -> listOf("threshold", "vo2", "tempo", "endurance")[rnd.nextInt(4)] }) { _, _, rnd -> 1 + rnd.nextDouble(-0.012, 0.012) }
            Triple(seed, correlationHeadlines(r), sessionHeadlines(r))
        }
        val withCorr = results.count { it.second.isNotEmpty() }
        val withSession = results.count { it.third.isNotEmpty() }
        val detail = results.joinToString("\n") { (s, c, t) -> "seed $s: ${c.size} correlation + ${t.size} session-type headlines ${(c + t).take(2)}" }
        println(detail)
        assertTrue(withCorr <= 1 && withSession <= 1,
            "random seasons: $withCorr/${seeds.count()} produced correlation headlines, $withSession/${seeds.count()} session-type headlines\n$detail")
    }
}
