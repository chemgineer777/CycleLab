package dev.cyclelab.core.util

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.sqrt

object Stats {
    fun mean(xs: DoubleArray): Double = if (xs.isEmpty()) Double.NaN else xs.sum() / xs.size
    fun mean(xs: List<Double>): Double = if (xs.isEmpty()) Double.NaN else xs.sum() / xs.size

    fun median(xs: List<Double>): Double {
        if (xs.isEmpty()) return Double.NaN
        val s = xs.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2.0
    }

    fun stdDev(xs: List<Double>): Double {
        if (xs.size < 2) return Double.NaN
        val m = mean(xs)
        return sqrt(xs.sumOf { (it - m) * (it - m) } / (xs.size - 1))
    }

    fun pearson(x: List<Double>, y: List<Double>): Double {
        require(x.size == y.size)
        if (x.size < 3) return Double.NaN
        val mx = mean(x); val my = mean(y)
        var sxy = 0.0; var sxx = 0.0; var syy = 0.0
        for (i in x.indices) {
            val dx = x[i] - mx; val dy = y[i] - my
            sxy += dx * dy; sxx += dx * dx; syy += dy * dy
        }
        if (sxx == 0.0 || syy == 0.0) return Double.NaN
        return sxy / sqrt(sxx * syy)
    }

    /** Average ranks (ties share the mean rank). */
    fun ranks(xs: List<Double>): List<Double> {
        val idx = xs.indices.sortedBy { xs[it] }
        val r = DoubleArray(xs.size)
        var i = 0
        while (i < idx.size) {
            var j = i
            while (j + 1 < idx.size && xs[idx[j + 1]] == xs[idx[i]]) j++
            val avg = (i + j) / 2.0 + 1.0
            for (k in i..j) r[idx[k]] = avg
            i = j + 1
        }
        return r.toList()
    }

    /** Spearman rank correlation - robust to outliers and non-linear monotone relationships. */
    fun spearman(x: List<Double>, y: List<Double>): Double = pearson(ranks(x), ranks(y))

    /**
     * Ordinary least squares with optional ridge penalty (not applied to the intercept).
     * [rows] are predictor rows WITHOUT the intercept column; an intercept is added.
     */
    fun ols(rows: List<DoubleArray>, y: List<Double>, ridge: Double = 0.0): Regression? {
        val n = rows.size
        if (n == 0) return null
        val p = rows[0].size + 1
        if (n < p + 2) return null
        val xtx = Array(p) { DoubleArray(p) }
        val xty = DoubleArray(p)
        for (i in 0 until n) {
            val x = DoubleArray(p).also { it[0] = 1.0; rows[i].copyInto(it, 1) }
            for (a in 0 until p) {
                xty[a] += x[a] * y[i]
                for (b in 0 until p) xtx[a][b] += x[a] * x[b]
            }
        }
        for (a in 1 until p) xtx[a][a] += ridge
        val beta = solve(xtx, xty) ?: return null
        val my = mean(y)
        var ssRes = 0.0; var ssTot = 0.0
        for (i in 0 until n) {
            var pred = beta[0]
            for (a in 1 until p) pred += beta[a] * rows[i][a - 1]
            ssRes += (y[i] - pred) * (y[i] - pred)
            ssTot += (y[i] - my) * (y[i] - my)
        }
        val r2 = if (ssTot > 0) 1 - ssRes / ssTot else 0.0
        // Standard errors from sigma^2 (X'X)^-1 (unpenalised case only - indicative when ridge > 0)
        val sigma2 = ssRes / (n - p).coerceAtLeast(1)
        val se = DoubleArray(p) { a ->
            val e = DoubleArray(p).also { it[a] = 1.0 }
            val col = solve(xtx, e)
            if (col == null || col[a] < 0) Double.NaN else sqrt(sigma2 * col[a])
        }
        return Regression(beta.toList(), se.toList(), r2, n)
    }

    /** Gaussian elimination with partial pivoting. Returns null for singular systems. */
    fun solve(a0: Array<DoubleArray>, b0: DoubleArray): DoubleArray? {
        val n = b0.size
        val a = Array(n) { a0[it].copyOf() }
        val b = b0.copyOf()
        // Singularity test relative to the matrix's scale (X'X entries can be ~1e6 or ~1e-2).
        val scale = a.maxOf { row -> row.maxOf { abs(it) } }.takeIf { it > 0 } ?: return null
        for (col in 0 until n) {
            var piv = col
            for (r in col + 1 until n) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
            if (abs(a[piv][col]) < 1e-10 * scale) return null
            a[col] = a[piv].also { a[piv] = a[col] }
            b[col] = b[piv].also { b[piv] = b[col] }
            for (r in col + 1 until n) {
                val f = a[r][col] / a[col][col]
                if (f == 0.0) continue
                for (c in col until n) a[r][c] -= f * a[col][c]
                b[r] -= f * b[col]
            }
        }
        val x = DoubleArray(n)
        for (r in n - 1 downTo 0) {
            var s = b[r]
            for (c in r + 1 until n) s -= a[r][c] * x[c]
            x[r] = s / a[r][r]
        }
        return x
    }
}

/** coefficients[0] is the intercept; the rest follow the predictor column order. */
@Serializable
data class Regression(
    val coefficients: List<Double>,
    val standardErrors: List<Double>,
    val r2: Double,
    val n: Int,
) {
    fun tStat(i: Int): Double = coefficients[i] / standardErrors[i]
}
