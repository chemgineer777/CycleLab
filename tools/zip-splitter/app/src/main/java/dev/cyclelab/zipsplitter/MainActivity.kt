package dev.cyclelab.zipsplitter

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val vm: SplitViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // "Share" a zip to this app from a file manager / browser.
        if (savedInstanceState == null) incomingUri(intent)?.let(vm::split)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Screen(vm, ::share) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        incomingUri(intent)?.let(vm::split)
    }

    @Suppress("DEPRECATION")
    private fun incomingUri(intent: Intent?): Uri? = when (intent?.action) {
        Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM)
        Intent.ACTION_VIEW -> intent.data
        else -> null
    }

    private fun share(parts: List<SavedPart>) {
        if (parts.isEmpty()) return
        val send = if (parts.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, parts[0].uri)
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(parts.map { it.uri }))
        }
        send.type = "application/zip"
        send.clipData = ClipData.newRawUri(parts[0].name, parts[0].uri).apply {
            parts.drop(1).forEach { addItem(ClipData.Item(it.uri)) }
        }
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Send parts"))
    }
}

@Composable
private fun Screen(vm: SplitViewModel, share: (List<SavedPart>) -> Unit) {
    val state by vm.state.collectAsState()
    val limit by vm.limitMb.collectAsState()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.split(uri)
    }
    val working = state is UiState.Working

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Zip Splitter", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "Choose a zip and it's split into smaller zips, each one complete on its own, saved to " +
                "Downloads › ZipSplitter.",
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = limit,
            onValueChange = { vm.limitMb.value = it },
            label = { Text("Each part smaller than (MB)") },
            singleLine = true,
            enabled = !working,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            supportingText = {
                Text(vm.limitBytes()?.let { "Every part will be under ${"%,d".format(it)} bytes" } ?: "At least 1 MB")
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { pick.launch(arrayOf("*/*")) },
            enabled = !working,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Choose zip file") }

        when (val s = state) {
            UiState.Idle -> Unit
            is UiState.Working -> Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.padding(end = 12.dp))
                        Text(s.step)
                    }
                    s.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
                }
            }
            is UiState.Failed -> Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Couldn't split that file", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error)
                    Text(s.message)
                }
            }
            is UiState.Done -> Done(s, share, vm::reset)
        }
    }
}

@Composable
private fun Done(s: UiState.Done, share: (List<SavedPart>) -> Unit, reset: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "${s.inputName} → ${s.parts.size} part${if (s.parts.size == 1) "" else "s"}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text("Saved in ${s.folder}", style = MaterialTheme.typography.bodySmall)
            if (s.splitFiles.isNotEmpty()) {
                Text(
                    "${s.splitFiles.size} file${if (s.splitFiles.size == 1) " was" else "s were"} too big for one part " +
                        "and were cut into .001, .002… pieces. HOW-TO-REJOIN.txt in the last part explains how to join them.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            for (p in s.parts) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.name, style = MaterialTheme.typography.bodyMedium)
                        Text(mb(p.bytes), style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { share(listOf(p)) }) { Text("Share") }
                }
            }
            Row {
                Button(onClick = { share(s.parts) }) { Text("Share all") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = reset) { Text("Done") }
            }
        }
    }
}

private fun mb(bytes: Long) = "%.2f MB".format(bytes / 1_000_000.0)
