package dev.cyclelab.core.scale

import dev.cyclelab.core.metrics.RideAnalyzer
import dev.cyclelab.core.model.DeviceReportedProfile
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideStreams
import dev.cyclelab.core.model.RideSummary
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * A realistic multi-year rider for scale tests. Builds 1 Hz streams in memory (fast) and summarizes them with the
 * real [RideAnalyzer]. Known physiology:
 *
 *   HR = hrBase + 0.36 * P_smoothed(60 s) + drift * hours + heatBpmPerDegC * (T - 15) + indoorHrOffset + noise
 *
 * Power reported by the power meter is true power * [Config.powerMeterScale] (on and after the given day).
 */
object ScaleRider {
    data class Config(
        val years: Double = 5.0,
        val start: LocalDate = LocalDate.of(2021, 1, 4), // Monday
        val zone: ZoneId = ZoneId.of("Europe/London"),
        val ridesPerWeek: Int = 6,
        val heatBpmPerDegC: Double = 0.5,
        /** Extra HR on the trainer (no airflow) - typical 5-10 bpm. */
        val indoorHrOffset: Double = 0.0,
        /** Indoor rides record temperature (a head unit near the body) - Zwift-only setups record none. */
        val indoorRecordsTemp: Boolean = true,
        /** Winter weekday rides go indoors (Nov-Feb). */
        val winterIndoor: Boolean = true,
        /** Power meter multiplier applied from [powerMeterChangeDay] on. */
        val powerMeterScale: Double = 1.0,
        val powerMeterChangeDay: LocalDate? = null,
        /** When true, true FTP stays constant (no fitness change at all). */
        val constantFitness: Boolean = false,
        val seed: Int = 42,
    )

    data class Plan(val day: LocalDate, val hour: Int, val minute: Int, val kind: String, val segs: List<Pair<Int, Double>>, val indoor: Boolean, val outdoorTemp: Double, val ftp: Double)

    private val cache = ConcurrentHashMap<Config, List<RideSummary>>()

    /** Summaries for the config (cached for the JVM: generating 1,500 multi-hour rides takes a while). */
    fun summaries(cfg: Config = Config()): List<RideSummary> = cache.getOrPut(cfg) {
        plans(cfg).parallelStream().map { RideAnalyzer.summarize(ride(it, cfg)) }.toList()
    }

    fun plans(cfg: Config): List<Plan> {
        val rnd = Random(cfg.seed)
        val out = ArrayList<Plan>()
        val weeks = (cfg.years * 52.18).roundToInt()
        var ftp = 240.0
        for (w in 0 until weeks) {
            val monday = cfg.start.plusWeeks(w.toLong())
            val doy = monday.dayOfYear
            val season = sin(2 * PI * (doy - 110) / 365.0) // -1 late Jan .. +1 late July
            val phase = (w / 4) % 4 // 0 base, 1 threshold, 2 vo2, 3 race/maintain
            val recovery = w % 4 == 3
            // two-week break each autumn
            val breakWeek = monday.monthValue == 10 && monday.dayOfMonth <= 14
            if (breakWeek) { if (!cfg.constantFitness) ftp *= 0.985; continue }
            val dows = when (cfg.ridesPerWeek) {
                in 0..3 -> listOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY, DayOfWeek.SATURDAY).take(cfg.ridesPerWeek)
                4 -> listOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
                5 -> listOf(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
                else -> listOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
            }
            for (dow in dows) {
                if (recovery && dow in setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY)) continue
                if (rnd.nextDouble() < 0.08) continue // missed sessions
                val day = monday.plusDays((dow.value - 1).toLong())
                val weekend = dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY
                val outdoorTemp = 12.0 + 9.0 * season + rnd.nextDouble(-4.0, 4.0)
                val winter = day.monthValue in listOf(11, 12, 1, 2)
                val indoor = cfg.winterIndoor && winter && !weekend
                val f = ftp
                val (kind, segs) = when {
                    recovery -> "recovery" to listOf((3000 + rnd.nextInt(1200)) to 0.52)
                    dow == DayOfWeek.SUNDAY && !winter -> "long" to List(36 + rnd.nextInt(30)) { 300 to listOf(0.62, 0.70, 0.66, 0.74, 0.60, 0.68)[it % 6] }
                    dow == DayOfWeek.SUNDAY -> "endurance" to List(24 + rnd.nextInt(12)) { 300 to listOf(0.62, 0.70, 0.66, 0.72)[it % 4] }
                    dow == DayOfWeek.SATURDAY && w % 4 == 0 -> "test" to testSegs()
                    dow == DayOfWeek.SATURDAY && !winter -> "group" to groupSegs(rnd)
                    !weekend && phase == 1 && dow in setOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY) ->
                        "threshold" to (listOf(900 to 0.6) + List(3) { listOf(720 to 0.99, 300 to 0.55) }.flatten() + listOf(900 to 0.58))
                    !weekend && phase == 2 && dow in setOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY) ->
                        "vo2" to (listOf(900 to 0.6) + List(5) { listOf(240 to 1.15, 240 to 0.5) }.flatten() + listOf(1200 to 0.6))
                    dow == DayOfWeek.MONDAY -> "recovery" to listOf((3600 + rnd.nextInt(600)) to 0.5)
                    else -> "endurance" to List(14 + rnd.nextInt(16)) { 300 to listOf(0.62, 0.68, 0.72, 0.66)[it % 4] }
                }
                val hour = if (weekend) 8 else 18
                out += Plan(day, hour, if (weekend) 30 else 0, kind, segs, indoor, outdoorTemp, f)
            }
            if (!cfg.constantFitness) {
                ftp *= when {
                    recovery -> 1.0
                    phase == 1 -> 1.008
                    phase == 2 -> 1.010
                    else -> 0.997
                }
                ftp = ftp.coerceIn(200.0, 330.0)
            }
        }
        return out
    }

    private fun testSegs(): List<Pair<Int, Double>> =
        listOf(1200 to 0.6, 300 to 1.30, 900 to 0.5, 1200 to 1.05, 900 to 0.55, 180 to 1.45, 1200 to 0.6)

    private fun groupSegs(rnd: Random): List<Pair<Int, Double>> = buildList {
        add(900 to 0.6)
        repeat(25 + rnd.nextInt(20)) {
            add((20 + rnd.nextInt(60)) to (1.2 + rnd.nextDouble(0.5)))
            add((90 + rnd.nextInt(200)) to (0.55 + rnd.nextDouble(0.3)))
        }
        add(300 to 1.1)
        add(1200 to 0.55)
    }

    fun ride(p: Plan, cfg: Config): Ride {
        val rnd = Random(p.day.toEpochDay().toInt() * 31 + cfg.seed)
        val n = p.segs.sumOf { it.first }
        val truePower = IntArray(n)
        var i = 0
        for ((dur, frac) in p.segs) repeat(dur) {
            val coast = !p.indoor && rnd.nextDouble() < 0.04
            truePower[i++] = if (coast) 0 else max(0, (p.ftp * frac + rnd.nextDouble(-15.0, 15.0)).roundToInt())
        }
        val scale = if (cfg.powerMeterChangeDay != null && !p.day.isBefore(cfg.powerMeterChangeDay)) cfg.powerMeterScale else 1.0
        val reported = IntArray(n) { (truePower[it] * scale).roundToInt() }
        val temp = FloatArray(n) { idx ->
            val h = idx / 3600.0
            (if (p.indoor) 20.0 + 1.5 * h else p.outdoorTemp + 2.0 * h).toFloat()
        }
        val hrBase = 62.0 - (p.ftp - 240.0) * 0.06
        val k = 1 - exp(-1 / 60.0)
        var ew = truePower[0].toDouble()
        val hr = IntArray(n) { idx ->
            ew += (truePower[idx] - ew) * k
            val h = hrBase + 0.36 * ew + 3.5 * idx / 3600.0 + cfg.heatBpmPerDegC * (temp[idx] - 15.0) +
                (if (p.indoor) cfg.indoorHrOffset else 0.0) + rnd.nextDouble(-1.5, 1.5)
            h.roundToInt().coerceIn(45, 200)
        }
        val cad = IntArray(n) { if (truePower[it] > 0) 85 + rnd.nextInt(10) else 0 }
        val start: Instant = p.day.atTime(p.hour, p.minute).atZone(cfg.zone).toInstant()
        val recordTemp = !p.indoor || cfg.indoorRecordsTemp
        return Ride(
            id = "ride-${start.epochSecond}",
            startTime = start,
            sport = "CYCLING",
            subSport = if (p.indoor) "VIRTUAL_ACTIVITY" else "ROAD",
            indoor = p.indoor,
            streams = RideStreams(IntArray(n) { it }, reported, hr, cad, FloatArray(n) { if (p.indoor) 0f else 8f },
                FloatArray(n) { 100f }, if (recordTemp) temp else null),
            totalDistanceM = n * if (p.indoor) 9.0 else 8.0,
            totalAscentM = if (p.indoor) 0.0 else n / 10.0,
            totalElapsedSec = n - 1,
            device = DeviceReportedProfile(weightKg = 72.0),
        )
    }
}
