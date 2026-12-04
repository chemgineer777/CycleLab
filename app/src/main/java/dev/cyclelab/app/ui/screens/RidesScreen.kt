package dev.cyclelab.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.cyclelab.app.ui.Fmt
import dev.cyclelab.core.fitness.FitnessReport

@Composable
fun RidesScreen(report: FitnessReport?, onOpen: (String) -> Unit) {
    val rides = report?.rides?.asReversed().orEmpty()
    if (rides.isEmpty()) {
        Text("No rides yet - import some from the Trends or Settings tab.", Modifier.padding(24.dp))
        return
    }
    val listState = rememberLazyListState()
    // Rides are keyed, so newer rides arriving (sync, import, re-analysis) would otherwise be inserted
    // above the viewport with the old top ride kept in place. If you were at the top, stay at the top.
    val newestId = rides.first().id
    val shownNewest = remember { arrayOf(newestId) }
    if (shownNewest[0] != newestId) {
        if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) listState.requestScrollToItem(0)
        shownNewest[0] = newestId
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(rides, key = { it.id }) { r ->
            Card(
                // Excluded rides stay listed (so they can be restored) but are visibly set apart.
                Modifier.fillMaxWidth().clickable { onOpen(r.id) }.alpha(if (r.excluded) 0.55f else 1f),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(Fmt.fullDate(r.epochDay), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        AssistChip(onClick = { onOpen(r.id) }, label = {
                            Text(when {
                                r.excluded -> "Excluded"
                                r.powerIgnored -> r.sessionType.label + " · power ignored"
                                else -> r.sessionType.label + if (r.indoor) " · indoor" else ""
                            })
                        })
                    }
                    Spacer(Modifier.height(2.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Metric("Time", Fmt.duration(r.movingMin))
                        Metric("TSS", Fmt.f0(r.tss))
                        Metric("NP", r.normalizedPower?.let { "${Fmt.f0(it)} W" } ?: "–")
                        Metric("HR", Fmt.f0(r.avgHr))
                        Metric("EF", Fmt.f2(r.efficiencyFactor))
                        Metric("°C", Fmt.f0(r.avgTempC))
                    }
                }
            }
        }
    }
}

@Composable
private fun Metric(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
