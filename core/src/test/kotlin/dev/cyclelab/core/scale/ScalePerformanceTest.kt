package dev.cyclelab.core.scale

import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.report.TextReport
import kotlinx.serialization.json.Json
import java.lang.management.ManagementFactory
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Scale: FitnessAnalyzer.analyze runs on a phone on every settings change, so it must stay well under ~2 s on a dev
 * machine for a 5-year history, and must not grow quadratically with history length.
 */
class ScalePerformanceTest {
    private val settings = AthleteSettings(zoneId = "Europe/London", weightKg = 72.0)
    private val cfg = ScaleRider.Config(years = 8.0)

    private fun allocatedBytes(block: () -> Unit): Long {
        val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        val a = mx.getThreadAllocatedBytes(id)
        block()
        return mx.getThreadAllocatedBytes(id) - a
    }

    /** Fastest of [reps] runs: background load only ever adds time, so the minimum is the steadiest estimate. */
    private fun timeMs(reps: Int = 5, block: () -> Unit): Long {
        val times = (0 until reps).map { val t = System.nanoTime(); block(); (System.nanoTime() - t) / 1_000_000 }
        return times.min()
    }

    private fun today(rs: List<RideSummary>) = LocalDate.ofEpochDay(rs.maxOf { it.startEpochSec } / 86400 + 1)

    data class Point(val rides: Int, val years: Double, val ms: Long, val allocMb: Long)

    fun measure(): List<Point> {
        val all = ScaleRider.summaries(cfg).sortedBy { it.startEpochSec }
        println("generated ${all.size} rides over ${(all.last().startEpochSec - all.first().startEpochSec) / 86400 / 365.25} years")
        // warm-up (JIT), on the full history so every code path is compiled before timing
        repeat(2) { FitnessAnalyzer.analyze(all, settings, today(all)) }
        return listOf(250, 500, 1000, 1500, 2000).filter { it <= all.size }.map { n ->
            val rs = all.take(n)
            val t = today(rs)
            val ms = timeMs { FitnessAnalyzer.analyze(rs, settings, t) }
            val alloc = allocatedBytes { FitnessAnalyzer.analyze(rs, settings, t) }
            val years = (rs.last().startEpochSec - rs.first().startEpochSec) / 86400 / 365.25
            Point(n, years, ms, alloc / 1_000_000).also { println("analyze: $it") }
        }
    }

    /**
     * BUG candidate: analyze must stay below 2 s for ~1,500 rides (5 years) and scale roughly linearly with history.
     */
    @Test fun analyzeFiveYearsUnderTwoSecondsAndNotQuadratic() {
        val pts = measure()
        val p1500 = pts.first { it.rides == 1500 }
        val p500 = pts.first { it.rides == 500 }
        val p2000 = pts.firstOrNull { it.rides == 2000 }
        val growth = p1500.ms.toDouble() / p500.ms.coerceAtLeast(1)
        val detail = pts.joinToString("; ") { "${it.rides} rides (${"%.1f".format(it.years)} y): ${it.ms} ms, ${it.allocMb} MB allocated" } +
            "; 1500/500 time ratio = ${"%.1f".format(growth)} (linear = 3, quadratic = 9)"
        println(detail)
        assertTrue(p1500.ms < 2000, "analyze on 1,500 rides took ${p1500.ms} ms: $detail")
        assertTrue(growth < 5.0, "analyze grows super-linearly with history: $detail")
        if (p2000 != null) assertTrue(p2000.ms < 3000, detail)
    }

    @Test fun summarizeEightHourRide() {
        val plan = ScaleRider.Plan(LocalDate.of(2025, 7, 5), 6, 0, "long", List(96) { 300 to listOf(0.62, 0.70, 0.66, 0.74)[it % 4] }, false, 20.0, 260.0)
        val ride = ScaleRider.ride(plan, ScaleRider.Config())
        RideAnalyzer.summarize(ride) // warm-up
        val ms = timeMs(5) { RideAnalyzer.summarize(ride) }
        val alloc = allocatedBytes { RideAnalyzer.summarize(ride) }
        println("summarize 8 h ride (${ride.streams.size} samples): $ms ms, ${alloc / 1_000_000} MB allocated")
        assertTrue(ms < 500, "summarize of an 8 h ride took $ms ms")
    }

    @Test fun reportJsonAndTextSize() {
        val all = ScaleRider.summaries(ScaleRider.Config(years = 5.0)).sortedBy { it.startEpochSec }
        val r: FitnessReport = FitnessAnalyzer.analyze(all, settings, today(all))
        val json = Json { allowSpecialFloatingPointValues = true }
        val js = json.encodeToString(FitnessReport.serializer(), r)
        val summariesJs = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(RideSummary.serializer()), all)
        val txt = TextReport.render(r)
        val sizes = "rides=${all.size}; report JSON=${js.length / 1024} KB (rides=${r.rides.size}, pmc=${r.pmc.size}, cpHistory=${r.cpHistory.size}, " +
            "efRolling=${r.efficiencyRolling.size}, vo2=${r.vo2MaxEstimate.size}); summaries cache JSON=${summariesJs.length / 1024} KB; text report=${txt.length / 1024} KB, ${txt.lines().size} lines"
        println(sizes)
        assertTrue(js.length < 5_000_000, sizes)
    }

    /** Heap retained by ~1,500 decoded RideSummary objects (what the app keeps in memory). */
    @Test fun retainedHeapOfSummaries() {
        val all = ScaleRider.summaries(cfg).take(1500)
        val json = Json { allowSpecialFloatingPointValues = true }
        val text = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(RideSummary.serializer()), all)
        fun used(): Long { repeat(3) { System.gc(); Thread.sleep(50) }; val rt = Runtime.getRuntime(); return rt.totalMemory() - rt.freeMemory() }
        val before = used()
        val decoded = json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(RideSummary.serializer()), text)
        val after = used()
        val mb = (after - before) / 1_000_000.0
        println("retained heap for ${decoded.size} summaries ≈ ${"%.1f".format(mb)} MB (JSON ${text.length / 1024} KB)")
        assertTrue(mb < 150, "summaries retain $mb MB")
    }
}
