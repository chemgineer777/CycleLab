package dev.cyclelab.core.report

import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.coach.CoachReport
import dev.cyclelab.core.coach.FindingKind
import dev.cyclelab.core.coach.SessionStatus
import dev.cyclelab.core.util.EpochDays
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.fitness.TrendPoint
import dev.cyclelab.core.util.Stats
import java.time.LocalDate
import java.time.YearMonth
import kotlin.math.abs

/** Plain-text rendering of a [FitnessReport] (used by the CLI and the app's "share report"). */
object TextReport {
    fun render(r: FitnessReport): String = buildString {
        val rides = r.rides.filter { !it.excluded }
        if (rides.isEmpty()) { appendLine("No cycling activities found."); return@buildString }
        val first = LocalDate.ofEpochDay(rides.first().epochDay)
        val last = LocalDate.ofEpochDay(rides.last().epochDay)
        h1("CycleLab report — ${rides.size} rides, $first → $last")
        val excluded = r.rides.count { it.excluded }
        val noPower = r.rides.count { it.powerIgnored && !it.excluded }
        if (excluded + noPower > 0) appendLine("($excluded ride(s) excluded, $noPower with power ignored, by your choice)")

        val c = r.current
        h2("Where you are now")
        line("FTP", "${c.ftp.f0()} W  (${c.ftpSource})" + (c.weightKg?.let { "  = ${(c.ftp / it).f2()} W/kg" } ?: ""))
        if (c.cp != null && c.wPrimeJ != null) line("Critical power", "${c.cp.f0()} W, W′ ${(c.wPrimeJ / 1000).f1()} kJ")
        c.vo2MaxEstimate?.let { line("VO2max (from 5-min power)", "${it.f1()} ml/kg/min") }
        c.deviceVo2Max?.let { line("VO2max (Garmin)", "${it.f1()} ml/kg/min") }
        c.thresholdHr?.let { line("Threshold HR", "${it.f0()} bpm  (${c.thresholdHrSource})") }
        c.maxHr?.let { line("Max HR", "${it.f0()} bpm  (${c.maxHrSource})") }
        if (c.ctl != null) line("Fitness / fatigue / form", "CTL ${c.ctl.f0()} · ATL ${c.atl!!.f0()} · TSB ${c.tsb!!.signed0()}")
        if (c.weightKg == null) appendLine("  (Set your weight to get W/kg and VO2max estimates.)")

        h2("Monthly trends")
        val months = rides.groupBy { YearMonth.from(LocalDate.ofEpochDay(it.epochDay)) }.toSortedMap()
        appendLine(row("Month", "Rides", "Hours", "TSS", "eFTP", "Best 5m", "VO2est", "EF", "HR@${r.referencePower?.f0() ?: "-"}W", "CTL"))
        r.referencePowerBasis?.let { appendLine("  HR@${r.referencePower?.f0()}W: reference power is $it, fixed across your history.") }
        for ((ym, rs) in months) {
            val end = ym.atEndOfMonth().toEpochDay()
            val start = ym.atDay(1).toEpochDay()
            appendLine(row(
                ym.toString(), rs.size.toString(), (rs.sumOf { it.movingMin } / 60).f1(), rs.sumOf { it.tss }.f0(),
                r.cpHistory.lastOrNull { it.epochDay <= end }?.eftp?.f0() ?: "-",
                r.best5MinRolling.lastAtOrBefore(end)?.f0() ?: "-",
                r.vo2MaxEstimate.lastAtOrBefore(end)?.f1() ?: "-",
                r.efficiency.between(start, end).medianOrNull()?.f2() ?: "-",
                r.hrAtReferencePower.between(start, end).medianOrNull()?.f0() ?: "-",
                r.pmc.lastOrNull { it.epochDay <= end }?.ctl?.f0() ?: "-",
            ))
        }
        appendLine("  EF = NP/HR on steady rides (higher = fitter). HR@ref = HR at a fixed power after 1 h, temperature-adjusted (lower = fitter).")

        h2("Power curve (W)")
        appendLine(row("", "5 s", "1 min", "5 min", "20 min", "60 min"))
        val ds = listOf(5, 60, 300, 1200, 3600)
        for ((label, curve) in listOf("Last 6 weeks" to r.powerCurveRecent, "6 weeks before" to r.powerCurvePrevious, "All time" to r.powerCurveAllTime)) {
            appendLine(row(label, *ds.map { curve[it]?.toString() ?: "-" }.toTypedArray()))
        }

        h2("Fatigue: what happens as you tire")
        val f = r.fatigue
        f.medianDriftBpmPerHour?.let { line("Cardiac drift", "HR rises ${it.f1()} bpm per hour at the same power (median of rides ≥ 90 min)") }
        f.medianPowerFadeWPerHour?.let { line("Power fade", "≈ ${it.f0()} W per hour lost at the same heart rate") }
        if (f.decouplingByDuration.isNotEmpty()) {
            appendLine(row("Ride length", "Rides", "Pw:HR decoupling", "Drift bpm/h"))
            for (b in f.decouplingByDuration) appendLine(row(b.label, b.rides.toString(), b.meanDecouplingPct?.let { "${it.f1()} %" } ?: "-", b.meanDriftBpmPerHour?.f1() ?: "-"))
            appendLine("  Decoupling under ~5% on long steady rides indicates good aerobic endurance.")
        }
        if (f.durabilityCurve.isNotEmpty()) {
            appendLine("\n  Durability — best power after doing N kJ of work (last 90 days, % of fresh):")
            val kjs = f.durabilityCurve.map { it.afterKj }.distinct().sorted()
            appendLine(row("Duration", *kjs.map { "${it} kJ" }.toTypedArray()))
            for (d in listOf(60, 300, 1200)) {
                val cells = kjs.map { kj -> f.durabilityCurve.firstOrNull { it.afterKj == kj && it.durationSec == d }?.let { "${it.bestWatts} (${it.pctOfFresh.f0()}%)" } ?: "-" }
                appendLine(row(if (d < 300) "1 min" else "${d / 60} min", *cells.toTypedArray()))
            }
        }

        h2("Temperature effects")
        val t = r.temperature
        if (t.bins.isNotEmpty()) {
            appendLine(row("Avg temp", "Rides", "EF", "Decoupling", "HR@${t.referencePower?.f0() ?: "-"}W", "Drift bpm/h"))
            for (b in t.bins) appendLine(row(b.label, b.rides.toString(), b.meanEf?.f2() ?: "-", b.meanDecouplingPct?.let { "${it.f1()} %" } ?: "-", b.meanHrAtRefPower?.f0() ?: "-", b.meanDriftBpmPerHour?.f1() ?: "-"))
        }
        t.hrPerDegC?.let {
            val se = t.hrPerDegCStdErr
            val sig = se != null && abs(it) > 2 * se
            line("Heat → heart rate", "${it.signed1()} bpm per +1 °C at ${t.referencePower?.f0()} W (±${se?.f1()}, ${t.ridesUsed} rides, controlled for fitness)" + if (sig) "" else " — not clearly different from zero")
            line("…over a 10 °C swing", "${(it * 10).signed0()} bpm")
        }
        t.efPerDegC?.let { line("Heat → efficiency", "${(it * 10).signed2()} W/bpm EF per +10 °C") }
        t.decouplingPerDegC?.let { line("Heat → decoupling", "${(it * 10).signed1()} pct-points per +10 °C (controlled for ride length)") }
        t.withinRideMedianBpmPerDegC?.let { line("Within-ride heat effect", "${it.signed1()} bpm/°C (median, rides with ≥ 3 °C range)") }
        if (t.hrPerDegC == null) appendLine("  Need ≥ 10 rides with HR, power and a spread of temperatures for the heat regression.")
        appendLine("  Note: Garmin temperature sensors read high in sun and near the body; treat absolute values loosely.")

        h2("What worked")
        val ins = r.insights
        if (ins.headlines.isEmpty()) appendLine("  No clear findings yet.")
        ins.headlines.forEach { appendLine("  • $it") }
        for (m in ins.markers) {
            if (m.correlations.isEmpty() && m.sessionTypes.isEmpty()) continue
            appendLine("\n  ${m.marker} — ${m.description}. Change over the following ${m.horizonDays} days; ${m.windows} blocks analysed.")
            if (m.correlations.isNotEmpty()) {
                appendLine(row("  Training in block", "ρ", "Top ⅓", "Bottom ⅓", width = 30))
                m.correlations.take(8).forEach { appendLine(row("  " + it.feature, it.spearman.f2(), it.responseTopThirdPct.signedPct(), it.responseBottomThirdPct.signedPct(), width = 30)) }
            }
            if (m.sessionTypes.isNotEmpty()) {
                appendLine(row("  After session type", "n", "Change", "vs typical", width = 30))
                m.sessionTypes.forEach { appendLine(row("  " + it.type.label, it.sessions.toString(), it.meanResponsePct.signedPct(), it.liftPct.signedPct(), width = 30)) }
            }
            m.bestBlocks.forEach { b ->
                appendLine("  ▲ ${LocalDate.ofEpochDay(b.startDay)} ${b.responsePct.signedPct()}: ${b.hours.f1()} h, ${b.tss.f0()} TSS — " +
                    b.sessionCounts.entries.sortedByDescending { it.value }.joinToString { "${it.value}× ${it.key.label}" })
            }
            m.worstBlocks.forEach { b ->
                appendLine("  ▼ ${LocalDate.ofEpochDay(b.startDay)} ${b.responsePct.signedPct()}: ${b.hours.f1()} h, ${b.tss.f0()} TSS — " +
                    b.sessionCounts.entries.sortedByDescending { it.value }.joinToString { "${it.value}× ${it.key.label}" })
            }
        }
        appendLine()
        ins.caveats.forEach { appendLine("  ⚠ $it") }

        r.coach?.let { append(renderCoach(it)) }
        r.trainingResponse?.let { append(dev.cyclelab.core.response.ResponseText.render(it)) }
        r.trainingResponseRecent?.let { recent ->
            val early = recent.responses.filter { it.evidence == Evidence.LEANING }
            appendLine("  Last 12 months only (${recent.rides} rides): " + if (early.isEmpty()) "nothing stands out."
                else "early signs (not clear of chance) – " + early.joinToString { "${dev.cyclelab.core.response.ZoneDose.label(it.type).lowercase()} ${it.scorePerHourWeek.signed2()}" } + ".")
        }

        r.wellness?.takeIf { it.hasAny }?.let { w ->
            h2("Wellness")
            if (w.hasHrv) line("HRV (7-day mean)", "${w.hrv7d.lastOrNull()?.value?.f0() ?: "-"} ms")
            if (w.hasRestingHr) line("Resting HR (7-day mean)", "${w.restingHr7d.lastOrNull()?.value?.f0() ?: "-"} bpm")
            if (w.hasSleep) w.sleepHours7d.lastOrNull()?.let { line("Sleep (7-day mean)", "${it.value.f1()} h") }
            if (w.hasWeight) line("Weight", "${w.weightKg.last().value.f1()} kg")
        }
        r.powerMeters?.let { pm ->
            h2("Power meters")
            pm.meters.forEach { m -> line(m.name.take(26), "${m.rides} rides" + (if (m.main) " (main)" else m.ratioVsOthers?.let { " · reads ${((it - 1) * 100).signed1()}% vs main" } ?: "")) }
            pm.warnings.forEach { appendLine("  ⚠ $it") }
        }

        h2("Recent rides")
        appendLine(row("Date", "Type", "Min", "TSS", "IF", "NP", "HR", "EF", "Decpl", "°C", width = 11))
        rides.takeLast(15).reversed().forEach {
            appendLine(row(LocalDate.ofEpochDay(it.epochDay).toString(), it.sessionType.shortLabel, it.movingMin.f0(), it.tss.f0(),
                it.intensityFactor?.f2() ?: "-", it.normalizedPower?.f0() ?: "-", it.avgHr?.f0() ?: "-",
                it.efficiencyFactor?.f2() ?: "-", it.decouplingPct?.let { d -> "${d.f1()}%" } ?: "-", it.avgTempC?.f0() ?: "-", width = 11))
        }
    }

    /** The coach section on its own (also printed by the CLI's `coach` view). */
    fun renderCoach(c: CoachReport): String = buildString {
        h2("Coach — ${c.phase.label} phase · ${c.goal.label}")
        c.readiness?.let { r ->
            appendLine("  Readiness: ${r.score}/100 – ${r.level.label}. ${r.advice}")
            r.factors.forEach { f -> appendLine("    ${f.name}: ${f.value}${if (f.name != "Training load" && f.points != 0) " (${f.points})" else ""} – ${f.detail}") }
        }
        c.notes.forEach { appendLine("  • $it") }

        if (c.responses.isNotEmpty()) {
            appendLine("\n  What works for you (aerobic fitness per extra aerobic-equivalent hour a week of time in each zone):")
            appendLine(row("  Zone", "score/h·wk", "EF %/h·wk", "Evidence", "Last 12 wk", width = 13))
            c.responses.forEach {
                appendLine(row("  " + dev.cyclelab.core.response.ZoneDose.label(it.type), it.scorePerHourWeek?.signed2() ?: "-", it.efficiencyPctPerHourWeek?.signed2() ?: "-",
                    it.evidence.label, "${it.recentHours.f1()} h in zone", width = 13))
            }
            c.contrasts.filter { it.evidence.graded }.forEach {
                appendLine("    ${dev.cyclelab.core.response.ZoneDose.label(it.better)} over ${dev.cyclelab.core.response.ZoneDose.label(it.worse)}, for the same load: ${it.scorePerHourWeek.signed2()} ±${it.scoreStdErr.f2()} (${it.evidence.label.lowercase()})")
            }
        }

        val w = c.week
        appendLine("\n  This week: ${w.hours.f1()} h, ~${w.tss.f0()} TSS. Mix: " +
            w.mix.entries.sortedByDescending { it.value }.joinToString { "${it.key.label} ${(it.value * 100).f0()}%" })
        w.sessions.forEach { appendLine("    – ${it.epochDay?.let { d -> EpochDays.short(d) + " · " } ?: ""}${it.title} (${it.minutes} min): ${it.detail}") }
        w.rationale.forEach { appendLine("    · $it") }

        c.load?.let { l ->
            appendLine("\n  Load: CTL ${l.ctl.f0()} · ATL ${l.atl.f0()} · form ${l.tsb.signed0()} · planned ramp ${l.rampPerWeek.signed1()} CTL/week at ~${l.tssPerHour.f0()} TSS/h")
        }
        if (c.upcoming.isNotEmpty()) {
            appendLine("\n  Events:")
            c.upcoming.forEach { o ->
                val proj = if (o.projectedCtl != null && o.projectedTsb != null) " — projected CTL ${o.projectedCtl.f0()}, form ${o.projectedTsb.signed0()}" else ""
                appendLine("    ${LocalDate.ofEpochDay(o.event.epochDay)} ${o.event.priority.name}  ${o.event.name} (${o.event.focus.label}, ${o.daysToGo} days)$proj")
                appendLine("      ${o.advice}")
            }
        }
        if (c.findings.isNotEmpty()) {
            appendLine("\n  Strengths and limiters:")
            c.findings.forEach { appendLine("    ${when (it.kind) { FindingKind.LIMITER -> "▼"; FindingKind.STRENGTH -> "▲"; FindingKind.NOTE -> "•" }} ${it.title}: ${it.detail}") }
        }
        c.compliance?.let { pc ->
            appendLine("\n  Planned vs done:")
            pc.current?.let { w0 -> appendLine("    This plan (${EpochDays.dayMonth(w0.startDay)}–${EpochDays.dayMonth(w0.endDay)}): " +
                w0.checks.joinToString { "${it.session.title} ${it.status.label.lowercase()}" }) }
            pc.history.take(6).forEach { wk -> appendLine("    ${EpochDays.dayMonth(wk.startDay)}: ${wk.checks.count { it.status == SessionStatus.DONE }}/${wk.checks.size} sessions, " +
                "${wk.actualHours.f1()} of ${wk.plannedHours.f1()} h" + (wk.ctlChange?.let { ", CTL ${it.signed1()}" } ?: "")) }
            pc.notes.forEach { appendLine("    · $it") }
        }
        appendLine()
        c.caveats.forEach { appendLine("  ⚠ $it") }
    }

    private fun StringBuilder.h1(s: String) { appendLine(s); appendLine("=".repeat(s.length)) }
    private fun StringBuilder.h2(s: String) { appendLine(); appendLine(s); appendLine("-".repeat(s.length)) }
    private fun StringBuilder.line(k: String, v: String) = appendLine("  ${k.padEnd(26)} $v")
    private fun row(vararg cells: String, width: Int = 12): String =
        // Always keep at least one space between columns, even when a cell is wider than its column.
        cells.mapIndexed { i, s -> if (i == 0) s.padEnd(maxOf(width, 16)) else " " + s.padStart(width - 1) }.joinToString("")

    private fun List<TrendPoint>.lastAtOrBefore(day: Long) = lastOrNull { it.epochDay <= day }?.value
    private fun List<TrendPoint>.between(a: Long, b: Long) = filter { it.epochDay in a..b }.map { it.value }
    private fun List<Double>.medianOrNull() = if (isEmpty()) null else Stats.median(this)

    private fun Double.f0() = "%.0f".format(this)
    private fun Double.f1() = "%.1f".format(this)
    private fun Double.f2() = "%.2f".format(this)
    private fun Double.signed0() = (if (this >= 0) "+" else "") + f0()
    private fun Double.signed1() = (if (this >= 0) "+" else "") + f1()
    private fun Double.signed2() = (if (this >= 0) "+" else "") + f2()
    private fun Double.signedPct() = signed1() + "%"
}
