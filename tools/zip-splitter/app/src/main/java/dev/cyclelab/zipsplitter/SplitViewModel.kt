package dev.cyclelab.zipsplitter

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream

data class SavedPart(val name: String, val bytes: Long, val uri: Uri)

sealed interface UiState {
    data object Idle : UiState
    data class Working(val step: String, val progress: Float?) : UiState
    data class Done(val inputName: String, val folder: String, val parts: List<SavedPart>, val splitFiles: List<String>) : UiState
    data class Failed(val message: String) : UiState
}

class SplitViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow<UiState>(UiState.Idle)
    val state: StateFlow<UiState> = _state

    /** Parts must be strictly smaller than this many MB (1 MB = 1,000,000 bytes). */
    val limitMb = MutableStateFlow("30")

    fun limitBytes(): Long? = limitMb.value.trim().replace(',', '.').toDoubleOrNull()
        ?.let { (it * 1_000_000).toLong() }
        ?.takeIf { it >= ZipSplitter.MIN_PART_BYTES }

    fun split(source: Uri) {
        if (_state.value is UiState.Working) return
        val limit = limitBytes() ?: run { _state.value = UiState.Failed("Enter a part size of at least 1 MB."); return }
        _state.value = UiState.Working("Reading…", null)
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val work = File(ctx.cacheDir, "split").apply { deleteRecursively(); mkdirs() }
            val created = mutableListOf<Uri>()
            val saved = mutableListOf<SavedPart>()
            try {
                val name = displayName(source)
                val input = File(work, "input")
                ctx.contentResolver.openInputStream(source).use { s ->
                    requireNotNull(s) { "Couldn't open the file." }
                    input.outputStream().use { s.copyTo(it, 1 shl 16) }
                }
                val folder = "${Environment.DIRECTORY_DOWNLOADS}/ZipSplitter/${ZipSplitter.baseNameOf(name)}"
                val result = ZipSplitter(limit, work).split(input, name, { partName ->
                    _state.value = UiState.Working("Writing $partName", currentProgress())
                    val uri = createDownload(folder, partName)
                    created += uri
                    val os = requireNotNull(ctx.contentResolver.openOutputStream(uri)) { "Couldn't write to Downloads." }
                    object : FilterOutputStream(os) {
                        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                        override fun close() {
                            super.close()
                            publish(uri)
                            saved += SavedPart(partName, 0, uri)
                        }
                    }
                }) { p -> _state.value = (state.value as? UiState.Working)?.copy(progress = p) ?: state.value }
                val withSizes = result.parts.zip(saved) { p, s -> s.copy(bytes = p.bytes) }
                _state.value = UiState.Done(name, "$folder/", withSizes, result.splitFiles)
            } catch (t: Throwable) {
                created.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
                _state.value = UiState.Failed(t.message ?: t.javaClass.simpleName)
            } finally {
                work.deleteRecursively()
            }
        }
    }

    private fun currentProgress() = (state.value as? UiState.Working)?.progress

    private fun displayName(uri: Uri): String {
        val r = getApplication<Application>().contentResolver
        r.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { if (it.isNotBlank()) return it }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "archive.zip"
    }

    private fun createDownload(folder: String, name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return requireNotNull(
            getApplication<Application>().contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ) { "Couldn't create $name in Downloads." }
    }

    private fun publish(uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        getApplication<Application>().contentResolver.update(uri, values, null, null)
    }

    fun reset() { if (_state.value !is UiState.Working) _state.value = UiState.Idle }
}
