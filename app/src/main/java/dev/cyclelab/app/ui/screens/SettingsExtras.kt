package dev.cyclelab.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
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
import dev.cyclelab.app.ui.SectionCard
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FtpEntry
import dev.cyclelab.core.fitness.PowerMeterReport
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Known FTP values over time (lab or field tests). Each applies from its date until the next, so
 * older rides' TSS and zones use the FTP you actually had then. Inline editor (no dialog).
 */
@Composable
fun FtpHistoryCard(a: AthleteSettings, onSave: (FtpEntry) -> Unit, onDelete: (Long) -> Unit) {
    var adding by rememberSaveable { mutableStateOf(false) }
    SectionCard("FTP history", subtitle = "FTPs from tests over time. Each applies from its date until the next, so older rides are scored against the FTP you had then.") {
        if (a.ftpOverride != null) Explainer(a.ftpOverrideFromDay?.let { "The FTP set above (${Fmt.f0(a.ftpOverride)} W) is used for rides from ${Fmt.fullDate(it)}. Older rides use this history, or the estimate from your rides if it's empty." }
            ?: "A fixed FTP (${Fmt.f0(a.ftpOverride)} W) is set above and is used for every ride. Clear it to use this history.")
        val entries = a.ftpHistory.sortedByDescending { it.epochDay }
        if (entries.isEmpty()) Explainer("No entries: FTP is estimated from your rides.")
        entries.forEach { e ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${Fmt.f0(e.ftp)} W", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text("from ${Fmt.fullDate(e.epochDay)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { onDelete(e.epochDay) }) { Icon(Icons.Filled.Delete, contentDescription = "Delete FTP ${Fmt.f0(e.ftp)} W from ${Fmt.fullDate(e.epochDay)}") }
            }
        }
        if (adding) FtpEntryEditor(onCancel = { adding = false }) { adding = false; onSave(it) }
        else OutlinedButton(onClick = { adding = true }, modifier = Modifier.padding(top = 4.dp)) { Text("Add FTP") }
    }
}

@Composable
private fun FtpEntryEditor(onCancel: () -> Unit, onSave: (FtpEntry) -> Unit) {
    var date by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
    var watts by rememberSaveable { mutableStateOf("") }
    var dateError by rememberSaveable { mutableStateOf<String?>(null) }
    var wattsError by rememberSaveable { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        OutlinedTextField(date, { date = it; dateError = null }, label = { Text("From (YYYY-MM-DD)") }, singleLine = true,
            isError = dateError != null, supportingText = dateError?.let { { Text(it) } }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(watts, { v -> watts = v.filter { it.isDigit() }; wattsError = null }, label = { Text("FTP (W)") }, singleLine = true,
            isError = wattsError != null, supportingText = wattsError?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val d = runCatching { LocalDate.parse(date.trim()) }.getOrNull()
                val w = watts.trim().toDoubleOrNull()
                dateError = when {
                    d == null -> "Use YYYY-MM-DD"
                    d.isAfter(LocalDate.now()) -> "Can't be in the future"
                    else -> null
                }
                wattsError = if (w == null || w !in 50.0..600.0) "Enter 50–600 W" else null
                if (dateError == null && wattsError == null) onSave(FtpEntry(d!!.toEpochDay(), w!!))
            }) { Text("Save FTP") }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

/** Every power meter / smart trainer seen, with a warning when one reads off from your main one. */
@Composable
fun PowerMetersCard(pm: PowerMeterReport, ignored: Set<String>, onSetIgnored: (List<String>, Boolean) -> Unit) {
    SectionCard("Power meters", subtitle = "Compared on steady rides by power per heartbeat, against your main meter at around the same time. 20% or more apart is flagged.") {
        pm.warnings.forEach { Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 3.dp)) }
        pm.meters.forEach { m ->
            val allIgnored = m.rideIds.isNotEmpty() && m.rideIds.all { it in ignored }
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                Text(m.name + if (m.main) " · main" else "", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    "${m.rides} rides, ${Fmt.shortDate(m.firstDay)} – ${Fmt.shortDate(m.lastDay)}" + when {
                        m.main -> ""
                        m.ratioVsOthers != null -> {
                            val pct = (m.ratioVsOthers!! - 1) * 100
                            if (abs(pct) < 0.5) " · reads the same as your main meter" else " · reads ${abs(pct).roundToInt()}% ${if (pct > 0) "higher" else "lower"}"
                        }
                        else -> " · not enough steady rides to compare"
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (m.flagged || allIgnored) TextButton(onClick = { onSetIgnored(m.rideIds, !allIgnored) }) {
                    Text(if (allIgnored) "Use this meter's power again" else "Ignore power from this meter")
                }
            }
        }
    }
}
