package dev.cyclelab.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.garmin.fit.DateTime
import com.garmin.fit.Fit
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import dev.cyclelab.app.data.AppSettings
import dev.cyclelab.app.data.RideStore
import dev.cyclelab.core.sample.SampleSeason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.Collections
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min

// =====================================================================================================
// Fabricated import files (real FIT bytes via the Garmin SDK)
// =====================================================================================================

object FlowFiles {
    /** 40 weeks of sample rides written once per JVM (≈145 FIT files). */
    val season: List<File> by lazy {
        Files.createTempDirectory("flowseason").toFile().also { SampleSeason.write(it, weeks = 40) }
            .listFiles()!!.sortedBy { it.name }
    }

    private val dir: File by lazy { Files.createTempDirectory("flowfiles").toFile() }

    fun fit(i: Int): File = season[i]

    fun gz(src: File): File = File(dir, src.name + ".gz").also { out ->
        GZIPOutputStream(out.outputStream()).use { it.write(src.readBytes()) }
    }

    fun zip(name: String, entries: List<Pair<String, ByteArray>>): File = File(dir, name).also { out ->
        ZipOutputStream(out.outputStream()).use { z ->
            for ((n, b) in entries) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() }
        }
    }

    /** outer.zip: 3 FIT + 1 gz + inner.zip (3 FIT + a duplicate of one outer FIT + a readme). */
    val nestedZip: File by lazy {
        val inner = zip("inner.zip", listOf(
            "activities/${fit(10).name}" to fit(10).readBytes(),
            "activities/${fit(11).name}" to fit(11).readBytes(),
            "activities/${fit(12).name}" to fit(12).readBytes(),
            "activities/dup_${fit(1).name}" to fit(1).readBytes(),
            "readme.txt" to "hello".toByteArray(),
        ))
        zip("garmin_export.zip", listOf(
            "DI_CONNECT/${fit(1).name}" to fit(1).readBytes(),
            "DI_CONNECT/${fit(2).name}" to fit(2).readBytes(),
            "DI_CONNECT/${fit(3).name}" to fit(3).readBytes(),
            "DI_CONNECT/${fit(4).name}.gz" to gz(fit(4)).readBytes(),
            "DI_CONNECT/UploadedFiles_0-_Part1.zip" to inner.readBytes(),
        ))
    }
    const val NESTED_ZIP_RIDES = 7

    /** A valid FIT file for a run. */
    val run: File by lazy {
        val f = File(dir, "morning_run.fit")
        val start = 1_100_000_000L
        val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
        enc.write(FileIdMesg().apply { type = com.garmin.fit.File.ACTIVITY; manufacturer = Manufacturer.DEVELOPMENT; product = 0; serialNumber = 2L; timeCreated = DateTime(start) })
        repeat(600) { t -> enc.write(RecordMesg().apply { timestamp = DateTime(start + t); heartRate = 150.toShort(); enhancedSpeed = 3.2f }) }
        enc.write(SessionMesg().apply { sport = Sport.RUNNING; startTime = DateTime(start); timestamp = DateTime(start + 600); totalElapsedTime = 600f; totalTimerTime = 600f })
        enc.close()
        f
    }

    /** Rides from 2021 that are not in [season] or the zips. */
    val extra: List<File> by lazy {
        Files.createTempDirectory("flowextra").toFile().also { SampleSeason.write(it, weeks = 2, startMonday = java.time.LocalDate.of(2021, 3, 1), seed = 3) }
            .listFiles()!!.sortedBy { it.name }
    }

    val garbage: File by lazy { File(dir, "broken.fit").also { it.writeBytes(ByteArray(4096) { i -> (i * 31 % 251).toByte() }) } }

    /** Every sample ride in one flat zip (for slow, multi-batch imports). */
    val bigZip: File by lazy { zip("big_export.zip", season.map { it.name to it.readBytes() }) }
}

/** content:// provider with controllable display names (Drive/Files-style URIs). */
class FakeDocsProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "dev.cyclelab.test.docs"
        /** path segment -> (file, display name or null). */
        val docs = Collections.synchronizedMap(HashMap<String, Pair<File, String?>>())
        fun uri(key: String, file: File, displayName: String?): Uri {
            docs[key] = file to displayName
            return Uri.parse("content://$AUTHORITY/document/$key")
        }
    }
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val d = docs[uri.lastPathSegment] ?: return null
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf(d.second, d.first.length())) }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val d = docs[uri.lastPathSegment] ?: throw FileNotFoundException("no such document: $uri")
        return ParcelFileDescriptor.open(d.first, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri): String = "application/octet-stream"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

// =====================================================================================================
// Flow-test harness: drives the real MainActivity + AppViewModel + RideStore
// =====================================================================================================

abstract class FlowTestBase {
    @get:Rule val compose = createEmptyComposeRule()

    protected val app: CycleLabApp get() = ApplicationProvider.getApplicationContext()
    protected val store: RideStore get() = app.store
    protected lateinit var scenario: ActivityScenario<MainActivity>
    /** Every snackbar message the view model emitted, in order. */
    protected val messages: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val watcher = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outDir = File(System.getProperty("screenshots.dir") ?: "build/screenshots", "flows").apply { mkdirs() }

    @Before fun initWork() {
        // Test-only: AndroidViewModelFactory caches the first test's Application in a static, so every later
        // test's AppViewModel would talk to a stale RideStore. (A real process has one Application.)
        ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("_instance").apply { isAccessible = true }.set(null, null)
        val cfg = Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, cfg)
        Robolectric.setupContentProvider(FakeDocsProvider::class.java, FakeDocsProvider.AUTHORITY)
    }

    @After fun tearDown() {
        watcher.cancel()
        if (::scenario.isInitialized) runCatching { scenario.close() }
    }

    protected fun seedSettings(transform: (AppSettings) -> AppSettings) = runBlocking { store.updateSettings(transform) }

    protected fun launch(intent: Intent? = null): ActivityScenario<MainActivity> {
        val i = intent ?: Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        if (i.component == null) i.setClass(app, MainActivity::class.java)
        scenario = ActivityScenario.launch(i)
        watchMessages()
        return scenario
    }

    protected fun vm(): AppViewModel {
        var v: AppViewModel? = null
        scenario.onActivity { v = ViewModelProvider(it)[AppViewModel::class.java] }
        return v!!
    }

    /** Records each message (watches whichever view model the current activity has). */
    protected fun watchMessages() {
        val v = vm()
        watcher.launch { v.message.collect { if (it != null) messages += it } }
    }

    protected fun waitFor(what: String, timeoutMs: Long = 90_000, cond: () -> Boolean) {
        try { // The VM resumes on the main looper, which waitUntil alone doesn't always drain under Robolectric.
            compose.waitUntil(timeoutMs) { shadowOf(android.os.Looper.getMainLooper()).idle(); cond() } } catch (e: Throwable) {
            throw AssertionError("Timed out waiting for: $what (messages=$messages, rides=${store.summaries.value.size}, busy=${runCatching { vm().busy.value }.getOrNull()})", e)
        }
    }

    protected fun waitIdleVm(timeoutMs: Long = 120_000) {
        waitFor("view model idle", timeoutMs) { vm().busy.value == null }
        compose.waitForIdle()
    }

    protected fun awaitMessage(timeoutMs: Long = 120_000, pred: (String) -> Boolean): String {
        waitFor("message", timeoutMs) { messages.any(pred) }
        return messages.first(pred)
    }

    protected fun hasNode(text: String, substring: Boolean = false) =
        compose.onAllNodesWithText(text, substring = substring, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    protected fun waitForText(text: String, substring: Boolean = false, timeoutMs: Long = 90_000) =
        waitFor("text \"$text\"", timeoutMs) { hasNode(text, substring) }

    protected fun tab(label: String) {
        compose.onAllNodesWithText(label).onFirst().performClick()
        compose.waitForIdle()
    }

    /** Top-bar title (a tab title also appears as its bottom-nav label, hence the count). */
    protected fun titleIs(title: String): Boolean {
        val n = compose.onAllNodesWithText(title, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).size
        return if (title in listOf("Trends", "Rides", "Coach", "Insights", "Settings")) n >= 2 else n >= 1
    }

    /** Lets background work run for [ms] of real time while pumping the main looper. */
    protected fun settle(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(20) }
        compose.waitForIdle()
    }

    protected fun shot(name: String) {
        compose.waitForIdle()
        scenario.onActivity { a ->
            val view = a.window.decorView
            val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bmp))
            File(outDir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    protected fun sendIntent(vararg uris: Uri): Intent =
        if (uris.size == 1) Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/octet-stream").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList()))

    protected fun viewIntent(uri: Uri?): Intent = Intent(Intent.ACTION_VIEW).apply { if (uri != null) setDataAndType(uri, "application/octet-stream") }

    protected fun deliverNewIntent(i: Intent) {
        i.setClass(app, MainActivity::class.java)
        scenario.onActivity { a ->
            // What the framework does for a singleTask activity that is already running.
            val m = MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
            m.isAccessible = true
            m.invoke(a, i)
        }
    }

    protected fun allNodes(): List<SemanticsNode> =
        compose.onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = false).fetchSemanticsNodes(atLeastOneRootRequired = false)

    protected fun textOf(n: SemanticsNode): String =
        (n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty() + " " +
            n.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()).trim()

    protected fun loadDemo() {
        waitForText("Try with demo data")
        compose.onNodeWithText("Try with demo data").performClick()
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class DemoFlowTest : FlowTestBase() {

    @Test fun freshInstall_demo_trends_rides_detail_back() {
        launch()
        waitForText("Bring in your rides")
        shot("01_fresh_empty")
        loadDemo()
        // Progress is shown while generating/importing.
        waitFor("progress text") { hasNode("Generating a sample season", substring = true) || hasNode("Imported ", substring = true) }
        shot("02_demo_progress")
        val msg = awaitMessage { it.startsWith("Imported") }
        assertTrue(msg, msg.contains("synthetic demo data"))
        waitIdleVm()
        waitForText("Fitness (CTL)")
        shot("03_trends_populated")
        assertFalse(hasNode("Bring in your rides"))

        tab("Rides")
        val n = store.summaries.value.size
        assertTrue("rides imported: $n", n > 100)
        shot("04_rides_list")
        // Tap the newest ride (first card).
        val newest = store.summaries.value.values.maxBy { it.startEpochSec }
        val date = dev.cyclelab.app.ui.Fmt.fullDate(java.time.Instant.ofEpochSecond(newest.startEpochSec).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay())
        waitForText(date)
        compose.onAllNodesWithText(date).onFirst().performClick()
        waitForText("Ride")
        waitFor("detail chart loaded") { !hasNode("Loading…") }
        shot("05_ride_detail")
        assertTrue(hasNode("Heart rate"))
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        assertTrue("back returns to the Rides list", hasNode("Rides") && !hasNode("Heart rate"))
        shot("06_back_to_rides")
    }
}
