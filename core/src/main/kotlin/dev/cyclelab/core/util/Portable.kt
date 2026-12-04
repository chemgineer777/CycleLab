package dev.cyclelab.core.util

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Small platform-neutral helpers, so new engine code needs neither `java.time` nor `String.format`
 * (CLAUDE.md §4.11: keep `core/` portable to Kotlin Multiplatform).
 */
object EpochDays {
    /** ISO date ("2026-12-04") for a day count since 1970-01-01 (proleptic Gregorian). */
    fun toIso(epochDay: Long): String {
        val (y, m, d) = civil(epochDay)
        return "${y.toString().padStart(4, '0')}-${m.toString().padStart(2, '0')}-${d.toString().padStart(2, '0')}"
    }

    /** Parses "YYYY-MM-DD" (anything after the date, like a time, is ignored); null if it isn't a valid date. */
    fun fromIso(text: String): Long? {
        val s = text.trim()
        if (s.length < 10 || s[4] != '-' || s[7] != '-') return null
        val y = s.substring(0, 4).toIntOrNull() ?: return null
        val m = s.substring(5, 7).toIntOrNull() ?: return null
        val d = s.substring(8, 10).toIntOrNull() ?: return null
        if (m !in 1..12 || d !in 1..daysInMonth(y, m)) return null
        return fromCivil(y, m, d)
    }

    /** 1 = Monday ... 7 = Sunday (ISO). 1970-01-01 was a Thursday. */
    fun dayOfWeek(epochDay: Long): Int = ((epochDay + 3).mod(7L) + 1).toInt()

    /** The Monday on or before [epochDay]. */
    fun weekStart(epochDay: Long): Long = epochDay - (dayOfWeek(epochDay) - 1)

    private val DOW = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    private val MON = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /** "Sat 5 Dec". */
    fun short(epochDay: Long): String {
        val (_, m, d) = civil(epochDay)
        return "${DOW[dayOfWeek(epochDay) - 1]} $d ${MON[m - 1]}"
    }

    /** "5 Dec". */
    fun dayMonth(epochDay: Long): String {
        val (_, m, d) = civil(epochDay)
        return "$d ${MON[m - 1]}"
    }

    fun dayName(epochDay: Long): String = DOW[dayOfWeek(epochDay) - 1]

    private fun isLeap(y: Int) = (y % 4 == 0 && y % 100 != 0) || y % 400 == 0
    private fun daysInMonth(y: Int, m: Int) = when (m) { 2 -> if (isLeap(y)) 29 else 28; 4, 6, 9, 11 -> 30; else -> 31 }

    // Howard Hinnant's civil-date algorithms.
    private fun fromCivil(y0: Int, m: Int, d: Int): Long {
        val y = (if (m <= 2) y0 - 1 else y0).toLong()
        val era = y.floorDiv(400L)
        val yoe = y - era * 400
        val mp = (m + 9) % 12
        val doy = (153 * mp + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }

    private fun civil(z0: Long): Triple<Int, Int, Int> {
        val z = z0 + 719468
        val era = z.floorDiv(146097L)
        val doe = z - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
        val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
        return Triple((if (m <= 2) y + 1 else y).toInt(), m, d)
    }
}

/** Locale-neutral number formatting without `String.format`. */
object Num {
    /** Fixed decimals, e.g. fixed(3.14159, 1) = "3.1"; never "-0". */
    fun fixed(v: Double, decimals: Int): String {
        if (v.isNaN()) return "NaN"
        if (decimals <= 0) return v.roundToLong().let { if (it == 0L) "0" else it.toString() }
        val scale = 10.0.pow(decimals)
        val n = (abs(v) * scale).roundToLong()
        val int = n / scale.toLong()
        val frac = (n % scale.toLong()).toString().padStart(decimals, '0')
        val neg = v < 0 && n != 0L
        return (if (neg) "-" else "") + "$int.$frac"
    }

    /** Whole numbers without a decimal point, otherwise one decimal: 6 -> "6", 6.5 -> "6.5". */
    fun h1(v: Double): String = if (v == kotlin.math.round(v)) fixed(v, 0) else fixed(v, 1)

    /** "+3", "-2", "0". */
    fun signed(v: Double, decimals: Int = 0): String {
        val s = fixed(v, decimals)
        return if (s.startsWith("-") || s.trim('0', '.') == "") s else "+$s"
    }
}
