package dev.cyclelab.app.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.cyclelab.app.ui.Explainer
import dev.cyclelab.app.ui.Fmt
import dev.cyclelab.app.ui.KeyValue
import dev.cyclelab.app.ui.SectionCard
import dev.cyclelab.app.ui.StatRow
import dev.cyclelab.app.ui.TableRow
import dev.cyclelab.app.ui.charts.ChartPoint
import dev.cyclelab.app.ui.charts.LineChart
import dev.cyclelab.app.ui.charts.LineSeries
import dev.cyclelab.app.ui.charts.LineStyle
import dev.cyclelab.app.ui.theme.LocalChartColors
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.metrics.PowerMath
import dev.cyclelab.core.metrics.ThresholdMetrics
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideSummary
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

private const val MAX_POINTS = 600

private sealed interface RideLoad {
    data object Loading : RideLoad
    data object Missing : RideLoad
    data class Loaded(val ride: Ride) : RideLoad
}

@Composable
fun RideDetailScreen(
    id: String,
    report: FitnessReport?,
    summary: RideSummary?,
    onSetExcluded: (Boolean) -> Unit = {},
    onSetPowerIgnored: (Boolean) -> Unit = {},
    /** Open another ride (e.g. the one holding an all-time best). */
    onOpenRide: (String) -> Unit = {},
    loadRide: suspend (String) -> Ride?,
) {
    val row = report?.rides?.firstOrNull { it.id == id }
    if (row == null || summary == null) { Text("Ride not found", Modifier.padding(24.dp)); return }
    // Loading, loaded, or the original FIT file is gone (summary-only ride).
    val load by produceState<RideLoad>(RideLoad.Loading, id) { value = loadRide(id)?.let { RideLoad.Loaded(it) } ?: RideLoad.Missing }
    val ride = (load as? RideLoad.Loaded)?.ride
    val cc = LocalChartColors.current
    val totalMin = summary.elapsedSec / 60.0
    val stepMin = when { totalMin <= 90 -> 15; totalMin <= 180 -> 30; totalMin <= 360 -> 60; else -> 120 }
    val timeTicks = (0..(totalMin / stepMin).toInt() + 1).map { (it * stepMin).toDouble() }
    val minutes: (Double) -> String = { m -> if (stepMin >= 60) "${(m / 60).roundToInt()}h" else "${m.roundToInt()}′" }
    val pending = when (load) { RideLoad.Loading -> "Loading…"; RideLoad.Missing -> "Original FIT file not available – re-import it to see this chart"; else -> null }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text(Fmt.fullDate(row.epochDay), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text(when {
                    row.excluded -> "Excluded from analysis"
                    row.powerIgnored -> "Power ignored · analysed from heart rate"
                    else -> "${row.sessionType.label} · ${row.sessionType.description}"
                } + if (row.indoor) " · indoor" else "",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item { UseInAnalysisRow(row.excluded, row.powerIgnored, summary.hasPower, onSetExcluded, onSetPowerIgnored) }
        item {
            StatRow(
                Triple("Time", Fmt.duration(row.movingMin), row.distanceKm?.let { "%.1f km".format(it) }),
                Triple("TSS", Fmt.f0(row.tss), if (row.powerIgnored) "from heart rate" else "IF ${Fmt.f2(row.intensityFactor)}"),
                // Show what the file recorded even when it's ignored, so the bad reading is visible.
                Triple("NP", summary.normalizedPower?.let { "${Fmt.f0(it)} W" } ?: "–",
                    if (row.powerIgnored) "ignored in analysis" else "avg ${Fmt.f0(summary.avgPower)} W"),
            )
        }
        item {
            StatRow(
                Triple("Avg HR", Fmt.f0(row.avgHr), summary.maxHr?.let { "max $it" }),
                Triple("EF", Fmt.f2(row.efficiencyFactor), "W per beat"),
                Triple("Decoupling", row.decouplingPct?.let { "%.1f%%".format(it) } ?: "–", decouplingLabel(row.decouplingPct)),
            )
        }

        // ---- Streams (separate charts: never two y-axes) -----------------------------------------
        item {
            SectionCard("Power", subtitle = "30-second average" + (summary.powerMeterName?.let { " · measured by $it" } ?: "")) {
                val r = ride
                if (r == null) Explainer(pending ?: "")
                else r.streams.power?.let { p ->
                    LineChart(listOf(LineSeries("Power", downsample(r, PowerMath.rollingMean(p, 30)), cc.s1)),
                        xLabel = minutes, xTicks = timeTicks, tooltipX = { Fmt.duration(it) }, tooltipY = { "${it.roundToInt()} W" }, includeZero = true)
                } ?: Explainer("No power data")
            }
        }
        item {
            SectionCard("Heart rate") {
                val r = ride
                if (r == null) Explainer(pending ?: "")
                else r.streams.heartRate?.let { h ->
                    val d = DoubleArray(h.size) { h[it].toDouble() }
                    LineChart(listOf(LineSeries("HR", downsample(r, d).filter { it.y > 0 }, cc.s2)),
                        xLabel = minutes, xTicks = timeTicks, tooltipX = { Fmt.duration(it) }, tooltipY = { "${it.roundToInt()} bpm" })
                } ?: Explainer("No heart-rate data")
            }
        }
        val temps = ride?.streams?.temperature
        if (temps != null) item {
            SectionCard("Temperature", subtitle = "Device sensor - reads high in direct sun") {
                val r = ride!!
                LineChart(listOf(LineSeries("Temp", downsample(r, DoubleArray(temps.size) { temps[it].toDouble() }).filter { !it.y.isNaN() }, cc.s4)),
                    xLabel = minutes, xTicks = timeTicks, tooltipX = { Fmt.duration(it) }, tooltipY = { "%.0f °C".format(it) })
            }
        }

        // ---- Fatigue ------------------------------------------------------------------------------
        if (summary.fatigueSegments.size >= 2) item {
            SectionCard("How you faded", subtitle = "Watts per heartbeat in each segment. A falling line means HR rose relative to power as you tired.") {
                val segs = summary.fatigueSegments
                LineChart(
                    listOf(LineSeries("W per beat", segs.mapNotNull { s -> s.wattsPerBeat?.let { ChartPoint((s.startMin + s.endMin) / 2, it) } }, cc.s1)),
                    xLabel = minutes, yLabel = { "%.2f".format(it) }, height = 150.dp,
                )
                Spacer(Modifier.height(8.dp))
                TableRow(listOf("Segment", "Avg W", "NP", "HR", "W/beat", "°C"), header = true)
                segs.forEach { s ->
                    TableRow(listOf("${s.startMin.roundToInt()}–${s.endMin.roundToInt()}′", Fmt.f0(s.avgPower), Fmt.f0(s.normalizedPower),
                        Fmt.f0(s.avgHr), Fmt.f2(s.wattsPerBeat), Fmt.f0(s.avgTempC)))
                }
            }
        }
        summary.hrModel?.let { m ->
            item {
                SectionCard("Heart-rate model", subtitle = "HR regressed on smoothed power, elapsed time and temperature (30-s blocks after warm-up)") {
                    KeyValue("Cardiac drift", "${Fmt.signed(m.bpmPerHour)} bpm / hour", "HR change per hour at the same power")
                    m.powerFadeWattsPerHour?.let { KeyValue("Power fade", "${Fmt.f0(it)} W / hour", "Power lost per hour at the same HR") }
                    m.bpmPerWatt?.let { KeyValue("HR cost of power", "${Fmt.f2(it)} bpm per W", "≈ ${Fmt.f0(it * 10)} bpm per +10 W") }
                    m.bpmPerDegC?.let { KeyValue("Heat effect (this ride)", "${Fmt.signed(it)} bpm / °C", "Time and temperature often rise together; see Insights for the cross-ride estimate") }
                    KeyValue("Model fit", "R² ${Fmt.f2(m.r2)} on ${m.blocks} blocks")
                }
            }
        }
        if (summary.durability.isNotEmpty()) item {
            SectionCard("Durability", subtitle = "Best power available after doing this much work") {
                val kjs = summary.durability.map { it.afterKj }.distinct().sorted()
                TableRow(listOf("After") + listOf("1 min", "5 min", "20 min"), header = true)
                kjs.forEach { kj ->
                    TableRow(listOf("$kj kJ") + listOf(60, 300, 1200).map { d ->
                        summary.durability.firstOrNull { it.afterKj == kj && it.durationSec == d }?.let { "${it.watts} W" } ?: "–"
                    })
                }
            }
        }

        // ---- Zones & power curve ------------------------------------------------------------------
        if (row.powerZoneSec.sum() > 0) item {
            SectionCard("Time in power zones", subtitle = "FTP used: ${Fmt.f0(row.ftpUsed)} W") {
                val total = row.powerZoneSec.sum().toFloat()
                val maxZ = row.powerZoneSec.max().toFloat()
                row.powerZoneSec.forEachIndexed { i, sec ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(ThresholdMetrics.POWER_ZONE_NAMES[i], Modifier.width(130.dp), style = MaterialTheme.typography.bodySmall)
                        Canvas(Modifier.weight(1f).height(14.dp)) {
                            drawRoundRect(cc.sequential[i], Offset.Zero, Size(size.width * sec / maxZ, size.height), CornerRadius(4.dp.toPx()))
                        }
                        Text("${Fmt.durationSec(sec)} · ${(100 * sec / total).roundToInt()}%", Modifier.width(78.dp).padding(start = 6.dp), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        if (summary.mmp.isNotEmpty()) item {
            var selected by rememberSaveable(id) { mutableStateOf<Int?>(null) }
            SectionCard("Power curve", subtitle = "This ride vs your all-time best. Tap an all-time number to open the ride that set it.") {
                fun pts(m: Map<Int, Int>) = m.entries.sortedBy { it.key }.map { ChartPoint(log10(it.key.toDouble()), it.value.toDouble()) }
                LineChart(
                    listOf(
                        // All-time first so "This ride" draws on top when they coincide.
                        LineSeries("All time", pts(report.powerCurveAllTime.filterKeys { it <= (summary.mmp.keys.maxOrNull() ?: 0) }), cc.s3, LineStyle.Dashed),
                        LineSeries("This ride", pts(summary.mmp), cc.s1),
                    ),
                    xLabel = { Fmt.durationSec(10.0.pow(it).roundToInt()) }, tooltipY = { "${it.roundToInt()} W" },
                    xTicks = listOf(5, 60, 300, 1200, 3600).map { log10(it.toDouble()) },
                    onSelectX = { x -> selected = x?.let { 10.0.pow(it).roundToInt() } },
                )
                RideBestsTable(id, summary, report, selected, countsInBests = !row.excluded && !row.powerIgnored, onOpenRide)
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

private val RIDE_BEST_DURATIONS = listOf(5, 15, 30, 60, 120, 300, 600, 1200, 1800, 3600, 7200)

/** This ride's bests next to the all-time bests; an all-time value opens the ride that holds it. */
@Composable
private fun RideBestsTable(id: String, summary: RideSummary, report: FitnessReport, selected: Int?, countsInBests: Boolean, onOpenRide: (String) -> Unit) {
    val dayOf = remember(report) { report.rides.associate { it.id to it.epochDay } }
    val durations = (RIDE_BEST_DURATIONS + listOfNotNull(selected)).distinct().sorted().filter { it in summary.mmp }
    if (durations.isEmpty()) return
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        listOf("Best" to 0.7f, "This ride" to 1f, "All time" to 1.2f).forEach { (h, w) ->
            Text(h, Modifier.weight(w), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    durations.forEach { d ->
        val mine = summary.mmp.getValue(d)
        val best = report.powerCurveAllTime[d]
        val holder = report.powerCurveAllTimeRides[d]
        val holderDay = holder?.let { dayOf[it] }
        // Ties count as a record too: this ride equals the best even if an earlier ride holds it.
        val isRecord = countsInBests && best != null && mine >= best
        Row(
            Modifier.fillMaxWidth()
                .then(if (d == selected) Modifier.background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp)) else Modifier)
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(Fmt.durationSec(d), Modifier.weight(0.7f).padding(start = 4.dp), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                Text("$mine W", style = MaterialTheme.typography.bodySmall)
                Text(if (!countsInBests) "not counted" else if (isRecord) "★ all-time best" else best?.let { "${(100.0 * mine / it).roundToInt()}% of best" } ?: "",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isRecord) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val linkable = best != null && holder != null && holderDay != null && holder != id
            Column(
                Modifier.weight(1.2f)
                    .then(if (linkable) Modifier.clickable(onClickLabel = "Open ride from ${Fmt.fullDate(holderDay!!)}", role = Role.Button) { onOpenRide(holder!!) } else Modifier)
                    .padding(vertical = 4.dp),
            ) {
                Text(best?.let { "$it W" } ?: "–", style = MaterialTheme.typography.bodySmall,
                    color = if (linkable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (linkable) FontWeight.Medium else FontWeight.Normal)
                if (holderDay != null) Text(if (holder == id) "this ride" else Fmt.shortDate(holderDay),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * Lets the rider keep a bad recording from skewing their analysis, reversibly. A compact chip row:
 * it's an occasional action, so it shouldn't push the ride's charts down on every page.
 */
@Composable
private fun UseInAnalysisRow(
    excluded: Boolean,
    powerIgnored: Boolean,
    hasPower: Boolean,
    onSetExcluded: (Boolean) -> Unit,
    onSetPowerIgnored: (Boolean) -> Unit,
) {
    androidx.compose.foundation.layout.Column {
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (hasPower) androidx.compose.material3.FilterChip(
                selected = powerIgnored, enabled = !excluded,
                onClick = { onSetPowerIgnored(!powerIgnored) },
                label = { Text("Ignore power data") },
            )
            androidx.compose.material3.FilterChip(
                selected = excluded,
                onClick = { onSetExcluded(!excluded) },
                label = { Text("Exclude ride") },
            )
        }
        when {
            excluded -> Explainer("Left out of every calculation – trends, power curve, FTP, training load and insights. Tap again to include it.")
            powerIgnored -> Explainer("Power from this ride is ignored (power curve, FTP, VO2max, efficiency). It still counts toward training load, from heart rate.")
        }
    }
}

/** Downsample a 1 Hz stream to at most [MAX_POINTS] points (bucket means), x = elapsed minutes. */
private fun downsample(ride: Ride, values: DoubleArray): List<ChartPoint> {
    val n = values.size
    if (n == 0) return emptyList()
    val step = (n + MAX_POINTS - 1) / MAX_POINTS
    return (0 until n step step).map { i ->
        val end = (i + step).coerceAtMost(n)
        var sum = 0.0; var cnt = 0
        for (k in i until end) if (!values[k].isNaN()) { sum += values[k]; cnt++ }
        ChartPoint(ride.streams.elapsedSec[i] / 60.0, if (cnt > 0) sum / cnt else Double.NaN)
    }
}

private fun decouplingLabel(d: Double?) = when {
    d == null -> "needs 40 min+"
    d < 5 -> "good endurance"
    d < 10 -> "some drift"
    else -> "large drift"
}
