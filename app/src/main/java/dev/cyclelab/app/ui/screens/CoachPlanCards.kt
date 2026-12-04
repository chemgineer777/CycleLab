package dev.cyclelab.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.cyclelab.app.ui.Explainer
import dev.cyclelab.app.ui.Fmt
import dev.cyclelab.app.ui.SectionCard
import dev.cyclelab.app.ui.StatRow
import dev.cyclelab.core.coach.CoachReport
import dev.cyclelab.core.coach.PlanCompliance
import dev.cyclelab.core.coach.PlannedSession
import dev.cyclelab.core.coach.SessionStatus
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.wellness.Readiness
import kotlin.math.roundToInt

/** Readiness out of 100, with only the inputs that were actually available. */
@Composable
fun ReadinessCard(r: Readiness) {
    SectionCard("Readiness", subtitle = "How fresh you are this morning, out of 100. 85+ = primed (tapered); under 45 = carrying fatigue.") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${r.score}", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { contentDescription = "Readiness ${r.score} out of 100, ${r.level.label}" })
            Spacer(Modifier.width(12.dp))
            Column {
                Text(r.level.label, style = MaterialTheme.typography.titleMedium)
                Text("/ 100", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        LinearProgressIndicator(progress = { r.score / 100f }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
        Text(r.advice, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(6.dp))
        r.factors.forEach { f ->
            val pts = if (f.name == "Training load") "" else if (f.points < 0) " (${f.points})" else ""
            Column(Modifier.padding(vertical = 3.dp)) {
                Text("${f.name}: ${f.value}$pts", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(f.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (r.usesWellness.isEmpty()) Explainer("Based on training load only. If your watch records HRV, resting heart rate or sleep and intervals.icu receives it, those sharpen the score automatically.")
    }
}

/**
 * This week's plan: the adopted plan with each session's status when there is one, otherwise the
 * coach's suggestion. Sessions can be sent to intervals.icu, which passes them on to Garmin.
 */
@Composable
fun PlanCard(c: CoachReport, canSend: Boolean, onReplan: () -> Unit, onSend: () -> Unit) {
    val w = c.week
    val current = c.compliance?.current
    SectionCard(
        "This week",
        subtitle = current?.let { "Plan for ${Fmt.shortDate(it.startDay)} – ${Fmt.shortDate(it.endDay)}. ${c.phase.description}" } ?: c.phase.description,
    ) {
        if (current != null) {
            StatRow(
                Triple("Done", "${current.checks.count { it.status == SessionStatus.DONE }} / ${current.checks.size}", "sessions"),
                Triple("Hours", "${Fmt.f1(current.actualHours)} / ${Fmt.f1(current.plannedHours)}", null),
                Triple("Load", "${current.actualTss.roundToInt()} / ${current.plannedTss.roundToInt()}", "TSS"),
            )
            Spacer(Modifier.height(8.dp))
            current.checks.forEach { ch -> SessionRow(ch.session, ch.status, ch.rideLabel) }
            if (current.extraRides > 0) Explainer("${current.extraRides} other ride${if (current.extraRides == 1) "" else "s"} this week that weren't on the plan.")
        } else {
            StatRow(
                Triple("Hours", Fmt.f1(w.hours), null),
                Triple("Load", "${w.tss.roundToInt()}", "TSS"),
                Triple("Key sessions", "${w.sessions.count { it.type != TrainingType.ENDURANCE }}", null),
            )
            Spacer(Modifier.height(8.dp))
            w.sessions.forEach { SessionRow(it, null, null) }
        }
        Spacer(Modifier.height(6.dp))
        Text("Mix: " + w.mix.entries.sortedByDescending { it.value }.joinToString { "${it.key.label} ${(it.value * 100).roundToInt()}%" },
            style = MaterialTheme.typography.labelMedium)
        w.rationale.forEach { Explainer(it) }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSend, enabled = canSend) { Text("Send to Garmin") }
            if (current != null) OutlinedButton(onClick = onReplan) { Text("Re-plan from today") }
        }
        Explainer(
            if (canSend) "Sends the remaining sessions to your intervals.icu calendar as structured workouts. With \"Upload planned workouts\" switched on in intervals.icu's Garmin settings, they appear on your Garmin. Sending again replaces what CycleLab sent before; your own calendar entries are never touched."
            else "Connect intervals.icu in Settings to send these workouts to your Garmin.",
        )
        if (current != null) Explainer("The plan stays fixed for the week so you can check it off. Re-plan takes the coach's latest suggestion from today.")
    }
}

@Composable
private fun SessionRow(s: PlannedSession, status: SessionStatus?, rideLabel: String?) {
    val mark = when (status) {
        SessionStatus.DONE -> "✓ "
        SessionStatus.SWAPPED -> "↔ "
        SessionStatus.MISSED -> "✗ "
        SessionStatus.TODAY -> "● "
        SessionStatus.UPCOMING, null -> ""
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        val day = s.epochDay?.let { Fmt.weekday(it) + " · " }.orEmpty()
        Text("$mark$day${s.title} · ${Fmt.durationSec(s.minutes * 60)}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Text(s.detail, style = MaterialTheme.typography.bodySmall)
        if (status != null && status != SessionStatus.UPCOMING) {
            Text(status.label + (rideLabel?.let { ": $it" } ?: ""), style = MaterialTheme.typography.labelSmall,
                color = if (status == SessionStatus.MISSED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Past weeks: how much of each plan was ridden, and whether following it showed in fitness. */
@Composable
fun PlanHistoryCard(pc: PlanCompliance) {
    if (pc.history.isEmpty()) return
    SectionCard("Planned vs done", subtitle = "Earlier weeks' plans against what you rode") {
        pc.notes.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 2.dp)) }
        Spacer(Modifier.height(6.dp))
        dev.cyclelab.app.ui.TableRow(listOf("Week of", "Sessions", "Hours", "CTL"), header = true)
        pc.history.forEach { wk ->
            dev.cyclelab.app.ui.TableRow(listOf(
                Fmt.day(wk.startDay),
                "${wk.checks.count { it.status == SessionStatus.DONE }}/${wk.checks.size}",
                "${Fmt.f1(wk.actualHours)}/${Fmt.f1(wk.plannedHours)}",
                wk.ctlChange?.let { Fmt.signed(it) } ?: "–",
            ))
        }
    }
}
