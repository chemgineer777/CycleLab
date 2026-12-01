package dev.cyclelab.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.cyclelab.app.data.AppSettings
import dev.cyclelab.app.data.Importer
import dev.cyclelab.app.data.IntervalsIcuClient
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
import java.time.LocalDate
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
        viewModelScope.launch { store.load(); _loaded.value = true }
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

    fun syncIntervals(daysBack: Long = 730) = runBusy("Connecting to intervals.icu…") {
        val s = store.settings.value
        if (s.intervalsApiKey.isBlank()) return@runBusy "Add your intervals.icu API key first"
        val client = IntervalsIcuClient(s.intervalsAthleteId.ifBlank { "0" }, s.intervalsApiKey.trim())
        val rides = withContext(Dispatchers.IO) { client.listRides(LocalDate.now().minusDays(daysBack), LocalDate.now()) }
        val todo = rides.filter { it.id !in s.syncedIntervalsIds }
        var added = 0; var failed = 0
        val done = HashSet<String>()
        todo.forEachIndexed { i, a ->
            _busy.value = "Downloading ${i + 1} of ${todo.size}…"
            runCatching { withContext(Dispatchers.IO) { client.downloadOriginal(a.id) } }
                .onSuccess { bytes -> if (importer.importBytes(a.id, bytes)) added++; done += a.id }
                .onFailure { failed++ }
            if (done.size % 20 == 0) store.updateSettings { it.copy(syncedIntervalsIds = it.syncedIntervalsIds + done) }
        }
        store.updateSettings { it.copy(syncedIntervalsIds = it.syncedIntervalsIds + done) }
        "intervals.icu: ${todo.size} new rides found, $added imported" + if (failed > 0) ", $failed could not be downloaded" else ""
    }

    fun updateAthlete(transform: (AthleteSettings) -> AthleteSettings) = viewModelScope.launch {
        store.updateSettings { it.copy(athlete = transform(it.athlete)) }
    }

    fun updateIntervals(athleteId: String, apiKey: String) = viewModelScope.launch {
        store.updateSettings { it.copy(intervalsAthleteId = athleteId.trim(), intervalsApiKey = apiKey.trim()) }
    }

    fun deleteAll() = runBusy("Deleting…") { store.deleteAll(); "All rides deleted" }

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
