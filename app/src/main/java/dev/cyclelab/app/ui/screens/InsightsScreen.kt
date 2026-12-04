package dev.cyclelab.app.ui.screens

import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.cyclelab.app.ui.Explainer
import dev.cyclelab.app.ui.Fmt
import dev.cyclelab.app.ui.KeyValue
import dev.cyclelab.app.ui.SectionCard
import dev.cyclelab.app.ui.TableRow
import dev.cyclelab.app.ui.charts.ChartPoint
import dev.cyclelab.app.ui.charts.DivergingBars
import dev.cyclelab.app.ui.charts.LineChart
import dev.cyclelab.app.ui.charts.LineSeries
import dev.cyclelab.app.ui.charts.LineStyle
import dev.cyclelab.app.ui.theme.LocalChartColors
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.insights.TrainingBlock
import kotlin.math.abs

@Composable
fun InsightsScreen(report: FitnessReport?, onOpenReport: () -> Unit = {}, onShareReport: () -> Unit = {}) {
    if (report == null) { Text("Import rides to see insights.", Modifier.padding(24.dp)); return }
    val ins = report.insights
    val cc = LocalChartColors.current
    var markerIdx by rememberSaveable { mutableIntStateOf(0) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // ---- Training response report ----------------------------------------------------------------
        TrainingReport.build(report)?.let { rr ->
            item {
                SectionCard("Training response report", subtitle = "What went with your gains, with the sample sizes and confidence behind it. One page you can share.") {
                    Text(rr.verdict, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onOpenReport) { Text("Open report") }
                        OutlinedButton(onClick = onShareReport) { Text("Share") }
                    }
                }
            }
        }
        // ---- What worked -----------------------------------------------------------------------------
        item {
            SectionCard("What worked", subtitle = "Training in each 4-week block vs how your fitness markers changed over it") {
                if (ins.headlines.isEmpty()) Explainer(ins.caveats.lastOrNull() ?: "No clear findings yet.")
                ins.headlines.forEach { h ->
                    Text("• $h", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 3.dp))
                }
            }
        }
        if (ins.markers.isNotEmpty()) {
            item {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ins.markers.forEachIndexed { i, m -> FilterChip(selected = i == markerIdx, onClick = { markerIdx = i }, label = { Text(m.marker) }) }
                }
            }
            val m = ins.markers[markerIdx.coerceIn(0, ins.markers.lastIndex)]
            item {
                SectionCard("Training vs ${m.marker} change", subtitle = "${m.description}, measured a week after each block (adaptation lag). Spearman ρ across ${m.windows} blocks; blue = more of this went with bigger gains.") {
                    if (m.correlations.isEmpty()) Explainer("Need at least 8 four-week blocks with this marker - keep riding!")
                    else {
                        val shown = m.correlations.take(10)
                        DivergingBars(shown.map { it.feature to it.spearman }, 1.0, { "%.2f".format(it) },
                            muted = shown.indices.filter { !shown[it].significant }.toSet())
                        Explainer("Faded bars aren't statistically significant once overlapping blocks are accounted for (≈${maxOf(3, m.windows / 4)} independent blocks).")
                        Spacer(Modifier.height(10.dp))
                        TableRow(listOf("Feature", "Top ⅓", "Bottom ⅓"), header = true)
                        m.correlations.take(6).forEach { TableRow(listOf(it.feature, Fmt.pct(it.responseTopThirdPct), Fmt.pct(it.responseBottomThirdPct))) }
                        Explainer("Average ${m.marker} change in blocks where each feature was in its top vs bottom third.")
                    }
                }
            }
            if (m.sessionTypes.isNotEmpty()) item {
                SectionCard("After each session type", subtitle = "${m.marker} change over the next ${m.horizonDays} days, relative to your typical ${m.horizonDays}-day change (${Fmt.pct(m.baselineResponsePct)})") {
                    val maxAbs = m.sessionTypes.maxOf { abs(it.liftPct) }.coerceAtLeast(0.5)
                    DivergingBars(m.sessionTypes.map { "${it.type.label} (${it.sessions})" to it.liftPct }, maxAbs, { Fmt.pct(it) },
                        muted = m.sessionTypes.indices.filter { !m.sessionTypes[it].significant }.toSet())
                    Explainer("Faded = within the noise of your normal month-to-month variation.")
                }
            }
            if (m.multivariate.isNotEmpty()) item {
                SectionCard("Each kind of training, holding the others fixed", subtitle = "Standardised ridge-regression coefficients - which ingredient mattered most once the rest of the mix is accounted for") {
                    DivergingBars(m.multivariate.map { it.feature to it.standardizedBeta }, m.multivariate.maxOf { abs(it.standardizedBeta) }.coerceAtLeast(0.1), { "%.2f".format(it) })
                }
            }
            if (m.bestBlocks.isNotEmpty()) item {
                SectionCard("Your best and worst blocks", subtitle = "Non-overlapping 4-week windows with the largest ${m.marker} changes") {
                    m.bestBlocks.forEach { BlockRow(it, up = true) }
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    m.worstBlocks.forEach { BlockRow(it, up = false) }
                }
            }
        }

        // ---- Fatigue -----------------------------------------------------------------------------------
        item {
            val f = report.fatigue
            SectionCard("As you tire", subtitle = "How power and heart rate behave late in rides") {
                f.medianDriftBpmPerHour?.let { KeyValue("Cardiac drift", "${Fmt.signed(it)} bpm / hour", "Median HR rise at constant power, rides ≥ 90 min") }
                f.medianPowerFadeWPerHour?.let { KeyValue("Power fade", "${Fmt.f0(it)} W / hour", "Median power lost at constant HR") }
                if (f.decouplingByDuration.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    TableRow(listOf("Ride length", "Rides", "Decoupling", "Drift"), header = true)
                    f.decouplingByDuration.forEach { TableRow(listOf(it.label, it.rides.toString(), it.meanDecouplingPct?.let { d -> "%.1f%%".format(d) } ?: "–", Fmt.f1(it.meanDriftBpmPerHour))) }
                }
                if (f.driftTrend.size >= 3) {
                    Spacer(Modifier.height(8.dp))
                    Text("Drift per ride over time (lower = more durable)", style = MaterialTheme.typography.labelMedium)
                    LineChart(listOf(LineSeries("Drift", f.driftTrend.map { ChartPoint(it.epochDay.toDouble(), it.value) }, cc.s1, LineStyle.Dots)),
                        xLabel = { Fmt.month(it.toLong()) }, tooltipX = { Fmt.fullDate(it.toLong()) }, tooltipY = { "%.1f bpm/h".format(it) }, height = 150.dp, dateAxis = true)
                }
            }
        }
        if (report.fatigue.durabilityCurve.isNotEmpty()) item {
            val f = report.fatigue
            SectionCard("Durability", subtitle = "Best power after N kJ of work, last 90 days, as % of your fresh best") {
                val kjs = f.durabilityCurve.map { it.afterKj }.distinct().sorted()
                val durs = listOf(60 to "1 min", 300 to "5 min", 1200 to "20 min")
                LineChart(
                    durs.mapIndexed { i, (d, label) ->
                        LineSeries(label, f.durabilityCurve.filter { it.durationSec == d }.map { ChartPoint(it.afterKj.toDouble(), it.pctOfFresh) }, cc.series[i])
                    },
                    xLabel = { "${it.toInt()} kJ" }, tooltipY = { "%.0f%%".format(it) }, height = 170.dp,
                )
                Spacer(Modifier.height(6.dp))
                TableRow(listOf("After") + durs.map { it.second }, header = true)
                kjs.forEach { kj ->
                    TableRow(listOf("$kj kJ") + durs.map { (d, _) -> f.durabilityCurve.firstOrNull { it.afterKj == kj && it.durationSec == d }?.let { "${it.bestWatts} W" } ?: "–" })
                }
                Explainer("Flat lines = you hold your power late in long rides. Values come only from rides that went that deep, so they're lower bounds.")
            }
        }

        // ---- Heat --------------------------------------------------------------------------------------
        item {
            val t = report.temperature
            SectionCard("Temperature effects", subtitle = "Across rides, controlling for your fitness (CTL)") {
                t.hrPerDegC?.let {
                    KeyValue("Heart rate", "${Fmt.signed(it)} bpm per +1 °C", "At ${Fmt.f0(t.referencePower)} W · ±${Fmt.f1(t.hrPerDegCStdErr)} · ${t.ridesUsed} rides · ${Fmt.signed(it * 10, 0)} bpm over 10 °C")
                }
                t.efPerDegC?.let { KeyValue("Efficiency factor", "${Fmt.signed(it * 10, 2)} per +10 °C") }
                t.decouplingPerDegC?.let { KeyValue("Decoupling", "${Fmt.signed(it * 10)} pts per +10 °C", "Controlled for ride length") }
                t.withinRideMedianBpmPerDegC?.let { KeyValue("Within-ride estimate", "${Fmt.signed(it)} bpm / °C", "Median over rides with ≥ 3 °C range") }
                if (t.hrPerDegC == null) Explainer("Needs ≥ 10 rides with power, HR and a spread of temperatures.")
                if (t.bins.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    TableRow(listOf("Avg temp", "Rides", "EF", "Decpl", "HR@${Fmt.f0(t.referencePower)}W"), header = true)
                    t.bins.forEach { b -> TableRow(listOf(b.label, b.rides.toString(), Fmt.f2(b.meanEf), b.meanDecouplingPct?.let { "%.1f%%".format(it) } ?: "–", Fmt.f0(b.meanHrAtRefPower))) }
                }
                Explainer("Garmin's temperature sensor reads high in sun and close to the body; indoor rides count as their room temperature.")
            }
        }
        item {
            Column {
                ins.caveats.forEach { Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 3.dp)) }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun BlockRow(b: TrainingBlock, up: Boolean) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text("${if (up) "▲" else "▼"} ${Fmt.fullDate(b.startDay)}  ${Fmt.pct(b.responsePct)}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Text("${"%.1f".format(b.hours)} h · ${b.tss.toInt()} TSS · start CTL ${b.startCtl.toInt()}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(b.sessionCounts.entries.sortedByDescending { it.value }.joinToString { "${it.value}× ${it.key.label}" }, style = MaterialTheme.typography.bodySmall)
    }
}
