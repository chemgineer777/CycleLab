package dev.cyclelab.zipsplitter

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Calendar
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * Splits a zip into several standalone zips, each strictly smaller than [maxPartBytes].
 *
 * Every part is an ordinary zip that opens on its own. Files are kept whole whenever they fit in a
 * part; a file too big for any single part is cut into pieces named `name.001`, `name.002`, … (join
 * them back with `cat` / `copy /b`), and a HOW-TO-REJOIN.txt is added to the last part.
 *
 * Each piece is compressed to a temp file first, so its exact size is known before it is placed:
 * the size limit is guaranteed, not estimated.
 */
class ZipSplitter(
    private val maxPartBytes: Long,
    private val tempDir: File,
) {
    init {
        require(maxPartBytes >= MIN_PART_BYTES) { "Part size must be at least ${MIN_PART_BYTES / 1_000_000} MB" }
    }

    data class Part(val name: String, val bytes: Long, val entries: Int)
    data class Result(val parts: List<Part>, val splitFiles: List<String>, val inputWasZip: Boolean)

    /** Opens the output for one part. Called once per part, in order. */
    fun interface PartOpener {
        fun open(name: String): OutputStream
    }

    /**
     * @param input the zip (any other file is treated as a single file and zipped into parts).
     * @param inputName the original file name; parts are named `<name without .zip>_part01.zip`, …
     * @param progress fraction 0..1 of input bytes processed.
     */
    fun split(
        input: File,
        inputName: String,
        opener: PartOpener,
        progress: (Float) -> Unit = {},
    ): Result {
        val baseName = baseNameOf(inputName)
        val packer = Packer(baseName, opener)
        val splitFiles = mutableListOf<String>()
        val zip = try { ZipFile(input) } catch (e: ZipException) { null }
        if (zip != null) {
            zip.use {
                val entries = it.entries().toList()
                val total = entries.sumOf { e -> maxOf(e.size, 0L) }.coerceAtLeast(1L)
                var done = 0L
                for (e in entries) {
                    if (e.isDirectory) {
                        packer.addDirectory(e.name, e.time)
                        continue
                    }
                    val split = it.getInputStream(e).use { s ->
                        addFile(packer, e.name, e.time, s) { n -> done += n; progress((done.toFloat() / total).coerceAtMost(1f)) }
                    }
                    if (split) splitFiles += e.name
                }
            }
        } else {
            val total = input.length().coerceAtLeast(1L)
            var done = 0L
            val split = FileInputStream(input).use { s ->
                addFile(packer, inputName, input.lastModified(), s) { n -> done += n; progress(done.toFloat() / total) }
            }
            if (split) splitFiles += inputName
        }
        if (splitFiles.isNotEmpty()) {
            val text = rejoinText(splitFiles).toByteArray(Charsets.UTF_8)
            addFile(packer, "HOW-TO-REJOIN.txt", System.currentTimeMillis(), text.inputStream()) {}
        }
        progress(1f)
        return Result(packer.finish(), splitFiles, inputWasZip = zip != null)
    }

    /** Adds one file, cutting it into pieces if it doesn't fit in one part. Returns true if it was cut. */
    private fun addFile(packer: Packer, name: String, time: Long, data: InputStream, read: (Int) -> Unit): Boolean {
        val reader = ChunkReader(data, read)
        // The largest piece that still fits in an otherwise empty part.
        val budget = maxPartBytes - 1 - END_RECORD - LOCAL_HEADER - CENTRAL_HEADER - 2L * nameBytes("$name.000").size
        val temp = File.createTempFile("piece", ".bin", tempDir)
        try {
            var index = 0
            while (true) {
                index++
                val piece = compressPiece(reader, budget, temp)
                if (index == 1 && !piece.more) {
                    packer.addPiece(name, time, piece, temp)
                    return false
                }
                packer.addPiece("$name.${index.toString().padStart(3, '0')}", time, piece, temp)
                if (!piece.more) return true
            }
        } finally {
            temp.delete()
        }
    }

    private class Piece(val crc: Long, val compressed: Long, val uncompressed: Long, val more: Boolean)

    /**
     * Deflates from [reader] into [temp] until the input ends or the next chunk might push the
     * compressed size past [budget]. A sync flush after every chunk keeps the output size exact.
     */
    private fun compressPiece(reader: ChunkReader, budget: Long, temp: File): Piece {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        val crc = CRC32()
        val buf = ByteArray(OUT_BUF)
        var written = 0L
        var uncompressed = 0L
        try {
            BufferedOutputStream(FileOutputStream(temp)).use { out ->
                fun drain(flush: Int) {
                    while (true) {
                        val n = deflater.deflate(buf, 0, buf.size, flush)
                        if (n > 0) { out.write(buf, 0, n); written += n }
                        if (n < buf.size) break
                    }
                }
                while (true) {
                    val chunk = reader.peek() ?: break
                    if (written + chunk.size + CHUNK_SLACK > budget) break
                    if (uncompressed + chunk.size > MAX_PIECE_UNCOMPRESSED) break
                    reader.consume()
                    crc.update(chunk)
                    uncompressed += chunk.size
                    deflater.setInput(chunk)
                    drain(Deflater.SYNC_FLUSH)
                }
                deflater.finish()
                while (!deflater.finished()) {
                    val n = deflater.deflate(buf)
                    out.write(buf, 0, n); written += n
                }
            }
        } finally {
            deflater.end()
        }
        check(written <= budget) { "internal: piece $written > budget $budget" }
        return Piece(crc.value, written, uncompressed, more = reader.peek() != null)
    }

    /** Reads the input in fixed chunks, one chunk ahead, so we know whether more data follows. */
    private class ChunkReader(private val input: InputStream, private val onRead: (Int) -> Unit) {
        private var next: ByteArray? = null
        private var eof = false

        fun peek(): ByteArray? {
            if (next == null && !eof) {
                val b = ByteArray(CHUNK)
                var n = 0
                while (n < b.size) {
                    val r = input.read(b, n, b.size - n)
                    if (r < 0) { eof = true; break }
                    n += r
                }
                if (n > 0) { next = if (n == b.size) b else b.copyOf(n); onRead(n) }
            }
            return next
        }

        fun consume() { next = null }
    }

    /** Fills parts in order, starting a new part whenever the next piece wouldn't fit. */
    private inner class Packer(private val baseName: String, private val opener: PartOpener) {
        private val parts = mutableListOf<Part>()
        private var current: PartWriter? = null

        private fun partFor(cost: Long): PartWriter {
            val c = current
            if (c != null && c.committed + cost + END_RECORD < maxPartBytes && c.count < MAX_ENTRIES) return c
            closeCurrent()
            val name = "${baseName}_part${(parts.size + 1).toString().padStart(2, '0')}.zip"
            return PartWriter(name, opener.open(name)).also { current = it }
        }

        fun addDirectory(name: String, time: Long) {
            val n = nameBytes(name)
            partFor(LOCAL_HEADER + CENTRAL_HEADER + 2L * n.size).addEntry(n, time, STORED, 0, 0, 0, null)
        }

        fun addPiece(name: String, time: Long, piece: Piece, data: File) {
            val n = nameBytes(name)
            partFor(LOCAL_HEADER + CENTRAL_HEADER + 2L * n.size + piece.compressed)
                .addEntry(n, time, DEFLATED, piece.crc, piece.compressed, piece.uncompressed, data)
        }

        private fun closeCurrent() {
            current?.let {
                it.finish()
                check(it.size < maxPartBytes) { "internal: part ${it.name} is ${it.size} bytes" }
                parts += Part(it.name, it.size, it.count)
            }
            current = null
        }

        fun finish(): List<Part> {
            if (current == null && parts.isEmpty()) partFor(0) // empty input -> one empty zip
            closeCurrent()
            return parts
        }
    }

    /** Minimal zip writer (no zip64: parts are small and pieces are capped below 4 GB). */
    private class PartWriter(val name: String, raw: OutputStream) {
        private val out = BufferedOutputStream(raw, 1 shl 16)
        private val central = java.io.ByteArrayOutputStream()
        var size = 0L; private set
        var count = 0; private set
        /** Bytes this part will have once finished, before the end record. */
        val committed get() = size + central.size()

        fun addEntry(name: ByteArray, time: Long, zipMethod: Int, crc: Long, csize: Long, usize: Long, data: File?) {
            val dos = dosTime(time)
            val offset = size
            val local = Le().apply {
                u32(0x04034b50); u16(20); u16(FLAG_UTF8); u16(zipMethod); u32(dos)
                u32(crc); u32(csize); u32(usize); u16(name.size); u16(0); bytes(name)
            }
            write(local.toByteArray())
            if (data != null) FileInputStream(data).use { s ->
                val b = ByteArray(1 shl 16)
                var copied = 0L
                while (true) { val r = s.read(b); if (r < 0) break; out.write(b, 0, r); copied += r }
                if (copied != csize) throw IOException("piece size changed")
                size += copied
            }
            Le().apply {
                u32(0x02014b50); u16(20); u16(20); u16(FLAG_UTF8); u16(zipMethod); u32(dos)
                u32(crc); u32(csize); u32(usize); u16(name.size); u16(0); u16(0); u16(0); u16(0)
                u32(if (name.last() == '/'.code.toByte()) 0x10 else 0); u32(offset); bytes(name)
            }.writeTo(central)
            count++
        }

        private fun write(b: ByteArray) { out.write(b); size += b.size }

        fun finish() {
            val cd = central.toByteArray()
            val cdOffset = size
            write(cd)
            write(Le().apply {
                u32(0x06054b50); u16(0); u16(0); u16(count); u16(count)
                u32(cd.size.toLong()); u32(cdOffset); u16(0)
            }.toByteArray())
            out.close()
        }
    }

    private class Le : java.io.ByteArrayOutputStream() {
        fun u16(v: Int) { write(v and 0xff); write((v shr 8) and 0xff) }
        fun u32(v: Long) { for (i in 0 until 4) write(((v shr (8 * i)) and 0xff).toInt()) }
        fun bytes(b: ByteArray) = write(b, 0, b.size)
    }

    companion object {
        const val MIN_PART_BYTES = 1_000_000L
        private const val CHUNK = 64 * 1024
        private const val OUT_BUF = 64 * 1024
        /** Worst-case growth of one deflated chunk (stored blocks + sync marker + final block). */
        private const val CHUNK_SLACK = 1024L
        private const val MAX_PIECE_UNCOMPRESSED = 0xF000_0000L
        private const val MAX_ENTRIES = 65_000
        private const val LOCAL_HEADER = 30L
        private const val CENTRAL_HEADER = 46L
        private const val END_RECORD = 22L
        private const val FLAG_UTF8 = 1 shl 11
        private const val STORED = 0
        private const val DEFLATED = 8

        fun baseNameOf(fileName: String): String {
            val n = fileName.substringAfterLast('/').ifBlank { "archive" }
            return if (n.endsWith(".zip", ignoreCase = true) && n.length > 4) n.dropLast(4) else n
        }

        private fun nameBytes(name: String) = name.toByteArray(Charsets.UTF_8)

        private fun dosTime(millis: Long): Long {
            val c = Calendar.getInstance().apply { timeInMillis = if (millis > 0) millis else System.currentTimeMillis() }
            val year = c.get(Calendar.YEAR)
            if (year < 1980) return (1L shl 21) or (1L shl 16)
            return ((year - 1980).toLong() shl 25) or ((c.get(Calendar.MONTH) + 1).toLong() shl 21) or
                (c.get(Calendar.DAY_OF_MONTH).toLong() shl 16) or (c.get(Calendar.HOUR_OF_DAY).toLong() shl 11) or
                (c.get(Calendar.MINUTE).toLong() shl 5) or (c.get(Calendar.SECOND) / 2).toLong()
        }

        fun rejoinText(files: List<String>): String = buildString {
            appendLine("Some files were too big for one part, so they were cut into pieces:")
            appendLine()
            files.forEach { appendLine("  $it  ->  $it.001, $it.002, ...") }
            appendLine()
            appendLine("To rejoin: unzip all the parts into the same folder, then")
            appendLine("  Mac/Linux:  cat \"name.001\" \"name.002\" ... > \"name\"")
            appendLine("  Windows:    copy /b \"name.001\"+\"name.002\"+... \"name\"")
            appendLine("(Python:  open('name','wb').write(b''.join(open(f'name.{i:03}','rb').read() for i in range(1, N+1))) )")
        }
    }
}
