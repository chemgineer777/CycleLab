package dev.cyclelab.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import dev.cyclelab.app.ui.screens.CoachScreen
import dev.cyclelab.app.ui.screens.FtpHistoryCard
import dev.cyclelab.app.ui.screens.PowerMetersCard
import dev.cyclelab.app.ui.screens.TrendsScreen
import dev.cyclelab.app.ui.theme.CycleLabTheme
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.fitness.FtpEntry
import dev.cyclelab.core.fitness.PowerMeterInfo
import dev.cyclelab.core.fitness.PowerMeterReport
import dev.cyclelab.core.sample.SampleWellness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneOffset

/** The v0.3.0 cards: readiness, wellness charts, the weekly plan, FTP history and power meters. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h6000dp-xhdpi")
class NewCardsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val today = LocalDate.now(ZoneOffset.UTC)
    private val athlete = AthleteSettings(zoneId = "UTC", weightKg = 72.0)

    private fun report(withWellness: Boolean): FitnessReport {
        val d = Datasets.get("threeYears")
        val end = today.toEpochDay()
        val wellness = if (withWellness) SampleWellness.days(end - 200, end) else emptyList()
        return FitnessAnalyzer.analyze(d.summaries.values.toList(), athlete, wellness = wellness)
    }

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            CycleLabTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() } }
        }
        compose.waitForIdle()
    }

    private fun has(text: String) =
        compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label, substring = true)).performScrollTo()

    @Test fun trends_withWellness_showsEveryRecordedMeasure() {
        val r = report(withWellness = true)
        assertNotNull(r.wellness)
        show { TrendsScreen(r, loading = false, onImport = {}, onDemo = {}) }
        assertTrue(has("Readiness"))
        assertTrue(has("adjusted for"))
        assertTrue(has("HRV"))
        assertTrue(has("Resting heart rate"))
        assertTrue(has("Sleep"))
        assertTrue(has("Weight"))
        val issues = Shots.textIssues(compose, "trends_wellness")
        assertTrue(issues.joinToString("\n"), issues.isEmpty())
    }

    @Test fun trends_withoutWellness_hidesWellnessCharts() {
        val r = report(withWellness = false)
        show { TrendsScreen(r, loading = false, onImport = {}, onDemo = {}) }
        assertFalse(has("Overnight heart-rate variability"))
        assertFalse(has("Resting heart rate"))
        assertFalse(has("Hours asleep"))
        assertFalse(has("sleep score"))
        assertFalse(has("adjusted for"))
    }

    @Test fun trends_partialWellness_showsOnlyWhatIsRecorded() {
        val d = Datasets.get("threeYears")
        val end = today.toEpochDay()
        val onlyRhr = SampleWellness.days(end - 120, end).map { it.copy(hrvMs = null, sleepHours = null, sleepScore = null, weightKg = null) }
        val r = FitnessAnalyzer.analyze(d.summaries.values.toList(), athlete, wellness = onlyRhr)
        show { TrendsScreen(r, loading = false, onImport = {}, onDemo = {}) }
        assertTrue(has("Resting heart rate"))
        assertFalse(has("Overnight heart-rate variability"))
        assertFalse(has("Hours asleep"))
        assertFalse(has("sleep score"))
    }

    @Test fun coach_readiness_withAndWithoutWellness() {
        val with = report(withWellness = true)
        assertNotNull(with.coach?.readiness)
        show { CoachScreen(with, athlete, { _, _ -> }, {}, {}) }
        assertTrue(has("Readiness"))
        assertFalse(has("Based on training load only"))
        compose.onNodeWithContentDescription("Readiness", substring = true).assertExists()
    }

    @Test fun coach_readiness_trainingLoadOnly() {
        val without = report(withWellness = false)
        show { CoachScreen(without, athlete, { _, _ -> }, {}, {}) }
        if (without.coach?.readiness != null) assertTrue(has("Based on training load only"))
        assertFalse(has("HRV:"))
    }

    @Test fun plan_sendToGarmin_disabledWithoutIntervals() {
        show { CoachScreen(report(false), athlete, { _, _ -> }, {}, {}, canSendToCalendar = false) }
        compose.onNodeWithText("Send to Garmin").performScrollTo().assertIsNotEnabled()
        assertTrue(has("Connect intervals.icu in Settings"))
    }

    @Test fun plan_sendToGarmin_callsBack() {
        var sent = 0
        show { CoachScreen(report(false), athlete, { _, _ -> }, {}, {}, canSendToCalendar = true, onSendToCalendar = { sent++ }) }
        compose.onNodeWithText("Send to Garmin").performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, sent)
    }

    @Test fun ftpHistory_validatesSavesAndDeletes() {
        var saved: FtpEntry? = null
        var deleted: Long? = null
        val old = FtpEntry(today.minusDays(100).toEpochDay(), 250.0)
        show {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                FtpHistoryCard(AthleteSettings(ftpHistory = listOf(old)), onSave = { saved = it }, onDelete = { deleted = it })
            }
        }
        assertTrue(has("250 W"))
        compose.onNodeWithText("Add FTP").performClick()
        compose.waitForIdle()
        field("FTP (W)").performTextInput("20")
        compose.onNodeWithText("Save FTP").performClick()
        compose.waitForIdle()
        assertNull(saved)
        assertTrue(has("Enter 50–600 W"))

        field("From").performTextClearance()
        field("From").performTextInput(today.plusDays(3).toString())
        field("FTP (W)").performTextClearance()
        field("FTP (W)").performTextInput("265")
        compose.onNodeWithText("Save FTP").performClick()
        compose.waitForIdle()
        assertNull("future date must not save", saved)
        assertTrue(has("Can't be in the future"))

        val d = today.minusDays(10)
        field("From").performTextClearance()
        field("From").performTextInput(d.toString())
        compose.onNodeWithText("Save FTP").performClick()
        compose.waitForIdle()
        assertEquals(FtpEntry(d.toEpochDay(), 265.0), saved)

        compose.onNodeWithContentDescription("Delete FTP 250 W", substring = true).performClick()
        assertEquals(old.epochDay, deleted)
    }

    @Test fun powerMeters_flaggedMeterCanBeIgnoredAndRestored() {
        val day = today.toEpochDay()
        val main = PowerMeterInfo("a", "Favero Assioma", 120, day - 300, day, 60, main = true, rideIds = listOf("r1"))
        val odd = PowerMeterInfo("b", "Wahoo Kickr", 30, day - 90, day, 12, ratioVsOthers = 1.08, flagged = true, rideIds = listOf("r2", "r3"))
        val pm = PowerMeterReport(listOf(main, odd), listOf("Wahoo Kickr reads 8% higher than your main meter."))
        var call: Pair<List<String>, Boolean>? = null
        var ignored by mutableStateOf(emptySet<String>())
        show { Column { PowerMetersCard(pm, ignored = ignored, onSetIgnored = { ids, ig -> call = ids to ig; ignored = if (ig) ignored + ids else ignored - ids.toSet() }) } }
        assertTrue(has("Favero Assioma · main"))
        assertTrue(has("reads 8% higher"))
        assertTrue(has("⚠ Wahoo Kickr"))
        compose.onNodeWithText("Ignore power from this meter").performClick()
        assertEquals(listOf("r2", "r3") to true, call)
        compose.waitForIdle()
        compose.onNodeWithText("Use this meter's power again").performClick()
        assertEquals(listOf("r2", "r3") to false, call)
    }
}
