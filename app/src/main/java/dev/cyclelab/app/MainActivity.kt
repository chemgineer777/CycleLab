package dev.cyclelab.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.PedalBike
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SportsScore
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.cyclelab.app.ui.screens.CoachScreen
import dev.cyclelab.app.ui.screens.InsightsScreen
import dev.cyclelab.app.ui.screens.ReportScreen
import dev.cyclelab.app.ui.screens.TrainingReport
import dev.cyclelab.app.ui.screens.RideDetailScreen
import dev.cyclelab.app.ui.screens.RidesScreen
import dev.cyclelab.app.ui.screens.SettingsScreen
import dev.cyclelab.app.ui.screens.TrendsScreen
import dev.cyclelab.app.ui.theme.CycleLabTheme
import dev.cyclelab.core.report.TextReport

private enum class Tab(val route: String, val label: String, val icon: ImageVector) {
    Trends("trends", "Trends", Icons.Filled.Timeline),
    Rides("rides", "Rides", Icons.Filled.PedalBike),
    Coach("coach", "Coach", Icons.Filled.SportsScore),
    Insights("insights", "Insights", Icons.Filled.Insights),
    Settings("settings", "Settings", Icons.Filled.Settings),
}

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleIncoming(intent)
        setContent { CycleLabTheme { CycleLabUi(vm) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncoming(intent)
    }

    /** FIT/zip files shared or opened from another app (Files, Drive, email...). */
    private fun handleIncoming(intent: Intent?) {
        intent ?: return
        // Reopening from Recents replays the original launch intent: that share was already handled.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uris: List<Uri?> = when (intent.action) {
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            Intent.ACTION_SEND -> listOfNotNull(intent.parcelable(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.parcelableList(Intent.EXTRA_STREAM)
            else -> emptyList()
        }
        if (uris.isNotEmpty()) vm.import(uris)
    }

    @Suppress("DEPRECATION")
    private fun Intent.parcelable(key: String): Uri? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(key, Uri::class.java) else getParcelableExtra(key)

    @Suppress("DEPRECATION")
    private fun Intent.parcelableList(key: String): List<Uri?> =
        (if (Build.VERSION.SDK_INT >= 33) getParcelableArrayListExtra(key, Uri::class.java) else getParcelableArrayListExtra(key)).orEmpty()
}

/** Pull down to sync new rides. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Refreshable(refreshing: Boolean, onRefresh: () -> Unit, content: @Composable () -> Unit) {
    PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) { content() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CycleLabUi(vm: AppViewModel) {
    val nav = rememberNavController()
    val analysis by vm.analysis.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val loaded by vm.loaded.collectAsStateWithLifecycle()
    val syncProgress by vm.syncProgress.collectAsStateWithLifecycle()
    val syncRunning by vm.syncRunning.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.import(uris)
    }
    val openPicker = { picker.launch(arrayOf("*/*")) } // FIT files have no reliable MIME type

    LaunchedEffect(message) {
        // Mark it shown as soon as it's displayed, so leaving mid-snackbar doesn't replay it later.
        message?.let { vm.messageShown(); snackbar.showSnackbar(it) }
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Text(when {
                            route?.startsWith("ride/") == true -> "Ride"
                            route == "report" -> "Training response"
                            else -> Tab.entries.firstOrNull { it.route == route }?.label ?: "CycleLab"
                        })
                    },
                    actions = {
                        if (route == "report") IconButton(onClick = {
                            TrainingReport.build(analysis.report)?.let { context.startActivity(TrainingReport.shareIntent(context, it)) }
                        }) { Icon(Icons.Filled.Share, contentDescription = "Share report") }
                    },
                    navigationIcon = {
                        if (route?.startsWith("ride/") == true || route == "report") IconButton(onClick = { nav.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
                (busy ?: syncProgress)?.let {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
                }
            }
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { tab ->
                    NavigationBarItem(
                        // A ride's detail page belongs to the Rides tab.
                        selected = route == tab.route || (tab == Tab.Rides && route?.startsWith("ride/") == true) ||
                            (tab == Tab.Insights && route == "report"),
                        onClick = {
                            nav.navigate(tab.route) {
                                popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        NavHost(nav, startDestination = Tab.Trends.route, modifier = Modifier.padding(padding).fillMaxSize()) {
            composable(Tab.Trends.route) {
                Refreshable(syncRunning, vm::syncNow) {
                    TrendsScreen(analysis.report, loading = !loaded || analysis.computing, onImport = openPicker, onDemo = vm::loadDemoData,
                        onOpenRide = { id -> nav.navigate("ride/$id") })
                }
            }
            composable(Tab.Rides.route) {
                Refreshable(syncRunning, vm::syncNow) { RidesScreen(analysis.report) { id -> nav.navigate("ride/$id") } }
            }
            composable(Tab.Coach.route) {
                CoachScreen(
                    report = analysis.report,
                    athlete = settings.athlete,
                    onSaveGoal = vm::setGoal,
                    onSaveEvent = vm::saveEvent,
                    onDeleteEvent = vm::deleteEvent,
                    canSendToCalendar = settings.syncConfigured && busy == null,
                    onReplan = vm::replan,
                    onSendToCalendar = vm::sendPlanToCalendar,
                )
            }
            composable(Tab.Insights.route) {
                InsightsScreen(
                    analysis.report,
                    onOpenReport = { nav.navigate("report") },
                    onShareReport = {
                        TrainingReport.build(analysis.report)?.let { context.startActivity(TrainingReport.shareIntent(context, it)) }
                    },
                )
            }
            composable("report") { ReportScreen(analysis.report) }
            composable(Tab.Settings.route) {
                SettingsScreen(
                    settings = settings,
                    report = analysis.report,
                    busy = busy != null,
                    onSaveAthlete = { vm.updateAthlete(it) },
                    syncProgress = syncProgress,
                    onSaveSync = vm::updateSync,
                    onImport = openPicker,
                    onDemo = vm::loadDemoData,
                    onShare = {
                        analysis.report?.let { r ->
                            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_SUBJECT, "CycleLab report")
                                .putExtra(Intent.EXTRA_TEXT, TextReport.render(r))
                            context.startActivity(Intent.createChooser(send, "Share report"))
                        }
                    },
                    onDeleteAll = vm::deleteAll,
                    onSaveFtpEntry = vm::saveFtpEntry,
                    onDeleteFtpEntry = vm::deleteFtpEntry,
                    onSetMeterPowerIgnored = vm::setMeterPowerIgnored,
                )
            }
            composable("ride/{id}") { entry ->
                val id = entry.arguments?.getString("id").orEmpty()
                RideDetailScreen(
                    id, analysis.report, analysis.summaries[id],
                    onSetExcluded = { vm.setRideExcluded(id, it) },
                    onSetPowerIgnored = { vm.setRidePowerIgnored(id, it) },
                    onOpenRide = { other -> nav.navigate("ride/$other") },
                    loadRide = vm::loadRide,
                )
            }
        }
    }
}
