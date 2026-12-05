package dev.cyclelab.cli

import kotlinx.serialization.builtins.ListSerializer
import dev.cyclelab.core.wellness.WellnessDay
import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
import dev.cyclelab.core.coach.EventPriority
import dev.cyclelab.core.coach.GoalFocus
import dev.cyclelab.core.coach.TargetEvent
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.report.TextReport
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

private const val USAGE = """
Usage: cyclelab <path>... [options]
       cyclelab generate-sample <dir> [weeks]   (write a synthetic season of FIT files to try it out)
       cyclelab sync <dir> --icu-key <key> [--icu-athlete 0] [--history-from 2020-01-01]
                [--icu-url https://intervals.icu] [--max-downloads N]
                (download rides from intervals.icu into <dir>; re-run to fetch only new ones)

  <path>              FIT files, folders, or zips (e.g. your unzipped Garmin Connect data export)

Options:
  --weight <kg>       Body weight (for W/kg and VO2max estimate)
  --ftp <W>           Fix FTP instead of estimating it from your power curve (every ride,
                      or only from --ftp-from)
  --ftp-from <date>   First day (YYYY-MM-DD) --ftp applies to; older rides use the estimate
  --maxhr <bpm>       Max heart rate (default: estimated)
  --lthr <bpm>        Threshold heart rate (default: estimated)
  --tz <zone>         Time zone for day boundaries, e.g. Europe/London (default: system)
  --cache <file>      Store parsed ride summaries here; later runs only parse new files
  --json <file>       Also write the full analysis as JSON
  --report <file>     Also write the training response report (one self-contained HTML page)
  --tests <mode>      strict (default) or loose: loose grades the training-response model and report
                      with looser tests (bootstrap only, no placebo or multiple-testing correction),
                      for comparison only
  --exclude <ids>     Comma-separated ride ids (e.g. ride-1714550400) to leave out of the analysis
  --ignore-power <ids> Ride ids whose power data is wrong; they count from heart rate only
  --ref-power <W>     Power for the "HR at reference power" trend (default ~65% of FTP)

Coach:
  --goal <focus>      What you train for: general_fitness, gran_fondo, ultra, road_race,
                      criterium, time_trial, climbing, gravel (default general_fitness)
  --hours <h>         Hours a week you can train (default: plan around your recent riding)
  --event <spec>      Target event(s), ';'-separated: DATE,PRIORITY,FOCUS[,HOURS[,NAME]]
                      e.g. --event "2027-06-15,A,gran_fondo,6,Dragon Ride;2027-05-04,B,road_race"
"""

private val json = Json { prettyPrint = false; ignoreUnknownKeys = true; allowSpecialFloatingPointValues = true }

fun main(args: Array<String>) {
    try {
        run(args)
    } catch (e: OutOfMemoryError) {
        System.err.println("\nOut of memory - try a larger heap, e.g. JAVA_OPTS=-Xmx2g")
        exitProcess(3)
    }
}

private fun run(args: Array<String>) {
    System.setOut(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8"))
    if (args.isEmpty() || args.contains("-h") || args.contains("--help")) { println(USAGE.trimIndent()); return }
    if (args[0] == "sync") { sync(args.drop(1)); return }
    if (args[0] == "generate-sample") {
        val dir = File(args.getOrNull(1) ?: fail("generate-sample needs a directory"))
        val n = dev.cyclelab.core.sample.SampleSeason.write(dir, weeks = args.getOrNull(2)?.toInt() ?: 40)
        println("Wrote $n synthetic rides to $dir")
        return
    }
    val paths = ArrayList<File>()
    val opts = HashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a.startsWith("--")) { opts[a.removePrefix("--")] = args.getOrNull(i + 1) ?: fail("Missing value for $a"); i += 2 }
        else { paths += File(a); i++ }
    }
    if (paths.isEmpty()) fail("No input paths given")

    val settings = AthleteSettings(
        ftpOverride = opts["ftp"]?.toDouble(),
        ftpOverrideFromDay = opts["ftp-from"]?.let { java.time.LocalDate.parse(it).toEpochDay() },
        weightKg = opts["weight"]?.toDouble(),
        maxHrOverride = opts["maxhr"]?.toDouble(),
        thresholdHrOverride = opts["lthr"]?.toDouble(),
        zoneId = opts["tz"] ?: java.time.ZoneId.systemDefault().id,
        excludedRideIds = opts["exclude"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty(),
        powerIgnoredRideIds = opts["ignore-power"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty(),
        hrReferencePower = opts["ref-power"]?.toDouble(),
        goal = opts["goal"]?.let { parseFocus(it) } ?: GoalFocus.GENERAL_FITNESS,
        weeklyHoursAvailable = opts["hours"]?.toDouble(),
        events = opts["event"]?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }?.mapIndexed { i, spec -> parseEvent(i, spec) }.orEmpty(),
    )

    // Cached summaries keyed by source file name, so re-runs only parse new files.
    val cacheFile = opts["cache"]?.let(::File)
    val cache: MutableMap<String, RideSummary> = ConcurrentHashMap()
    if (cacheFile != null && cacheFile.exists()) {
        runCatching { json.decodeFromString(CacheFile.serializer(), cacheFile.readText()) }
            .onSuccess { cache.putAll(it.entries) }
            .onFailure { System.err.println("Ignoring unreadable cache: ${it.message}") }
    }

    val threads = Runtime.getRuntime().availableProcessors()
    // Daemon threads so an error on the main thread can never leave the JVM hanging.
    val pool = Executors.newFixedThreadPool(threads) { r -> Thread(r).apply { isDaemon = true } }
    // Bound files in flight: an export can be gigabytes, so never queue it all in memory.
    val inFlight = java.util.concurrent.Semaphore(threads * 2)
    val found = AtomicInteger(); val parsed = AtomicInteger(); val skipped = AtomicInteger(); val failed = AtomicInteger()
    val summaries = ConcurrentHashMap<String, RideSummary>()
    cache.forEach { (_, s) -> if (s.analysisVersion == RideAnalyzer.ANALYSIS_VERSION) summaries[s.id] = s }

    for (p in paths) {
        if (!p.exists()) fail("Not found: $p")
        FitParser.findFitPayloads(p) { name, bytes ->
            found.incrementAndGet()
            // Cached and analysed by the current version: reuse. Older analyses are redone.
            if (cache[name]?.analysisVersion == RideAnalyzer.ANALYSIS_VERSION) return@findFitPayloads
            inFlight.acquire()
            pool.submit {
                try { when (val res = FitParser.parse(bytes)) {
                    is ParseResult.Success -> {
                        val s = RideAnalyzer.summarize(res.ride)
                        // Same ride twice (re-upload, damaged copy): keep the more complete one.
                        summaries.merge(s.id, s) { a, b -> if (b.movingSec > a.movingSec) b else a }
                        cache[name] = s
                        val n = parsed.incrementAndGet()
                        if (n % 50 == 0) System.err.print("\rParsed $n rides…")
                    }
                    is ParseResult.Skipped -> { skipped.incrementAndGet(); cache.remove(name) }
                    is ParseResult.Failed -> { failed.incrementAndGet(); cache.remove(name); System.err.println("\n$name: ${res.reason}") }
                } } finally { inFlight.release() }
            }
        }
    }
    pool.shutdown(); pool.awaitTermination(1, TimeUnit.DAYS)
    System.err.println("\rFound ${found.get()} FIT files: ${parsed.get()} new rides parsed, ${skipped.get()} non-cycling skipped, ${failed.get()} failed, ${summaries.size} rides total.")

    cacheFile?.writeText(json.encodeToString(CacheFile.serializer(), CacheFile(cache.toMap())))

    // Wellness saved by `cyclelab sync` (HRV, resting HR, sleep) is used when it's there.
    val wellness = paths.filter { it.isDirectory }.map { File(it, WELLNESS_FILE) }.filter { it.exists() }.flatMap { f ->
        runCatching { json.decodeFromString(ListSerializer(WellnessDay.serializer()), f.readText()) }
            .getOrElse { System.err.println("Ignoring unreadable ${f.path}: ${it.message}"); emptyList() }
    }
    val strictTests = when (opts["tests"] ?: "strict") { "strict" -> true; "loose" -> false; else -> fail("--tests must be strict or loose") }
    val report = FitnessAnalyzer.analyze(summaries.values.toList(), settings, wellness = wellness, strictTests = strictTests)
    println(TextReport.render(report))
    opts["json"]?.let { File(it).writeText(json.encodeToString(dev.cyclelab.core.fitness.FitnessReport.serializer(), report)); System.err.println("Wrote $it") }
    opts["report"]?.let { out ->
        val rr = dev.cyclelab.core.report.ResponseReportBuilder.build(report) ?: fail("No rides to report on")
        File(out).writeText(dev.cyclelab.core.report.ResponseReportHtml.render(rr, java.time.LocalDate.now().toEpochDay()))
        System.err.println("Wrote $out")
    }
}

private const val WELLNESS_FILE = "wellness.json"

@kotlinx.serialization.Serializable
private data class CacheFile(val entries: Map<String, RideSummary>)

private fun parseFocus(s: String): GoalFocus =
    GoalFocus.entries.firstOrNull { it.name.equals(s.trim().replace('-', '_'), ignoreCase = true) }
        ?: fail("Unknown goal '$s' (one of ${GoalFocus.entries.joinToString { it.name.lowercase() }})")

/** DATE,PRIORITY,FOCUS[,HOURS[,NAME]] - the name may contain commas. */
private fun parseEvent(index: Int, spec: String): TargetEvent {
    val p = spec.split(',', limit = 5).map { it.trim() }
    if (p.size < 3) fail("Event '$spec' needs at least DATE,PRIORITY,FOCUS")
    val date = runCatching { java.time.LocalDate.parse(p[0]) }.getOrNull() ?: fail("Bad event date '${p[0]}' (use YYYY-MM-DD)")
    val priority = EventPriority.entries.firstOrNull { it.name.equals(p[1], ignoreCase = true) } ?: fail("Event priority must be A, B or C, not '${p[1]}'")
    return TargetEvent(
        id = "cli-$index", name = p.getOrNull(4) ?: "Event ${index + 1}", epochDay = date.toEpochDay(),
        priority = priority, focus = parseFocus(p[2]), durationHours = p.getOrNull(3)?.takeIf { it.isNotEmpty() }?.toDoubleOrNull(),
    )
}

private fun fail(msg: String): Nothing { System.err.println(msg); System.err.println(USAGE.trimIndent()); exitProcess(1) }

@kotlinx.serialization.Serializable
private data class CliSyncFile(val state: dev.cyclelab.core.sync.SyncState = dev.cyclelab.core.sync.SyncState(), val rideIds: Set<String> = emptySet())

/** Downloads rides into a folder; state lives in <dir>/.cyclelab-sync.json so re-runs are incremental. */
private fun sync(args: List<String>) {
    val dir = File(args.firstOrNull()?.takeIf { !it.startsWith("--") } ?: fail("sync needs a target directory"))
    val opts = args.drop(1).chunked(2).associate { it[0].removePrefix("--") to (it.getOrNull(1) ?: fail("Missing value for ${it[0]}")) }
    val key = opts["icu-key"] ?: System.getenv("INTERVALS_API_KEY") ?: fail("--icu-key (or INTERVALS_API_KEY) is required")
    dir.mkdirs()
    val stateFile = File(dir, ".cyclelab-sync.json")
    var saved = if (!stateFile.exists()) CliSyncFile() else runCatching { json.decodeFromString(CliSyncFile.serializer(), stateFile.readText()) }
        .getOrElse { System.err.println("Sync state unreadable (${it.message}); starting over (existing files are overwritten, not duplicated)"); CliSyncFile() }
    val rideIds = saved.rideIds.toMutableSet()

    val client = dev.cyclelab.core.sync.IntervalsIcuClient(opts["icu-athlete"] ?: "0", key, opts["icu-url"] ?: "https://intervals.icu")
    val engine = dev.cyclelab.core.sync.SyncEngine(
        source = client,
        import = { id, bytes ->
            when (val r = FitParser.parse(bytes)) {
                is ParseResult.Success -> if (!rideIds.add(r.ride.id)) dev.cyclelab.core.sync.ImportOutcome.DUPLICATE else {
                    val gz = bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
                    File(dir, "icu_$id.fit" + if (gz) ".gz" else "").writeBytes(bytes)
                    dev.cyclelab.core.sync.ImportOutcome.ADDED
                }
                is ParseResult.Skipped -> dev.cyclelab.core.sync.ImportOutcome.NOT_CYCLING
                is ParseResult.Failed -> dev.cyclelab.core.sync.ImportOutcome.UNREADABLE
            }
        },
        onProgress = { System.err.print("\r\u001b[2K$it") },
        onCheckpoint = { st ->
            saved = CliSyncFile(st, rideIds.toSet())
            // write-then-rename so an interrupted run never leaves a half-written state file
            val tmp = File(dir, ".cyclelab-sync.json.tmp")
            tmp.writeText(json.encodeToString(CliSyncFile.serializer(), saved))
            java.nio.file.Files.move(tmp.toPath(), stateFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        },
    )
    val report = engine.run(saved.state, dev.cyclelab.core.sync.SyncOptions(
        historyFrom = java.time.LocalDate.parse(opts["history-from"] ?: java.time.LocalDate.now().minusYears(5).toString()),
        maxDownloads = opts["max-downloads"]?.toInt() ?: Int.MAX_VALUE,
    ))
    System.err.println()
    println("Sync: ${report.describe()}. Listed ${report.listed}, downloaded ${report.downloaded}.")
    // Wellness (optional): merged into <dir>/wellness.json, which the analysis picks up.
    val wellnessFile = File(dir, WELLNESS_FILE)
    val storedWellness = if (wellnessFile.exists()) runCatching { json.decodeFromString(ListSerializer(WellnessDay.serializer()), wellnessFile.readText()) }.getOrDefault(emptyList()) else emptyList()
    val today = java.time.LocalDate.now().toEpochDay()
    val historyFrom = java.time.LocalDate.parse(opts["history-from"] ?: java.time.LocalDate.now().minusYears(5).toString()).toEpochDay()
    val w = dev.cyclelab.core.sync.WellnessSync.run(client, storedWellness, report.state, today, historyFrom)
    if (w.state.wellnessError == null) {
        wellnessFile.writeText(json.encodeToString(ListSerializer(WellnessDay.serializer()), w.days))
        println("Wellness: ${w.days.size} days stored")
    } else println("Wellness not downloaded: ${w.state.wellnessError}")
    saved = CliSyncFile(w.state, rideIds.toSet())
    stateFile.writeText(json.encodeToString(CliSyncFile.serializer(), saved))
    report.state.lastError?.let { println("Error: $it") }
    report.state.backfilledToDay?.let { println("History downloaded back to ${java.time.LocalDate.ofEpochDay(it)}") }
    if (report.state.lastError != null) exitProcess(2)
}
