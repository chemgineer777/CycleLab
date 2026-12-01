package dev.cyclelab.core.scale

import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs the installed CLI (`./gradlew :cli:installDist` first; skipped otherwise) on a Garmin-export-shaped zip with
 * ~110 MB of FIT inside, under a 96 MB heap. FitParser.scanZip streams entries one at a time, but the CLI hands every
 * entry's bytes to an unbounded thread-pool queue, so the whole decompressed export ends up on the heap: it dies with
 * OutOfMemoryError in the main thread and then never exits, because the non-daemon parse pool is never shut down.
 *
 * tools/scale/cli-big-export.sh does the same with 1,500 distinct 3-hour rides (251 MB of FIT): OOM + hang at
 * -Xmx256m, completes in 47 s at -Xmx1g.
 */
class CliBigExportTest {
    private val cli = File("../cli/build/install/cyclelab/bin/cyclelab").absoluteFile

    @Test fun cliStreamsABigExportInASmallHeapAndExits() {
        assumeTrue("CLI not installed (run ./gradlew :cli:installDist)", cli.canExecute())
        val root = Files.createTempDirectory("bigexport").toFile()
        val upl = File(root, "DI_CONNECT/DI-Connect-Uploaded-Files").apply { mkdirs() }
        // One 3-hour 1 Hz ride re-used for every entry (fast to build); distinct names, so each is a separate payload.
        val fit = GarminExport.cyclingFit(Instant.parse("2025-06-01T07:00:00Z"), 3 * 3600, 250.0, Random(1))
        val entries = (110_000_000 / fit.size) + 1
        ZipOutputStream(File(upl, "UploadedFiles_0-_Part1.zip").outputStream().buffered()).use { z ->
            repeat(entries) { i -> z.putNextEntry(ZipEntry("someone@example.com_$i.fit")); z.write(fit); z.closeEntry() }
        }
        val pb = ProcessBuilder(cli.path, root.path, "--tz", "UTC").redirectErrorStream(false)
        pb.environment()["JAVA_OPTS"] = "-Xmx96m"
        val err = File(root, "stderr.txt"); val out = File(root, "stdout.txt")
        pb.redirectError(err); pb.redirectOutput(out)
        val p = pb.start()
        val exited = p.waitFor(120, TimeUnit.SECONDS)
        if (!exited) p.destroyForcibly().waitFor()
        val stderr = err.readText().lines().filter { "Picked up" !in it && "Parsed" !in it }.joinToString("\n").take(800)
        assertTrue(exited, "CLI did not exit within 120 s on a ${entries}-file, ${entries.toLong() * fit.size / 1_000_000} MB export (hung):\n$stderr")
        assertEquals(0, p.exitValue(), "CLI failed:\n$stderr")
        assertTrue("Found $entries FIT files" in err.readText(), stderr)
    }
}
