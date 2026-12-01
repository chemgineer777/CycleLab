package dev.cyclelab.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.ui.Alignment
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.cyclelab.app.data.AppSettings
import dev.cyclelab.app.ui.Explainer
import dev.cyclelab.app.ui.Fmt
import dev.cyclelab.app.ui.KeyValue
import dev.cyclelab.app.ui.SectionCard
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessReport

@Composable
fun SettingsScreen(
    settings: AppSettings,
    report: FitnessReport?,
    busy: Boolean,
    onSaveAthlete: ((AthleteSettings) -> AthleteSettings) -> Unit,
    syncProgress: String?,
    onSaveSync: (athleteId: String, apiKey: String, historyFrom: String, autoSync: Boolean, syncAfter: Boolean) -> Unit,
    onImport: () -> Unit,
    onDemo: () -> Unit,
    onShare: () -> Unit,
    onDeleteAll: () -> Unit,
) {
    val a = settings.athlete
    var weight by remember(a) { mutableStateOf(a.weightKg?.let { Fmt.f1(it) }.orEmpty()) }
    var ftp by remember(a) { mutableStateOf(a.ftpOverride?.let { Fmt.f0(it) }.orEmpty()) }
    var lthr by remember(a) { mutableStateOf(a.thresholdHrOverride?.let { Fmt.f0(it) }.orEmpty()) }
    var maxHr by remember(a) { mutableStateOf(a.maxHrOverride?.let { Fmt.f0(it) }.orEmpty()) }
    var window by remember(a) { mutableStateOf(a.rollingWindowDays.toString()) }
    var icuId by remember(settings) { mutableStateOf(settings.intervalsAthleteId) }
    var icuKey by remember(settings) { mutableStateOf(settings.intervalsApiKey) }
    var historyFrom by remember(settings) { mutableStateOf(settings.historyFrom) }
    var autoSync by remember(settings) { mutableStateOf(settings.autoSync) }
    var confirmDelete by remember { mutableStateOf(false) }
    val c = report?.current

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionCard("Your data") {
            Button(onClick = onImport, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Import FIT / ZIP files") }
            Explainer("Pick individual .fit files or your full Garmin Connect export zip (garmin.com → Account → Data Management → Export Your Data). Already-imported rides are skipped.")
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onShare, enabled = report != null, modifier = Modifier.weight(1f)) { Text("Share report") }
                OutlinedButton(onClick = onDemo, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Demo data") }
            }
            Spacer(Modifier.height(4.dp))
            TextButton(onClick = { confirmDelete = true }, enabled = !busy) { Text("Delete all rides") }
        }

        SectionCard("Athlete", subtitle = "Leave blank to estimate from your rides") {
            NumberField("Weight (kg)", weight) { weight = it }
            NumberField("FTP (W)", ftp, c?.let { "Estimated: ${Fmt.f0(it.ftp)} W – ${it.ftpSource}" }) { ftp = it }
            NumberField("Threshold HR (bpm)", lthr, c?.thresholdHr?.let { "Estimated: ${Fmt.f0(it)} – ${c.thresholdHrSource}" }) { lthr = it }
            NumberField("Max HR (bpm)", maxHr, c?.maxHr?.let { "Estimated: ${Fmt.f0(it)} – ${c.maxHrSource}" }) { maxHr = it }
            NumberField("eFTP look-back window (days)", window) { window = it }
            Spacer(Modifier.height(8.dp))
            Button(onClick = {
                onSaveAthlete {
                    it.copy(
                        weightKg = weight.toDoubleOrNull(),
                        ftpOverride = ftp.toDoubleOrNull(),
                        thresholdHrOverride = lthr.toDoubleOrNull(),
                        maxHrOverride = maxHr.toDoubleOrNull(),
                        rollingWindowDays = window.toIntOrNull()?.coerceIn(14, 365) ?: 60,
                    )
                }
            }) { Text("Save") }
        }

        SectionCard("Automatic sync", subtitle = "Garmin only offers its activity API to approved companies. intervals.icu is free, syncs from Garmin Connect, and gives you a personal API key – CycleLab pulls your rides from there.") {
            OutlinedTextField(icuKey, { icuKey = it }, label = { Text("intervals.icu API key") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(icuId, { icuId = it }, label = { Text("Athlete ID (0 = the key's owner)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(historyFrom, { historyFrom = it }, label = { Text("Download history from (YYYY-MM-DD)") }, singleLine = true,
                supportingText = { Text("Blank = last 5 years. New rides come first; history fills in behind.") }, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Sync automatically (every ~6 h and on open)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(autoSync, { autoSync = it })
            }
            Explainer("Key: intervals.icu → Settings → Developer Settings. Connect Garmin Connect directly in intervals.icu – rides that arrive there via Strava can't be downloaded.")
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onSaveSync(icuId, icuKey, historyFrom, autoSync, false) }) { Text("Save") }
                Button(onClick = { onSaveSync(icuId, icuKey, historyFrom, autoSync, true) }, enabled = syncProgress == null && icuKey.isNotBlank()) { Text("Sync now") }
            }
            if (settings.syncConfigured) SyncStatus(settings, syncProgress)
        }

        if (c != null) SectionCard("Current thresholds") {
            KeyValue("FTP", "${Fmt.f0(c.ftp)} W", c.ftpSource)
            c.cp?.takeIf { !it.isNaN() }?.let { KeyValue("Critical power", "${Fmt.f0(it)} W", "W′ ${Fmt.f1(c.wPrimeJ?.div(1000))} kJ") }
            c.thresholdHr?.let { KeyValue("Threshold HR", "${Fmt.f0(it)} bpm", c.thresholdHrSource) }
            c.maxHr?.let { KeyValue("Max HR", "${Fmt.f0(it)} bpm", c.maxHrSource) }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete all rides?") },
        text = { Text("This removes every imported ride and FIT file from this phone. Your settings are kept.") },
        confirmButton = { TextButton(onClick = { confirmDelete = false; onDeleteAll() }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
}

@Composable
private fun SyncStatus(settings: AppSettings, progress: String?) {
    val st = settings.sync
    Spacer(Modifier.height(8.dp))
    progress?.let { KeyValue("Now", it) }
    KeyValue("Last sync", st.lastRunEpochSec?.let {
        java.time.Instant.ofEpochSecond(it).atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("d MMM, HH:mm"))
    } ?: "never")
    val from = settings.historyFromDate()
    KeyValue("History", when {
        st.historyComplete(from) -> "complete back to $from"
        st.backfilledToDay != null -> "downloaded back to ${java.time.LocalDate.ofEpochDay(st.backfilledToDay!!)} (continuing to $from)"
        else -> "not started"
    })
    KeyValue("Activities processed", "${st.processedIds.size}" + if (st.unavailableIds.isNotEmpty()) " · ${st.unavailableIds.size} not downloadable" else "")
    st.lastError?.let { KeyValue("Last error", it) }
}

@Composable
private fun NumberField(label: String, value: String, hint: String? = null, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { v -> onChange(v.filter { it.isDigit() || it == '.' }) },
        label = { Text(label) },
        supportingText = hint?.let { { Text(it) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}
