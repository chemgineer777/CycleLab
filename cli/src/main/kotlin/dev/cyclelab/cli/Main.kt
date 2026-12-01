package dev.cyclelab.cli

import dev.cyclelab.core.fit.FitParser
import dev.cyclelab.core.fit.ParseResult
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

  <path>              FIT files, folders, or zips (e.g. your unzipped Garmin Connect data export)

Options:
  --weight <kg>       Body weight (for W/kg and VO2max estimate)
  --ftp <W>           Fix FTP instead of estimating it from your power curve
  --maxhr <bpm>       Max heart rate (default: estimated)
  --lthr <bpm>        Threshold heart rate (default: estimated)
  --tz <zone>         Time zone for day boundaries, e.g. Europe/London (default: system)
  --cache <file>      Store parsed ride summaries here; later runs only parse new files
  --json <file>       Also write the full analysis as JSON
"""

private val json = Json { prettyPrint = false; ignoreUnknownKeys = true; allowSpecialFloatingPointValues = true }

fun main(args: Array<String>) {
    System.setOut(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8"))
    if (args.isEmpty() || args.contains("-h") || args.contains("--help")) { println(USAGE.trimIndent()); return }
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
        weightKg = opts["weight"]?.toDouble(),
        maxHrOverride = opts["maxhr"]?.toDouble(),
        thresholdHrOverride = opts["lthr"]?.toDouble(),
        zoneId = opts["tz"] ?: java.time.ZoneId.systemDefault().id,
    )

    // Cached summaries keyed by source file name, so re-runs only parse new files.
    val cacheFile = opts["cache"]?.let(::File)
    val cache: MutableMap<String, RideSummary> = ConcurrentHashMap()
    if (cacheFile != null && cacheFile.exists()) {
        runCatching { json.decodeFromString(CacheFile.serializer(), cacheFile.readText()) }
            .onSuccess { cache.putAll(it.entries) }
            .onFailure { System.err.println("Ignoring unreadable cache: ${it.message}") }
    }

    val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())
    val found = AtomicInteger(); val parsed = AtomicInteger(); val skipped = AtomicInteger(); val failed = AtomicInteger()
    val summaries = ConcurrentHashMap<String, RideSummary>()
    cache.forEach { (_, s) -> summaries[s.id] = s }

    for (p in paths) {
        if (!p.exists()) fail("Not found: $p")
        FitParser.findFitPayloads(p) { name, bytes ->
            found.incrementAndGet()
            if (cache.containsKey(name)) return@findFitPayloads
            pool.submit {
                when (val res = FitParser.parse(bytes)) {
                    is ParseResult.Success -> {
                        val s = RideAnalyzer.summarize(res.ride)
                        summaries[s.id] = s; cache[name] = s
                        val n = parsed.incrementAndGet()
                        if (n % 50 == 0) System.err.print("\rParsed $n rides…")
                    }
                    is ParseResult.Skipped -> skipped.incrementAndGet()
                    is ParseResult.Failed -> { failed.incrementAndGet(); System.err.println("\n$name: ${res.reason}") }
                }
            }
        }
    }
    pool.shutdown(); pool.awaitTermination(1, TimeUnit.DAYS)
    System.err.println("\rFound ${found.get()} FIT files: ${parsed.get()} new rides parsed, ${skipped.get()} non-cycling skipped, ${failed.get()} failed, ${summaries.size} rides total.")

    cacheFile?.writeText(json.encodeToString(CacheFile.serializer(), CacheFile(cache.toMap())))

    val report = FitnessAnalyzer.analyze(summaries.values.toList(), settings)
    println(TextReport.render(report))
    opts["json"]?.let { File(it).writeText(json.encodeToString(dev.cyclelab.core.fitness.FitnessReport.serializer(), report)); System.err.println("Wrote $it") }
}

@kotlinx.serialization.Serializable
private data class CacheFile(val entries: Map<String, RideSummary>)

private fun fail(msg: String): Nothing { System.err.println(msg); System.err.println(USAGE.trimIndent()); exitProcess(1) }
