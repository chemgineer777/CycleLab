package dev.cyclelab.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.cyclelab.app.ui.Explainer
import dev.cyclelab.app.ui.Fmt
import dev.cyclelab.app.ui.Range
import dev.cyclelab.app.ui.RangeChips
import dev.cyclelab.app.ui.SectionCard
import dev.cyclelab.app.ui.StatRow
import dev.cyclelab.app.ui.charts.ChartPoint
import dev.cyclelab.app.ui.charts.LineChart
import dev.cyclelab.app.ui.charts.LineSeries
import dev.cyclelab.app.ui.charts.LineStyle
import dev.cyclelab.app.ui.charts.StackedBar
import dev.cyclelab.app.ui.charts.StackedBarChart
import dev.cyclelab.app.ui.theme.LocalChartColors
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.fitness.TrendPoint
import dev.cyclelab.core.metrics.ThresholdMetrics
import java.time.LocalDate
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

@Composable
fun TrendsScreen(report: FitnessReport?, loading: Boolean, onImport: () -> Unit, onDemo: () -> Unit, onOpenRide: (String) -> Unit = {}) {
    if (report == null) {
        if (!loading) EmptyState(onImport, onDemo)
        return
    }
    var range by rememberSaveable { mutableStateOf(Range.Y1) }
    val today = LocalDate.now().toEpochDay()
    val from = range.days?.let { today - it } ?: Long.MIN_VALUE
    fun List<TrendPoint>.inRange() = filter { it.epochDay >= from }.map { ChartPoint(it.epochDay.toDouble(), it.value) }
    val cc = LocalChartColors.current
    val c = report.current
    val hasPower = report.rides.any { it.normalizedPower != null }
    val dateLabel: (Double) -> String = { Fmt.month(it.toLong()) }
    val dateTip: (Double) -> String = { Fmt.fullDate(it.toLong()) }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            StatRow(
                if (hasPower) Triple("FTP", "${Fmt.f0(c.ftp)} W", c.weightKg?.let { "%.2f W/kg".format(c.ftp / it) } ?: c.ftpSource.substringBefore(":"))
                else Triple("FTP", "–", "no power data"),
                Triple("VO2max", Fmt.f1(c.vo2MaxEstimate ?: c.deviceVo2Max), when {
                    c.vo2MaxEstimate != null && c.deviceVo2Max != null -> "Garmin: ${Fmt.f0(c.deviceVo2Max)}"
                    c.vo2MaxEstimate != null -> "from 5-min power"
                    c.deviceVo2Max != null -> "Garmin estimate"
                    !hasPower -> "needs a power meter"
                    else -> "set weight in Settings"
                }),
            )
        }
        item {
            StatRow(
                Triple("Fitness (CTL)", Fmt.f0(c.ctl), "Fatigue (ATL) ${Fmt.f0(c.atl)}"),
                Triple("Form (TSB)", Fmt.signed(c.tsb, 0), formLabel(c.tsb)),
            )
        }
        report.coach?.readiness?.let { r ->
            item {
                SectionCard("Readiness ${r.score}/100 · ${r.level.label}", subtitle = "How fresh you are each morning: training load" +
                    (if (r.usesWellness.isNotEmpty()) ", adjusted for ${r.usesWellness.joinToString { it.lowercase().replace("hrv", "HRV").replace("resting hr", "resting HR") }}" else "") +
                    ". Last 90 days.") {
                    LineChart(
                        listOf(LineSeries("Readiness", report.readinessTrend.map { ChartPoint(it.epochDay.toDouble(), it.value) }, cc.s1)),
                        xLabel = { Fmt.day(it.toLong()) }, tooltipX = dateTip, dateAxis = true, tooltipY = { "${it.roundToInt()} / 100" },
                        height = 150.dp, includeZero = true,
                    )
                    Explainer(r.advice)
                }
            }
        }
        item { RangeChips(range) { range = it } }
        if (!hasPower) item {
            SectionCard("No power data", subtitle = "These rides have heart rate but no power meter, so FTP, power curve, zones and VO2max estimates are hidden. Fitness, fatigue and form use heart-rate stress (hrTSS).") {}
        }

        item {
            SectionCard("Fitness, fatigue & form", subtitle = "Training-stress balance (TSS/day). Rising CTL = building fitness; TSB well below 0 = deep fatigue.") {
                val pmc = report.pmc.filter { it.epochDay >= from }
                LineChart(
                    listOf(
                        LineSeries("Fitness (CTL)", pmc.map { ChartPoint(it.epochDay.toDouble(), it.ctl) }, cc.s1),
                        LineSeries("Fatigue (ATL)", pmc.map { ChartPoint(it.epochDay.toDouble(), it.atl) }, cc.s2),
                        LineSeries("Form (TSB)", pmc.map { ChartPoint(it.epochDay.toDouble(), it.tsb) }, cc.s3, LineStyle.Dashed),
                    ),
                    xLabel = dateLabel, tooltipX = dateTip, dateAxis = true, referenceY = 0.0, height = 200.dp,
                )
            }
        }
        report.wellness?.takeIf { it.hasAny }?.let { w ->
            // Only what you actually record is shown.
            if (w.hasHrv) item {
                SectionCard("HRV", subtitle = "Overnight heart-rate variability (rMSSD). Watch the 7-day line: dropping below your normal band means you're not absorbing the training.") {
                    LineChart(
                        buildList {
                            add(LineSeries("Nightly", w.hrv.inRange(), cc.s1, LineStyle.Dots))
                            add(LineSeries("7-day mean", w.hrv7d.inRange(), cc.s2))
                            if (w.hrvBaselineLow.isNotEmpty()) add(LineSeries("Normal range", w.hrvBaselineLow.inRange(), cc.s3, LineStyle.Dashed))
                            if (w.hrvBaselineHigh.isNotEmpty()) add(LineSeries("Normal range", w.hrvBaselineHigh.inRange(), cc.s3, LineStyle.Dashed))
                        },
                        xLabel = dateLabel, tooltipX = dateTip, dateAxis = true, breakGapX = 28.0, tooltipY = { "${it.roundToInt()} ms" }, minSpan = 10.0,
                    )
                }
            }
            if (w.hasRestingHr) item {
                SectionCard("Resting heart rate", subtitle = "Morning resting HR. A rise of 5+ bpm over your normal often means fatigue, illness or poor sleep.") {
                    LineChart(
                        listOf(LineSeries("Daily", w.restingHr.inRange(), cc.s1, LineStyle.Dots), LineSeries("7-day mean", w.restingHr7d.inRange(), cc.s2)),
                        xLabel = dateLabel, tooltipX = dateTip, dateAxis = true, breakGapX = 28.0, tooltipY = { "${it.roundToInt()} bpm" }, minSpan = 8.0,
                    )
                }
            }
            if (w.hasSleep) item {
                SectionCard("Sleep", subtitle = if (w.sleepHours.size >= 7) "Hours asleep per night." else "Your device's sleep score (0–100).") {
                    if (w.sleepHours.size >= 7) LineChart(
                        listOf(LineSeries("Nightly", w.sleepHours.inRange(), cc.s1, LineStyle.Dots), LineSeries("7-day mean", w.sleepHours7d.inRange(), cc.s2)),
                        xLabel = dateLabel, tooltipX = dateTip, dateAxis = true, breakGapX = 28.0, tooltipY = { "%.1f h".format(it) }, minSpan = 2.0,
                    ) else LineChart(
                        listOf(LineSeries("Sleep score", w.sleepScore.inRange(), cc.s1, LineStyle.Dots)),
                        xLabel = dateLabel, tooltipX = dateTip, dateAxis = true, breakGapX = 28.0, tooltipY = { "${it.roundToInt()}" }, minSpan = 20.0,
                    )
                }
            }
            if (w.weightKg.size >= 2) item {
                SectionCard("Weight") {
                    LineChart(
                        listOf(LineSeries("Weight", w.weightKg.inRange(), cc.s1, LineStyle.Dots)),
                        xLabel = dateLabel, tooltipX = dateTip, dateAxis = true, breakGapX = 28.0, tooltipY = { "%.1f kg".format(it) }, minSpan = 3.0,
                    )
                }
            }
        }
        if (hasPower) item {
            SectionCard("Estimated FTP", subtitle = "Critical power fitted to your best 3–30 min efforts in a rolling window. It only moves when you ride hard - set FTP manually in Settings if it looks low.") {
                LineChart(
                    listOf(LineSeries("eFTP", report.cpHistory.filter { it.epochDay >= from }.map { ChartPoint(it.epochDay.toDouble(), it.eftp) }, cc.s1)),
                    xLabel = dateLabel, tooltipX = dateTip, dateAxis = true, breakGapX = 28.0, tooltipY = { "${it.roundToInt()} W" },
                )
                if (c.cp != null && !c.cp!!.isNaN()) Explainer("Now: CP ${Fmt.f0(c.cp)} W, W′ ${Fmt.f1(c.wPrimeJ?.div(1000))} kJ (your anaerobic reserve above CP).")
            }
        }
        item {
            SectionCard("VO2max", subtitle = "Estimate = 10.8 × (best 5-min W/kg) + 7. Garmin's own figure is shown when your device records it.") {
                val series = buildList {
                    if (report.vo2MaxEstimate.isNotEmpty()) add(LineSeries("From 5-min power", report.vo2MaxEstimate.inRange(), cc.s1))
                    if (report.deviceVo2Max.isNotEmpty()) add(LineSeries("Garmin", report.deviceVo2Max.inRange(), cc.s2, LineStyle.Dots))
                }
                LineChart(series, xLabel = dateLabel, tooltipX = dateTip, dateAxis = true, breakGapX = 28.0, yLabel = { "%.0f".format(it) }, tooltipY = { "%.1f".format(it) })
                if (c.weightKg == null) Explainer("Add your weight in Settings to get the power-based estimate.")
            }
        }
        item {
            SectionCard("Aerobic efficiency", subtitle = "Efficiency factor = NP ÷ average HR on steady rides. Higher = more watts per heartbeat.") {
                LineChart(
                    listOf(
                        LineSeries("Steady rides", report.efficiency.inRange(), cc.s1, LineStyle.Dots),
                        LineSeries("28-day median", report.efficiencyRolling.inRange(), cc.s2),
                    ),
                    xLabel = dateLabel, tooltipX = dateTip, dateAxis = true, breakGapX = 28.0, yLabel = { "%.2f".format(it) }, minSpan = 0.2,
                )
            }
        }
        if (report.referencePower != null) item {
            SectionCard(
                "Heart rate at ${Fmt.f0(report.referencePower)} W",
                subtitle = "Modelled HR at ${Fmt.f0(report.referencePower)} W (${report.referencePowerBasis ?: "a fixed power"}) after 1 h, adjusted to 15 °C. " +
                    "The power stays fixed across your history, so a falling line = more aerobic fitness. Change it in Settings.",
            ) {
                LineChart(
                    listOf(LineSeries("HR", report.hrAtReferencePower.inRange(), cc.s1, LineStyle.Dots)),
                    xLabel = dateLabel, tooltipX = dateTip, dateAxis = true, breakGapX = 28.0, tooltipY = { "%.1f bpm".format(it) }, minSpan = 10.0,
                )
            }
        }
        if (hasPower) item { PowerCurveCard(report, onOpenRide) }
        if (hasPower) item {
            SectionCard("Weekly hours by power zone") {
                val weeks = report.weekly.filter { it.weekStartEpochDay >= from }.takeLast(52)
                StackedBarChart(
                    bars = weeks.map { w -> StackedBar(Fmt.day(w.weekStartEpochDay), w.powerZoneHours) },
                    segmentNames = ThresholdMetrics.POWER_ZONE_NAMES.map { it.substringBefore(" ") },
                    colors = cc.sequential,
                    labelEvery = (weeks.size / 5).coerceAtLeast(1),
                    valueFormat = { "%.1f h".format(it) },
                )
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
fun PowerCurveCard(report: FitnessReport, onOpenRide: (String) -> Unit = {}) {
    val cc = LocalChartColors.current
    fun toPoints(m: Map<Int, Int>) = m.entries.sortedBy { it.key }.map { ChartPoint(log10(it.key.toDouble()), it.value.toDouble()) }
    val ticks = listOf(5, 60, 300, 1200, 3600).map { log10(it.toDouble()) }
    // Duration picked on the chart; its row is highlighted in the table below.
    var selected by rememberSaveable { mutableStateOf<Int?>(null) }
    SectionCard("Power curve", subtitle = "Best average power for each duration. Tap a number below to open the ride that set it.") {
        LineChart(
            listOf(
                LineSeries("Last 6 weeks", toPoints(report.powerCurveRecent), cc.s1),
                LineSeries("6 weeks before", toPoints(report.powerCurvePrevious), cc.s2),
                LineSeries("All time", toPoints(report.powerCurveAllTime), cc.s3, LineStyle.Dashed),
            ),
            xLabel = { Fmt.durationSec(10.0.pow(it).roundToInt()) },
            tooltipY = { "${it.roundToInt()} W" },
            xTicks = ticks, height = 200.dp,
            onSelectX = { x -> selected = x?.let { 10.0.pow(it).roundToInt() } },
        )
        BestEffortsTable(report, selected, onOpenRide)
    }
}

/** Durations listed under the power curve (plus whatever duration is picked on the chart). */
private val BEST_EFFORT_DURATIONS = listOf(5, 15, 30, 60, 120, 300, 600, 1200, 1800, 3600, 7200)

@Composable
private fun BestEffortsTable(report: FitnessReport, selected: Int?, onOpenRide: (String) -> Unit) {
    val dayOf = remember(report) { report.rides.associate { it.id to it.epochDay } }
    val durations = (BEST_EFFORT_DURATIONS + listOfNotNull(selected)).distinct().sorted()
        .filter { it in report.powerCurveAllTime }
    if (durations.isEmpty()) return
    val columns = listOf(
        "Last 6 wk" to (report.powerCurveRecent to report.powerCurveRecentRides),
        "6 wk before" to (report.powerCurvePrevious to report.powerCurvePreviousRides),
        "All time" to (report.powerCurveAllTime to report.powerCurveAllTimeRides),
    )
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text("Best", Modifier.weight(0.8f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        columns.forEach { (label, _) ->
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    durations.forEach { d ->
        val highlight = d == selected
        Row(
            Modifier.fillMaxWidth()
                .then(if (highlight) Modifier.background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp)) else Modifier)
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(Fmt.durationSec(d), Modifier.weight(0.8f).padding(start = 4.dp), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            columns.forEach { (_, curve) ->
                val (watts, rides) = curve
                val w = watts[d]
                val id = rides[d]
                val day = id?.let { dayOf[it] }
                Column(
                    Modifier.weight(1f)
                        .then(
                            if (w != null && id != null && day != null) Modifier.clickable(
                                onClickLabel = "Open ride from ${Fmt.fullDate(day)}",
                                role = Role.Button,
                            ) { onOpenRide(id) } else Modifier,
                        )
                        .padding(vertical = 4.dp),
                ) {
                    Text(w?.let { "$it W" } ?: "–", style = MaterialTheme.typography.bodySmall,
                        color = if (id != null && day != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        fontWeight = if (id != null && day != null) FontWeight.Medium else FontWeight.Normal)
                    if (day != null) Text(Fmt.shortDate(day), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private fun formLabel(tsb: Double?): String = when {
    tsb == null -> ""
    tsb > 15 -> "fresh – detraining if prolonged"
    tsb > 5 -> "fresh – good for racing"
    tsb > -10 -> "neutral"
    tsb > -30 -> "productive fatigue"
    else -> "very fatigued"
}

@Composable
private fun EmptyState(onImport: () -> Unit, onDemo: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Bring in your rides", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text(
            "Import .fit files or your whole Garmin Connect data export (.zip). On garmin.com: Account → Data Management → Export Your Data. " +
                "Or connect intervals.icu in Settings to sync automatically.",
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onImport, modifier = Modifier.fillMaxWidth()) { Text("Import FIT / ZIP files") }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onDemo, modifier = Modifier.fillMaxWidth()) { Text("Try with demo data") }
    }
}
