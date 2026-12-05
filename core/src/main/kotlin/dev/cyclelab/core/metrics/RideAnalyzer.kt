package dev.cyclelab.core.metrics

import dev.cyclelab.core.model.DurabilityPoint
import dev.cyclelab.core.model.FatigueSegment
import dev.cyclelab.core.model.HrPowerProfile
import dev.cyclelab.core.model.HrPowerModel
import dev.cyclelab.core.model.Ride
import dev.cyclelab.core.model.RideStreams
import dev.cyclelab.core.model.RideSummary
import dev.cyclelab.core.util.Stats

/** Turns a parsed [Ride] into a threshold-independent [RideSummary]. */
object RideAnalyzer {
    /**
     * Bump whenever parsing or per-ride metrics change in a way that alters stored summaries:
     * apps and the CLI re-analyse older summaries from their original FIT files.
     *  1 - initial release; 2 - dropouts, sustained max HR, multisport legs, local day, decoupling window.
     */
    const val ANALYSIS_VERSION = 6 // 3: power spikes (meter glitches) removed; 4: which power meter measured the ride; 5: HR onset/recovery events, HR during best 5 min; 6: power by HR bin

    private const val WARMUP_SEC = 600
    private const val BLOCK_SEC = 30
    private val DURABILITY_KJ = (0..5000 step 500).toList()
    private val DURABILITY_DURATIONS = intArrayOf(60, 300, 1200)

    fun summarize(raw: Ride): RideSummary {
        // Single-second power-meter glitches would otherwise set impossible bests (e.g. 2,000 W for 1 s).
        val ride = withoutPowerSpikes(raw)
        val s = ride.streams
        val n = s.size
        val p = s.power?.takeIf { s.hasPower }
        val hr = s.heartRate?.takeIf { s.hasHeartRate }
        val temps = s.temperature?.filter { !it.isNaN() }?.map { it.toDouble() }.orEmpty()

        val np = p?.let { PowerMath.normalizedPower(it) }
        val avgHr = hr?.let { h -> h.filter { it > 0 }.average() }
        val avgP = p?.average()

        return RideSummary(
            id = ride.id,
            startEpochSec = ride.startTime.epochSecond,
            subSport = ride.subSport,
            indoor = ride.indoor,
            movingSec = n,
            elapsedSec = ride.totalElapsedSec,
            distanceKm = ride.totalDistanceM?.div(1000.0),
            utcOffsetSec = ride.utcOffsetSec,
            analysisVersion = ANALYSIS_VERSION,
            ascentM = ride.totalAscentM,
            hasPower = p != null,
            hasHr = hr != null,
            avgPower = avgP,
            normalizedPower = np,
            maxPower = p?.max(),
            workKj = p?.let { it.sumOf { w -> w.toLong() } / 1000.0 },
            avgHr = avgHr,
            maxHr = hr?.let { sustainedMaxHr(it) },
            avgCadence = s.cadence?.filter { it > 0 }?.takeIf { it.isNotEmpty() }?.average(),
            avgTempC = temps.takeIf { it.isNotEmpty() }?.average(),
            minTempC = temps.minOrNull(),
            maxTempC = temps.maxOrNull(),
            efficiencyFactor = if (np != null && avgHr != null && avgHr > 0) np / avgHr else null,
            decouplingPct = if (p != null && hr != null) decoupling(p, hr) else null,
            hrAtBest20Min = if (p != null && hr != null) hrDuringBest(p, hr, 1200) else null,
            hrAtBest5Min = if (p != null && hr != null) hrDuringBest(p, hr, 300) else null,
            mmp = p?.let { PowerMath.meanMaxCurve(it) } ?: emptyMap(),
            powerHist = p?.let { PowerMath.histogram(DoubleArray(it.size) { i -> it[i].toDouble() }) } ?: emptyList(),
            powerHist30s = p?.let { PowerMath.histogram(PowerMath.rollingMean(it, 30)) } ?: emptyList(),
            hrHist = hr?.let { hrHistogram(it) } ?: emptyList(),
            fatigueSegments = fatigueSegments(ride),
            durability = p?.let { durability(it) } ?: emptyList(),
            hrModel = if (p != null && hr != null) hrModel(ride, p, hr) else null,
            hrEvents = if (p != null && hr != null) HrKinetics.events(s.elapsedSec, p, hr) else emptyList(),
            deviceVo2Max = ride.device.vo2Max,
            deviceFtp = ride.device.ftp,
            deviceWeightKg = ride.device.weightKg,
            deviceMaxHr = ride.device.maxHr,
            deviceThresholdHr = ride.device.thresholdHr,
            powerMeterId = ride.powerSource?.id?.takeIf { p != null },
            powerMeterName = ride.powerSource?.name?.takeIf { p != null },
            hrPower = if (p != null && hr != null) hrPowerProfile(p, hr) else null,
        )
    }

    /**
     * 60 s smoothed power against 60 s smoothed HR, after the first 10 minutes, in 2-bpm bins. Seconds
     * with HR dropouts in the minute, or smoothed power under 50 W (coasting), are left out.
     */
    fun hrPowerProfile(p: IntArray, hr: IntArray, window: Int = 60): HrPowerProfile? {
        val n = minOf(p.size, hr.size)
        if (n < WARMUP_SEC + window) return null
        val ps = LongArray(n + 1); val hs = LongArray(n + 1); val hc = IntArray(n + 1)
        for (i in 0 until n) {
            ps[i + 1] = ps[i] + p[i]
            hs[i + 1] = hs[i] + (if (hr[i] > 0) hr[i] else 0)
            hc[i + 1] = hc[i] + (if (hr[i] > 0) 1 else 0)
        }
        val sec = HashMap<Int, Int>(); val sp = HashMap<Int, Double>()
        for (end in maxOf(WARMUP_SEC, window)..n) {
            val c = hc[end] - hc[end - window]
            if (c < window * 0.9) continue
            val pw = (ps[end] - ps[end - window]).toDouble() / window
            if (pw < 50) continue
            val h = (hs[end] - hs[end - window]).toDouble() / c
            if (h < 80 || h > 220) continue
            val bin = (h / 2).toInt() * 2
            sec[bin] = (sec[bin] ?: 0) + 1
            sp[bin] = (sp[bin] ?: 0.0) + pw
        }
        if (sec.isEmpty()) return null
        val lo = sec.keys.min(); val hi = sec.keys.max()
        val bins = (lo..hi step 2).toList()
        return HrPowerProfile(lo, bins.map { sec[it] ?: 0 }, bins.map { b -> sec[b]?.let { k -> kotlin.math.round(sp.getValue(b) / k).toInt() } ?: 0 })
    }

    /** Mean HR over the window that produced the best [duration]-second power. */
    /** The ride with [PowerMath.despike] applied to its power stream (same object if nothing changed). */
    fun withoutPowerSpikes(ride: Ride): Ride {
        val st = ride.streams
        val p = st.power ?: return ride
        val clean = PowerMath.despike(p)
        if (clean.contentEquals(p)) return ride
        return Ride(
            id = ride.id, startTime = ride.startTime, sport = ride.sport, subSport = ride.subSport, indoor = ride.indoor,
            streams = RideStreams(st.elapsedSec, clean, st.heartRate, st.cadence, st.speed, st.altitude, st.temperature),
            totalDistanceM = ride.totalDistanceM, totalAscentM = ride.totalAscentM, totalElapsedSec = ride.totalElapsedSec,
            device = ride.device, utcOffsetSec = ride.utcOffsetSec,
        )
    }

    fun hrDuringBest(p: IntArray, hr: IntArray, duration: Int): Double? {
        if (p.size < duration) return null
        val ps = PowerMath.prefixSums(p)
        var bestEnd = duration
        for (end in duration..p.size) if (ps[end] - ps[end - duration] > ps[bestEnd] - ps[bestEnd - duration]) bestEnd = end
        val hrs = (bestEnd - duration until bestEnd).map { hr[it] }.filter { it > 0 }
        return if (hrs.size >= duration * 0.8) hrs.average() else null
    }

    /** Highest 5-second average HR: 1-2 s strap spikes (static, cadence lock) don't count. */
    fun sustainedMaxHr(hr: IntArray): Int? {
        var best = 0.0
        for (i in 4 until hr.size) {
            var s = 0; var ok = true
            for (k in i - 4..i) { if (hr[k] <= 0) { ok = false; break }; s += hr[k] }
            if (ok && s / 5.0 > best) best = s / 5.0
        }
        return if (best > 0) Math.round(best).toInt() else hr.filter { it > 0 }.maxOrNull()
    }

    private fun hrHistogram(hr: IntArray): List<Int> {
        val h = IntArray(231)
        for (v in hr) if (v > 0) h[v.coerceAtMost(230)]++
        return h.toList().dropLastWhile { it == 0 }
    }

    /**
     * Friel's Pw:HR decoupling. Skips the warm-up; needs >= 40 min of riding.
     * Positive = HR drifted up relative to power in the second half.
     */
    fun decoupling(p: IntArray, hr: IntArray): Double? {
        // Skip the warm-up when there's still >= 40 min left; otherwise use the whole ride.
        val start = if (p.size - WARMUP_SEC >= 2400) WARMUP_SEC else 0
        val len = p.size - start
        if (len < 2400) return null
        val mid = start + len / 2
        fun ef(a: Int, b: Int): Double? {
            var hs = 0L; var hc = 0
            for (i in a until b) if (hr[i] > 0) { hs += hr[i]; hc++ }
            if (hc < (b - a) * 0.8) return null
            val npSeg = PowerMath.normalizedPower(p, a, b)
            return npSeg / (hs.toDouble() / hc)
        }
        val ef1 = ef(start, mid) ?: return null
        val ef2 = ef(mid, p.size) ?: return null
        if (ef1 <= 0) return null
        return (ef1 - ef2) / ef1 * 100.0
    }

    fun fatigueSegments(ride: Ride): List<FatigueSegment> {
        val s = ride.streams
        val n = s.size
        if (n < 600) return emptyList()
        val segSec = when {
            n <= 3600 -> 600
            n <= 3 * 3600 -> 900
            n <= 5 * 3600 -> 1800
            else -> 3600
        }
        val p = s.power?.takeIf { s.hasPower }
        val hr = s.heartRate?.takeIf { s.hasHeartRate }
        val out = ArrayList<FatigueSegment>()
        var cumJ = 0.0
        var a = 0
        while (a < n) {
            var b = (a + segSec).coerceAtMost(n)
            if (n - b < segSec / 2) b = n // fold a short tail into the last segment
            val ap = p?.let { arr -> (a until b).sumOf { arr[it].toLong() }.toDouble() / (b - a) }
            val segNp = p?.let { PowerMath.normalizedPower(it, a, b) }
            if (p != null) cumJ += (a until b).sumOf { p[it].toLong() }.toDouble()
            val ah = hr?.let { arr -> (a until b).map { arr[it] }.filter { it > 0 }.takeIf { it.size > (b - a) / 2 }?.average() }
            val cad = s.cadence?.let { arr -> (a until b).map { arr[it] }.filter { it > 0 }.takeIf { it.isNotEmpty() }?.average() }
            val tmp = s.temperature?.let { arr -> (a until b).map { arr[it] }.filter { !it.isNaN() }.takeIf { it.isNotEmpty() }?.average() }
            out += FatigueSegment(
                startMin = s.elapsedSec[a] / 60.0,
                endMin = s.elapsedSec[b - 1] / 60.0,
                avgPower = ap,
                normalizedPower = segNp,
                avgHr = ah,
                wattsPerBeat = if (ap != null && ah != null && ah > 0) ap / ah else null,
                avgCadence = cad,
                avgTempC = tmp,
                cumulativeKj = if (p != null) cumJ / 1000.0 else null,
            )
            a = b
        }
        return out
    }

    /** Best 1/5/20-min power available after each cumulative-work threshold ("durability"). */
    fun durability(p: IntArray): List<DurabilityPoint> {
        val ps = PowerMath.prefixSums(p)
        val totalKj = ps.last() / 1000.0
        val out = ArrayList<DurabilityPoint>()
        for (kj in DURABILITY_KJ) {
            if (kj > totalKj) break
            // first index where cumulative work >= kj
            var start = 0
            while (start < p.size && ps[start] < kj * 1000L) start++
            for (d in DURABILITY_DURATIONS) {
                PowerMath.bestAverage(ps, d, start, p.size)?.let { out += DurabilityPoint(kj, d, it) }
            }
        }
        return out
    }

    /**
     * Fits HR ~ smoothed power + elapsed hours (+ temperature) on 30 s blocks after warm-up.
     * Power is passed through a 60 s first-order filter so it lines up with the slower HR response.
     */
    fun hrModel(ride: Ride, p: IntArray, hr: IntArray): HrPowerModel? {
        val s = ride.streams
        val n = s.size
        if (n < WARMUP_SEC + 20 * BLOCK_SEC) return null
        val ew = PowerMath.expSmooth(p, 60.0)
        val np = PowerMath.normalizedPower(p)
        val cad = s.cadence
        val temp = s.temperature

        data class Block(val power: Double, val hours: Double, val temp: Double?, val hr: Double)
        val blocks = ArrayList<Block>()
        var a = WARMUP_SEC
        while (a + BLOCK_SEC <= n) {
            val b = a + BLOCK_SEC
            // reject blocks spanning a pause, with HR dropouts, or mostly coasting
            val contiguous = s.elapsedSec[b - 1] - s.elapsedSec[a] == BLOCK_SEC - 1
            val hrOk = (a until b).all { hr[it] > 0 }
            val pedalling = cad == null || (a until b).count { cad[it] > 0 } >= BLOCK_SEC * 0.8
            if (contiguous && hrOk && pedalling) {
                val pw = (a until b).sumOf { ew[it] } / BLOCK_SEC
                if (pw >= 0.5 * np) {
                    val t = temp?.let { arr -> (a until b).map { arr[it] }.filter { !it.isNaN() }.takeIf { it.isNotEmpty() }?.average() }
                    blocks += Block(pw, s.elapsedSec[(a + b) / 2] / 3600.0, t?.toDouble(), (a until b).sumOf { hr[it] }.toDouble() / BLOCK_SEC)
                }
            }
            a = b
        }
        if (blocks.size < 20) return null

        val powers = blocks.map { it.power }
        val powerSd = Stats.stdDev(powers)
        val withTemps = blocks.all { it.temp != null }
        val tempRange = if (withTemps) blocks.maxOf { it.temp!! } - blocks.minOf { it.temp!! } else 0.0
        val hoursRange = blocks.maxOf { it.hours } - blocks.minOf { it.hours }
        if (hoursRange < 0.3) return null

        val usePower = powerSd >= 15.0
        // Temperature that rises in lockstep with time (a ride into the afternoon) can't be told
        // apart from drift: fitting both gives huge opposite-signed nonsense. Keep drift only.
        val tempTimeCorr = if (withTemps) Stats.pearson(blocks.map { it.temp!! }, blocks.map { it.hours }) else Double.NaN
        val useTemp = withTemps && tempRange >= 3.0 && !(kotlin.math.abs(tempTimeCorr) > 0.9)
        val rows = blocks.map { bl ->
            val r = ArrayList<Double>(3)
            if (usePower) r += bl.power
            r += bl.hours
            if (useTemp) r += bl.temp!!
            r.toDoubleArray()
        }
        val reg = Stats.ols(rows, blocks.map { it.hr }) ?: return null
        var i = 1
        val bpw = if (usePower) reg.coefficients[i++] else null
        val bph = reg.coefficients[i++]
        val bpt = if (useTemp) reg.coefficients[i] else null
        // A non-positive HR/power slope means the model is not physiological - don't trust it.
        if (bpw != null && bpw <= 0.0) return null
        return HrPowerModel(
            intercept = reg.coefficients[0],
            bpmPerWatt = bpw,
            bpmPerHour = bph,
            bpmPerDegC = bpt,
            r2 = reg.r2,
            blocks = blocks.size,
            meanPower = powers.average(),
            meanTempC = if (withTemps) blocks.map { it.temp!! }.average() else null,
            meanHours = blocks.map { it.hours }.average(),
        )
    }
}
