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
import dev.cyclelab.core.coach.GoalFocus
import dev.cyclelab.core.coach.TargetEvent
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
    private val tasks = (app as CycleLabApp).tasks
    val busy: StateFlow<String?> = tasks.busy

    /** One-shot user messages (shown as a snackbar). */
    /** Next user message to show (a snackbar); call [messageShown] once shown. */
    val message: StateFlow<String?> = tasks.messages.map { it.firstOrNull() }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    fun messageShown() { message.value?.let(tasks::consumed) }

    /** Sync runs whose result was already shown (declared before init, which uses it). */
    private val shownSyncResults = HashSet<java.util.UUID>()

    /** True only while a sync is actually running (not while it waits for network). */
    val syncRunning: StateFlow<Boolean> = WorkManager.getInstance(app)
        .getWorkInfosForUniqueWorkFlow(SyncWorker.UNIQUE_NOW)
        .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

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
            // Rides analysed by an older version are brought up to date from their FIT files.
            val outdated = store.outdatedCount()
            if (outdated > 0) tasks.run("Updating $outdated rides to the latest analysis…") { progress ->
                val r = store.reanalyzeOutdated { done, total -> progress("Updating rides to the latest analysis… $done of $total") }
                if (r.updated + r.removed > 0) r.describe() else null
            }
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
                    (info.outputData.getString(SyncWorker.KEY_MESSAGE)
                        ?: if (info.state == WorkInfo.State.FAILED) "Sync failed – it will retry later" else null)?.let(tasks::post)
                }
                first = false
            }
        }
    }

    fun import(uris: List<Uri?>) = runBusy("Reading files…") { progress ->
        val r = importer.importUris(getApplication<Application>().contentResolver, uris, progress)
        r.describe()
    }

    fun loadDemoData() = runBusy("Generating a sample season…") { progress ->
        val dir = File(getApplication<Application>().cacheDir, "sample").apply { deleteRecursively(); mkdirs() }
        withContext(Dispatchers.IO) { SampleSeason.write(dir, weeks = 40) }
        val r = importer.importFiles(dir.listFiles().orEmpty().sortedBy { it.name }, progress)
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
        if (!store.settings.value.syncConfigured) { tasks.post("Connect intervals.icu in Settings to sync automatically"); return }
        SyncWorker.syncNow(getApplication())
    }

    fun updateAthlete(transform: (AthleteSettings) -> AthleteSettings) = viewModelScope.launch {
        store.updateSettings { it.copy(athlete = transform(it.athlete)) }
    }

    /** Leave a ride out of all analysis (or bring it back). Kept in settings, so re-analysis and sync respect it. */
    fun setRideExcluded(id: String, excluded: Boolean) = updateAthlete {
        it.copy(excludedRideIds = if (excluded) it.excludedRideIds + id else it.excludedRideIds - id)
    }

    /** Ignore a ride's power data (bad meter reading); the ride still counts from heart rate. */
    fun setRidePowerIgnored(id: String, ignored: Boolean) = updateAthlete {
        it.copy(powerIgnoredRideIds = if (ignored) it.powerIgnoredRideIds + id else it.powerIgnoredRideIds - id)
    }

    /** What you're training for and the time you have; feeds the coach. */
    fun setGoal(goal: GoalFocus, weeklyHours: Double?) = updateAthlete { it.copy(goal = goal, weeklyHoursAvailable = weeklyHours) }

    /** Add an event, or replace the one with the same id. */
    fun saveEvent(e: TargetEvent) = updateAthlete { a -> a.copy(events = a.events.filter { it.id != e.id } + e) }

    fun deleteEvent(id: String) = updateAthlete { a -> a.copy(events = a.events.filter { it.id != id }) }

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

    private fun runBusy(start: String, block: suspend (progress: (String) -> Unit) -> String) = tasks.run(start, block)
}
