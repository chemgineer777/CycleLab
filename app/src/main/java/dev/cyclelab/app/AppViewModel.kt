package dev.cyclelab.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.cyclelab.app.data.AppSettings
import dev.cyclelab.app.data.Importer
import dev.cyclelab.app.data.SyncWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.flow.map
import dev.cyclelab.app.data.RideStore
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.sample.SampleSeason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.ZoneId

data class Analysis(val report: FitnessReport?, val summaries: Map<String, RideSummary>, val computing: Boolean)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val store = (app as CycleLabApp).store
    private val importer = Importer(store)

    val settings: StateFlow<AppSettings> = store.settings

    /** Progress text while importing/syncing; null when idle. */
    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()

    /** One-shot user messages (shown as a snackbar). */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    fun messageShown() { _message.value = null }

    /** Sync runs whose result was already shown (declared before init, which uses it). */
    private val shownSyncResults = HashSet<java.util.UUID>()

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /** Full re-analysis whenever rides or settings change (fast: works from summaries only). */
    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    val analysis: StateFlow<Analysis> = combine(store.summaries, store.settings) { s, set -> s to set.athlete }
        .debounce(150)
        .mapLatest { (summaries, athlete) ->
            val report = if (summaries.isEmpty()) null
            else FitnessAnalyzer.analyze(summaries.values.toList(), athlete.copy(zoneId = ZoneId.systemDefault().id))
            Analysis(report, summaries, computing = false)
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, Analysis(null, emptyMap(), computing = true))

    init {
        viewModelScope.launch {
            store.load()
            _loaded.value = true
            // Fetch anything new as soon as the app opens.
            applySchedule()
            if (store.settings.value.let { it.syncConfigured && it.autoSync }) SyncWorker.syncNow(getApplication())
        }
        // Surface each finished sync's summary once.
        viewModelScope.launch {
            var first = true // results already finished before the app opened aren't news
            WorkManager.getInstance(app).getWorkInfosForUniqueWorkFlow(SyncWorker.UNIQUE_NOW).collect { infos ->
                val fresh = infos.filter { it.state.isFinished && shownSyncResults.add(it.id) }
                if (!first) fresh.lastOrNull()?.let { info ->
                    _message.value = info.outputData.getString(SyncWorker.KEY_MESSAGE)
                        ?: if (info.state == WorkInfo.State.FAILED) "Sync failed – it will retry later" else null
                }
                first = false
            }
        }
    }

    fun import(uris: List<Uri>) = runBusy("Reading files…") {
        val r = importer.importUris(getApplication<Application>().contentResolver, uris) { _busy.value = it }
        r.describe()
    }

    fun loadDemoData() = runBusy("Generating a sample season…") {
        val dir = File(getApplication<Application>().cacheDir, "sample").apply { deleteRecursively(); mkdirs() }
        withContext(Dispatchers.IO) { SampleSeason.write(dir, weeks = 40) }
        val r = importer.importFiles(dir.listFiles().orEmpty().sortedBy { it.name }) { _busy.value = it }
        dir.deleteRecursively()
        r.describe() + " (synthetic demo data — clear it before importing your own)"
    }

    /** Progress text while a sync runs in the background; null when idle. */
    val syncProgress: StateFlow<String?> = WorkManager.getInstance(app)
        .getWorkInfosForUniqueWorkFlow(SyncWorker.UNIQUE_NOW)
        .map { infos ->
            val running = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
            val queued = infos.any { it.state == WorkInfo.State.ENQUEUED }
            when {
                running != null -> running.progress.getString(SyncWorker.KEY_MESSAGE) ?: "Syncing…"
                queued -> "Sync queued (waiting for network)…"
                else -> null
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)


    /** Sync from intervals.icu now (also what pull-to-refresh calls). */
    fun syncNow() {
        if (!store.settings.value.syncConfigured) { _message.value = "Connect intervals.icu in Settings to sync automatically"; return }
        SyncWorker.syncNow(getApplication())
    }

    fun updateAthlete(transform: (AthleteSettings) -> AthleteSettings) = viewModelScope.launch {
        store.updateSettings { it.copy(athlete = transform(it.athlete)) }
    }

    fun updateSync(athleteId: String, apiKey: String, historyFrom: String, autoSync: Boolean, syncAfter: Boolean) = viewModelScope.launch {
        val before = store.settings.value
        val newId = athleteId.trim().ifBlank { "0" }
        val credsChanged = before.intervalsApiKey != apiKey.trim() || before.intervalsAthleteId.ifBlank { "0" } != newId
        if (credsChanged) SyncWorker.cancelRunning(getApplication())
        store.updateSettings {
            it.copy(
                intervalsAthleteId = newId,
                intervalsApiKey = apiKey.trim(),
                historyFrom = historyFrom.trim(),
                autoSync = autoSync,
                // A different account means previously-seen ids are meaningless; the epoch bump
                // stops a sync already running from saving the old account's progress over this.
                sync = if (credsChanged) dev.cyclelab.core.sync.SyncState() else it.sync,
                syncEpoch = if (credsChanged) it.syncEpoch + 1 else it.syncEpoch,
            )
        }
        applySchedule()
        if (syncAfter) syncNow()
    }

    private fun applySchedule() {
        val s = store.settings.value
        if (s.syncConfigured && s.autoSync) SyncWorker.schedulePeriodic(getApplication()) else SyncWorker.cancelPeriodic(getApplication())
    }

    fun deleteAll() = runBusy("Deleting…") {
        SyncWorker.cancelRunning(getApplication())
        store.deleteAll()
        "All rides deleted"
    }

    suspend fun loadRide(id: String): Ride? = store.loadRide(id)

    private fun runBusy(start: String, block: suspend () -> String) {
        if (_busy.value != null) return
        _busy.value = start
        viewModelScope.launch {
            val msg = try { block() } catch (e: Exception) { "Failed: ${e.message ?: e.javaClass.simpleName}" }
            _busy.value = null
            _message.value = msg
        }
    }
}
