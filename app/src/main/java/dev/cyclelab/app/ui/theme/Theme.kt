package dev.cyclelab.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Chart tokens. Categorical slots come from a CVD-validated palette and are always assigned
 * in this fixed order; dark mode uses its own validated steps, not an automatic inversion.
 */
@Immutable
data class ChartColors(
    val surface: Color,
    val text: Color,
    val textSecondary: Color,
    val grid: Color,
    val axis: Color,
    /** Categorical, fixed order: blue, orange, aqua, yellow, magenta, green, violet, red. */
    val series: List<Color>,
    /** Sequential blue ramp, light -> dark, for ordered magnitudes like power zones. */
    val sequential: List<Color>,
    val positive: Color,
    val negative: Color,
    val neutral: Color,
) {
    val s1 get() = series[0]
    val s2 get() = series[1]
    val s3 get() = series[2]
    val s4 get() = series[3]
}

private val LightChart = ChartColors(
    surface = Color(0xFFFFFFFF),
    text = Color(0xFF191919),
    textSecondary = Color(0xFF666666),
    grid = Color(0xFFE7E7E7),
    axis = Color(0xFFC2C2C2),
    series = listOf(0xFF257DE0, 0xFFF47230, 0xFF00B894, 0xFFF2A600, 0xFFEE7FAC, 0xFF008A17, 0xFF6A4CE2, 0xFFEC4647).map { Color(it) },
    sequential = listOf(0xFFB6D5F8, 0xFF84B9F3, 0xFF519CED, 0xFF257DE0, 0xFF1B64BE, 0xFF0F4A96, 0xFF0E3D7E).map { Color(it) },
    positive = Color(0xFF257DE0),
    negative = Color(0xFFF47230),
    neutral = Color(0xFFC2C2C2),
)

private val DarkChart = ChartColors(
    surface = Color(0xFF191919),
    text = Color(0xFFEFEFEF),
    textSecondary = Color(0xFF9C9C9C),
    grid = Color(0xFF303030),
    axis = Color(0xFF474747),
    series = listOf(0xFF338CED, 0xFFE76624, 0xFF00A888, 0xFFD28E05, 0xFFE24D8B, 0xFF0AAC23, 0xFF9887EF, 0xFFEB6263).map { Color(it) },
    sequential = listOf(0xFF0E3D7E, 0xFF0F4A96, 0xFF1757AC, 0xFF2370CD, 0xFF338CED, 0xFF6AABF1, 0xFF9DC8F7).map { Color(it) },
    positive = Color(0xFF338CED),
    negative = Color(0xFFE76624),
    neutral = Color(0xFF474747),
)

val LocalChartColors = staticCompositionLocalOf { LightChart }

private val LightScheme = lightColorScheme(
    primary = Color(0xFF1B64BE),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCCE3FD),
    onPrimaryContainer = Color(0xFF0E3D7E),
    background = Color(0xFFF9F9F9),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFF1F1F1),
    onSurface = Color(0xFF191919),
    onSurfaceVariant = Color(0xFF666666),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFF6AABF1),
    onPrimary = Color(0xFF0B0B0B),
    primaryContainer = Color(0xFF0F4A96),
    onPrimaryContainer = Color(0xFFCCE3FD),
    background = Color(0xFF0B0B0B),
    surface = Color(0xFF191919),
    surfaceVariant = Color(0xFF242424),
    onSurface = Color(0xFFEFEFEF),
    onSurfaceVariant = Color(0xFF9C9C9C),
)

@Composable
fun CycleLabTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    CompositionLocalProvider(LocalChartColors provides if (dark) DarkChart else LightChart) {
        MaterialTheme(colorScheme = if (dark) DarkScheme else LightScheme, content = content)
    }
}
