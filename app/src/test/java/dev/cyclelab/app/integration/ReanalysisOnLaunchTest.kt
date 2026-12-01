package dev.cyclelab.app.integration

import android.util.Log
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import dev.cyclelab.app.AppViewModel
import dev.cyclelab.app.CycleLabApp
import dev.cyclelab.app.data.RideStore
import dev.cyclelab.core.metrics.RideAnalyzer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper
import java.time.LocalDateTime

/** Opening the app after an upgrade brings old rides up to date by itself and says so once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReanalysisOnLaunchTest {
    private lateinit var app: CycleLabApp

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as CycleLabApp
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app, Configuration.Builder().setMinimumLoggingLevel(Log.WARN).build(), WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS,
        )
        // What the previous app version left on disk (written by a separate store, as before the upgrade).
        val old = RideStore(app.filesDir)
        val rides = (0 until 6).map { Rides.fake(LocalDateTime.of(2026, 4, 1, 7, 0).plusDays(it.toLong()), seconds = 900) }
        runBlocking { old.load(); old.addRides(rides.map { (s, b) -> s.copy(analysisVersion = 0, maxHr = 999) to b }); old.flush() }
    }

    @Test fun launchReanalysesOutdatedRidesAndReportsIt() {
        val vm = AppViewModel(app)
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline &&
            (app.store.summaries.value.isEmpty() || app.store.outdatedCount() > 0 || vm.busy.value != null)) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(50)
        }
        assertEquals(6, app.store.summaries.value.size)
        assertEquals(0, app.store.outdatedCount())
        assertTrue(app.store.summaries.value.values.all { it.analysisVersion == RideAnalyzer.ANALYSIS_VERSION && (it.maxHr ?: 0) < 300 })
        assertEquals("Updated 6 rides to the latest analysis", app.tasks.messages.value.firstOrNull())
    }
}
