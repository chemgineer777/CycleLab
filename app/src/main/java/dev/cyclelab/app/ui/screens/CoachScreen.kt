package dev.cyclelab.app.ui.screens

import dev.cyclelab.core.response.ZoneDose
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.cyclelab.app.ui.Explainer
import dev.cyclelab.app.ui.Fmt
import dev.cyclelab.app.ui.KeyValue
import dev.cyclelab.app.ui.SectionCard
import dev.cyclelab.app.ui.StatRow
import dev.cyclelab.app.ui.TableRow
import dev.cyclelab.app.ui.charts.ChartPoint
import dev.cyclelab.app.ui.charts.DivergingBars
import dev.cyclelab.app.ui.charts.LineChart
import dev.cyclelab.app.ui.charts.LineSeries
import dev.cyclelab.app.ui.charts.LineStyle
import dev.cyclelab.app.ui.theme.LocalChartColors
import dev.cyclelab.core.coach.CoachReport
import dev.cyclelab.core.coach.EventPriority
import dev.cyclelab.core.coach.FindingKind
import dev.cyclelab.core.coach.GoalFocus
import dev.cyclelab.core.coach.TargetEvent
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.insights.Evidence
import java.time.LocalDate
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The coach: your goal and events, where you are in the season, what has worked for you, and this
 * week's plan. Goal/events live in [AthleteSettings], so changing them re-runs the analysis.
 */
@Composable
fun CoachScreen(
    report: FitnessReport?,
    athlete: AthleteSettings,
    onSaveGoal: (GoalFocus, Double?) -> Unit,
    onSaveEvent: (TargetEvent) -> Unit,
    onDeleteEvent: (String) -> Unit,
    canSendToCalendar: Boolean = false,
    onReplan: () -> Unit = {},
    onSendToCalendar: () -> Unit = {},
) {
    var editGoal by rememberSaveable { mutableStateOf(false) }
    var editingEventId by rememberSaveable { mutableStateOf<String?>(null) } // "" = new event
    val today = LocalDate.now().toEpochDay()
    val coach = report?.coach

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        coach?.readiness?.let { r -> item { ReadinessCard(r) } }
        if (coach != null) item { NotesCard(coach) }

        item {
            SectionCard("Goal & events", subtitle = "What you're training for. The plan is built around your next A event (or a close B event).") {
                if (editGoal) GoalEditor(athlete, onCancel = { editGoal = false }) { g, h -> editGoal = false; onSaveGoal(g, h) }
                else {
                    KeyValue("Training for", athlete.goal.label, athlete.goal.description)
                    KeyValue("Time available", athlete.weeklyHoursAvailable?.let { "${Fmt.f1(it)} h / week" } ?: "Not set",
                        if (athlete.weeklyHoursAvailable == null) "The plan follows your recent riding" else null)
                    OutlinedButton(onClick = { editGoal = true }, modifier = Modifier.padding(top = 4.dp)) { Text("Edit goal") }
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                val events = athlete.events.sortedBy { it.epochDay }
                if (events.isEmpty()) Explainer("No events yet. Add one to get phases (base → build → peak → taper) and race-day form projections.")
                events.forEach { e ->
                    if (editingEventId == e.id) EventEditor(e, athlete.goal, onCancel = { editingEventId = null }) { editingEventId = null; onSaveEvent(it) }
                    else EventRow(e, today, onEdit = { editingEventId = e.id }, onDelete = { onDeleteEvent(e.id) })
                }
                if (editingEventId == "") EventEditor(null, athlete.goal, onCancel = { editingEventId = null }) { editingEventId = null; onSaveEvent(it) }
                else OutlinedButton(onClick = { editingEventId = "" }, modifier = Modifier.padding(top = 8.dp)) { Text("Add event") }
            }
        }

        if (report == null || coach == null) {
            item { Text("Import or sync rides and the coach will analyse what works for you.", Modifier.padding(8.dp)) }
            return@LazyColumn
        }

        item { PlanCard(coach, canSendToCalendar, onReplan, onSendToCalendar) }
        coach.compliance?.let { pc -> if (pc.history.isNotEmpty()) item { PlanHistoryCard(pc) } }
        item { ResponsesCard(coach) }
        coach.load?.let { load ->
            if (load.projectedCtl.size >= 2) item {
                val cc = LocalChartColors.current
                val title = coach.targetEvent?.let { "Road to ${it.name.ifBlank { "your event" }}" } ?: "Next 8 weeks"
                SectionCard(title, subtitle = "Projected fitness (CTL) and form (TSB) if you follow the plan, in TSS/day. Form rising above 0 = fresh.") {
                    LineChart(
                        listOf(
                            LineSeries("Fitness (CTL)", load.projectedCtl.map { ChartPoint(it.epochDay.toDouble(), it.value) }, cc.s1),
                            LineSeries("Form (TSB)", load.projectedTsb.map { ChartPoint(it.epochDay.toDouble(), it.value) }, cc.s3, LineStyle.Dashed),
                        ),
                        xLabel = { Fmt.day(it.toLong()) }, tooltipX = { Fmt.fullDate(it.toLong()) }, tooltipY = { it.roundToInt().toString() },
                        dateAxis = true, referenceY = 0.0, height = 190.dp,
                    )
                    Explainer("Now: CTL ${Fmt.f0(load.ctl)}, form ${Fmt.signed(load.tsb, 0)}. Planned ramp ${Fmt.signed(load.rampPerWeek)} CTL a week at ~${Fmt.f0(load.tssPerHour)} TSS per hour.")
                    coach.upcoming.forEach { o ->
                        Spacer(Modifier.height(8.dp))
                        Text("${o.event.priority.name} · ${o.event.name.ifBlank { "Event" }} – ${Fmt.fullDate(o.event.epochDay)}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        if (o.projectedCtl != null && o.projectedTsb != null)
                            Text("Projected CTL ${Fmt.f0(o.projectedCtl)} · form ${Fmt.signed(o.projectedTsb, 0)} (target ${Fmt.signed(o.targetTsb.min, 0)} to ${Fmt.signed(o.targetTsb.max, 0)})",
                                style = MaterialTheme.typography.bodySmall)
                        Text(o.advice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (coach.findings.isNotEmpty()) item {
            SectionCard("Strengths and limiters", subtitle = "Your profile against what ${coach.targetEvent?.focus?.label?.lowercase() ?: coach.goal.label.lowercase()} demands") {
                coach.findings.forEach { f ->
                    val mark = when (f.kind) { FindingKind.LIMITER -> "▼ Limiter"; FindingKind.STRENGTH -> "▲ Strength"; FindingKind.NOTE -> "• Note" }
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Text("$mark: ${f.title}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(f.detail, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        item {
            Column {
                coach.caveats.forEach { Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 3.dp)) }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun NotesCard(c: CoachReport) {
    SectionCard("Coach", subtitle = "${c.phase.label} phase · ${c.goal.label}") {
        c.notes.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 3.dp)) }
    }
}

@Composable
private fun ResponsesCard(c: CoachReport) {
    SectionCard("What works for you", subtitle = "Change in aerobic fitness on steady rides (efficiency, heart rate at a fixed power, drift, power fade) per extra hour a week in each power zone, counted by how hard it is (1 h aerobic = 15 min sweet spot = 7.5 min threshold = 5 min VO2max = 4 min anaerobic). Faded = not clear from your data yet.") {
        val withData = c.responses.filter { it.scorePerHourWeek != null }
        if (withData.isEmpty()) Explainer("Needs about 5 months and 60 rides with power and heart rate, with some variety in what you did, before this can be estimated. Until then the plan uses standard periodisation.")
        else {
            val maxAbs = withData.maxOf { abs(it.scorePerHourWeek!!) }.coerceAtLeast(0.05)
            DivergingBars(withData.map { ZoneDose.label(it.type) to it.scorePerHourWeek!! }, maxAbs, { Fmt.signed(it, 2) },
                muted = withData.indices.filter { !withData[it].evidence.graded }.toSet())
            Spacer(Modifier.height(8.dp))
        }
        TableRow(listOf("Zone", "Efficiency", "Evidence", "Last 12 wk"), header = true)
        c.responses.forEach { r ->
            TableRow(listOf(ZoneDose.label(r.type), r.efficiencyPctPerHourWeek?.let { Fmt.signed(it, 1) + "%" } ?: "–", r.evidence.label, "${Fmt.f1(r.recentHours)} h"))
        }
        if (c.responses.any { it.evidence == Evidence.LEANING }) Explainer("Early sign = your data leans that way, but it isn't clear of chance yet, so the plan doesn't act on it.")
        val graded = c.contrasts.filter { it.evidence.graded }
        if (graded.isEmpty()) Explainer("The plan changes your intensity mix only when one kind of intensity clearly beats another for the same training load. None does yet.")
        else graded.forEach { Explainer("Time at ${ZoneDose.label(it.better).lowercase()} beats ${ZoneDose.label(it.worse).lowercase()} for the same load (${it.evidence.label.lowercase()} evidence), so the plan moves some time to ${it.better.label.lowercase()} sessions.") }
        Explainer("Scores are in units of your ride-to-ride variation. These measure aerobic fitness, not sprint or all-out power.")
    }
}

@Composable
private fun EventRow(e: TargetEvent, today: Long, onEdit: () -> Unit, onDelete: () -> Unit) {
    val days = e.epochDay - today
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("${e.priority.name} · ${e.name.ifBlank { "Event" }}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text("${Fmt.fullDate(e.epochDay)} · ${when { days > 0 -> "in $days days"; days == 0L -> "today"; else -> "${-days} days ago" }} · ${e.focus.label} · ${Fmt.f1(e.hours)} h",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = onEdit) { Text("Edit") }
        IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, contentDescription = "Delete ${e.name.ifBlank { "event" }}") }
    }
}

/** Inline (not a dialog), so it scrolls with the page and stays usable with the keyboard up. */
@Composable
private fun GoalEditor(a: AthleteSettings, onCancel: () -> Unit, onSave: (GoalFocus, Double?) -> Unit) {
    var goal by rememberSaveable { mutableStateOf(a.goal) }
    var hours by rememberSaveable { mutableStateOf(a.weeklyHoursAvailable?.let { fieldText(it) }.orEmpty()) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth()) {
        Text("What are you training for?", style = MaterialTheme.typography.labelMedium)
        FocusChips(goal) { goal = it }
        Explainer(goal.description)
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(hours, { v -> hours = v.filter { it.isDigit() || it == '.' || it == ',' }; error = null },
            label = { Text("Hours a week available") }, singleLine = true, isError = error != null,
            supportingText = { Text(error ?: "Blank = plan around your recent riding") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val t = hours.trim().replace(',', '.')
                val h = t.toDoubleOrNull()
                when {
                    t.isEmpty() -> onSave(goal, null)
                    h == null || h !in 1.0..40.0 -> error = "Enter 1–40 hours"
                    else -> onSave(goal, h)
                }
            }) { Text("Save goal") }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

@Composable
private fun EventEditor(existing: TargetEvent?, defaultFocus: GoalFocus, onCancel: () -> Unit, onSave: (TargetEvent) -> Unit) {
    val key = existing?.id ?: "new"
    var name by rememberSaveable(key) { mutableStateOf(existing?.name.orEmpty()) }
    var date by rememberSaveable(key) { mutableStateOf(existing?.let { LocalDate.ofEpochDay(it.epochDay).toString() }.orEmpty()) }
    var priority by rememberSaveable(key) { mutableStateOf(existing?.priority ?: EventPriority.A) }
    var focus by rememberSaveable(key) { mutableStateOf(existing?.focus ?: defaultFocus.takeIf { it != GoalFocus.GENERAL_FITNESS } ?: GoalFocus.GRAN_FONDO) }
    var hours by rememberSaveable(key) { mutableStateOf(existing?.durationHours?.let { fieldText(it) }.orEmpty()) }
    var dateError by rememberSaveable(key) { mutableStateOf<String?>(null) }
    var hoursError by rememberSaveable(key) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(if (existing == null) "New event" else "Edit event", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(date, { date = it; dateError = null }, label = { Text("Date (YYYY-MM-DD)") }, singleLine = true,
            isError = dateError != null, supportingText = dateError?.let { { Text(it) } }, modifier = Modifier.fillMaxWidth())
        Text("Priority", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EventPriority.entries.forEach { p -> FilterChip(selected = p == priority, onClick = { priority = p }, label = { Text(p.label) }) }
        }
        Text("Type", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
        FocusChips(focus, includeGeneral = false) { focus = it }
        OutlinedTextField(hours, { v -> hours = v.filter { it.isDigit() || it == '.' || it == ',' }; hoursError = null },
            label = { Text("Expected riding time (hours)") }, singleLine = true, isError = hoursError != null,
            supportingText = { Text(hoursError ?: "Blank = typical for this type (${Fmt.f1(focus.typicalHours)} h)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val d = runCatching { LocalDate.parse(date.trim()) }.getOrNull()
                val ht = hours.trim().replace(',', '.')
                val h = ht.toDoubleOrNull()
                dateError = if (d == null) "Use YYYY-MM-DD, e.g. ${LocalDate.now().plusMonths(3)}" else null
                hoursError = if (ht.isNotEmpty() && (h == null || h !in 0.2..72.0)) "Enter 0.2–72 hours" else null
                if (d != null && hoursError == null) onSave(
                    TargetEvent(
                        id = existing?.id ?: UUID.randomUUID().toString(),
                        name = name.trim(), epochDay = d.toEpochDay(), priority = priority, focus = focus,
                        durationHours = if (ht.isEmpty()) null else h,
                    )
                )
            }) { Text("Save event") }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

/** Locale-neutral number text that the editors read back exactly. */
private fun fieldText(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else String.format(java.util.Locale.ROOT, "%.1f", v)

@Composable
private fun FocusChips(selected: GoalFocus, includeGeneral: Boolean = true, onSelect: (GoalFocus) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GoalFocus.entries.filter { includeGeneral || it != GoalFocus.GENERAL_FITNESS }.forEach { g ->
            FilterChip(selected = g == selected, onClick = { onSelect(g) }, label = { Text(g.label) })
        }
    }
}
