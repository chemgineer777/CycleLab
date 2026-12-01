package dev.cyclelab.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.cyclelab.app.ui.Fmt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.min

private val TABS = listOf("Trends", "Rides", "Insights", "Settings")

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class RecreateFlowTest : SeededFlowTestBase() {

    private fun openNewestRide() {
        tab("Rides")
        val newest = store.summaries.value.values.maxBy { it.startEpochSec }
        val day = Instant.ofEpochSecond(newest.startEpochSec).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()
        compose.onAllNodesWithText(Fmt.fullDate(day)).onFirst().performClick()
        waitForText("Heart rate")
    }

    @Test fun recreateOnEachTab_andDetail_keepsStateWithoutSideEffects() {
        launchSeeded()
        compose.onNodeWithText("3M").performClick()
        for (t in TABS) {
            tab(t)
            messages.clear()
            scenario.recreate()
            compose.waitForIdle()
            settle(400)
            assertTrue("still on $t after recreate", titleIs(t))
            assertEquals("no messages after recreate on $t", emptyList<String>(), messages.toList())
            assertEquals(150, store.summaries.value.size)
        }
        tab("Trends")
        val chip = compose.onNodeWithText("3M").fetchSemanticsNode()
        assertEquals("range chip survives recreation", true, chip.config.getOrNull(SemanticsProperties.Selected))
        openNewestRide()
        scenario.recreate()
        compose.waitForIdle()
        waitFor("detail after recreate") { titleIs("Ride") && hasNode("Heart rate") }
        shot("40_detail_after_recreate")
    }

    @Test fun recreateMidImport_importsOnce() {
        launch(sendIntent(Uri.fromFile(FlowFiles.bigZip)))
        waitFor("import running") { vm().busy.value != null }
        scenario.recreate()
        compose.waitForIdle()
        if (vm().busy.value != null) {
            assertTrue("progress still visible after recreate", hasNode("Reading files", substring = true) || hasNode("Imported ", substring = true))
            shot("41_progress_after_recreate")
        }
        val msg = awaitMessage { it.startsWith("Imported") || it.startsWith("Failed") }
        waitIdleVm()
        settle(1500)
        assertEquals("Imported ${FlowFiles.season.size} rides", msg)
        assertEquals("exactly one import message: $messages", 1, messages.count { it.startsWith("Imported") })
        assertEquals(FlowFiles.season.size, store.summaries.value.size)
    }

    /** Process death: new ViewModel, saved state present -> the launch intent must not be re-imported. */
    @Test fun processDeathRecreation_doesNotReimportLaunchIntent() {
        val intent = sendIntent(Uri.fromFile(FlowFiles.fit(60)), Uri.fromFile(FlowFiles.fit(61))).setClass(app, MainActivity::class.java)
        launch(intent)
        awaitMessage { it.startsWith("Imported") }
        waitIdleVm()
        tab("Rides")
        val saved = Bundle()
        scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(it, saved) }
        scenario.close()
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup(saved)
        val v2 = ViewModelProvider(controller.get())[AppViewModel::class.java]
        val seen = java.util.Collections.synchronizedList(ArrayList<String>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { v2.message.collect { if (it != null) seen += it } }
        settle(3000)
        scope.cancel()
        assertTrue("fresh view model after simulated process death", v2.busy.value == null)
        assertEquals("no re-import message: $seen", emptyList<String>(), seen.toList())
        assertEquals(2, store.summaries.value.size)
        controller.pause().stop().destroy()
    }

    /** Reopening a finished share-launched task from Recents redelivers the original SEND intent (no saved state). */
    @Test fun relaunchFromRecents_doesNotReimport() {
        val intent = sendIntent(Uri.fromFile(FlowFiles.fit(62)))
        launch(intent)
        awaitMessage { it.startsWith("Imported") }
        waitIdleVm()
        scenario.close()
        messages.clear()
        launch(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        settle(3000)
        shot("42_relaunch_from_recents")
        assertEquals("messages on relaunch from Recents", emptyList<String>(), messages.toList())
    }

    @Test fun bottomNav_highlightsRidesOnRideDetail() {
        launchSeeded()
        openNewestRide()
        val rides = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected))
            .fetchSemanticsNodes().first { textOf(it) == "Rides" }
        assertEquals("Rides tab selected while viewing a ride", true, rides.config.getOrNull(SemanticsProperties.Selected))
    }
}

/** Accessibility basics on every destination. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class A11yFlowTest : SeededFlowTestBase() {
    private fun unlabeled(where: String): List<String> = allNodes().mapNotNull { n ->
        val actionable = n.config.getOrNull(SemanticsActions.OnClick) != null || n.config.getOrNull(SemanticsProperties.ToggleableState) != null
        val label = textOf(n).isNotBlank() || !n.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty()
        if (actionable && !label) "[$where] unlabeled ${if (n.config.getOrNull(SemanticsProperties.ToggleableState) != null) "toggle" else "clickable"} at ${n.boundsInRoot}" else null
    }

    @Test fun everyActionableElementHasALabel() {
        launch()
        waitForText("Try with demo data")
        val issues = ArrayList(unlabeled("empty"))
        scenario.close()
        seedRides()
        launch()
        waitForText("Fitness (CTL)")
        for (t in TABS) {
            tab(t); settle(200)
            if (t == "Settings") { // walk the whole scrolled column
                issues += unlabeled(t)
            } else issues += unlabeled(t)
            val nav = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)).fetchSemanticsNodes().map { textOf(it) }
            assertTrue("bottom nav items labelled: $nav", nav.containsAll(TABS))
        }
        tab("Rides")
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).fetchSemanticsNodes() // touch
        val newest = store.summaries.value.values.maxBy { it.startEpochSec }
        val day = Instant.ofEpochSecond(newest.startEpochSec).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()
        compose.onAllNodesWithText(Fmt.fullDate(day)).onFirst().performClick()
        waitForText("Heart rate")
        issues += unlabeled("detail")
        assertTrue("back button labelled", hasNode("Back") || compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Back"))).fetchSemanticsNodes().isNotEmpty())
        assertTrue(issues.distinct().joinToString("\n"), issues.isEmpty())
    }
}

/** Large text: nothing clipped, squeezed, off-screen or overlapping at 1.3x on a 360dp phone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi", fontScale = 1.3f)
class LargeFontFlowTest : SeededFlowTestBase() {
    private fun textIssues(where: String): List<String> {
        val nodes = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false)
        val rootW = compose.onRoot().fetchSemanticsNode().boundsInRoot.width
        val issues = ArrayList<String>()
        val texts = nodes.mapNotNull { n -> n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }?.takeIf { it.isNotBlank() }?.let { it to n } }
        for ((t, n) in texts) {
            if (n.boundsInRoot.width <= 0f) continue
            val results = ArrayList<TextLayoutResult>()
            n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
            val r = results.firstOrNull()
            val b = n.boundsInRoot
            if (b.width <= 0f || b.height <= 0f) continue // not laid out / scrolled away
            if (r != null && r.multiParagraph.didExceedMaxLines) issues += "[$where] clipped/ellipsized: \"${t.take(60)}\" (w=${b.width.toInt()}px)"
            if (r != null && r.lineCount >= 3 && t.length / r.lineCount.toDouble() < 4.0) issues += "[$where] squeezed: \"${t.take(60)}\" (${r.lineCount} lines)"
            if (b.right > rootW + 1f || b.left < -1f) issues += "[$where] off-screen: \"${t.take(60)}\""
        }
        for (i in texts.indices) for (j in i + 1 until texts.size) {
            val a = texts[i].second.boundsInRoot; val c = texts[j].second.boundsInRoot
            if (a.width <= 0f || c.width <= 0f) continue
            if (min(a.right, c.right) - max(a.left, c.left) > 4f && min(a.bottom, c.bottom) - max(a.top, c.top) > 4f)
                issues += "[$where] overlap: \"${texts[i].first.take(40)}\" / \"${texts[j].first.take(40)}\""
        }
        return issues
    }

    /** Checks each screenful while scrolling to the end of the tab's list. */
    private fun scan(shotName: String, where: String): List<String> {
        val out = ArrayList<String>()
        var last = -1f
        for (step in 0 until 14) {
            out += textIssues("$where#$step")
            shot("${shotName}_$step")
            val list = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNodes()
            val node = list.firstOrNull() ?: break
            val pos = node.config[SemanticsProperties.VerticalScrollAxisRange].value()
            if (pos == last) break
            last = pos
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).onFirst()
                .performTouchInput { swipeUp(startY = bottom - 20f, endY = top + 20f, durationMillis = 600) }
            settle(150)
        }
        return out
    }

    @Test fun allDestinations_largeFont() {
        launch()
        waitForText("Try with demo data")
        shot("50_font130_empty")
        val issues = ArrayList(textIssues("empty"))
        scenario.close()
        seedRides()
        launch()
        waitForText("Fitness (CTL)")
        for (t in TABS) {
            tab(t); settle(300)
            issues += scan("51_font130_$t", t)
        }
        tab("Rides")
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).onFirst().performScrollToIndex(0)
        val newest = store.summaries.value.values.maxBy { it.startEpochSec }
        val day = Instant.ofEpochSecond(newest.startEpochSec).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()
        compose.onAllNodesWithText(Fmt.fullDate(day)).onFirst().performClick()
        waitForText("Heart rate")
        issues += scan("52_font130_detail", "detail")
        assertTrue(issues.distinct().joinToString("\n"), issues.isEmpty())
    }
}
