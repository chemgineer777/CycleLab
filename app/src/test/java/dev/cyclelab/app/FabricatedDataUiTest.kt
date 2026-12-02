package dev.cyclelab.app

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import dev.cyclelab.app.data.AppSettings
import dev.cyclelab.app.ui.Fmt
import dev.cyclelab.app.ui.charts.ChartPoint
import dev.cyclelab.app.ui.charts.DivergingBars
import dev.cyclelab.app.ui.charts.LineChart
import dev.cyclelab.app.ui.charts.LineSeries
import dev.cyclelab.app.ui.charts.LineStyle
import dev.cyclelab.app.ui.charts.StackedBar
import dev.cyclelab.app.ui.charts.StackedBarChart
import dev.cyclelab.app.ui.charts.niceTicks
import dev.cyclelab.app.ui.screens.InsightsScreen
import dev.cyclelab.app.ui.screens.RideDetailScreen
import dev.cyclelab.app.ui.screens.RidesScreen
import dev.cyclelab.app.ui.screens.SettingsScreen
import dev.cyclelab.app.ui.screens.TrendsScreen
import dev.cyclelab.app.ui.theme.CycleLabTheme
import dev.cyclelab.app.ui.theme.LocalChartColors
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.metrics.ThresholdMetrics
import dev.cyclelab.core.model.DeviceReportedProfile
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideStreams
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.sample.SampleSeason
import dev.cyclelab.core.sync.SyncState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

// =====================================================================================================
// Fabricated data
// =====================================================================================================

/** Ride builder (adapted from core's test Synth) that can drop the power, HR or temperature stream. */
object Fab {
    fun ride(
        start: Instant,
        segments: List<Pair<Int, Int>>,
        power: Boolean = true,
        hr: Boolean = true,
        temp: Boolean = true,
        hrBase: Double = 60.0,
        bpmPerWatt: Double = 0.38,
        driftPerHour: Double = 4.0,
        tempStart: Double = 15.0,
        tempEnd: Double = tempStart,
        hrMax: Int = 200,
        indoor: Boolean = false,
        deviceWeightKg: Double? = 72.0,
        powerNoise: Int = 8,
        seed: Int = start.epochSecond.toInt(),
    ): Ride {
        val rnd = Random(seed)
        val n = segments.sumOf { it.first }
        val watts = IntArray(n)
        var i = 0
        for ((dur, w) in segments) repeat(dur) {
            watts[i++] = if (w == 0) 0 else (w + rnd.nextInt(-powerNoise, powerNoise + 1)).coerceAtLeast(0)
        }
        val elapsed = IntArray(n) { it }
        val t = FloatArray(n) { idx -> (tempStart + (tempEnd - tempStart) * idx / n).toFloat() }
        val k = 1 - exp(-1 / 60.0)
        var ew = watts[0].toDouble()
        val heart = IntArray(n) { idx ->
            ew += (watts[idx] - ew) * k
            val h = hrBase + bpmPerWatt * ew + driftPerHour * idx / 3600.0 + 0.6 * (t[idx] - 15.0) + rnd.nextDouble(-1.0, 1.0)
            h.toInt().coerceIn(40, hrMax)
        }
        val cad = IntArray(n) { if (watts[it] > 0) 88 else 0 }
        val speed = FloatArray(n) { (4f + watts[it] / 40f).coerceAtMost(16f) }
        return Ride(
            id = "ride-${start.epochSecond}",
            startTime = start,
            sport = "CYCLING", subSport = if (indoor) "INDOOR_CYCLING" else "ROAD", indoor = indoor,
            streams = RideStreams(
                elapsed,
                if (power) watts else null,
                if (hr) heart else null,
                cad,
                speed,
                FloatArray(n) { 100f },
                if (temp) t else null,
            ),
            totalDistanceM = speed.sum().toDouble(), totalAscentM = 0.0, totalElapsedSec = n,
            device = DeviceReportedProfile(weightKg = deviceWeightKg),
        )
    }

    data class Opts(
        val power: Boolean = true, val hr: Boolean = true, val temp: Boolean = true,
        val deviceWeightKg: Double? = 72.0, val ftp: Double = 250.0,
    )

    /** A realistic training season: 3-4 rides a week (intervals, endurance, tempo + sprints, long ride). */
    fun season(firstMonday: LocalDate, weeks: Int, o: Opts = Opts(), seed: Int = 1): List<Ride> {
        val today = LocalDate.now(ZoneOffset.UTC)
        val rnd = Random(seed)
        val out = ArrayList<Ride>()
        for (w in 0 until weeks) {
            val f = o.ftp * (1 + 0.003 * w)
            val recovery = w % 4 == 3
            for (dow in listOf(1, 3, 5, 6)) {
                if (recovery && dow == 1) continue
                val day = firstMonday.plusWeeks(w.toLong()).plusDays(dow.toLong())
                if (!day.isBefore(today)) continue
                fun p(x: Double) = (f * x).toInt()
                val segs: List<Pair<Int, Int>> = when (dow) {
                    1 -> listOf(900 to p(0.6)) + List(4) { listOf(240 to p(1.15), 240 to p(0.5)) }.flatten() +
                        listOf(600 to p(0.6), 1200 to p(0.98), 600 to p(0.5))
                    3 -> listOf(600 to p(0.55), 3000 to p(0.66), 600 to p(0.5))
                    5 -> listOf(1200 to p(0.6), 1200 to p(0.85), 300 to p(0.55), 1200 to p(0.85), 15 to p(3.0), 600 to p(0.5))
                    else -> (0 until (24 + rnd.nextInt(12))).map { 300 to p(listOf(0.62, 0.70, 0.66, 0.74, 0.6)[it % 5]) }
                }
                val seasonal = sin(2 * PI * (day.dayOfYear - 110) / 365.0)
                val tc = 14 + 10 * seasonal + rnd.nextDouble(-3.0, 3.0)
                out += ride(
                    day.atTime(if (dow == 6) 8 else 17, 30).toInstant(ZoneOffset.UTC), segs,
                    power = o.power, hr = o.hr, temp = o.temp, tempStart = tc, tempEnd = tc + rnd.nextDouble(0.0, 4.0),
                    deviceWeightKg = o.deviceWeightKg,
                )
            }
        }
        return out
    }
}

/** One dataset: summaries + a way to load the full ride (like RideStore.loadRide). */
class Dataset(
    val name: String,
    val summaries: Map<String, RideSummary>,
    val report: FitnessReport,
    private val loader: (String) -> Ride?,
    val detailId: String = report.rides.last().id,
) {
    fun load(id: String): Ride? = loader(id)
}

object Datasets {
    private val today: LocalDate get() = LocalDate.now(ZoneOffset.UTC)
    private fun monday(weeksAgo: Long) = today.minusWeeks(weeksAgo).with(java.time.DayOfWeek.MONDAY)
    private fun at(daysAgo: Long, hour: Int = 9) = today.minusDays(daysAgo).atTime(hour, 0).toInstant(ZoneOffset.UTC)
    private fun steady(min: Int, w: Int = 170) = listOf(600 to (w * 0.8).toInt(), (min * 60 - 600) to w)

    private fun fromRides(name: String, rides: List<Ride>, weightKg: Double? = 72.0, detailId: String? = null): Dataset {
        val byId = rides.associateBy { it.id }
        val sums = rides.associate { it.id to RideAnalyzer.summarize(it) }
        val report = FitnessAnalyzer.analyze(sums.values.toList(), AthleteSettings(weightKg = weightKg, zoneId = "UTC"))
        return Dataset(name, sums, report, { byId[it] }, detailId ?: report.rides.last().id)
    }

    private fun fromFitDir(name: String, dirs: List<File>): Dataset {
        val files = dirs.flatMap { it.listFiles()!!.toList() }
        val sums = HashMap<String, RideSummary>()
        val fileById = HashMap<String, File>()
        for (f in files) {
            val r = (FitParser.parse(f) as? ParseResult.Success)?.ride ?: continue
            sums[r.id] = RideAnalyzer.summarize(r); fileById[r.id] = f
        }
        val report = FitnessAnalyzer.analyze(sums.values.toList(), AthleteSettings(weightKg = 72.0, zoneId = "UTC"))
        return Dataset(name, sums, report, { id -> fileById[id]?.let { (FitParser.parse(it) as? ParseResult.Success)?.ride } })
    }

    private val cache = HashMap<String, Dataset>()

    val names = listOf(
        "single", "two", "short5min", "hrOnly", "powerOnly", "noTemp", "threeYears", "longGap",
        "weightUnset", "weightSet", "extreme",
    )

    @Synchronized
    fun get(name: String): Dataset = cache.getOrPut(name) { build(name) }

    private fun build(name: String): Dataset = when (name) {
        "single" -> fromRides(name, listOf(Fab.ride(at(3), steady(90))))
        "two" -> fromRides(name, listOf(Fab.ride(at(10), steady(75)), Fab.ride(at(3), steady(120, 190))))
        "short5min" -> fromRides(name, listOf(Fab.ride(at(1), listOf(60 to 150, 240 to 220))))
        "hrOnly" -> fromRides(name, Fab.season(monday(12), 12, Fab.Opts(power = false)))
        "powerOnly" -> fromRides(name, Fab.season(monday(12), 12, Fab.Opts(hr = false)))
        "noTemp" -> fromRides(name, Fab.season(monday(12), 12, Fab.Opts(temp = false)))
        "weightUnset" -> fromRides(name, Fab.season(monday(12), 12, Fab.Opts(deviceWeightKg = null)), weightKg = null)
        "weightSet" -> fromRides(name, Fab.season(monday(12), 12, Fab.Opts(deviceWeightKg = null)), weightKg = 68.5)
        "extreme" -> {
            val base = Fab.season(monday(8), 8)
            // 8 h ride with a 1500 W sprint and HR pinned near 200 bpm.
            val segs = listOf(1800 to 180) + List(7) { listOf(3000 to 230, 10 to 1500, 590 to 200) }.flatten() + listOf(1530 to 210)
            val epic = Fab.ride(at(1, 6), segs, hrBase = 115.0, hrMax = 200, tempStart = 18.0, tempEnd = 38.0)
            fromRides(name, base + epic, detailId = epic.id)
        }
        "threeYears" -> {
            val d = Files.createTempDirectory("y3").toFile()
            SampleSeason.write(d, weeks = 165)
            fromFitDir(name, listOf(d))
        }
        "longGap" -> {
            // 16 weeks ~2.5 years ago, nothing since, then 6 weeks up to now.
            val a = Files.createTempDirectory("gapA").toFile()
            SampleSeason.write(a, weeks = 16, startMonday = monday(130), seed = 3)
            val b = Files.createTempDirectory("gapB").toFile()
            SampleSeason.write(b, weeks = 6, startMonday = monday(6), seed = 5)
            fromFitDir(name, listOf(a, b))
        }
        else -> error("unknown dataset $name")
    }
}

// =====================================================================================================
// Rendering + checks shared by the test classes
// =====================================================================================================

object Shots {
    val outDir = File(System.getProperty("screenshots.dir") ?: "build/screenshots", "fabricated").apply { mkdirs() }
    private val findingsFile = File(outDir, "findings.txt")

    @Synchronized
    fun finding(msg: String) {
        println("FINDING: $msg")
        findingsFile.appendText(msg + "\n")
    }

    /** Draws the window, crops trailing blank space and writes 1400-px-high tiles for reviewing. */
    fun capture(rule: AndroidComposeTestRule<*, *>, name: String) {
        val act = rule.activity as android.app.Activity
        val night = (act.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val name = if (night) "${name}_dark" else name
        val view = act.window.decorView
        val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bmp))
        val bg = bmp.getPixel(1, bmp.height - 2)
        val row = IntArray(bmp.width)
        var last = bmp.height - 1
        while (last > 0) {
            bmp.getPixels(row, 0, bmp.width, 0, last, bmp.width, 1)
            if (row.any { it != bg }) break
            last--
        }
        val h = min(bmp.height, last + 40)
        val tile = 1400
        var y = 0; var part = 0
        while (y < h) {
            val th = min(tile, h - y)
            val t = Bitmap.createBitmap(bmp, 0, y, bmp.width, th)
            val suffix = if (h <= tile) "" else "_p$part"
            File(outDir, "$name$suffix.png").outputStream().use { t.compress(Bitmap.CompressFormat.PNG, 100, it) }
            y += tile; part++
        }
    }

    /** Flags clipped/ellipsized text, text squeezed to a sliver, text outside the window and overlapping texts. */
    fun textIssues(rule: AndroidComposeTestRule<*, *>, scenario: String): List<String> {
        val nodes = rule.onAllNodesCompat()
        val rootW = rule.onRoot().fetchSemanticsNode().boundsInRoot.width
        val issues = ArrayList<String>()
        data class T(val text: String, val node: SemanticsNode)
        val texts = nodes.mapNotNull { n ->
            val t = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } ?: return@mapNotNull null
            if (t.isBlank()) null else T(t, n)
        }
        for ((t, n) in texts) {
            val results = ArrayList<TextLayoutResult>()
            n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
            val r = results.firstOrNull()
            val b = n.boundsInRoot
            if (r != null) {
                // (didOverflowWidth/Height are ignored: under Robolectric they fire for most Texts even when the PNG shows them intact.)
                if (r.multiParagraph.didExceedMaxLines)
                    issues += "[$scenario] text clipped/ellipsized: \"${t.take(60)}\" (w=${b.width.toInt()}px, lines=${r.lineCount})"
                if (r.lineCount >= 3 && t.length / r.lineCount.toDouble() < 4.0)
                    issues += "[$scenario] text squeezed into a sliver: \"${t.take(60)}\" (w=${b.width.toInt()}px, ${r.lineCount} lines)"
            }
            if (b.right > rootW + 1f || b.left < -1f) issues += "[$scenario] text outside window: \"${t.take(60)}\" bounds=$b"
        }
        for (i in texts.indices) for (j in i + 1 until texts.size) {
            val a = texts[i].node.boundsInRoot; val c = texts[j].node.boundsInRoot
            val ix = min(a.right, c.right) - max(a.left, c.left)
            val iy = min(a.bottom, c.bottom) - max(a.top, c.top)
            if (ix > 4f && iy > 4f) issues += "[$scenario] overlapping texts: \"${texts[i].text.take(40)}\" / \"${texts[j].text.take(40)}\""
        }
        return issues
    }

    private fun AndroidComposeTestRule<*, *>.onAllNodesCompat(): List<SemanticsNode> =
        onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false)

    // ---- Axis-label audit: replicates LineChart's y-range / tick logic to list the labels a chart will draw. ----
    fun yTickLabels(ys: List<Double>, fmt: ((Double) -> String)?, includeZero: Boolean = false, referenceY: Double? = null, minSpan: Double = 0.0): List<String> {
        if (ys.isEmpty()) return emptyList()
        var yMin = ys.min(); var yMax = ys.max()
        if (referenceY != null) { yMin = min(yMin, referenceY); yMax = max(yMax, referenceY) }
        if (includeZero) { yMin = min(0.0, yMin); yMax = max(0.0, yMax) }
        if (yMax - yMin < minSpan) { val mid = (yMax + yMin) / 2; yMin = mid - minSpan / 2; yMax = mid + minSpan / 2 }
        val span = (yMax - yMin).takeIf { it > 0 } ?: max(1.0, abs(yMax) * 0.1)
        yMin -= span * 0.06; yMax += span * 0.06
        if (includeZero && ys.all { it >= 0 }) yMin = 0.0
        val ticks = niceTicks(yMin, yMax)
        val step = if (ticks.size > 1) ticks[1] - ticks[0] else 1.0
        val decimals = when { step >= 1 -> 0; step >= 0.1 -> 1; else -> 2 }
        val f = fmt ?: { v: Double -> "%.${decimals}f".format(v) }
        return ticks.map(dev.cyclelab.app.ui.charts.distinctLabels(ticks, f))
    }

    /** Mirrors LineChart: date axes use calendar ticks; consecutive identical labels are skipped. */
    fun xTickLabels(xs: List<Double>, fmt: (Double) -> String, fixed: List<Double>? = null, dateAxis: Boolean = false): List<String> {
        if (xs.isEmpty()) return emptyList()
        val xMin = xs.min(); val xMax = xs.max().let { if (it == xMin) xMin + 1 else it }
        val dates = if (dateAxis) dev.cyclelab.app.ui.charts.dateTicks(xMin.toLong(), xMax.toLong()) else null
        val f = dates?.second ?: fmt
        val drawn = ArrayList<String>()
        for (t in (dates?.first ?: fixed ?: niceTicks(xMin, xMax)).filter { it in xMin..xMax }) {
            val l = f(t); if (l != drawn.lastOrNull()) drawn += l
        }
        return drawn
    }

    fun stackedTickLabels(totals: List<Double>, fmt: (Double) -> String): List<String> {
        val maxTotal = totals.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val ticks = niceTicks(0.0, maxTotal * 1.05)
        return ticks.map(dev.cyclelab.app.ui.charts.distinctLabels(ticks, fmt))
    }

    fun dupes(labels: List<String>): List<String> = labels.groupBy { it }.filter { it.value.size > 1 }.keys.toList()
}

@Composable
private fun Themed(content: @Composable () -> Unit) {
    // Surface (like the app's Scaffold) provides the content colour, so plain Text is readable in dark mode too.
    CycleLabTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() } }
}

// =====================================================================================================
// 1 + 3: every screen x every dataset (plus missing-FIT ride detail)
// =====================================================================================================

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h3600dp-xhdpi")
class FabricatedDataUiTest(private val dataset: String, private val screen: String) {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    companion object {
        val screens = listOf("trends", "trendsAll", "rides", "coach", "insights", "detail", "settings")

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}")
        fun params(): List<Array<Any>> =
            Datasets.names.flatMap { d -> screens.map { arrayOf<Any>(d, it) } } +
                listOf(arrayOf<Any>("weightSet", "detailMissingFit"), arrayOf<Any>("hrOnly", "detailMissingFit"))
    }

    @Test fun renders() {
        val d = Datasets.get(dataset)
        val name = "${dataset}_$screen"
        try {
            compose.setContent {
                Themed {
                    when (screen) {
                        "trends", "trendsAll" -> TrendsScreen(d.report, loading = false, onImport = {}, onDemo = {})
                        "rides" -> RidesScreen(d.report) {}
                        "insights" -> InsightsScreen(d.report)
                        "coach" -> {
                            // Re-analyse with a goal and events so every coach section renders.
                            val today = LocalDate.now(ZoneOffset.UTC)
                            val athlete = AthleteSettings(
                                goal = dev.cyclelab.core.coach.GoalFocus.GRAN_FONDO,
                                events = listOf(
                                    dev.cyclelab.core.coach.TargetEvent("a", "Big Fondo", today.plusDays(50).toEpochDay(), durationHours = 6.0),
                                    dev.cyclelab.core.coach.TargetEvent("b", "Club race", today.plusDays(20).toEpochDay(), dev.cyclelab.core.coach.EventPriority.B, dev.cyclelab.core.coach.GoalFocus.ROAD_RACE),
                                ),
                            )
                            val r = FitnessAnalyzer.analyze(d.summaries.values.toList(), athlete.copy(zoneId = "UTC", weightKg = if (dataset == "weightUnset") null else 72.0))
                            dev.cyclelab.app.ui.screens.CoachScreen(r, athlete, { _, _ -> }, {}, {})
                        }
                        "detail" -> RideDetailScreen(d.detailId, d.report, d.summaries[d.detailId]) { d.load(it) }
                        "detailMissingFit" -> RideDetailScreen(d.detailId, d.report, d.summaries[d.detailId]) { null }
                        "settings" -> SettingsScreen(
                            settings = AppSettings(athlete = AthleteSettings(weightKg = if (dataset == "weightUnset") null else 68.5)),
                            report = d.report, busy = false, onSaveAthlete = {}, syncProgress = null,
                            onSaveSync = { _, _, _, _, _ -> }, onImport = {}, onDemo = {}, onShare = {}, onDeleteAll = {},
                        )
                    }
                }
            }
            compose.waitForIdle()
            if (screen == "trendsAll") { compose.onNodeWithText("All").performClick(); compose.waitForIdle() }
            if (screen == "detailMissingFit") compose.mainClock.advanceTimeBy(5_000)
            compose.waitForIdle()
            Shots.capture(compose, name)
            Shots.textIssues(compose, name).forEach(Shots::finding)
            if (screen == "detailMissingFit") {
                val stuck = compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Text, listOf(androidx.compose.ui.text.AnnotatedString("Loading…"))), true)
                    .fetchSemanticsNodes().size
                if (stuck > 0) Shots.finding("[$name] FIT missing (loadRide=null): $stuck chart(s) stuck on \"Loading…\" forever")
            }
        } catch (t: Throwable) {
            Shots.finding("[$name] CRASH: ${t::class.simpleName}: ${t.message?.lineSequence()?.firstOrNull()}")
            throw t
        }
    }
}

// =====================================================================================================
// 2: Settings sync states
// =====================================================================================================

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h3000dp-xhdpi")
class FabricatedDataUiTestSettings {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val key = "x7k2m9q4p1w8z3n6"
    private val historyFrom = "2021-06-01"
    private fun ids(prefix: String, n: Int) = (1..n).map { "$prefix$it" }.toSet()

    private fun render(name: String, settings: AppSettings, progress: String? = null, busy: Boolean = false, report: FitnessReport? = Datasets.get("weightSet").report) {
        try {
            compose.setContent {
                Themed {
                    SettingsScreen(settings, report, busy, {}, progress, { _, _, _, _, _ -> }, {}, {}, {}, {})
                }
            }
            compose.waitForIdle()
            Shots.capture(compose, "settings_$name")
            val issues = Shots.textIssues(compose, "settings_$name")
            issues.forEach(Shots::finding)
        } catch (t: Throwable) {
            Shots.finding("[settings_$name] CRASH: ${t::class.simpleName}: ${t.message?.lineSequence()?.firstOrNull()}")
            throw t
        }
    }

    private val now = Instant.now().epochSecond

    @Test fun notConnected() = render("1_not_connected", AppSettings())
    @Test fun notConnectedNoReport() = render("1b_not_connected_no_report", AppSettings(), report = null)

    @Test fun syncing() = render(
        "2_syncing",
        AppSettings(intervalsApiKey = key, historyFrom = historyFrom, sync = SyncState(processedIds = ids("i", 37))),
        progress = "Downloading 37 of 412 activities (history 2023-04-11)…", busy = true,
    )

    @Test fun partialHistory() = render(
        "3_partial_history",
        AppSettings(intervalsApiKey = key, historyFrom = historyFrom, sync = SyncState(
            processedIds = ids("i", 812), backfilledToDay = LocalDate.of(2023, 3, 14).toEpochDay(),
            lastRecentSyncDay = LocalDate.now().toEpochDay(), lastRunEpochSec = now - 3600,
        )),
    )

    @Test fun complete() = render(
        "4_complete",
        AppSettings(intervalsApiKey = key, historyFrom = historyFrom, sync = SyncState(
            processedIds = ids("i", 1423), backfilledToDay = LocalDate.of(2021, 5, 30).toEpochDay(),
            lastRecentSyncDay = LocalDate.now().toEpochDay(), lastRunEpochSec = now - 600,
        )),
    )

    @Test fun lastError() = render(
        "5_last_error",
        AppSettings(intervalsApiKey = key, historyFrom = historyFrom, sync = SyncState(
            processedIds = ids("i", 120), backfilledToDay = LocalDate.of(2024, 9, 1).toEpochDay(), lastRunEpochSec = now - 86400 * 3,
            lastError = "HTTP 401 Unauthorized from intervals.icu: API key rejected – check Settings → Developer Settings and that athlete id i123456 matches the key",
        )),
    )

    @Test fun manyUnavailable() = render(
        "6_many_unavailable",
        AppSettings(intervalsApiKey = key, historyFrom = historyFrom, sync = SyncState(
            processedIds = ids("i", 12345), unavailableIds = ids("u", 4321),
            backfilledToDay = LocalDate.of(2022, 1, 1).toEpochDay(), lastRunEpochSec = now - 7200,
        )),
    )

    @Test fun syncingWithErrorDefaultHistory() = render(
        "7_syncing_error_blank_history",
        AppSettings(intervalsApiKey = key, historyFrom = "", sync = SyncState(
            processedIds = ids("i", 3), lastError = "java.net.UnknownHostException: Unable to resolve host \"intervals.icu\": No address associated with hostname",
        )),
        progress = "Listing activities…", busy = true,
    )

    @Config(qualifiers = "+night")
    @Test fun lastErrorDark() = lastError()
}

// =====================================================================================================
// 4: Charts with edge-case series, axis-label audit, tooltips, dark mode
// =====================================================================================================

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h1400dp-xhdpi")
class FabricatedDataUiTestCharts {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val day0 = LocalDate.now().toEpochDay().toDouble()
    private val dateLabel: (Double) -> String = { Fmt.month(it.toLong()) }

    private fun pts(vararg xy: Pair<Double, Double>) = xy.map { ChartPoint(it.first, it.second) }

    private fun chartScreen(name: String, tapAt: ((w: Float, h: Float) -> Offset)? = null, content: @Composable () -> Unit) {
        try {
            compose.setContent {
                Themed {
                    Column(Modifier.padding(16.dp)) {
                        Text(name, style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(8.dp))
                        Box(Modifier.testTag("chart")) { content() }
                    }
                }
            }
            compose.waitForIdle()
            if (tapAt != null) {
                compose.onNodeWithTag("chart").performTouchInput { click(tapAt(width.toFloat(), height.toFloat())) }
                compose.waitForIdle()
            }
            Shots.capture(compose, "chart_$name")
        } catch (t: Throwable) {
            Shots.finding("[chart_$name] CRASH: ${t::class.simpleName}: ${t.message?.lineSequence()?.firstOrNull()}")
            throw t
        }
    }

    @Composable private fun s1() = LocalChartColors.current.s1
    @Composable private fun s2() = LocalChartColors.current.s2
    @Composable private fun s3() = LocalChartColors.current.s3

    @Test fun onePointDates() = chartScreen("01_one_point_dates") {
        LineChart(listOf(LineSeries("eFTP", pts(day0 to 251.0), s1())), xLabel = dateLabel, tooltipX = { Fmt.fullDate(it.toLong()) })
    }

    @Test fun twoPointsTwoDaysApart() = chartScreen("02_two_points_two_days") {
        LineChart(listOf(LineSeries("CTL", pts(day0 - 2 to 10.0, day0 to 12.0), s1())), xLabel = dateLabel)
    }

    @Test fun allEqual() = chartScreen("03_all_equal") {
        LineChart(listOf(LineSeries("HR", (0..20).map { ChartPoint(it.toDouble(), 142.0) }, s1())), xLabel = { "${it.toInt()}′" })
    }

    @Test fun allEqualZero() = chartScreen("04_all_zero_include_zero") {
        LineChart(listOf(LineSeries("Power", (0..20).map { ChartPoint(it.toDouble(), 0.0) }, s1())), xLabel = { "${it.toInt()}′" }, includeZero = true)
    }

    @Test fun negative() = chartScreen("05_negative_reference") {
        LineChart(
            listOf(
                LineSeries("Form (TSB)", (0..60).map { ChartPoint(day0 - 60 + it, -45.0 + 30 * sin(it / 9.0)) }, s3(), LineStyle.Dashed),
                LineSeries("Fatigue (ATL)", (0..60).map { ChartPoint(day0 - 60 + it, -5.0 - it * 0.3) }, s2()),
            ),
            xLabel = dateLabel, referenceY = 0.0,
        )
    }

    @Test fun hugeRange() = chartScreen("06_huge_range") {
        LineChart(listOf(LineSeries("Work", (0..50).map { ChartPoint(it * 20000.0, 0.01 * 10.0.pow(it / 6.0)) }, s1())), xLabel = { "${it.toInt()}" })
    }

    @Test fun tinyRangeFixedFormat() = chartScreen("07_tiny_range_2dp") {
        // "How you faded" chart: W/beat with yLabel = "%.2f" and no minSpan
        LineChart(listOf(LineSeries("W per beat", pts(15.0 to 1.512, 45.0 to 1.509, 75.0 to 1.506, 105.0 to 1.503), s1())),
            xLabel = { "${it.toInt()}′" }, yLabel = { "%.2f".format(it) }, height = 150.dp)
    }

    @Test fun nanAndInfinity() = chartScreen("08_nan_inf") {
        LineChart(listOf(LineSeries("Temp", pts(0.0 to 20.0, 1.0 to Double.NaN, 2.0 to 22.0, 3.0 to Double.POSITIVE_INFINITY), s1())), xLabel = { "${it.toInt()}′" })
    }

    @Test fun tooltipRightEdge() = chartScreen("09_tooltip_right_edge", tapAt = { w, _ -> Offset(w - 3f, 60f) }) {
        LineChart(
            listOf(
                LineSeries("Fitness (CTL)", (0..90).map { ChartPoint(day0 - 90 + it, 40.0 + it * 0.3) }, s1()),
                LineSeries("Fatigue (ATL)", (0..90).map { ChartPoint(day0 - 90 + it, 50.0 + 20 * sin(it / 5.0)) }, s2()),
                LineSeries("Form (TSB)", (0..90).map { ChartPoint(day0 - 90 + it, -10.0 + 20 * sin(it / 7.0)) }, s3(), LineStyle.Dashed),
            ),
            xLabel = dateLabel, tooltipX = { Fmt.fullDate(it.toLong()) }, referenceY = 0.0, height = 200.dp,
        )
    }

    @Test fun tooltipLeftEdge() = chartScreen("10_tooltip_left_edge", tapAt = { _, _ -> Offset(2f, 60f) }) {
        LineChart(
            listOf(LineSeries("Fitness (CTL) with an unusually long series name", (0..30).map { ChartPoint(day0 - 30 + it, 1234567.0 + it) }, s1())),
            xLabel = dateLabel, tooltipX = { Fmt.fullDate(it.toLong()) }, tooltipY = { "%.1f TSS/day".format(it) },
        )
    }

    @Test fun stackedTinyWeek() = chartScreen("11_stacked_tiny_week") {
        StackedBarChart(
            listOf(StackedBar(Fmt.day(day0.toLong() - 6), listOf(0.0, 0.03, 0.05, 0.0, 0.0, 0.0, 0.0))),
            ThresholdMetrics.POWER_ZONE_NAMES.map { it.substringBefore(" ") }, LocalChartColors.current.sequential,
            labelEvery = 1, valueFormat = { "%.1f h".format(it) },
        )
    }

    @Test fun stackedAllZero() = chartScreen("12_stacked_all_zero") {
        StackedBarChart(
            (0 until 12).map { StackedBar(Fmt.day(day0.toLong() - 7L * (12 - it)), List(7) { 0.0 }) },
            ThresholdMetrics.POWER_ZONE_NAMES.map { it.substringBefore(" ") }, LocalChartColors.current.sequential,
            labelEvery = 2, valueFormat = { "%.1f h".format(it) },
        )
    }

    @Test fun stackedTooltipLastBar() = chartScreen("13_stacked_tooltip_last_bar", tapAt = { w, _ -> Offset(w - 4f, 100f) }) {
        StackedBarChart(
            (0 until 52).map { i -> StackedBar(Fmt.day(day0.toLong() - 7L * (52 - i)), List(7) { z -> 0.2 + ((i * 7 + z) % 5) * 0.3 }) },
            ThresholdMetrics.POWER_ZONE_NAMES.map { it.substringBefore(" ") }, LocalChartColors.current.sequential,
            labelEvery = 10, valueFormat = { "%.1f h".format(it) },
        )
    }

    @Test fun diverging() = chartScreen("14_diverging_extremes") {
        DivergingBars(
            listOf(
                "Hours in zone 2 (endurance) per week, averaged over the block" to 0.93,
                "VO2" to -1.0,
                "Huge" to 2345.6,
                "Tiny negative" to -0.0004,
                "NaN" to Double.NaN,
            ),
            1.0, { Fmt.pct(it) },
        )
    }

    @Config(qualifiers = "+night")
    @Test fun darkTooltip() = tooltipRightEdge()

    @Config(qualifiers = "+night")
    @Test fun darkStacked() = stackedTooltipLastBar()

    /** Lists the tick labels the real screens would draw for each dataset and flags repeated identical labels. */
    @Test fun axisLabelAudit() {
        val problems = ArrayList<String>()
        fun check(where: String, labels: List<String>) {
            val d = Shots.dupes(labels)
            if (d.isNotEmpty()) problems += "[axis] $where: repeated tick labels $d in $labels"
        }
        val today = LocalDate.now().toEpochDay()
        for (name in Datasets.names) {
            val ds = Datasets.get(name)
            val r = ds.report
            val from = today - 365
            val pmc = r.pmc.filter { it.epochDay >= from }
            check("$name Trends PMC x (1Y)", Shots.xTickLabels(pmc.map { it.epochDay.toDouble() }, dateLabel, dateAxis = true))
            check("$name Trends PMC x (All)", Shots.xTickLabels(r.pmc.map { it.epochDay.toDouble() }, dateLabel, dateAxis = true))
            val cp = r.cpHistory.filter { it.epochDay >= from }
            check("$name Trends eFTP x", Shots.xTickLabels(cp.map { it.epochDay.toDouble() }, dateLabel, dateAxis = true))
            check("$name Trends eFTP y", Shots.yTickLabels(cp.map { it.eftp }, null))
            val vo2 = (r.vo2MaxEstimate + r.deviceVo2Max).filter { it.epochDay >= from }
            check("$name Trends VO2 y", Shots.yTickLabels(vo2.map { it.value }, { "%.0f".format(it) }))
            check("$name Trends VO2 x", Shots.xTickLabels(vo2.map { it.epochDay.toDouble() }, dateLabel, dateAxis = true))
            val ef = (r.efficiency + r.efficiencyRolling).filter { it.epochDay >= from }
            check("$name Trends EF y", Shots.yTickLabels(ef.map { it.value }, { "%.2f".format(it) }, minSpan = 0.2))
            check("$name Trends EF x", Shots.xTickLabels(ef.map { it.epochDay.toDouble() }, dateLabel, dateAxis = true))
            val hr = r.hrAtReferencePower.filter { it.epochDay >= from }
            check("$name Trends HR@ref y", Shots.yTickLabels(hr.map { it.value }, null, minSpan = 10.0))
            val weeks = r.weekly.filter { it.weekStartEpochDay >= from }.takeLast(52)
            check("$name Trends weekly hours y", Shots.stackedTickLabels(weeks.map { it.powerZoneHours.sum() }) { "%.1f h".format(it) })
            val hasPower = r.rides.any { it.normalizedPower != null } // power cards are hidden otherwise
            if (hasPower && weeks.isNotEmpty() && weeks.all { it.powerZoneHours.sum() == 0.0 })
                problems += "[chart] $name Trends 'Weekly hours by power zone': every bar is 0 h (no power data) - chart is an empty grid with no explanation"
            val drift = r.fatigue.driftTrend
            if (drift.size >= 3) check("$name Insights drift x", Shots.xTickLabels(drift.map { it.epochDay.toDouble() }, dateLabel, dateAxis = true))
            val s = ds.summaries[ds.detailId]!!
            val fade = s.fatigueSegments.mapNotNull { it.wattsPerBeat }
            if (s.fatigueSegments.size >= 2) check("$name RideDetail fade y", Shots.yTickLabels(fade, { "%.2f".format(it) }))
            if (hasPower && r.powerCurveAllTime.isEmpty() && r.powerCurveRecent.isEmpty())
                problems += "[chart] $name Trends 'Power curve': no power data - shows 'Not enough data yet' (misleading for HR-only riders)"
        }
        problems.forEach(Shots::finding)
        assertTrue(problems.joinToString("\n"), problems.none { it.startsWith("[axis]") })
    }
}

private fun Double.pow(e: Double) = Math.pow(this, e)
