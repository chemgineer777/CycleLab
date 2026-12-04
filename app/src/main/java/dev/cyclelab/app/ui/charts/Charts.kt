package dev.cyclelab.app.ui.charts

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cyclelab.app.ui.theme.ChartColors
import dev.cyclelab.app.ui.theme.LocalChartColors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

data class ChartPoint(val x: Double, val y: Double)

enum class LineStyle { Line, Dashed, Dots }

data class LineSeries(
    val name: String,
    val points: List<ChartPoint>,
    val color: Color,
    val style: LineStyle = LineStyle.Line,
)

/** "Nice" axis ticks (1/2/5 x 10^n steps). */
fun niceTicks(lo: Double, hi: Double, target: Int = 4): List<Double> {
    if (!lo.isFinite() || !hi.isFinite()) return emptyList()
    if (hi <= lo) return listOf(lo)
    val raw = (hi - lo) / target
    val mag = 10.0.pow(floor(log10(raw)))
    val step = listOf(1.0, 2.0, 2.5, 5.0, 10.0).map { it * mag }.first { it >= raw }
    val start = ceil(lo / step) * step
    return generateSequence(start) { it + step }.takeWhile { it <= hi + step * 1e-6 }
        .map { if (abs(it) < step * 1e-9) 0.0 else it } // no "-0"
        .toList()
}

private const val PAD_TOP = 10f

/**
 * Single-axis line / dot chart with a tap-or-drag crosshair tooltip. All series share one
 * y scale - measures with different units belong in separate charts.
 */
@Composable
fun LineChart(
    series: List<LineSeries>,
    xLabel: (Double) -> String,
    modifier: Modifier = Modifier,
    yLabel: ((Double) -> String)? = null,
    tooltipX: (Double) -> String = xLabel,
    tooltipY: ((Double) -> String)? = null,
    height: Dp = 180.dp,
    includeZero: Boolean = false,
    xTicks: List<Double>? = null,
    referenceY: Double? = null,
    /** Smallest y range to show, so tiny noise isn't magnified into apparent signal. */
    minSpan: Double = 0.0,
    /** x values are epoch days: pick calendar-aligned ticks and labels from the visible range. */
    dateAxis: Boolean = false,
    /** Don't draw a line across x gaps larger than this (e.g. a months-long break in riding). */
    breakGapX: Double? = null,
    /** Called with the x of the point the user taps or drags to (null when the selection is cleared). */
    onSelectX: ((Double?) -> Unit)? = null,
) {
    val cc = LocalChartColors.current
    val tm = rememberTextMeasurer()
    // Non-finite values can't be plotted; drop them rather than blank the whole chart.
    val series = series.map { s -> s.copy(points = s.points.filter { it.x.isFinite() && it.y.isFinite() }) }
    var selX by remember(series) { mutableStateOf<Float?>(null) }
    val all = series.flatMap { it.points }
    if (all.isEmpty()) { EmptyChart(height); return }
    // Plot bounds from the last draw (not state: writing them never triggers recomposition).
    val plotX = remember { FloatArray(2) }

    val xMin = all.minOf { it.x }; val xMax = all.maxOf { it.x }.let { if (it == xMin) xMin + 1 else it }
    var yMin = all.minOf { it.y }; var yMax = all.maxOf { it.y }
    if (referenceY != null) { yMin = min(yMin, referenceY); yMax = max(yMax, referenceY) }
    if (includeZero) { yMin = min(0.0, yMin); yMax = max(0.0, yMax) }
    if (yMax - yMin < minSpan) { val mid = (yMax + yMin) / 2; yMin = mid - minSpan / 2; yMax = mid + minSpan / 2 }
    val span = (yMax - yMin).takeIf { it > 0 } ?: max(1.0, abs(yMax) * 0.1)
    yMin -= span * 0.06; yMax += span * 0.06
    if (includeZero && all.all { it.y >= 0 }) yMin = 0.0
    val yTicks = niceTicks(yMin, yMax)
    // Default labels carry as many decimals as the tick step needs (so a narrow range never repeats "134").
    val step = if (yTicks.size > 1) yTicks[1] - yTicks[0] else 1.0
    val decimals = when { step >= 1 -> 0; step >= 0.1 -> 1; else -> 2 }
    val yLabel: (Double) -> String = distinctLabels(yTicks, yLabel ?: { "%.${decimals}f".format(it) })
    val tooltipY: (Double) -> String = tooltipY ?: { "%.${decimals + 1}f".format(it) }
    val dates = if (dateAxis) dateTicks(xMin.toLong(), xMax.toLong()) else null
    val xs = dates?.first ?: xTicks ?: niceTicks(xMin, xMax)
    val xLabel: (Double) -> String = dates?.second ?: xLabel
    val labelStyle = TextStyle(fontSize = 10.sp, color = cc.textSecondary)

    Column(modifier) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(height)
                .pointerInput(series) {
                    detectTapGestures {
                        selX = if (selX == null) it.x else null
                        onSelectX?.invoke(selX?.let { x -> nearestPointX(all, x, plotX, xMin, xMax) })
                    }
                }
                .pointerInput(series) {
                    detectHorizontalDragGestures(onDragEnd = { }) { change, _ ->
                        selX = change.position.x
                        onSelectX?.invoke(nearestPointX(all, change.position.x, plotX, xMin, xMax))
                    }
                }
        ) {
            val yLabW = yTicks.maxOfOrNull { tm.measure(yLabel(it), labelStyle).size.width }?.toFloat() ?: 0f
            val left = yLabW + 8f
            val bottom = size.height - tm.measure("0", labelStyle).size.height - 6f
            val right = size.width - 4f
            plotX[0] = left; plotX[1] = right
            fun px(x: Double) = (left + (x - xMin) / (xMax - xMin) * (right - left)).toFloat()
            fun py(y: Double) = (bottom - (y - yMin) / (yMax - yMin) * (bottom - PAD_TOP)).toFloat()

            // Recessive grid and axis
            for (t in yTicks) {
                val y = py(t)
                drawLine(cc.grid, Offset(left, y), Offset(right, y), strokeWidth = 1f)
                val l = tm.measure(yLabel(t), labelStyle)
                drawText(l, topLeft = Offset(left - 6f - l.size.width, y - l.size.height / 2f))
            }
            drawLine(cc.axis, Offset(left, bottom), Offset(right, bottom), strokeWidth = 1f)
            var lastLabelEnd = -1f
            var lastText: String? = null
            for (t in xs) {
                if (t < xMin || t > xMax) continue
                val text = xLabel(t)
                if (text == lastText) continue // never repeat a label
                val l = tm.measure(text, labelStyle)
                val x = (px(t) - l.size.width / 2f).coerceIn(left, right - l.size.width)
                if (x > lastLabelEnd + 6f) {
                    drawText(l, topLeft = Offset(x, bottom + 4f))
                    lastLabelEnd = x + l.size.width
                    lastText = text
                }
            }
            referenceY?.let {
                drawLine(cc.axis, Offset(left, py(it)), Offset(right, py(it)), strokeWidth = 1.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f)))
            }

            val stroke = 2.dp.toPx()
            for (s in series) {
                if (s.points.isEmpty()) continue
                when (s.style) {
                    LineStyle.Dots -> s.points.forEach { p ->
                        drawCircle(s.color.copy(alpha = 0.75f), radius = 3.dp.toPx(), center = Offset(px(p.x), py(p.y)))
                    }
                    else -> {
                        val path = Path()
                        s.points.forEachIndexed { i, p ->
                            val gap = i > 0 && breakGapX != null && p.x - s.points[i - 1].x > breakGapX
                            if (i == 0 || gap) path.moveTo(px(p.x), py(p.y)) else path.lineTo(px(p.x), py(p.y))
                        }
                        drawPath(path, s.color, style = Stroke(
                            width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round,
                            pathEffect = if (s.style == LineStyle.Dashed) PathEffect.dashPathEffect(floatArrayOf(10f, 8f)) else null,
                        ))
                        if (s.points.size == 1) drawCircle(s.color, 3.dp.toPx(), Offset(px(s.points[0].x), py(s.points[0].y)))
                    }
                }
            }

            // Crosshair + tooltip
            val sx = selX ?: return@Canvas
            val targetX = xMin + (sx - left) / (right - left) * (xMax - xMin)
            val nearestX = all.minByOrNull { abs(it.x - targetX) }?.x ?: return@Canvas
            val cx = px(nearestX)
            drawLine(cc.axis, Offset(cx, PAD_TOP), Offset(cx, bottom), strokeWidth = 1.5f)
            val tol = maxOf((xMax - xMin) * 0.02, 1e-9)
            val rows = series.mapNotNull { s ->
                val p = s.points.minByOrNull { abs(it.x - nearestX) }?.takeIf { abs(it.x - nearestX) <= tol } ?: return@mapNotNull null
                drawCircle(cc.surface, 5.dp.toPx(), Offset(px(p.x), py(p.y)))
                drawCircle(s.color, 3.5.dp.toPx(), Offset(px(p.x), py(p.y)))
                Triple(s.color, if (series.size > 1) "${s.name}  ${tooltipY(p.y)}" else tooltipY(p.y), p)
            }
            drawTooltip(tm, cc, tooltipX(nearestX), rows.map { it.first to it.second }, cx, left, right)
        }
        if (series.size > 1) Legend(series.map { it.name to it.color }.distinct()) // one entry per name (e.g. both edges of a band)
    }
}

/** The data x nearest to a pixel position, using the plot bounds from the last draw. */
private fun nearestPointX(all: List<ChartPoint>, sx: Float, plotX: FloatArray, xMin: Double, xMax: Double): Double? {
    val (left, right) = plotX[0] to plotX[1]
    if (right <= left) return null
    val target = xMin + (sx - left) / (right - left) * (xMax - xMin)
    return all.minByOrNull { abs(it.x - target) }?.x
}

private fun DrawScope.drawTooltip(
    tm: TextMeasurer, cc: ChartColors, title: String, rows: List<Pair<Color, String>>,
    anchorX: Float, left: Float, right: Float,
) {
    val titleStyle = TextStyle(fontSize = 11.sp, color = cc.textSecondary)
    val rowStyle = TextStyle(fontSize = 12.sp, color = cc.text)
    val t = tm.measure(title, titleStyle)
    val rs = rows.map { it.first to tm.measure(it.second, rowStyle) }
    val dot = 8.dp.toPx()
    val pad = 8.dp.toPx()
    val w = max(t.size.width.toFloat(), rs.maxOfOrNull { it.second.size.width + dot + 6f } ?: 0f) + pad * 2
    val h = t.size.height + rs.sumOf { it.second.size.height } + pad * 2
    val x = if (anchorX + 12f + w < right) anchorX + 12f else max(left, anchorX - 12f - w)
    val y = PAD_TOP
    drawRoundRect(cc.surface, Offset(x, y), Size(w, h.toFloat()), CornerRadius(6.dp.toPx()))
    drawRoundRect(cc.axis, Offset(x, y), Size(w, h.toFloat()), CornerRadius(6.dp.toPx()), style = Stroke(1f))
    drawText(t, topLeft = Offset(x + pad, y + pad))
    var cy = y + pad + t.size.height
    for ((c, l) in rs) {
        drawCircle(c, dot / 2, Offset(x + pad + dot / 2, cy + l.size.height / 2f))
        drawText(l, topLeft = Offset(x + pad + dot + 6f, cy))
        cy += l.size.height
    }
}

@Composable
fun Legend(items: List<Pair<String, Color>>) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items.forEach { (name, color) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(10.dp)) { drawRoundRect(color, cornerRadius = CornerRadius(2.dp.toPx())) }
                Spacer(Modifier.width(5.dp))
                Text(name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun EmptyChart(height: Dp) {
    Box(Modifier.fillMaxWidth().height(height), contentAlignment = Alignment.Center) {
        Text("Not enough data yet", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

data class StackedBar(val label: String, val values: List<Double>)

/** Stacked vertical bars (e.g. weekly hours by zone), 2 px gaps between segments, tap for details. */
@Composable
fun StackedBarChart(
    bars: List<StackedBar>,
    segmentNames: List<String>,
    colors: List<Color>,
    modifier: Modifier = Modifier,
    height: Dp = 180.dp,
    valueFormat: (Double) -> String = { "%.1f".format(it) },
    labelEvery: Int = 4,
) {
    val cc = LocalChartColors.current
    val tm = rememberTextMeasurer()
    var sel by remember(bars) { mutableStateOf<Int?>(null) }
    if (bars.isEmpty()) { EmptyChart(height); return }
    val maxTotal = bars.maxOf { it.values.sum() }.takeIf { it > 0 } ?: 1.0
    val ticks = niceTicks(0.0, maxTotal * 1.05)
    val top = max(ticks.lastOrNull() ?: maxTotal, maxTotal)
    val labelStyle = TextStyle(fontSize = 10.sp, color = cc.textSecondary)

    Column(modifier) {
        Canvas(
            Modifier.fillMaxWidth().height(height).pointerInput(bars) {
                detectTapGestures { o ->
                    val yLabW = 40f
                    val i = ((o.x - yLabW) / ((size.width - yLabW) / bars.size)).toInt()
                    sel = if (i in bars.indices && sel != i) i else null
                }
            }
        ) {
            val left = 40f
            val bottom = size.height - tm.measure("0", labelStyle).size.height - 6f
            val right = size.width
            fun py(v: Double) = (bottom - v / top * (bottom - PAD_TOP)).toFloat()
            val tickLabel = distinctLabels(ticks, valueFormat)
            for (t in ticks) {
                drawLine(cc.grid, Offset(left, py(t)), Offset(right, py(t)), 1f)
                val l = tm.measure(tickLabel(t), labelStyle)
                drawText(l, topLeft = Offset(left - 6f - l.size.width, py(t) - l.size.height / 2f))
            }
            val slot = (right - left) / bars.size
            val barW = max(2f, slot - max(2f, slot * 0.2f))
            val gap = 2f
            bars.forEachIndexed { i, b ->
                val x = left + i * slot + (slot - barW) / 2
                var acc = 0.0
                b.values.forEachIndexed { k, v ->
                    if (v <= 0) return@forEachIndexed
                    val y0 = py(acc); val y1 = py(acc + v)
                    val hgt = (y0 - y1 - gap).coerceAtLeast(0.5f)
                    drawRect(colors[k % colors.size].copy(alpha = if (sel == null || sel == i) 1f else 0.35f), Offset(x, y1), Size(barW, hgt))
                    acc += v
                }
                if (i % labelEvery == 0) {
                    val l = tm.measure(b.label, labelStyle)
                    if (x + l.size.width <= right) drawText(l, topLeft = Offset(x, bottom + 4f))
                }
            }
            drawLine(cc.axis, Offset(left, bottom), Offset(right, bottom), 1f)
            sel?.let { i ->
                val b = bars[i]
                val rows = b.values.mapIndexedNotNull { k, v -> if (v > 0.0) colors[k % colors.size] to "${segmentNames[k]}  ${valueFormat(v)}" else null }
                    .reversed() + listOf(cc.axis to "Total  ${valueFormat(b.values.sum())}")
                drawTooltip(tm, cc, b.label, rows, left + i * slot + slot / 2, left, right)
            }
        }
        Legend(segmentNames.zip(colors))
    }
}

/** Horizontal diverging bars around zero, e.g. correlation coefficients. */
@Composable
fun DivergingBars(
    items: List<Pair<String, Double>>,
    maxAbs: Double,
    format: (Double) -> String,
    modifier: Modifier = Modifier,
    /** Items to draw faded (e.g. not statistically significant). */
    muted: Set<Int> = emptySet(),
) {
    val cc = LocalChartColors.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEachIndexed { i, (label, v) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1.3f), style = MaterialTheme.typography.bodySmall, maxLines = 3,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Canvas(Modifier.weight(1f).height(14.dp)) {
                    val mid = size.width / 2
                    val w = (abs(v) / maxAbs).coerceIn(0.0, 1.0).toFloat() * mid
                    val color = (if (v >= 0) cc.positive else cc.negative).let { if (i in muted) it.copy(alpha = 0.3f) else it }
                    val x = if (v >= 0) mid else mid - w
                    drawRoundRect(color, Offset(x, 2f), Size(max(w, 2f), size.height - 4f), CornerRadius(4.dp.toPx()))
                    drawLine(cc.axis, Offset(mid, 0f), Offset(mid, size.height), 1.5f)
                }
                Text(format(v), Modifier.width(64.dp).padding(start = 6.dp), style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
        }
    }
}

/** If [fmt] maps different ticks to the same text, use plain numbers with enough decimals instead. */
fun distinctLabels(ticks: List<Double>, fmt: (Double) -> String): (Double) -> String {
    if (ticks.map(fmt).distinct().size == ticks.size) return fmt
    for (d in 1..3) {
        val f: (Double) -> String = { "%.${d}f".format(it) }
        if (ticks.map(f).distinct().size == ticks.size) return f
    }
    return { "%.4f".format(it) }
}

/** Calendar-aligned ticks for an epoch-day axis, with labels that can't be misread. */
fun dateTicks(minDay: Long, maxDay: Long): Pair<List<Double>, (Double) -> String> {
    val loc = java.util.Locale.getDefault()
    val dayMonth = java.time.format.DateTimeFormatter.ofPattern("d MMM", loc)
    val monthYear = java.time.format.DateTimeFormatter.ofPattern("MMM yyyy", loc)
    val month = java.time.format.DateTimeFormatter.ofPattern("MMM", loc)
    val a = java.time.LocalDate.ofEpochDay(minDay)
    val b = java.time.LocalDate.ofEpochDay(maxOf(maxDay, minDay + 1))
    val span = b.toEpochDay() - a.toEpochDay()
    val ticks = ArrayList<java.time.LocalDate>()
    val label: (java.time.LocalDate) -> String
    when {
        span <= 120 -> {
            val step = maxOf(1L, kotlin.math.ceil(span / 4.0).toLong()).let { if (it > 7) (it + 6) / 7 * 7 else it }
            var d = if (step >= 7) a.with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.MONDAY)) else a
            while (!d.isAfter(b)) { ticks += d; d = d.plusDays(step) }
            label = { it.format(dayMonth) }
        }
        span <= 800 -> {
            val months = span / 30.0
            val step = maxOf(1, kotlin.math.ceil(months / 5).toInt())
            var d = a.withDayOfMonth(1).plusMonths(1)
            while (!d.isAfter(b)) { ticks += d; d = d.plusMonths(step.toLong()) }
            // Year on the first tick and on each January; otherwise just the month.
            label = { if (it == ticks.firstOrNull() || it.monthValue == 1) it.format(monthYear) else it.format(month) }
        }
        else -> {
            val step = maxOf(1, kotlin.math.ceil(span / 365.0 / 5).toInt())
            var d = a.withDayOfYear(1).plusYears(1)
            while (!d.isAfter(b)) { ticks += d; d = d.plusYears(step.toLong()) }
            label = { it.year.toString() }
        }
    }
    return ticks.map { it.toEpochDay().toDouble() } to { x: Double -> label(java.time.LocalDate.ofEpochDay(x.toLong())) }
}
