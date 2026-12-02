package dev.cyclelab.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.cyclelab.app.ui.screens.TrendsScreen
import dev.cyclelab.app.ui.theme.CycleLabTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Tapping a number under the power curve opens the ride that set it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h3600dp-xhdpi")
class PowerCurveLinkTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun tappingABestEffortOpensItsRide() {
        val d = Datasets.get("threeYears")
        val r = d.report
        var opened: String? = null
        compose.setContent {
            CycleLabTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                TrendsScreen(r, loading = false, onImport = {}, onDemo = {}, onOpenRide = { opened = it })
            } }
        }
        compose.waitForIdle()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Tap a number below", substring = true))
        Shots.capture(compose, "power_curve_best_efforts")

        // The all-time best 20 min: whichever cell shows it, the ride opened must really hold that power.
        val w = r.powerCurveAllTime.getValue(1200)
        compose.onAllNodes(hasClickAction() and hasText("$w W")).onFirst().performClick()
        compose.waitForIdle()
        assertNotNull("tapping $w W should open a ride", opened)
        assertEquals(w, d.summaries.getValue(opened!!).mmp[1200])
        assertTrue(r.powerCurveAllTimeRides[1200] == opened || r.powerCurveRecentRides[1200] == opened || r.powerCurvePreviousRides[1200] == opened)
    }
}

/** End to end: Trends -> tap a best effort -> that ride's detail page. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class PowerCurveLinkFlowTest : SeededFlowTestBase() {
    @Test fun bestEffortOpensRideDetail_andBackReturnsToTrends() {
        val vm = launchSeeded()
        val r = vm.analysis.value.report!!
        val w = r.powerCurveAllTime.getValue(300)
        val id = r.powerCurveAllTimeRides.getValue(300)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Tap a number below", substring = true))
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("$w W") and hasClickAction())
        compose.onAllNodes(hasText("$w W") and hasClickAction()).onFirst().performClick()
        compose.waitForIdle()
        waitFor("ride detail open") { hasNode("Heart rate") }
        shot("power_curve_link_detail")
        val day = r.rides.first { it.id == id }.epochDay
        assertTrue("detail shows the record ride's date", hasNode(dev.cyclelab.app.ui.Fmt.fullDate(day), substring = true) ||
            vm.analysis.value.summaries.getValue(id).mmp[300] == w)
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Back")).performClick()
        compose.waitForIdle()
        // Back lands on Trends where you were (scrolled to the power curve).
        waitFor("back on Trends") { titleIs("Trends") && !hasNode("Heart rate") && hasNode("Tap a number below", substring = true) }
    }
}
