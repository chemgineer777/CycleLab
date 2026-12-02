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
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.cyclelab.app.ui.screens.RideDetailScreen
import dev.cyclelab.app.ui.theme.CycleLabTheme
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The ride page's power-curve table: this ride vs all-time bests, linking to the record holders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h5000dp-xhdpi")
class RideBestsLinkTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val d = Datasets.get("threeYears")

    private fun show(id: String, report: dev.cyclelab.core.fitness.FitnessReport = d.report, onOpen: (String) -> Unit = {}) {
        compose.setContent {
            CycleLabTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                RideDetailScreen(id, report, d.summaries[id], onOpenRide = onOpen) { null }
            } }
        }
        compose.waitForIdle()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Tap an all-time number", substring = true))
        compose.waitForIdle()
    }

    private fun has(t: String) = compose.onAllNodesWithText(t, substring = true, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    /** A ride that holds no records: tapping the all-time 20-min best opens the ride that does. */
    @Test fun allTimeBestOpensTheRecordRide() {
        val r = d.report
        val holder = r.powerCurveAllTimeRides.getValue(1200)
        val id = r.rides.first { !it.excluded && it.id !in r.powerCurveAllTimeRides.values && (d.summaries.getValue(it.id).mmp[1200] ?: 0) > 0 }.id
        var opened: String? = null
        show(id) { opened = it }
        Shots.capture(compose, "ride_bests_table")
        val best = r.powerCurveAllTime.getValue(1200)
        compose.onAllNodes(hasText("$best W") and hasClickAction()).onFirst().performClick()
        compose.waitForIdle()
        assertEquals(best, d.summaries.getValue(opened!!).mmp[1200])
        assertTrue("opened a record holder, got $opened (20-min holder $holder)", opened in r.powerCurveAllTimeRides.values)
        assertTrue(has("% of best"))
    }

    /** The ride holding a record shows it, and doesn't link to itself. */
    @Test fun recordRideIsMarkedAndNotSelfLinked() {
        val r = d.report
        val id = r.powerCurveAllTimeRides.getValue(1200)
        var opened: String? = null
        show(id) { opened = it }
        assertTrue(has("★ all-time best"))
        assertTrue(has("this ride"))
        val best = r.powerCurveAllTime.getValue(1200)
        // Its own 20-min value appears in both columns; neither click target may open this same ride.
        compose.onAllNodes(hasText("$best W") and hasClickAction()).fetchSemanticsNodes().forEach { _ -> }
        compose.onAllNodes(hasText("$best W") and hasClickAction()).let { nodes ->
            if (nodes.fetchSemanticsNodes().isNotEmpty()) { nodes.onFirst().performClick(); compose.waitForIdle() }
        }
        assertTrue("must not open itself: $opened", opened != id)
    }

    /** An excluded ride never claims a record, even if its numbers beat the counted bests. */
    @Test fun excludedRideIsNotCounted() {
        val holder = d.report.powerCurveAllTimeRides.getValue(1200)
        val report = FitnessAnalyzer.analyze(d.summaries.values.toList(), AthleteSettings(weightKg = 72.0, zoneId = "UTC", excludedRideIds = setOf(holder)))
        show(holder, report)
        assertTrue(has("not counted"))
        assertFalse(has("★ all-time best"))
    }
}

/** End to end: ride page -> tap an all-time best -> the record ride -> back to the first ride. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class RideBestsLinkFlowTest : SeededFlowTestBase() {
    @Test fun rideToRecordRideAndBack() {
        val vm = launchSeeded()
        val r = vm.analysis.value.report!!
        val holder = r.powerCurveAllTimeRides.getValue(300)
        val best = r.powerCurveAllTime.getValue(300)
        val start = r.rides.last { !it.excluded && it.id != holder && (vm.analysis.value.summaries[it.id]?.mmp?.get(300) ?: 0) < best }
        // Navigate to the starting ride through the Rides tab.
        tab("Rides")
        val date = dev.cyclelab.app.ui.Fmt.fullDate(start.epochDay)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(date))
        compose.onAllNodesWithText(date).onFirst().performClick()
        waitFor("start ride open") { hasNode("Heart rate") }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("$best W") and hasClickAction())
        compose.onAllNodes(hasText("$best W") and hasClickAction()).onFirst().performClick()
        compose.waitForIdle()
        val holderDate = dev.cyclelab.app.ui.Fmt.fullDate(r.rides.first { it.id == holder }.epochDay)
        waitFor("record ride open") { hasNode(holderDate) }
        shot("ride_bests_record_ride")
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Back")).performClick()
        compose.waitForIdle()
        // Back returns to the first ride, where you were (its power-curve section).
        waitFor("back on the first ride") { !hasNode(holderDate) && hasNode("Tap an all-time number", substring = true) }
    }
}
