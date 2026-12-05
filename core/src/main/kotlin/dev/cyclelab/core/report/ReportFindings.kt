package dev.cyclelab.core.report

import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.fitness.RideRow
import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.response.Outcome
import dev.cyclelab.core.response.TypeResponse
import dev.cyclelab.core.response.ZoneDose
import dev.cyclelab.core.util.Num
import kotlin.math.abs

/** Charts' data for the report: training per 4-week block and each fitness measure over time. */
object ReportTrends {
    private const val BLOCK_DAYS = 28
    private const val ROLL_DAYS = 28
    private const val MIN_POINTS = 10

    fun zoneBlocks(rides: List<RideRow>): List<ZoneBlock> {
        if (rides.isEmpty()) return emptyList()
        val first = rides.minOf { it.epochDay }
        // Coggan zones 1..7 into the model's five: Z1-2, Z3, Z4, Z5, Z6-7.
        val group = intArrayOf(0, 0, 1, 2, 3, 4, 4)
        return rides.groupBy { (it.epochDay - first) / BLOCK_DAYS }.toSortedMap().map { (k, rs) ->
            val h = DoubleArray(ZoneBlock.ZONES.size)
            var none = 0.0
            for (r in rs) {
                if (r.normalizedPower == null || r.powerIgnored || r.powerZoneSec.isEmpty()) { none += r.movingMin / 60; continue }
                r.powerZoneSec.forEachIndexed { z, sec -> h[group[z.coerceAtMost(6)]] += sec / 3600.0 }
            }
            ZoneBlock(first + k * BLOCK_DAYS, h.toList(), none)
        }
    }

    /** Readable name for a setup id: the power meter's name, or the kind of ride. */
    fun setupName(r: FitnessReport, id: String): String = when {
        id == "unknown meter" -> "unnamed power meter"
        id == "GENERIC" -> "general cycling"
        id == "MOUNTAIN" -> "mountain bike"
        id == "GRAVEL_CYCLING" -> "gravel"
        else -> r.powerMeters?.meters?.firstOrNull { it.id == id }?.name
            ?: if (':' in id) id.substringBefore(':') else id.lowercase().replace('_', ' ') + " rides"
    }

    fun trends(r: FitnessReport): List<MeasureTrend> {
        val offsets = r.trainingResponse?.setupOffsets.orEmpty().associate { (it.outcome to it.setup) to it.offset }
        val out = ArrayList<MeasureTrend>()
        fun add(o: Outcome, title: String, unit: String) {
            val pts = r.measureTrends.filter { it.outcome == o }
            if (pts.size < MIN_POINTS) return
            val modelOffsets = offsets.filterKeys { it.first == o }.mapKeys { it.key.second }
            val bySetup = pts.groupBy { it.setup ?: "?" }
            val main = bySetup.maxByOrNull { it.value.size }!!.key
            // Measures the model uses carry its fitted offsets; for others (speed per heartbeat) a setup
            // with enough rides is moved by the difference in medians, and rare setups are left out.
            val off: Map<String, Double> = if (modelOffsets.isNotEmpty() || o in dev.cyclelab.core.response.ResponseModel.DEFAULT_MEASURES) modelOffsets
                else bySetup.filter { it.value.size >= MIN_POINTS }.mapValues { (_, v) -> median(v.map { it.value }) - median(bySetup.getValue(main).map { it.value }) }
            val keep = pts.filter { p -> val s = p.setup ?: "?"; s == main || s in off || o in dev.cyclelab.core.response.ResponseModel.DEFAULT_MEASURES }
            val adj = keep.map { it.epochDay to it.value - (off[it.setup ?: "?"] ?: 0.0) }.sortedBy { it.first }
            val note = when {
                off.isEmpty() || bySetup.size < 2 -> ""
                else -> "Each bike is moved onto the baseline of your ${setupName(r, main)} rides, so switching bikes doesn't show as a jump."
            }
            out += MeasureTrend(title, unit, o.higherIsBetter, adj, rolling(adj), note)
        }
        r.powerAtHrReference?.let { add(Outcome.POWER_AT_HR, "Power at ${Num.fixed(it.hr, 0)} bpm", "W") }
        r.referencePower?.let { add(Outcome.HR_AT_POWER, "Heart rate at ${Num.fixed(it, 0)} W", "bpm") }
        add(Outcome.EFFICIENCY, "Efficiency on steady rides", "W per bpm")
        add(Outcome.SPEED_PER_HR, "Speed per heartbeat, rides without power", "km/h per 100 bpm")
        val eftp = (r.cpHistory.filter { it.confident && it.eftp > 0 }.takeIf { it.size >= 2 } ?: r.cpHistory.filter { it.eftp > 0 }).map { it.epochDay to it.eftp }
        if (eftp.size >= 2) out += MeasureTrend("eFTP", "W", true, emptyList(), eftp, "From your hardest efforts, so it only moves when you go hard.")
        return out
    }

    /** Median of the previous [ROLL_DAYS] days at each day with a ride. */
    fun rolling(pts: List<Pair<Long, Double>>): List<Pair<Long, Double>> {
        val days = pts.map { it.first }.distinct()
        var lo = 0
        var hi = 0
        return days.map { d ->
            while (hi < pts.size && pts[hi].first <= d) hi++
            while (lo < hi && pts[lo].first <= d - ROLL_DAYS) lo++
            d to median(pts.subList(lo, hi).map { it.second })
        }.let { rs -> rs.filter { (d, _) -> pts.count { it.first in (d - ROLL_DAYS + 1)..d } >= 3 } }
    }

    fun median(xs: List<Double>): Double {
        val s = xs.sorted(); val n = s.size
        return if (n == 0) Double.NaN else if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
    }
}

/** The numbered, plain-language findings at the top of the report. Fixed rules, no AI. */
object ReportFindings {
    private val INTENSITY = setOf(TrainingType.TEMPO_SWEET_SPOT, TrainingType.THRESHOLD, TrainingType.VO2MAX)

    private fun names(l: List<TypeResponse>) =
        l.mapIndexed { i, t -> if (i == 0) ZoneDose.label(t.type) else ZoneDose.label(t.type).lowercase() }.joinToString(" and ")

    private fun perOutcome(t: TypeResponse, r: FitnessReport): String = buildList {
        t.perOutcome[Outcome.POWER_AT_HR]?.let { v -> r.powerAtHrReference?.let { add("${Num.signed(v, 1)} W at ${Num.fixed(it.hr, 0)} bpm") } }
        t.perOutcome[Outcome.HR_AT_POWER]?.let { v -> r.referencePower?.let { add("${Num.signed(v, 1)} bpm at ${Num.fixed(it, 0)} W") } }
        t.efficiencyPctPerHourWeek?.let { add("${Num.signed(it, 1)}% efficiency") }
    }.joinToString(", ")

    fun findings(r: FitnessReport, markers: List<MarkerSection>, trends: List<MeasureTrend>, strict: Boolean): List<Finding> {
        val m = r.trainingResponse
        val graded = ArrayList<Finding>()
        val chance = if (strict) "" else " With the looser tests this could well be chance."
        m?.responses?.filter { it.evidence.graded }?.take(3)?.forEach { t ->
            val up = t.scorePerHourWeek > 0
            val title = if (up) "${ZoneDose.label(t.type)} went with better rides" else "More ${ZoneDose.label(t.type).lowercase()} went with worse rides"
            val detail = perOutcome(t, r)
            graded += Finding(title,
                "Each extra aerobic-equivalent hour a week of ${ZoneDose.label(t.type).lowercase()}, kept up for about 6 weeks, went with " +
                    (if (detail.isNotEmpty()) "$detail on your rides" else "${if (up) "better" else "worse"} rides") +
                    " (${t.evidence.label.lowercase()}; you average ${Num.fixed(t.meanHoursPerWeek, 1)} h a week in this zone).$chance")
        }
        m?.contrasts?.filter { it.evidence.graded && it.better in INTENSITY && it.worse in INTENSITY }?.take(2)?.forEach { c ->
            graded += Finding("${ZoneDose.label(c.better)} beat ${ZoneDose.label(c.worse).lowercase()}, hour for hour",
                "For the same training load, moving time from ${ZoneDose.label(c.worse).lowercase()} to ${ZoneDose.label(c.better).lowercase()} went with better rides (${c.evidence.label.lowercase()}).$chance")
        }
        val block = ArrayList<Finding>()
        markers.filter { !it.madeByHardEfforts }.forEach { mk ->
            mk.typeEffects.filter { it.evidence.graded }.sortedWith(compareBy({ it.evidence.ordinal }, { -abs(it.perHourPct) })).take(2).forEach { t ->
                val better = t.perHourPct > 0
                block += Finding("Block check: ${t.label.lowercase()} went with ${if (better) "better" else "worse"} ${mk.name}",
                    "Each hour of ${t.label.lowercase()} in a 4-week block went with ${mk.name} about ${Num.fixed(abs(t.perHourPct), 1)}% ${if (better) "better" else "worse"} a week after the block (${t.evidence.label.lowercase()}, about ${mk.independentBlocks} independent blocks). " +
                        "This simpler method counts whole rides by session type and is less strict about chance than the ride-by-ride model, so the coach doesn't act on it.$chance")
            }
        }
        val out = ArrayList<Finding>(graded)
        if (graded.isEmpty()) {
            if (m != null && block.isNotEmpty()) {
                out += Finding("No kind of training clearly stands out in the ride-by-ride model",
                    "Across ${m.rides} rides, no zone's effect is bigger than what chance alone produces when your form drifts (checked by sliding your training calendar against your rides)." +
                        (m.validation?.let { v -> " Knowing your training mix did predict unseen 4-week periods ${Num.signed(v.skill * 100, 1)}% better than ignoring it, so it isn't nothing, but the effects are small next to ride-to-ride noise." } ?: "") +
                        " The simpler block check below finds something, but it's weaker evidence.")
            }
        }
        if (graded.isEmpty() && (m == null || block.isEmpty())) {
            val v = m?.validation
            out += Finding("No kind of training clearly stands out yet",
                if (m == null) "There isn't enough history for the ride-by-ride model yet: it needs about 5 months and 60 rides with power and heart rate."
                else "Across ${m.rides} rides, no zone's effect is bigger than what chance alone produces when your form drifts " +
                    "(checked by sliding your training calendar against your rides)." +
                    (v?.let { " Knowing your training mix did predict unseen 4-week periods ${Num.signed(it.skill * 100, 1)}% better than ignoring it, so it isn't nothing, but the effects are small next to ride-to-ride noise." } ?: "") +
                    " For one rider this usually takes 2 to 3 years of varied training.")
        }
        out += block
        // Trend of power at the fixed HR: last 90 days vs the same 90 days a year earlier.
        trends.firstOrNull { it.unit == "W" && it.points.isNotEmpty() && it.title.startsWith("Power at") }?.let { t ->
            val last = t.points.maxOf { it.first }
            val now = t.points.filter { it.first > last - 90 }.map { it.second }
            val then = t.points.filter { it.first in (last - 365 - 90 + 1)..(last - 365) }.map { it.second }
            if (now.size >= 5 && then.size >= 5) {
                val a = ReportTrends.median(now); val b = ReportTrends.median(then)
                val pct = (a - b) / b * 100
                val dir = if (abs(pct) < 1.5) "about the same as" else if (a > b) "up on" else "down on"
                out += Finding("${t.title.replaceFirstChar { it.uppercase() }} is $dir a year ago",
                    "${Num.fixed(a, 0)} W over your last 90 days against ${Num.fixed(b, 0)} W a year earlier (${Num.signed(pct, 1)}%; medians of ${now.size} and ${then.size} rides). " +
                        "This needs no all-out effort, so it's the steadiest sign of aerobic fitness here. Heat, fatigue and sleep move it too.")
            }
        }
        val early = m?.responses?.filter { it.evidence == Evidence.LEANING }.orEmpty()
        if (strict && early.isNotEmpty()) out += Finding("Early signs: ${names(early).lowercase()}",
            "These point toward ${if (early.all { it.scorePerHourWeek > 0 }) "better" else if (early.all { it.scorePerHourWeek < 0 }) "worse" else "different"} rides but aren't clear of chance yet: about 1 in 5 simulated riders whose training made no difference showed one too. The coach doesn't act on them.")
        val recentEarly = r.trainingResponseRecent?.responses?.filter { it.evidence == Evidence.LEANING }.orEmpty()
        val rUp = recentEarly.filter { it.scorePerHourWeek > 0 }
        val rDown = recentEarly.filter { it.scorePerHourWeek < 0 }
        if (recentEarly.isNotEmpty()) out += Finding("Last 12 months: early signs" + (if (rUp.isNotEmpty()) " for ${names(rUp).lowercase()}" else ""),
            "Looking at the last year on its own (${r.trainingResponseRecent!!.rides} rides), " +
                listOfNotNull(rUp.takeIf { it.isNotEmpty() }?.let { "${names(it).lowercase()} leaned toward better rides" },
                    rDown.takeIf { it.isNotEmpty() }?.let { "${names(it).lowercase()} toward worse ones" }).joinToString(" and ") +
                ". It's a second look at the same data, so it's capped at an early sign.")
        // Setups that read differently: say so, and that neither is thrown away.
        val offs = m?.setupOffsets.orEmpty()
        val key = offs.filter { it.outcome == Outcome.POWER_AT_HR }.ifEmpty { offs.filter { it.outcome == Outcome.EFFICIENCY } }
        key.filter { it.setup != "unknown meter" && it.reference != "unknown meter" && (it.offsetPct?.let { p -> abs(p) >= 3 } ?: false) }
            .sortedByDescending { abs(it.offsetPct!!) }.take(2).forEach { o ->
                val what = if (o.outcome == Outcome.POWER_AT_HR) "power at the same heart rate" else "power per heartbeat"
                out += Finding("Your ${ReportTrends.setupName(r, o.setup)} rides show ${Num.fixed(abs(o.offsetPct!!), 0)}% ${if (o.offset < 0) "less" else "more"} $what",
                    "Compared with your ${ReportTrends.setupName(r, o.reference)} rides at the same fitness (${o.rides} rides). That could be the meter reading ${if (o.offset < 0) "low" else "high"}, or the bike fitting or riding differently: the data can't tell which. " +
                        "So neither is ignored: each bike is measured against its own baseline, and switching bikes isn't mistaken for a change in fitness.")
            }
        return out
    }

    fun lede(findings: List<Finding>, r: FitnessReport, strict: Boolean): String {
        val first = findings.firstOrNull() ?: return "Not enough rides yet to say what your training did for you."
        val base = if (first.title.startsWith("No kind") || first.title.startsWith("Block check")) {
            val trend = findings.firstOrNull { it.title.startsWith("Power at") }
            "No kind of training clearly stands out yet." + (trend?.let { " ${it.title}." } ?: "")
        } else "${first.title}. This is from your own history, so treat it as a lead to test, not a proven cause."
        return if (strict) base else "Looser tests (for comparison): $base"
    }
}
