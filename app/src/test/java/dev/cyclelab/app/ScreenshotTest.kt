package dev.cyclelab.app

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.cyclelab.app.ui.screens.InsightsScreen
import dev.cyclelab.app.ui.screens.RideDetailScreen
import dev.cyclelab.app.ui.screens.RidesScreen
import dev.cyclelab.app.ui.screens.TrendsScreen
import dev.cyclelab.app.ui.theme.CycleLabTheme
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.sample.SampleSeason
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files

/**
 * Renders the main screens with a synthetic season so layouts and charts can be eyeballed
 * without a device. PNGs go to app/build/screenshots (override with -Dscreenshots.dir).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h2400dp-xhdpi")
class ScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    companion object {
        private val fitDir: File by lazy { Files.createTempDirectory("sample").toFile().also { SampleSeason.write(it, weeks = 40) } }
        private val rides: Map<String, Pair<Ride, RideSummary>> by lazy {
            fitDir.listFiles()!!.mapNotNull { f -> (FitParser.parse(f) as? ParseResult.Success)?.ride }
                .associate { it.id to (it to RideAnalyzer.summarize(it)) }
        }
        val report: FitnessReport by lazy {
            FitnessAnalyzer.analyze(rides.values.map { it.second }, AthleteSettings(weightKg = 72.0, zoneId = "UTC"))
        }
    }

    private val outDir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }

    private fun shot(name: String, content: @Composable () -> Unit) {
        compose.setContent {
            CycleLabTheme { Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() } }
        }
        compose.waitForIdle()
        // Draw the window directly (captureToImage() waits on frames Robolectric never delivers).
        val view = compose.activity.window.decorView
        val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bmp))
        File(outDir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun trends() = shot("1_trends") { TrendsScreen(report, loading = false, onImport = {}, onDemo = {}) }

    @Test fun rides() = shot("2_rides") { RidesScreen(report) {} }

    @Test fun insights() = shot("3_insights") { InsightsScreen(report) }

    @Test fun rideDetail() {
        // A long weekend ride shows the fatigue features best.
        val row = report.rides.filter { it.movingMin > 150 }.maxBy { it.epochDay }
        shot("4_ride_detail") { RideDetailScreen(row.id, report, rides[row.id]!!.second) { rides[it]?.first } }
    }

    @Test fun emptyState() = shot("0_empty") { TrendsScreen(null, loading = false, onImport = {}, onDemo = {}) }

    @Config(qualifiers = "+night")
    @Test fun trendsDark() = shot("5_trends_dark") { TrendsScreen(report, loading = false, onImport = {}, onDemo = {}) }
}
