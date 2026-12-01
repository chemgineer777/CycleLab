package dev.cyclelab.app.integration

import android.graphics.Bitmap
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import dev.cyclelab.app.AppViewModel
import dev.cyclelab.app.CycleLabApp
import dev.cyclelab.app.data.RideStore
import dev.cyclelab.app.ui.screens.RideDetailScreen
import dev.cyclelab.app.ui.theme.CycleLabTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h1400dp-xhdpi")
class RideExclusionAppTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var app: CycleLabApp
    private lateinit var ids: List<String>

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as CycleLabApp
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app, Configuration.Builder().setMinimumLoggingLevel(Log.WARN).build(), WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS,
        )
        val rides = (0 until 4).map { Rides.fake(LocalDateTime.of(2026, 5, 1, 7, 0).plusDays(it.toLong()), seconds = 1800) }
        ids = rides.map { it.first.id }
        runBlocking { app.store.load(); app.store.addRides(rides); app.store.flush() }
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!cond()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(30)
        }
    }

    @Test fun excludeAndIgnorePowerFromTheViewModel_persist_andDeleteAllClearsThem() {
        val vm = AppViewModel(app)
        waitFor("first analysis") { vm.analysis.value.report?.rides?.size == 4 }
        vm.setRideExcluded(ids[0], true)
        vm.setRidePowerIgnored(ids[1], true)
        waitFor("exclusion applied") {
            vm.analysis.value.report?.rides?.let { rs -> rs.single { it.id == ids[0] }.excluded && rs.single { it.id == ids[1] }.powerIgnored } == true
        }
        val report = vm.analysis.value.report!!
        assertEquals("all rides still listed", 4, report.rides.size)
        assertEquals("excluded ride left out of training load", 3, report.weekly.sumOf { it.rides })
        assertEquals(null, report.rides.single { it.id == ids[1] }.normalizedPower)

        // Persisted: a fresh store (app restart) sees the same choices.
        val reopened = RideStore(app.filesDir).also { runBlocking { it.load() } }
        assertEquals(setOf(ids[0]), reopened.settings.value.athlete.excludedRideIds)
        assertEquals(setOf(ids[1]), reopened.settings.value.athlete.powerIgnoredRideIds)

        // Undo works.
        vm.setRideExcluded(ids[0], false)
        waitFor("restored") { vm.analysis.value.report?.rides?.none { it.excluded } == true }

        // Delete all clears per-ride choices.
        runBlocking { app.store.deleteAll() }
        assertTrue(app.store.settings.value.athlete.powerIgnoredRideIds.isEmpty())
    }

    @Test fun rideDetailShowsTheUseInAnalysisCard() {
        val vm = AppViewModel(app)
        waitFor("analysis") { vm.analysis.value.report?.rides?.size == 4 }
        vm.setRidePowerIgnored(ids[2], true)
        waitFor("applied") { vm.analysis.value.report?.rides?.single { it.id == ids[2] }?.powerIgnored == true }
        val a = vm.analysis.value
        compose.setContent {
            CycleLabTheme { Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                RideDetailScreen(ids[2], a.report, a.summaries[ids[2]]) { null }
            } }
        }
        compose.waitForIdle()
        compose.onNodeWithTextCompat("Ignore power data")
        compose.onNodeWithTextCompat("Exclude ride")
        val view = compose.activity.window.decorView
        val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bmp))
        File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
            .resolve("ride_detail_use_in_analysis.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, *>.onNodeWithTextCompat(text: String) =
        onNode(androidx.compose.ui.test.hasText(text), useUnmergedTree = true).assertExists()
}
