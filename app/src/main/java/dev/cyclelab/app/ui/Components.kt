package dev.cyclelab.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    content: @Composable () -> Unit,
) {
    Card(
        modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

/** A headline number: label, big value, optional context line. */
@Composable
fun StatTile(label: String, value: String, modifier: Modifier = Modifier, sub: String? = null) {
    Card(
        modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
            if (sub != null) Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
        }
    }
}

@Composable
fun StatRow(vararg tiles: Triple<String, String, String?>) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        tiles.forEach { (l, v, s) -> StatTile(l, v, Modifier.weight(1f), s) }
    }
}

@Composable
fun KeyValue(label: String, value: String, note: String? = null) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        // Fixed split so a long value wraps in its own column instead of squeezing the label to nothing.
        Row(Modifier.fillMaxWidth()) {
            Text(label, Modifier.weight(0.42f).padding(end = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, Modifier.weight(0.58f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                textAlign = androidx.compose.ui.text.style.TextAlign.End)
        }
        if (note != null) Text(note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun Explainer(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** One row of chips above the charts: the time range all trend charts share. */
enum class Range(val label: String, val days: Long?) { M3("3M", 91), M6("6M", 182), Y1("1Y", 365), ALL("All", null) }

@Composable
fun RangeChips(selected: Range, onSelect: (Range) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Range.entries.forEach { r -> FilterChip(selected = r == selected, onClick = { onSelect(r) }, label = { Text(r.label) }) }
    }
}

/** A simple table row with a wide first column. */
@Composable
fun TableRow(cells: List<String>, header: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        cells.forEachIndexed { i, c ->
            Text(
                c,
                Modifier.weight(if (i == 0) 1.4f else 1f),
                style = if (header) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall,
                color = if (header) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                // Wrap rather than clip (large font sizes, long feature names); ellipsize only beyond 3 lines.
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

object Fmt {
    private val dayMonth = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())
    private val monthYear = DateTimeFormatter.ofPattern("MMM yy", Locale.getDefault())
    private val full = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.getDefault())
    private val weekdayFmt = DateTimeFormatter.ofPattern("EEE d MMM", Locale.getDefault())

    fun day(epochDay: Long): String = LocalDate.ofEpochDay(epochDay).format(dayMonth)
    fun month(epochDay: Long): String = LocalDate.ofEpochDay(epochDay).format(monthYear)
    fun fullDate(epochDay: Long): String = LocalDate.ofEpochDay(epochDay).format(full)
    /** "Sat 5 Dec" (planned sessions). */
    fun weekday(epochDay: Long): String = LocalDate.ofEpochDay(epochDay).format(weekdayFmt)
    /** "3 Oct" this year, "3 Oct ’24" otherwise (records can be years old). */
    fun shortDate(epochDay: Long): String {
        val y = LocalDate.ofEpochDay(epochDay).year
        return if (y == LocalDate.now().year) day(epochDay) else "${day(epochDay)} ’${(y % 100).toString().padStart(2, '0')}"
    }
    fun duration(min: Double): String = "%d:%02d".format((min / 60).toInt(), (min % 60).toInt())
    fun durationSec(sec: Int): String = when {
        sec < 60 -> "${sec}s"
        sec < 3600 -> if (sec % 60 == 0) "${sec / 60}m" else "%d:%02d".format(sec / 60, sec % 60)
        else -> if (sec % 3600 == 0) "${sec / 3600}h" else "%dh%02d".format(sec / 3600, (sec % 3600) / 60)
    }
    fun f0(v: Double?) = v?.let { "%.0f".format(it) } ?: "–"
    fun f1(v: Double?) = v?.let { "%.1f".format(it) } ?: "–"
    fun f2(v: Double?) = v?.let { "%.2f".format(it) } ?: "–"
    fun signed(v: Double?, decimals: Int = 1) = v?.let {
        val x = if (kotlin.math.abs(it) < 0.5 * Math.pow(10.0, -decimals.toDouble())) 0.0 else it // no "-0.0"
        (if (x >= 0) "+" else "") + "%.${decimals}f".format(x)
    } ?: "–"
    fun pct(v: Double?) = v?.let { signed(it) + "%" } ?: "–"
}
