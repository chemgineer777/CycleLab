package dev.cyclelab.core.response

import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.util.Num

/** Plain-text rendering of [ResponseModelReport] (CLI and text report). Portable: no String.format. */
object ResponseText {
    fun render(r: ResponseModelReport): String = buildString {
        appendLine()
        appendLine("Training response model")
        appendLine("-----------------------")
        appendLine("  Which training over the previous 6 weeks comes before better rides: higher efficiency,")
        appendLine("  lower HR at the same power, less drift and less fade. ${r.rides} rides; " +
            r.outcomeRides.entries.joinToString { "${it.value} measure ${it.key.label.lowercase()}" } + ".")
        r.validation?.let { v ->
            appendLine("  Tested on ${v.folds} later 4-week periods it hadn't seen (${v.testRides} ride measures): " +
                "knowing your training mix cut prediction error by ${Num.signed(v.skill * 100, 1)}%.")
        }
        appendLine()
        appendLine("  " + "Power zone".padEnd(22) + "h/wk".padStart(6) + "  Effect per extra load-h/wk (80% range)".padEnd(40) + "Efficiency".padStart(11) + "  Evidence")
        for (t in r.responses) {
            val effect = "${Num.signed(t.scorePerHourWeek, 2)} (${Num.signed(t.scoreLow80, 2)} to ${Num.signed(t.scoreHigh80, 2)})"
            val ef = t.efficiencyPctPerHourWeek?.let { Num.signed(it, 1) + "%" } ?: "-"
            appendLine("  " + ZoneDose.label(t.type).padEnd(22) + Num.fixed(t.meanHoursPerWeek, 1).padStart(6) + "  " + effect.padEnd(38) + ef.padStart(11) + "  " + t.evidence.label)
        }
        appendLine("  h/wk = real time in the zone (30 s power). Effects are in SDs of your ride-to-ride variation per extra")
        appendLine("  aerobic-equivalent hour a week held for ~6 weeks (1 h aerobic = 15 min sweet spot = 7.5 min threshold")
        appendLine("  = 5 min VO2max = 4 min anaerobic), so zones are compared for the same training load.")
        r.fatiguePer100Tss?.let { appendLine("  Fatigue going in: ${Num.signed(it, 2)} per extra 100 TSS in the previous week.") }
        r.scoreChange12w?.let { change ->
            val parts = r.responses.filter { kotlin.math.abs(it.contribution12w) >= 0.02 }
                .sortedByDescending { kotlin.math.abs(it.contribution12w) }
                .joinToString { "${ZoneDose.label(it.type).lowercase()} ${Num.signed(it.contribution12w, 2)}" }
            appendLine("  Last 12 weeks: score ${Num.signed(change, 2)}" + if (parts.isNotEmpty()) "; the model credits $parts." else ".")
        }
        r.responses.firstOrNull { it.evidence.graded && it.scorePerHourWeek > 0 }?.let {
            appendLine("  ▶ Best return for you so far: ${ZoneDose.label(it.type).lowercase()} (${it.evidence.label.lowercase()} evidence).")
        }
        r.notes.forEach { appendLine("  ⚠ $it") }
    }
}
