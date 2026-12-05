package dev.cyclelab.core.response

import dev.cyclelab.core.metrics.TrainingType
import dev.cyclelab.core.metrics.TrainingType.ENDURANCE
import dev.cyclelab.core.metrics.TrainingType.TEMPO_SWEET_SPOT
import dev.cyclelab.core.metrics.TrainingType.THRESHOLD
import dev.cyclelab.core.metrics.TrainingType.VO2MAX
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Simulated riders whose true response to each kind of training is known, for the training-response
 * model and the coach. The simulator deliberately differs from the model (longer fitness memory, a
 * slow random drift in form, seasonal heat, indoor winters) so the tests check the method, not a copy.
 */
object ResponseSim {
    /**
     * A rider's season. Every 2-3 weeks the emphasis changes at random; fitness builds from each
     * kind of training with gain [gain] per h/week (τ = 30 days, no cut-off) and drifts at random.
     * Rides then measure fitness through efficiency, HR at a fixed power and decoupling, each also
     * pushed around by temperature, indoor riding, intensity and fatigue.
     */
    fun season(
        seed: Int,
        gain: Map<TrainingType, Double>,
        weeks: Int = 78,
        drift: Double = 0.04,
        /** When true, VO2max blocks happen in summer (hot days, which lower efficiency). */
        vo2InSummer: Boolean = false,
    ): List<ResponseRide> {
        val rnd = Random(seed)
        fun gauss() = sqrt(-2 * kotlin.math.ln(rnd.nextDouble().coerceAtLeast(1e-12))) * kotlin.math.cos(2 * PI * rnd.nextDouble())
        val rnd2 = Random(seed * 7919 + 11)
        fun gauss2() = sqrt(-2 * kotlin.math.ln(rnd2.nextDouble().coerceAtLeast(1e-12))) * kotlin.math.cos(2 * PI * rnd2.nextDouble())
        val days = weeks * 7
        val hoursByDay = Array(TrainingType.entries.size) { DoubleArray(days) }
        val tssByDay = DoubleArray(days)
        val plan = ArrayList<Pair<Int, ResponseRide>>()
        var w = 0
        while (w < weeks) {
            val len = 2 + rnd.nextInt(2)
            val summer = { d: Int -> sin(2 * PI * (d - 100) / 365.0) > 0.3 }
            val focus = if (vo2InSummer) (if (summer(w * 7)) VO2MAX else listOf(ENDURANCE, TEMPO_SWEET_SPOT, THRESHOLD)[rnd.nextInt(3)])
            else listOf(ENDURANCE, TEMPO_SWEET_SPOT, THRESHOLD, VO2MAX)[rnd.nextInt(4)]
            val volume = 0.6 + rnd.nextDouble() * 0.8
            for (ww in w until minOf(weeks, w + len)) {
                for (dow in listOf(1, 2, 4, 5, 6)) {
                    if (rnd.nextDouble() < 0.15) continue
                    val d = ww * 7 + dow
                    val type = when (dow) {
                        2, 4 -> if (rnd.nextDouble() < 0.8) focus else ENDURANCE
                        else -> ENDURANCE
                    }
                    val hours = when (type) {
                        ENDURANCE -> (if (dow == 6) 2.5 else 1.3) * volume
                        TEMPO_SWEET_SPOT -> 1.3 * volume
                        THRESHOLD -> 1.2 * volume
                        else -> 1.1 * volume
                    }
                    val iF = when (type) { ENDURANCE -> 0.65; TEMPO_SWEET_SPOT -> 0.82; THRESHOLD -> 0.88; else -> 0.9 } + 0.03 * gauss()
                    val tss = hours * iF * iF * 100
                    hoursByDay[type.ordinal][d] += hours
                    tssByDay[d] += tss
                    val temp = 12 + 10 * sin(2 * PI * (d - 100) / 365.0) + 3 * gauss()
                    val indoor = temp < 6 && rnd.nextDouble() < 0.6
                    plan += d to ResponseRide(d.toLong(), type, hours, tss, indoor, iF, if (indoor) 19.0 else temp, 5 + 5 * rnd.nextDouble())
                }
            }
            w += len
        }
        // True fitness on each day (score units ~ SD of ride noise).
        val fitness = DoubleArray(days)
        var rw = 0.0
        for (d in 0 until days) {
            var f = 0.0
            for (t in TrainingType.entries) {
                val g = gain[t] ?: continue
                var s = 0.0
                for (k in 1..120) if (d - k >= 0) s += hoursByDay[t.ordinal][d - k] * exp(-k / 30.0)
                f += g * s / 4.3 // ≈ h/week equivalent
            }
            rw += drift * gauss()
            fitness[d] = f + rw
        }
        return plan.map { (d, r) ->
            var fat = 0.0
            for (k in 1..7) if (d - k >= 0) fat += tssByDay[d - k] * exp(-k / 7.0)
            val fatigue = fat / 300.0 // ~ -0.3 score at a heavy week
            val heat = if (r.indoor) 0.0 else r.tempC!! - 15
            val form = fitness[d] - 0.3 * fatigue
            val steady = r.type == ENDURANCE
            r.copy(
                efficiency = if (steady) 1.60 + 0.04 * form - 0.006 * heat + (if (r.indoor) -0.05 else 0.0) + 0.3 * (r.intensityFactor!! - 0.7) + 0.04 * gauss() else null,
                hrAtRefPower = if (rnd.nextDouble() < 0.7) 135 - 2.5 * form + 0.35 * heat + (if (r.indoor) 3.0 else 0.0) + 2.5 * gauss() else null,
                decouplingPct = if (steady && r.hours >= 1.0) 5 - 1.0 * form + 0.15 * heat + 0.8 * (r.hours - 1.5) + 2.0 * gauss() else null,
                // Power at a fixed HR: measured on most rides of any kind (its own random stream, so the
                // other measures are unchanged from before it was added).
                powerAtHr = if (rnd2.nextDouble() < 0.6) 200 + 6.0 * form - 0.8 * heat + (if (r.indoor) -6.0 else 0.0) + 8.0 * gauss2() else null,
            )
        }
    }


    /**
     * A rider who trains by feel (blind review, 2026-12-05): the choice of training depends on current
     * form, which is the main threat in one rider's data. Form drifts at random and illness strikes now
     * and then (a week or two off, form down, recovering over two weeks). When form is above its recent
     * average the rider does intervals (VO2max or threshold) and rides more; when it's below, they ride
     * easy and skip more days. Because form carries over, the training that follows good days tends to
     * be followed by good rides - with no causal effect at all when [gain] is empty.
     */
    fun byFeel(seed: Int, gain: Map<TrainingType, Double> = emptyMap(), weeks: Int = 104, drift: Double = 0.06): List<ResponseRide> {
        val rnd = Random(seed)
        fun gauss() = sqrt(-2 * kotlin.math.ln(rnd.nextDouble().coerceAtLeast(1e-12))) * kotlin.math.cos(2 * PI * rnd.nextDouble())
        val rnd2 = Random(seed * 7919 + 11)
        fun gauss2() = sqrt(-2 * kotlin.math.ln(rnd2.nextDouble().coerceAtLeast(1e-12))) * kotlin.math.cos(2 * PI * rnd2.nextDouble())
        val days = weeks * 7
        // Form that training doesn't explain: random walk plus illness dips.
        val walk = DoubleArray(days)
        var rw = 0.0
        for (d in 0 until days) { rw += drift * gauss(); walk[d] = rw }
        val dip = DoubleArray(days)
        val sick = BooleanArray(days)
        var d0 = 30
        while (d0 < days) {
            if (rnd.nextDouble() < 0.12) {
                val len = 5 + rnd.nextInt(10)
                for (k in 0 until len) if (d0 + k < days) sick[d0 + k] = true
                for (k in 0 until len + 14) if (d0 + k < days) dip[d0 + k] -= 0.8 * (if (k < len) 1.0 else 1.0 - (k - len) / 14.0)
            }
            d0 += 21 + rnd.nextInt(21)
        }
        val feel = DoubleArray(days) { walk[it] + dip[it] }
        val hoursByDay = Array(TrainingType.entries.size) { DoubleArray(days) }
        val tssByDay = DoubleArray(days)
        val plan = ArrayList<Pair<Int, ResponseRide>>()
        var w = 0
        while (w < weeks) {
            val len = 1 + rnd.nextInt(2)
            val start = w * 7
            val recent = (maxOf(0, start - 56) until start).map { feel[it] }
            val good = recent.isEmpty() || feel[start] > recent.average()
            val focus = if (good) (if (rnd.nextBoolean()) VO2MAX else THRESHOLD) else listOf(ENDURANCE, TEMPO_SWEET_SPOT)[rnd.nextInt(2)]
            val volume = if (good) 0.9 + rnd.nextDouble() * 0.5 else 0.5 + rnd.nextDouble() * 0.4
            for (ww in w until minOf(weeks, w + len)) {
                for (dow in listOf(1, 2, 4, 5, 6)) {
                    val d = ww * 7 + dow
                    if (sick[d] || rnd.nextDouble() < (if (good) 0.1 else 0.3)) continue
                    val type = when (dow) {
                        2, 4 -> if (rnd.nextDouble() < 0.8) focus else ENDURANCE
                        else -> ENDURANCE
                    }
                    val hours = when (type) {
                        ENDURANCE -> (if (dow == 6) 2.5 else 1.3) * volume
                        TEMPO_SWEET_SPOT -> 1.3 * volume
                        THRESHOLD -> 1.2 * volume
                        else -> 1.1 * volume
                    }
                    val iF = when (type) { ENDURANCE -> 0.65; TEMPO_SWEET_SPOT -> 0.82; THRESHOLD -> 0.88; else -> 0.9 } + 0.03 * gauss()
                    val tss = hours * iF * iF * 100
                    hoursByDay[type.ordinal][d] += hours
                    tssByDay[d] += tss
                    val temp = 12 + 10 * sin(2 * PI * (d - 100) / 365.0) + 3 * gauss()
                    val indoor = temp < 6 && rnd.nextDouble() < 0.6
                    plan += d to ResponseRide(d.toLong(), type, hours, tss, indoor, iF, if (indoor) 19.0 else temp, 5 + 5 * rnd.nextDouble())
                }
            }
            w += len
        }
        val fitness = DoubleArray(days)
        for (d in 0 until days) {
            var f = 0.0
            for (t in TrainingType.entries) {
                val g = gain[t] ?: continue
                var s = 0.0
                for (k in 1..120) if (d - k >= 0) s += hoursByDay[t.ordinal][d - k] * exp(-k / 30.0)
                f += g * s / 4.3
            }
            fitness[d] = f + feel[d]
        }
        return plan.map { (d, r) ->
            var fat = 0.0
            for (k in 1..7) if (d - k >= 0) fat += tssByDay[d - k] * exp(-k / 7.0)
            val heat = if (r.indoor) 0.0 else r.tempC!! - 15
            val form = fitness[d] - 0.3 * fat / 300.0
            val steady = r.type == ENDURANCE
            r.copy(
                efficiency = if (steady) 1.60 + 0.04 * form - 0.006 * heat + (if (r.indoor) -0.05 else 0.0) + 0.3 * (r.intensityFactor!! - 0.7) + 0.04 * gauss() else null,
                hrAtRefPower = if (rnd.nextDouble() < 0.7) 135 - 2.5 * form + 0.35 * heat + (if (r.indoor) 3.0 else 0.0) + 2.5 * gauss() else null,
                decouplingPct = if (steady && r.hours >= 1.0) 5 - 1.0 * form + 0.15 * heat + 0.8 * (r.hours - 1.5) + 2.0 * gauss() else null,
                // Power at a fixed HR: measured on most rides of any kind (its own random stream, so the
                // other measures are unchanged from before it was added).
                powerAtHr = if (rnd2.nextDouble() < 0.6) 200 + 6.0 * form - 0.8 * heat + (if (r.indoor) -6.0 else 0.0) + 8.0 * gauss2() else null,
            )
        }
    }

    /**
     * The same rides with time in each power zone ([ResponseRide.zoneHours]) as the app's dose: every
     * ride has some time in each zone, and a session of a type adds 25-45% of its hours in that zone.
     * The true effects stay defined on session type, so this tilts responder tests toward labels.
     */
    fun withZoneTime(rides: List<ResponseRide>, seed: Int): List<ResponseRide> {
        val rnd = Random(seed * 104729 + 3)
        return rides.map { r ->
            if (r.type == null) return@map r
            val h = r.hours; val f = 0.25 + 0.2 * rnd.nextDouble()
            var ss = h * (0.08 + 0.12 * rnd.nextDouble()); var thr = h * 0.03 * rnd.nextDouble(); var vo2 = h * 0.02 * rnd.nextDouble()
            val ana = h * 0.01 * rnd.nextDouble()
            when (r.type) { TEMPO_SWEET_SPOT -> ss += h * f; THRESHOLD -> thr += h * f; VO2MAX -> vo2 += h * f * 0.6; else -> {} }
            r.copy(zoneHours = mapOf(ENDURANCE to (h - ss - thr - vo2 - ana).coerceAtLeast(0.0), TEMPO_SWEET_SPOT to ss,
                THRESHOLD to thr, VO2MAX to vo2, TrainingType.RACING to ana))
        }
    }

    /**
     * A second bike, ridden in spells of a few months (so it overlaps seasons and training phases),
     * whose power meter reads 6% low - or that fits differently: either way efficiency and power at a
     * fixed HR read 6% lower and HR at the reference power 4 bpm higher on it. [ResponseRide.setup] names it.
     */
    fun withSecondBike(rides: List<ResponseRide>, seed: Int): List<ResponseRide> {
        val rnd = Random(seed * 31 + 5)
        val phase = rnd.nextDouble() * 2 * PI
        val period = 150.0 + rnd.nextDouble() * 150
        return rides.map { r ->
            val b = sin(2 * PI * r.day / period + phase) > 0.4
            if (!b) r.copy(setup = "A") else r.copy(
                setup = "B",
                efficiency = r.efficiency?.let { it * 0.94 },
                powerAtHr = r.powerAtHr?.let { it * 0.94 },
                hrAtRefPower = r.hrAtRefPower?.let { it + 4 },
            )
        }
    }
}
