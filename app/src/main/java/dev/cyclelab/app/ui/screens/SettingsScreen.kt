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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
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
import dev.cyclelab.core.fitness.FtpEntry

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
    onSaveFtpEntry: (FtpEntry) -> Unit = {},
    onDeleteFtpEntry: (Long) -> Unit = {},
    onSetMeterPowerIgnored: (List<String>, Boolean) -> Unit = { _, _ -> },
) {
    val a = settings.athlete
    // Typed text survives rotation (rememberSaveable) and is only reset when *that section's*
    // saved values change - saving one section never wipes unsaved input in the other.
    var weight by rememberSaveable(a.weightKg) { mutableStateOf(fieldText(a.weightKg)) }
    var ftp by rememberSaveable(a.ftpOverride) { mutableStateOf(fieldText(a.ftpOverride)) }
    var lthr by rememberSaveable(a.thresholdHrOverride) { mutableStateOf(fieldText(a.thresholdHrOverride)) }
    var maxHr by rememberSaveable(a.maxHrOverride) { mutableStateOf(fieldText(a.maxHrOverride)) }
    var window by rememberSaveable(a.rollingWindowDays) { mutableStateOf(a.rollingWindowDays.toString()) }
    var refPower by rememberSaveable(a.hrReferencePower) { mutableStateOf(fieldText(a.hrReferencePower)) }
    var athleteErrors by rememberSaveable { mutableStateOf(mapOf<String, String>()) }
    val syncKey = listOf(settings.intervalsAthleteId, settings.intervalsApiKey, settings.historyFrom, settings.autoSync.toString())
    var icuId by rememberSaveable(syncKey) { mutableStateOf(settings.intervalsAthleteId) }
    var icuKey by rememberSaveable(syncKey) { mutableStateOf(settings.intervalsApiKey) }
    var historyFrom by rememberSaveable(syncKey) { mutableStateOf(settings.historyFrom) }
    var autoSync by rememberSaveable(syncKey) { mutableStateOf(settings.autoSync) }
    var historyError by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    fun saveSync(syncAfter: Boolean) {
        historyError = validateDate(historyFrom)
        if (historyError == null) onSaveSync(icuId, icuKey, historyFrom, autoSync, syncAfter)
    }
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
            NumberField("Weight (kg)", weight, null, athleteErrors["weight"]) { weight = it }
            NumberField("FTP (W)", ftp, c?.let { "Estimated: ${Fmt.f0(it.ftp)} W – ${it.ftpSource}" }, athleteErrors["ftp"]) { ftp = it }
            NumberField("Threshold HR (bpm)", lthr, c?.thresholdHr?.let { "Estimated: ${Fmt.f0(it)} – ${c.thresholdHrSource}" }, athleteErrors["lthr"]) { lthr = it }
            NumberField("Max HR (bpm)", maxHr, c?.maxHr?.let { "Estimated: ${Fmt.f0(it)} – ${c.maxHrSource}" }, athleteErrors["maxHr"]) { maxHr = it }
            NumberField("eFTP look-back window (days)", window, null, athleteErrors["window"]) { window = it }
            NumberField("Reference power for the HR trend (W)", refPower,
                report?.referencePower?.let { "Now ${Fmt.f0(it)} W (${report.referencePowerBasis}). Blank = ≈65% of FTP, an easy aerobic power." },
                athleteErrors["refPower"]) { refPower = it }
            Spacer(Modifier.height(8.dp))
            Button(onClick = {
                // Validate everything first: a typo must never silently clear or corrupt a value.
                val parsed = mapOf(
                    "weight" to parseField(weight, 30.0..200.0, "kg"),
                    "ftp" to parseField(ftp, 50.0..600.0, "W"),
                    "lthr" to parseField(lthr, 80.0..220.0, "bpm"),
                    "maxHr" to parseField(maxHr, 100.0..230.0, "bpm"),
                    "window" to parseField(window, 14.0..365.0, "days", allowBlank = false),
                    "refPower" to parseField(refPower, 50.0..600.0, "W"),
                )
                athleteErrors = parsed.mapNotNull { (k, v) -> v.error?.let { k to it } }.toMap()
                if (athleteErrors.isEmpty()) onSaveAthlete {
                    it.copy(
                        weightKg = parsed.getValue("weight").value,
                        ftpOverride = parsed.getValue("ftp").value,
                        thresholdHrOverride = parsed.getValue("lthr").value,
                        maxHrOverride = parsed.getValue("maxHr").value,
                        rollingWindowDays = parsed.getValue("window").value!!.toInt(),
                        hrReferencePower = parsed.getValue("refPower").value,
                    )
                }
            }) { Text("Save") }
        }

        FtpHistoryCard(a, onSaveFtpEntry, onDeleteFtpEntry)

        report?.powerMeters?.let { PowerMetersCard(it, a.powerIgnoredRideIds, onSetMeterPowerIgnored) }

        SectionCard("Automatic sync", subtitle = "Garmin only offers its activity API to approved companies. intervals.icu is free, syncs from Garmin Connect, and gives you a personal API key – CycleLab pulls your rides from there.") {
            OutlinedTextField(icuKey, { icuKey = it }, label = { Text("intervals.icu API key") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(icuId, { icuId = it }, label = { Text("Athlete ID (0 = the key's owner)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(historyFrom, { historyFrom = it; historyError = null }, label = { Text("Download history from (YYYY-MM-DD)") }, singleLine = true,
                isError = historyError != null,
                supportingText = { Text(historyError ?: "Blank = last 5 years. New rides come first; history fills in behind.") }, modifier = Modifier.fillMaxWidth())
            // The whole row is the switch, so its text is the switch's accessible label.
            Row(
                Modifier.fillMaxWidth().toggleable(value = autoSync, role = Role.Switch, onValueChange = { autoSync = it }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Sync automatically (every ~6 h and on open)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(autoSync, onCheckedChange = null)
            }
            Explainer("Key: intervals.icu → Settings → Developer Settings. Connect Garmin Connect directly in intervals.icu – rides that arrive there via Strava can't be downloaded.")
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { saveSync(false) }) { Text("Save") }
                Button(onClick = { saveSync(true) }, enabled = syncProgress == null && icuKey.isNotBlank()) { Text("Sync now") }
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
    // Wellness is optional: only mention it once there's something to say.
    st.wellnessError?.let { KeyValue("Wellness (HRV, sleep)", "not downloaded: $it") }
}

private class Parsed(val value: Double?, val error: String?)

/** Accepts "72.5" or "72,5" (comma-decimal locales); blank = "estimate it" unless [allowBlank] is false. */
private fun parseField(text: String, range: ClosedFloatingPointRange<Double>, unit: String, allowBlank: Boolean = true): Parsed {
    val t = text.trim().replace(',', '.')
    if (t.isEmpty()) return if (allowBlank) Parsed(null, null) else Parsed(null, "Required")
    val v = t.toDoubleOrNull() ?: return Parsed(null, "Not a number")
    if (v !in range) return Parsed(null, "Enter ${range.start.toInt()}–${range.endInclusive.toInt()} $unit")
    return Parsed(v, null)
}

/** Field text in a locale-neutral form that [parseField] always reads back exactly. */
private fun fieldText(v: Double?): String = v?.let { if (it == Math.rint(it)) it.toLong().toString() else String.format(java.util.Locale.ROOT, "%.1f", it) }.orEmpty()

private fun validateDate(text: String): String? =
    if (text.isBlank() || runCatching { java.time.LocalDate.parse(text.trim()) }.isSuccess) null
    else "Use YYYY-MM-DD, e.g. 2021-01-01"

@Composable
private fun NumberField(label: String, value: String, hint: String? = null, error: String? = null, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { v -> onChange(v.filter { it.isDigit() || it == '.' || it == ',' }) },
        label = { Text(label) },
        isError = error != null,
        supportingText = (error ?: hint)?.let { { Text(it) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}
