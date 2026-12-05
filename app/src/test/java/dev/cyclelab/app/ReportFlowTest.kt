package dev.cyclelab.app

import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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

/** Insights -> training response report -> share it as one HTML file. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class ReportFlowTest : SeededFlowTestBase() {

    @Test fun openReport_showsPage_andBackReturnsToInsights() {
        launchSeeded()
        tab("Insights")
        waitForText("Training response report")
        shot("report_card")
        compose.onNodeWithText("Open report").performClick()
        compose.waitForIdle()
        waitFor("report open") { titleIs("Training response") }
        compose.onNodeWithTag("report-webview").assertExists()
        // The page loaded into the WebView is the report: it has its sections and no scripts.
        var html: String? = null
        scenario.onActivity { a ->
            val web = findWebView(a.window.decorView)
            html = web?.let { shadowOf(it).lastLoadDataWithBaseURL?.data }
        }
        assertNotNull("WebView got the report", html)
        assertTrue(html!!.contains("Correlation, causation and data limits"))
        assertTrue(html!!.contains("independent"))
        assertFalse(html!!.contains("<script"))
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        waitFor("back on Insights") { titleIs("Insights") }
    }

    @Test fun shareReport_sendsHtmlFile() {
        launchSeeded()
        tab("Insights")
        waitForText("Training response report")
        compose.onNodeWithText("Share").performClick()
        compose.waitForIdle()
        var started: Intent? = null
        scenario.onActivity { started = shadowOf(it).nextStartedActivity }
        assertNotNull("share sheet opened", started)
        assertEquals(Intent.ACTION_CHOOSER, started!!.action)
        @Suppress("DEPRECATION") val send = started!!.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals("text/html", send.type)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        @Suppress("DEPRECATION") val uri = send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals("content", uri.scheme)
        val text = app.contentResolver.openInputStream(uri)!!.bufferedReader().readText()
        assertTrue(text.startsWith("<!doctype html>"))
        assertTrue(text.contains("Training response report"))
        for (bad in listOf("NaN", "Infinity")) assertFalse("report contains $bad", text.contains(bad))
        assertTrue(send.getStringExtra(Intent.EXTRA_TEXT)!!.isNotBlank())
    }

    private fun findWebView(v: android.view.View): WebView? {
        if (v is WebView) return v
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) findWebView(v.getChildAt(i))?.let { return it }
        return null
    }
}
