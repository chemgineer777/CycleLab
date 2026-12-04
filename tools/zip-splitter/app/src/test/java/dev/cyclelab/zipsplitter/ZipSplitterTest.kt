package dev.cyclelab.zipsplitter

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class ZipSplitterTest {
    @get:Rule val tmp = TemporaryFolder()

    private val max = 5_000_000L

    private fun makeZip(files: Map<String, ByteArray?>): File {
        val f = tmp.newFile("in.zip")
        ZipOutputStream(FileOutputStream(f)).use { z ->
            for ((name, data) in files) {
                z.putNextEntry(ZipEntry(name))
                if (data != null) z.write(data)
                z.closeEntry()
            }
        }
        return f
    }

    private fun split(input: File, name: String = "in.zip", limit: Long = max): Pair<ZipSplitter.Result, File> {
        val out = tmp.newFolder()
        val result = ZipSplitter(limit, tmp.newFolder()).split(input, name, { File(out, it).outputStream() })
        return result to out
    }

    /** Unzips every part (checking CRCs) and rejoins cut files. */
    private fun readBack(result: ZipSplitter.Result, out: File): MutableMap<String, ByteArray?> {
        val all = linkedMapOf<String, ByteArray?>()
        for (p in result.parts) {
            val f = File(out, p.name)
            assertEquals(p.bytes, f.length())
            assertTrue("${p.name} is ${f.length()} bytes", f.length() < max)
            ZipFile(f).use { z ->
                for (e in z.entries()) all[e.name] = if (e.isDirectory) null else z.getInputStream(e).readBytes()
            }
        }
        for (name in result.splitFiles) {
            val pieces = generateSequence(1) { it + 1 }.map { "$name.${it.toString().padStart(3, '0')}" }
                .takeWhile { it in all }.toList()
            assertTrue(pieces.size >= 2)
            all[name] = pieces.map { all.remove(it)!! }.reduce { a, b -> a + b }
        }
        return all
    }

    @Test fun `splits into valid parts under the limit and loses nothing`() {
        val rnd = Random(1)
        val files = linkedMapOf<String, ByteArray?>(
            "docs/" to null,
            "docs/readme.txt" to "hello".toByteArray(),
            "empty.txt" to ByteArray(0),
            "ünïcödé/日本.txt" to "utf8 name".toByteArray(),
            "big-random.bin" to rnd.nextBytes(12_300_000),      // can't fit in one part -> cut
            "zeros.bin" to ByteArray(40_000_000),                 // compresses to almost nothing -> whole
        )
        repeat(30) { files["photos/img$it.jpg"] = rnd.nextBytes(400_000) } // 12 MB of small files
        val input = makeZip(files)

        val (result, out) = split(input)

        assertTrue(result.inputWasZip)
        assertEquals(listOf("big-random.bin"), result.splitFiles)
        assertTrue("${result.parts.size} parts", result.parts.size in 5..7) // ~24.4 MB of data in < 5 MB parts
        val back = readBack(result, out)
        assertTrue(back.remove("HOW-TO-REJOIN.txt") != null)
        assertEquals(files.keys, back.keys)
        for ((k, v) in files) if (v == null) assertEquals(null, back[k]) else assertArrayEquals(k, v, back[k])
        // Part numbering, and small files stay whole.
        assertEquals("in_part01.zip", result.parts.first().name)
    }

    @Test fun `a small zip gives one part`() {
        val files = mapOf("a.txt" to "a".toByteArray(), "b/c.txt" to "c".toByteArray())
        val (result, out) = split(makeZip(files), "My Export.ZIP")
        assertEquals(listOf("My Export_part01.zip"), result.parts.map { it.name })
        assertTrue(result.splitFiles.isEmpty())
        val back = readBack(result, out)
        assertEquals(files.keys, back.keys)
    }

    @Test fun `parts are packed close to the limit`() {
        val rnd = Random(2)
        val files = (0 until 100).associate { "f$it.bin" to rnd.nextBytes(200_000) } // 20 MB incompressible
        val (result, out) = split(makeZip(files))
        assertEquals(5, result.parts.size) // 20 MB / just under 5 MB each
        result.parts.dropLast(1).forEach { assertTrue(it.bytes > max - 210_000) }
        assertEquals(files.keys, readBack(result, out).keys)
    }

    @Test fun `a file that is not a zip is zipped into parts`() {
        val data = Random(3).nextBytes(11_000_000)
        val f = tmp.newFile("video.mp4").apply { writeBytes(data) }
        val (result, out) = split(f, "video.mp4")
        assertFalse(result.inputWasZip)
        assertEquals("video.mp4_part01.zip", result.parts.first().name)
        assertEquals(3, result.parts.size)
        val back = readBack(result, out)
        assertArrayEquals(data, back["video.mp4"])
    }

    @Test fun `empty zip gives one empty zip`() {
        val (result, out) = split(makeZip(emptyMap()))
        assertEquals(1, result.parts.size)
        assertTrue(readBack(result, out).isEmpty())
    }

    @Test fun `limit is strict at exactly 30 MB`() {
        val data = Random(4).nextBytes(65_000_000)
        val f = tmp.newFile("x.bin").apply { writeBytes(data) }
        val out = tmp.newFolder()
        val limit = 30_000_000L
        val result = ZipSplitter(limit, tmp.newFolder()).split(f, "x.bin", { File(out, it).outputStream() })
        assertEquals(3, result.parts.size)
        result.parts.forEach { assertTrue(File(out, it.name).length() < limit) }
    }
}
