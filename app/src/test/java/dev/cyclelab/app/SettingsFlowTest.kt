package dev.cyclelab.app

import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.cyclelab.app.data.Importer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Shared by the settings / delete / share / sync flows: a store pre-filled with the sample season. */
abstract class SeededFlowTestBase : FlowTestBase() {
    protected fun seedRides(files: List<File> = FlowFiles.season) = runBlocking {
        store.load()
        Importer(store).importFiles(files) {}
    }

    protected fun launchSeeded(): AppViewModel {
        seedRides()
        launch()
        waitFor("report computed") { vm().analysis.value.report != null }
        waitForText("Fitness (CTL)")
        return vm()
    }

    protected fun field(label: String): SemanticsNodeInteraction =
        compose.onNode(hasSetTextAction() and hasText(label, substring = true)).performScrollTo()

    protected fun fieldText(label: String): String =
        field(label).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    protected fun setField(label: String, value: String) {
        field(label).performTextClearance()
        if (value.isNotEmpty()) field(label).performTextInput(value)
    }

    /** 0 = athlete Save, 1 = sync Save. */
    protected fun clickSave(which: Int) {
        compose.onAllNodesWithText("Save")[which].performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** The tab's vertically scrolling list (what PullToRefreshBox wraps). */
    protected fun pullDown() = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).onFirst()

    protected fun ftp() = vm().analysis.value.report!!.current.ftp

    protected fun scrollToText(t: String) = compose.onAllNodesWithText(t, substring = true).onFirst().performScrollTo()

    protected fun allTexts(): List<String> = allNodes().map { textOf(it) }.filter { it.isNotBlank() }

    protected fun periodicState(): List<WorkInfo.State> =
        WorkManager.getInstance(app).getWorkInfosForUniqueWork("icu-sync-periodic").get().map { it.state }
    protected fun syncNowState(): List<WorkInfo.State> =
        WorkManager.getInstance(app).getWorkInfosForUniqueWork("icu-sync").get().map { it.state }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class SettingsFlowTest : SeededFlowTestBase() {

    @Test fun athleteOverrides_changeTrends_clearingRevertsToEstimate() {
        val v = launchSeeded()
        val estFtp = ftp()
        tab("Settings")
        setField("Weight (kg)", "80")
        setField("FTP (W)", "300")
        setField("Threshold HR (bpm)", "170")
        clickSave(0)
        waitFor("FTP override applied") { ftp() == 300.0 }
        assertEquals(170.0, v.analysis.value.report!!.current.thresholdHr)
        assertEquals("80", fieldText("Weight (kg)").substringBefore("."))
        shot("20_settings_saved")
        tab("Trends")
        waitForText("300 W")
        assertTrue("W/kg follows the new weight", hasNode("3.75 W/kg"))
        shot("21_trends_after_override")

        tab("Settings")
        setField("FTP (W)", "")
        setField("Threshold HR (bpm)", "")
        clickSave(0)
        waitFor("FTP back to estimate") { ftp() == estFtp }
        assertTrue(v.analysis.value.report!!.current.thresholdHrSource != "Set manually")
        tab("Trends")
        waitForText("${dev.cyclelab.app.ui.Fmt.f0(estFtp)} W")
    }

    /** "1.2.3" passes the digit/dot filter, then toDoubleOrNull() silently turns it into "estimate". */
    @Test fun malformedNumber_isRejectedNotSilentlyCleared() {
        launchSeeded()
        tab("Settings")
        setField("FTP (W)", "300"); clickSave(0)
        waitFor("FTP 300") { ftp() == 300.0 }
        setField("FTP (W)", "1.2.3"); clickSave(0)
        settle(1000)
        shot("22_settings_malformed_ftp")
        assertTrue("FTP kept at 300 or an error shown; ftp=${ftp()}", ftp() == 300.0 || allTexts().any { it.contains("invalid", true) || it.contains("valid number", true) })
    }

    @Test fun zeroAndHugeValues_noCrash_noNaNOnScreen() {
        launchSeeded()
        val bad = LinkedHashMap<String, String>()
        for ((w, f, l) in listOf(Triple("0", "0", "0"), Triple("99999999999", "99999999999", "99999999999"))) {
            tab("Settings")
            setField("Weight (kg)", w); setField("FTP (W)", f); setField("Threshold HR (bpm)", l); setField("Max HR (bpm)", l)
            clickSave(0)
            settle(1500)
            for (t in listOf("Trends", "Rides", "Insights", "Settings")) {
                tab(t); settle(300)
                shot("23_extreme_${w.length}_$t")
                allTexts().filter { it.contains("NaN") || it.contains("Infinity") || it.contains("∞") }.take(3).forEach { bad.putIfAbsent("[$w/$f/$l $t] $it", "") }
            }
        }
        val accepted = store.settings.value.athlete
        assertTrue("NaN/Infinity rendered:\n" + bad.keys.joinToString("\n"), bad.isEmpty())
        assertTrue("implausible athlete values accepted without validation: $accepted",
            (accepted.ftpOverride ?: 300.0) < 2000 && (accepted.weightKg ?: 70.0) < 500)
    }

    @Test fun zeroValues_rejected() {
        launchSeeded()
        tab("Settings")
        setField("Weight (kg)", "0"); setField("FTP (W)", "0"); setField("Threshold HR (bpm)", "0")
        clickSave(0)
        settle(1500)
        val a = store.settings.value.athlete
        assertTrue("0 kg / 0 W / 0 bpm should be rejected, got $a", a.weightKg != 0.0 && a.ftpOverride != 0.0 && a.thresholdHrOverride != 0.0)
    }

    @Test fun historyFrom_invalidDate_isFlagged() {
        seedSettings { it.copy(intervalsApiKey = "test-key", autoSync = false) }
        launchSeeded()
        tab("Settings")
        for (bad in listOf("2024-13-45", "yesterday", "01/02/2024")) {
            setField("Download history from", bad)
            clickSave(1)
            settle(500)
            scrollToText("History")
            shot("24_history_from_${bad.replace('/', '_')}")
            assertTrue("invalid date \"$bad\" saved silently (stored=\"${store.settings.value.historyFrom}\")",
                store.settings.value.historyFrom != bad || allTexts().any { it.contains("invalid", true) || it.contains("YYYY-MM-DD") && it.contains("use", true) })
        }
    }

    @Test fun autoSyncToggle_schedulesAndCancelsPeriodicWork() {
        seedSettings { it.copy(intervalsApiKey = "test-key", autoSync = true) }
        launchSeeded()
        waitFor("periodic scheduled on open") { periodicState().contains(WorkInfo.State.ENQUEUED) }
        tab("Settings")
        compose.onNode(isToggleable()).performScrollTo().performClick()
        clickSave(1)
        waitFor("periodic cancelled") { periodicState().none { it == WorkInfo.State.ENQUEUED } }
        assertFalse(store.settings.value.autoSync)
        compose.onNode(isToggleable()).performScrollTo().performClick()
        clickSave(1)
        waitFor("periodic re-scheduled") { periodicState().contains(WorkInfo.State.ENQUEUED) }
        assertTrue(store.settings.value.autoSync)
    }

    @Test fun syncNow_withoutKey_disabledWithGuidance() {
        launchSeeded()
        tab("Settings")
        compose.onNodeWithText("Sync now").performScrollTo().assertIsNotEnabled()
        assertTrue(hasNode("Developer Settings", substring = true))
        shot("25_sync_no_key")
        setField("intervals.icu API key", "abc")
        compose.onNodeWithText("Sync now").performScrollTo().assertIsEnabled()
    }

    /** Typing in the sync section, then saving the athlete section, wipes the unsaved sync input. */
    @Test fun unsavedSyncInput_survivesAthleteSave() {
        launchSeeded()
        tab("Settings")
        setField("Athlete ID", "i12345")
        setField("Download history from", "2023-01-01")
        setField("Weight (kg)", "71")
        clickSave(0)
        settle(500)
        assertEquals("athlete ID field after pressing the athlete Save", "i12345", fieldText("Athlete ID"))
        assertEquals("2023-01-01", fieldText("Download history from"))
    }

    @Test fun unsavedInput_survivesRotation() {
        launchSeeded()
        tab("Settings")
        setField("Weight (kg)", "81")
        scenario.recreate()
        compose.waitForIdle()
        assertTrue(titleIs("Settings"))
        assertEquals("typed weight after rotation", "81", fieldText("Weight (kg)"))
    }

    @Test fun deleteConfirmation_survivesRotation() {
        launchSeeded()
        tab("Settings")
        compose.onNodeWithText("Delete all rides").performScrollTo().performClick()
        waitForText("Delete all rides?")
        scenario.recreate()
        compose.waitForIdle()
        assertTrue("confirmation dialog still shown after rotation", hasNode("Delete all rides?"))
    }
}

/** Comma-decimal locale: the number fields show "72,5" but only accept digits and '.'. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "de-rDE-w400dp-h860dp-xhdpi")
class SettingsGermanLocaleFlowTest : SeededFlowTestBase() {
    @Test fun savingUnchangedWeight_keepsIt() {
        seedSettings { it.copy(athlete = it.athlete.copy(weightKg = 72.5)) }
        launchSeeded()
        tab("Settings")
        val shown = fieldText("Weight (kg)")
        setField("FTP (W)", "280")
        clickSave(0)
        waitFor("ftp saved") { store.settings.value.athlete.ftpOverride == 280.0 }
        shot("26_settings_de_locale")
        assertEquals("weight after saving another field (field showed \"$shown\")", 72.5, store.settings.value.athlete.weightKg)
    }

    @Test fun typingCommaDecimal_isUnderstood() {
        launchSeeded()
        tab("Settings")
        setField("Weight (kg)", "68,5")
        clickSave(0)
        settle(800)
        assertEquals("typed 68,5 (field shows \"${fieldText("Weight (kg)")}\")", 68.5, store.settings.value.athlete.weightKg)
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class DeleteShareSyncFlowTest : SeededFlowTestBase() {

    @Test fun deleteAll_returnsToEmpty_rideRouteHandled() {
        seedSettings { it.copy(athlete = it.athlete.copy(weightKg = 70.0)) }
        launchSeeded()
        tab("Rides")
        val newest = store.summaries.value.values.maxBy { it.startEpochSec }
        val day = java.time.Instant.ofEpochSecond(newest.startEpochSec).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay()
        compose.onAllNodesWithText(dev.cyclelab.app.ui.Fmt.fullDate(day)).onFirst().performClick()
        waitForText("Heart rate")
        tab("Settings")
        compose.onNodeWithText("Delete all rides").performScrollTo().performClick()
        waitForText("Delete all rides?")
        shot("30_delete_confirm")
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(150, store.summaries.value.size)
        compose.onNodeWithText("Delete all rides").performScrollTo().performClick()
        compose.onNodeWithText("Delete").performClick()
        assertEquals("All rides deleted", awaitMessage { it.contains("deleted") })
        waitIdleVm()
        waitFor("report cleared") { vm().analysis.value.report == null }
        assertEquals(0, store.summaries.value.size)
        assertEquals("settings kept", 70.0, store.settings.value.athlete.weightKg)
        assertTrue("share disabled with no report", runCatching { compose.onNodeWithText("Share report").performScrollTo().assertIsNotEnabled() }.isSuccess)
        tab("Trends")
        waitForText("Bring in your rides")
        shot("31_after_delete_trends")
        // Rides tab restores its back stack, i.e. the detail of a ride that no longer exists.
        tab("Rides")
        settle(300)
        shot("32_after_delete_rides_tab")
        assertTrue("deleted ride route handled", hasNode("Ride not found") || hasNode("No rides yet", substring = true))
        if (hasNode("Ride not found")) {
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitForIdle()
            assertTrue(hasNode("No rides yet", substring = true))
        }
        assertFalse(File(app.filesDir, "fit").listFiles().orEmpty().any())
    }

    @Test fun shareReport_sendsPlainTextReport() {
        launchSeeded()
        tab("Settings")
        compose.onNodeWithText("Share report").performScrollTo().performClick()
        compose.waitForIdle()
        var started: Intent? = null
        scenario.onActivity { started = shadowOf(it).nextStartedActivity }
        assertNotNull("an activity was started", started)
        assertEquals(Intent.ACTION_CHOOSER, started!!.action)
        @Suppress("DEPRECATION") val send = started!!.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals("CycleLab report", send.getStringExtra(Intent.EXTRA_SUBJECT))
        val text = send.getStringExtra(Intent.EXTRA_TEXT)!!
        File(System.getProperty("screenshots.dir") ?: "build/screenshots", "flows/share_report.txt").writeText(text)
        assertTrue(text.take(200), text.contains("CycleLab report — 150 rides"))
        assertTrue(text.contains("FTP"))
        for (bad in listOf("NaN", "Infinity", "null")) assertFalse("report contains $bad", text.contains(bad))
        assertTrue("report small enough for a Binder transaction (${text.length} chars)", text.length < 100_000)
    }

    @Test fun pullToRefresh_withoutKey_showsGuidance_onTrendsAndRides() {
        launchSeeded()
        for (t in listOf("Trends", "Rides")) {
            waitFor("previous snackbar dismissed", 30_000) { vm().message.value == null }
            messages.clear()
            tab(t)
            pullDown().performTouchInput { swipeDown(startY = top + 10f, endY = bottom, durationMillis = 400) }
            assertEquals("Connect intervals.icu in Settings to sync automatically", awaitMessage(10_000) { true })
            shot("33_pull_no_key_$t")
            assertTrue(syncNowState().isEmpty())
        }
    }

    @Test fun pullToRefresh_withKey_enqueuesSync_andShowsProgress() {
        seedSettings { it.copy(intervalsApiKey = "test-key", autoSync = false) }
        launchSeeded()
        assertTrue("no sync queued on open with auto sync off", syncNowState().isEmpty())
        pullDown().performTouchInput { swipeDown(startY = top + 10f, endY = bottom, durationMillis = 400) }
        waitFor("sync queued") { syncNowState().contains(WorkInfo.State.ENQUEUED) }
        waitForText("Sync queued (waiting for network)…")
        shot("34_pull_with_key_trends")
        tab("Rides")
        pullDown().performTouchInput { swipeDown(startY = top + 10f, endY = bottom, durationMillis = 400) }
        settle(300)
        assertEquals("pull again keeps a single queued sync", 1, syncNowState().size)
        shot("35_pull_with_key_rides")
        tab("Settings")
        scrollToText("Sync now")
        shot("36_settings_sync_queued")
    }
}
