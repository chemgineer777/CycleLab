package dev.cyclelab.app

import android.content.Intent
import android.net.Uri
import androidx.lifecycle.Lifecycle
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** "Share to CycleLab" / "Open with" intents handled by the real MainActivity. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class ImportFlowTest : FlowTestBase() {
    private fun importDone() = awaitMessage { it.startsWith("Imported") || it.startsWith("Failed") }.also { waitIdleVm() }

    @Test fun sendSingleFit_thenSameAgain_reportsDuplicate() {
        launch(sendIntent(Uri.fromFile(FlowFiles.fit(0))))
        assertEquals("Imported 1 ride", importDone())
        waitForText("Fitness (CTL)")
        shot("10_send_single_fit")
        messages.clear()
        deliverNewIntent(sendIntent(Uri.fromFile(FlowFiles.fit(0))))
        assertEquals("Imported 0 rides, 1 already imported", importDone())
        assertEquals(1, store.summaries.value.size)
    }

    @Test fun viewFitGz() {
        launch(viewIntent(Uri.fromFile(FlowFiles.gz(FlowFiles.fit(20)))))
        assertEquals("Imported 1 ride", importDone())
    }

    @Test fun sendMultiple_mixedFiles_countsEachKind_thenRepeatIsAllDuplicates() {
        val uris = arrayOf(FlowFiles.fit(30), FlowFiles.run, FlowFiles.garbage, FlowFiles.nestedZip).map { Uri.fromFile(it) }.toTypedArray()
        launch(sendIntent(*uris))
        val msg = importDone()
        shot("11_send_multiple_mixed")
        assertEquals("Imported ${1 + FlowFiles.NESTED_ZIP_RIDES} rides, 1 already imported, 1 non-cycling skipped, 1 unreadable", msg)
        assertEquals(1 + FlowFiles.NESTED_ZIP_RIDES, store.summaries.value.size)
        messages.clear()
        deliverNewIntent(sendIntent(*uris))
        assertEquals("Imported 0 rides, ${2 + FlowFiles.NESTED_ZIP_RIDES} already imported, 1 non-cycling skipped, 1 unreadable", importDone())
        assertEquals(1 + FlowFiles.NESTED_ZIP_RIDES, store.summaries.value.size)
    }

    @Test fun nonCyclingAndGarbageOnly_emptyStateStays() {
        launch(sendIntent(Uri.fromFile(FlowFiles.run), Uri.fromFile(FlowFiles.garbage)))
        assertEquals("Imported 0 rides, 1 non-cycling skipped, 1 unreadable", importDone())
        waitForText("Bring in your rides")
        shot("12_noncycling_garbage")
    }

    /** Drive / Gmail / chat apps can expose a zip under a display name without ".zip". */
    @Test fun contentUri_zipWithoutZipExtension_isImported() {
        val uri = FakeDocsProvider.uri("doc1", FlowFiles.nestedZip, "Garmin export")
        launch(sendIntent(uri))
        val msg = importDone()
        assertEquals("zip should be detected by content, not name", "Imported ${FlowFiles.NESTED_ZIP_RIDES} rides, 1 already imported", msg)
    }

    @Test fun contentUri_withDisplayName_andNullDisplayName() {
        launch(sendIntent(FakeDocsProvider.uri("a", FlowFiles.nestedZip, "export.ZIP"), FakeDocsProvider.uri("b", FlowFiles.fit(40), null)))
        assertEquals("Imported ${FlowFiles.NESTED_ZIP_RIDES + 1} rides, 1 already imported", importDone())
    }

    @Test fun oddIntents_doNotCrashOrImport() {
        launch(viewIntent(null))
        settle(500)
        listOf(
            Intent(Intent.ACTION_SEND).setType("application/octet-stream"),                 // no stream
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, "file:///sdcard/a.fit"), // wrong extra type
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "hello"),                  // shared text
            Intent(Intent.ACTION_SEND_MULTIPLE),                                              // no list
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>()),
            Intent("com.example.UNKNOWN").setData(Uri.fromFile(FlowFiles.fit(0))),
        ).forEach { deliverNewIntent(it); settle(200) }
        assertEquals(emptyList<String>(), messages.toList())
        assertEquals(0, store.summaries.value.size)
        assertTrue(hasNode("Bring in your rides"))
    }

    /** One unreadable URI in a multi-share must not throw away the good files. */
    @Test fun sendMultiple_withMissingFile_importsTheOthers() {
        launch(sendIntent(Uri.fromFile(FlowFiles.fit(50)), Uri.fromFile(File("/nonexistent/x.fit")), Uri.fromFile(FlowFiles.fit(51))))
        val msg = importDone()
        shot("13_send_multiple_missing_file")
        assertEquals("good files imported (message was \"$msg\")", 2, store.summaries.value.size)
    }

    /** e.g. a document deleted / permission revoked between sharing and reading. */
    @Test fun sendMultiple_withVanishedContentUri_importsTheOthers() {
        launch(sendIntent(Uri.fromFile(FlowFiles.fit(52)), Uri.parse("content://${FakeDocsProvider.AUTHORITY}/document/gone")))
        val msg = importDone()
        assertEquals("good file imported (message was \"$msg\")", 1, store.summaries.value.size)
    }

    @Test fun sendMultiple_withNullElement_noCrash_importsTheOthers() {
        val list = ArrayList<Uri?>().apply { add(Uri.fromFile(FlowFiles.fit(53))); add(null) }
        @Suppress("UNCHECKED_CAST")
        launch(Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, list as ArrayList<Uri>))
        val msg = importDone()
        assertEquals("good file imported (message was \"$msg\")", 1, store.summaries.value.size)
    }

    /** A second share arriving while the first import runs. */
    @Test fun shareWhileImportRunning_isNotDropped() {
        launch(sendIntent(Uri.fromFile(FlowFiles.bigZip)))
        waitFor("import started") { vm().busy.value != null }
        deliverNewIntent(sendIntent(Uri.fromFile(FlowFiles.extra[0])))
        waitFor("imports finished", 180_000) { vm().busy.value == null && messages.isNotEmpty() }
        settle(1000)
        shot("14_share_while_busy")
        val extraId = (FitParser.parse(FlowFiles.extra[0]) as ParseResult.Success).ride.id
        assertTrue("second shared file imported (or user told to retry); messages=$messages",
            extraId in store.summaries.value.keys || messages.any { it.contains("busy", true) || it.contains("wait", true) || it.contains("again", true) })
    }

    /**
     * Leaving right after sharing files (Back finishes the share-launched activity -> ViewModel cleared)
     * must not lose the import.
     */
    @Test fun backPressedDuringImport_importStillCompletes() {
        val files = FlowFiles.season.take(20)
        launch(sendIntent(*files.map { Uri.fromFile(it) }.toTypedArray()))
        waitFor("import started") { vm().busy.value != null }
        scenario.moveToState(Lifecycle.State.DESTROYED) // finish(): what Back does for a share-launched task
        settle(8000)
        assertEquals("rides stored after leaving the app mid-import", 20, store.summaries.value.size)
    }

    @Test fun backPressedDuringZipImport_importStillCompletes() {
        launch(sendIntent(Uri.fromFile(FlowFiles.bigZip)))
        waitFor("import started") { vm().busy.value != null }
        scenario.moveToState(Lifecycle.State.DESTROYED) // finish(): what Back does for a share-launched task
        settle(20000)
        assertEquals("rides stored after leaving the app mid-import", FlowFiles.season.size, store.summaries.value.size)
    }
}
