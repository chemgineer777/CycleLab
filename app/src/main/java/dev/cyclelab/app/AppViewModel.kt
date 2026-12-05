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
import dev.cyclelab.core.coach.PlanSnapshot
import dev.cyclelab.core.coach.WeekPlan
import dev.cyclelab.core.fitness.FtpEntry
import dev.cyclelab.core.sync.HttpStatusException
import dev.cyclelab.core.sync.PlanPublisher
import dev.cyclelab.core.wellness.WellnessDay
import java.time.LocalDate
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

private data class Inputs(
    val summaries: Map<String, RideSummary>, val athlete: AthleteSettings,
    val wellness: List<WellnessDay>, val plans: List<PlanSnapshot>,
)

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
    val analysis: StateFlow<Analysis> = combine(store.summaries, store.settings, store.wellness) { s, set, w -> Inputs(s, set.athlete, w, set.plans) }
        .debounce(150)
        .mapLatest { i ->
            val report = if (i.summaries.isEmpty()) null
            else FitnessAnalyzer.analyze(i.summaries.values.toList(), i.athlete.copy(zoneId = ZoneId.systemDefault().id), wellness = i.wellness, plans = i.plans)
            Analysis(report, i.summaries, computing = false)
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, Analysis(null, emptyMap(), computing = true))

    init {
        viewModelScope.launch {
            store.load()
            // A hand-set FTP saved before it had a start day applied to every ride, rescoring the whole
            // history; from now on it applies from today, and older rides use the history / estimate.
            if (store.settings.value.athlete.let { it.ftpOverride != null && it.ftpOverrideFromDay == null })
                store.updateSettings { it.copy(athlete = it.athlete.copy(ftpOverrideFromDay = LocalDate.now().toEpochDay())) }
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
        // The coach's week becomes "the plan" when none is running, so it stays put for the week
        // (the live suggestion changes with every ride) and can be checked against what you ride.
        viewModelScope.launch {
            analysis.collect { a -> a.report?.coach?.let { c -> if (store.settings.value.plans.none { it.endDay >= LocalDate.now().toEpochDay() }) adoptPlan(c.week) } }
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
        // Demo wellness too (HRV, resting HR, sleep) so readiness and the wellness charts can be seen -
        // but never over real wellness data.
        if (store.wellness.value.isEmpty()) {
            val today = LocalDate.now().toEpochDay()
            store.saveWellness(dev.cyclelab.core.sample.SampleWellness.days(today - 40 * 7, today))
        }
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
        store.updateSettings { it.copy(athlete = stampFtpOverride(it.athlete, transform(it.athlete), LocalDate.now().toEpochDay())) }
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

    /** Adopt the coach's current suggestion as this week's plan (replacing the rest of the running one). */
    fun replan() = viewModelScope.launch { analysis.value.report?.coach?.week?.let { adoptPlan(it) } }

    private suspend fun adoptPlan(week: WeekPlan) {
        val sessions = week.sessions.filter { it.epochDay != null }
        if (sessions.isEmpty()) return
        val start = minOf(sessions.minOf { it.epochDay!! }, LocalDate.now().toEpochDay())
        val snap = PlanSnapshot(start, sessions, week.hours, week.tss)
        store.updateSettings { s ->
            // A new plan takes over from its first day; older weeks stay for planned-vs-done.
            s.copy(plans = (s.plans.filter { it.startDay < start } + snap).takeLast(MAX_PLANS))
        }
    }

    /** Sends the running plan's remaining sessions to the intervals.icu calendar (Garmin picks them up from there). */
    fun sendPlanToCalendar() {
        val s = store.settings.value
        if (!s.syncConfigured) { tasks.post("Connect intervals.icu in Settings first"); return }
        tasks.run("Sending workouts to intervals.icu…") {
            val today = LocalDate.now().toEpochDay()
            val plan = store.settings.value.plans.lastOrNull { it.endDay >= today } ?: return@run "No plan to send yet"
            try {
                val r = withContext(Dispatchers.IO) { PlanPublisher.publish(SyncWorker.calendarFactory(s), plan.sessions, today) }
                store.updateSettings { st -> st.copy(plans = st.plans.map { if (it.startDay == plan.startDay) it.copy(sentToCalendar = true) else it }) }
                if (r.added == 0) "Nothing left to send this week"
                else "Sent ${r.added} workout${if (r.added == 1) "" else "s"} to intervals.icu" + if (r.replaced > 0) " (replaced ${r.replaced} sent earlier)" else ""
            } catch (e: HttpStatusException) {
                "Couldn't send workouts: ${e.message}"
            } catch (e: java.io.IOException) {
                "Couldn't send workouts (${e.message ?: "network error"}) – try again when you're online"
            }
        }
    }

    /** Ignore power on every ride from one power meter (it reads off); they still count from heart rate. */
    fun setMeterPowerIgnored(rideIds: List<String>, ignored: Boolean) = updateAthlete {
        it.copy(powerIgnoredRideIds = if (ignored) it.powerIgnoredRideIds + rideIds else it.powerIgnoredRideIds - rideIds.toSet())
    }

    /** Add (or replace, same day) a known FTP from that date on. */
    fun saveFtpEntry(e: FtpEntry) = updateAthlete { a -> a.copy(ftpHistory = (a.ftpHistory.filter { it.epochDay != e.epochDay } + e).sortedBy { it.epochDay }) }

    fun deleteFtpEntry(epochDay: Long) = updateAthlete { a -> a.copy(ftpHistory = a.ftpHistory.filter { it.epochDay != epochDay }) }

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

    private companion object { const val MAX_PLANS = 26 }

    private fun runBusy(start: String, block: suspend (progress: (String) -> Unit) -> String) = tasks.run(start, block)
}

/**
 * A hand-set FTP applies from the day it was set: changing it stamps today, clearing it clears the
 * day, so typing in today's FTP never rescores rides from before it.
 */
internal fun stampFtpOverride(old: AthleteSettings, new: AthleteSettings, today: Long): AthleteSettings = when {
    new.ftpOverride == null -> new.copy(ftpOverrideFromDay = null)
    new.ftpOverride != old.ftpOverride || new.ftpOverrideFromDay == null -> new.copy(ftpOverrideFromDay = today)
    else -> new
}
