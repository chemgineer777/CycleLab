package dev.cyclelab.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/**
 * Long-running user tasks (imports, demo data, delete) run here, in an application-wide scope,
 * one at a time. Leaving the screen or rotating can't cancel them, and a task requested while
 * another runs (e.g. a second shared file) is queued rather than dropped.
 */
class AppTasks {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private val pending = AtomicInteger()

    private val _busy = MutableStateFlow<String?>(null)
    /** Progress of the running task; null when idle. */
    val busy: StateFlow<String?> = _busy.asStateFlow()

    private val _messages = MutableStateFlow<List<String>>(emptyList())
    /** Results waiting to be shown, oldest first (a list so quick successive results aren't lost). */
    val messages: StateFlow<List<String>> = _messages.asStateFlow()

    /** Test hook: sees every message as it is posted, before the UI can show and consume it. */
    @Volatile var onPost: ((String) -> Unit)? = null

    fun post(message: String) { onPost?.invoke(message); _messages.update { it + message } }
    fun consumed(message: String) = _messages.update { list -> list.toMutableList().also { it.remove(message) } }

    /** Runs [block] after any queued tasks; its non-null result is shown to the user. */
    fun run(start: String, block: suspend (progress: (String) -> Unit) -> String?) {
        val queuedBehind = pending.getAndIncrement()
        if (queuedBehind > 0) _busy.value = (_busy.value ?: start) + " (+$queuedBehind queued)"
        scope.launch {
            lock.withLock {
                _busy.value = start
                val msg = try {
                    block { _busy.value = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "Something went wrong (${e.javaClass.simpleName}). Please try again."
                }
                msg?.let(::post)
            }
            if (pending.decrementAndGet() == 0) _busy.value = null
        }
    }
}
