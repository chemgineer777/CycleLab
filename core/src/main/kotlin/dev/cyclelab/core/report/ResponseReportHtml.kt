package dev.cyclelab.core.report

import dev.cyclelab.core.insights.Evidence
import dev.cyclelab.core.insights.TrainingBlock
import dev.cyclelab.core.metrics.SessionType
import dev.cyclelab.core.response.Outcome
import dev.cyclelab.core.response.ResponseModelReport
import dev.cyclelab.core.response.ZoneDose
import dev.cyclelab.core.util.EpochDays
import dev.cyclelab.core.util.Num
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

/**
 * Renders a [ResponseReport] as one self-contained HTML page (inline CSS and SVG, no scripts, no
 * network), so the same file shows in the app and can be shared, emailed or posted as-is.
 */
object ResponseReportHtml {

    fun render(r: ResponseReport, generatedDay: Long): String = buildString {
        append(HEAD)
        append("<main>")
        // ---- Header: title, the answer in a sentence, headline numbers ----------------------------
        append("<header class=band><p class=kicker>Training response report · ${esc(range(r.firstDay, r.lastDay))}")
        if (!r.strict) append(" · <span class=loose>Looser tests</span>")
        append("</p><h1>What your training did for you</h1>")
        append("<p class=lede>${esc(r.lede)}</p>")
        append("<div class=figs>")
        fig("Hours", Num.fixed(r.hours, 0), "over ${Num.fixed(r.months, 1)} months")
        fig("Rides", r.rides.toString(), "${r.ridesWithPower} with power")
        fig("Hours with power", Num.fixed(r.powerShare * 100, 0) + "%", "the rest count from heart rate")
        val ind = r.markers.maxOfOrNull { it.independentBlocks }
        fig("Independent blocks", ind?.let { "≈$it" } ?: "–", "4-week blocks that don't overlap")
        append("</div></header>")

        // ---- What the data says --------------------------------------------------------------------
        if (r.findings.isNotEmpty()) {
            append("<section class=band id=findings><h2>What the data says</h2>")
            if (!r.strict) append("<p class=warnbox>These use looser tests, like a typical correlation report: ranges from resampling alone, no check against a shifted training calendar and no correction for testing many things at once. Compare with the standard report; anything here but not there is more likely chance.</p>")
            r.findings.forEachIndexed { i, f ->
                append("<div class=finding><h3>${i + 1}. ${esc(f.title)}</h3><p>${esc(f.body)}</p></div>")
            }
            append("</section>")
        }

        // ---- Training by zone ----------------------------------------------------------------------
        if (r.zoneBlocks.size >= 2) {
            append("<section class=band id=zones><h2>How your riding was split across zones</h2>")
            append("<p class=sub>Hours per 4-week block in each power zone (% of the FTP in use on the day). Grey is riding without power, which counts toward load but not toward a zone.</p>")
            append(zoneLegend())
            append(zoneChart(r.zoneBlocks))
            append("</section>")
        }

        // ---- Measures over time --------------------------------------------------------------------
        if (r.trends.isNotEmpty()) {
            append("<section class=band id=measures><h2>Your fitness measures over time</h2>")
            append("<p class=sub>Dots are single rides; the line is the median of the previous 28 days. Gaps are spells with no ride that measures it.</p><div class=multiples>")
            r.trends.forEach { t ->
                append("<figure><h3>${esc(t.title)} <small>(${esc(t.unit)}${if (t.higherIsBetter) ", higher is better" else ", lower is better"})</small></h3>")
                append(trendChart(t))
                if (t.note.isNotEmpty()) append("<figcaption>${esc(t.note)}</figcaption>")
                append("</figure>")
            }
            append("</div></section>")
        }

        // ---- The model, then the block-by-block check ------------------------------------------
        model(r.model, r.recentModel)
        if (r.markers.isNotEmpty()) {
            append("<section class=band><h2>Check with 4-week blocks</h2><p class=sub>A second, simpler method: each 4-week block's training against how each marker changed a week after it.</p></section>")
            r.markers.forEach { m -> marker(m) }
        }

        r.recovery?.let { recovery(it) }

        // ---- Limits --------------------------------------------------------------------------------
        append("<section class=band><h2>Correlation, causation and data limits</h2><ul class=trust>")
        r.trust.forEach { t ->
            append("<li class=${if (t.level == TrustLevel.OK) "ok" else "warn"}><b>${esc(t.title)}.</b> ${esc(t.detail)}</li>")
        }
        append("</ul></section>")

        append("<section class=band><details><summary>Method details</summary><ol class=method>")
        r.method.forEach { append("<li>${esc(it)}</li>") }
        if (!r.strict) append("<li>${esc(LOOSE_METHOD)}</li>")
        append("</ol></details></section>")
        append("<footer class=band>Made with CycleLab on ${esc(EpochDays.toIso(generatedDay))}. Computed from the rider's own rides by fixed formulas: no AI, no cloud.</footer>")
        append("</main></body></html>")
    }

    private const val LOOSE_METHOD = "Looser tests (this version): a kind of training is graded \"possible\" when its 90% bootstrap range clears zero and \"clear\" at 95%, with no shifted-calendar check, no correction for testing several kinds at once and no requirement to predict unseen weeks; block correlations count at p < 0.05 before correction; eFTP and 5-min power are allowed to judge training. In 100 simulated riders whose training made no difference, these rules grade something far more often than the standard ones."

    /** Zone colours: sequential, light to dark with intensity; grey for no power. */
    private val ZONE_COLORS = listOf("#9cc7ef", "#5ea3e0", "#2a7fcf", "#1b5fa6", "#123f73")
    private const val NO_POWER_COLOR = "#a9b3ba"

    private fun zoneLegend(): String = buildString {
        append("<div class=legend>")
        ZoneBlock.ZONES.forEachIndexed { i, z -> append("<span><i style=\"background:${ZONE_COLORS[i]}\"></i>${esc(z)}</span>") }
        append("<span><i style=\"background:$NO_POWER_COLOR\"></i>No power</span></div>")
    }

    private fun zoneChart(blocks: List<ZoneBlock>): String {
        val w = 720.0; val h = 240.0; val l = 40.0; val rgt = 8.0; val t = 10.0; val b = 26.0
        val totals = blocks.map { it.hours.sum() + it.noPowerHours }
        val step = niceStep(totals.max().coerceAtLeast(4.0) / 4)
        val top = kotlin.math.ceil(totals.max() / step) * step
        val bw = (w - l - rgt) / blocks.size
        fun y(v: Double) = t + (1 - v / top) * (h - t - b)
        val sb = StringBuilder("<svg viewBox=\"0 0 ${w.toInt()} ${h.toInt()}\" role=img aria-label=\"Hours per 4-week block by power zone\">")
        var v = 0.0
        while (v <= top + 1e-9) {
            sb.append("<line class=grid x1=\"$l\" x2=\"${w - rgt}\" y1=\"${Num.fixed(y(v), 1)}\" y2=\"${Num.fixed(y(v), 1)}\"/>")
            sb.append("<text class=tick x=\"${l - 6}\" y=\"${Num.fixed(y(v) + 4, 1)}\" text-anchor=end>${Num.fixed(v, 0)} h</text>")
            v += step
        }
        blocks.forEachIndexed { i, bl ->
            val x = l + i * bw + bw * 0.08
            var acc = 0.0
            val parts = bl.hours.mapIndexed { z, hz -> ZONE_COLORS[z] to hz } + (NO_POWER_COLOR to bl.noPowerHours)
            parts.forEach { (c, hz) ->
                if (hz <= 0) return@forEach
                val y1 = y(acc + hz); val y0 = y(acc)
                sb.append("<rect x=\"${Num.fixed(x, 1)}\" y=\"${Num.fixed(y1, 1)}\" width=\"${Num.fixed(bw * 0.84, 1)}\" height=\"${Num.fixed(maxOf(0.0, y0 - y1), 1)}\" fill=\"$c\"><title>${esc(dayMonthYear(bl.startDay))}: ${Num.fixed(hz, 1)} h</title></rect>")
                acc += hz
            }
        }
        // One label per calendar year, at its first block (skipped when it would crowd the previous one).
        var lastYear = ""
        var lastX = -1e9
        blocks.forEachIndexed { i, bl ->
            val yr = EpochDays.toIso(bl.startDay).substring(0, 4)
            if (yr != lastYear) {
                lastYear = yr
                val xx = l + i * bw
                if (xx - lastX >= 40) { sb.append("<text class=tick x=\"${Num.fixed(xx, 1)}\" y=\"${h - 8}\">$yr</text>"); lastX = xx }
            }
        }
        sb.append("</svg>")
        return sb.toString()
    }

    private fun trendChart(tr: MeasureTrend): String {
        val w = 360.0; val h = 190.0; val l = 40.0; val rgt = 8.0; val t = 8.0; val b = 24.0
        val all = tr.points + tr.rolling
        if (all.isEmpty()) return ""
        val x0 = all.minOf { it.first }; val x1 = maxOf(all.maxOf { it.first }, x0 + 1)
        // Scale to the rolling line plus most of the dots (outliers are clipped at the edges).
        val sorted = tr.points.map { it.second }.sorted()
        val loP = if (sorted.size >= 20) sorted[sorted.size * 2 / 100] else sorted.minOrNull()
        val hiP = if (sorted.size >= 20) sorted[sorted.size * 98 / 100] else sorted.maxOrNull()
        val vals = tr.rolling.map { it.second } + listOfNotNull(loP, hiP)
        val span = (vals.max() - vals.min()).coerceAtLeast(abs(vals.max()) * 0.02 + 1e-6)
        val step = niceStep(span / 4)
        val lo = kotlin.math.floor(vals.min() / step) * step; val hi = kotlin.math.ceil(vals.max() / step) * step
        fun x(d: Long) = l + (d - x0).toDouble() / (x1 - x0) * (w - l - rgt)
        fun y(v: Double) = t + (1 - ((v - lo) / (hi - lo).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)) * (h - t - b)
        val dec = if (step < 0.1) 2 else if (step < 1) 1 else 0
        val sb = StringBuilder("<svg viewBox=\"0 0 ${w.toInt()} ${h.toInt()}\" role=img aria-label=\"${esc(tr.title)} over time\">")
        var v = lo
        while (v <= hi + 1e-9) {
            sb.append("<line class=grid x1=\"$l\" x2=\"${w - rgt}\" y1=\"${Num.fixed(y(v), 1)}\" y2=\"${Num.fixed(y(v), 1)}\"/>")
            sb.append("<text class=tick x=\"${l - 5}\" y=\"${Num.fixed(y(v) + 4, 1)}\" text-anchor=end>${Num.fixed(v, dec)}</text>")
            v += step
        }
        var lastYear = ""
        var lastX = -1e9
        var d = x0
        while (d <= x1) {
            val iso = EpochDays.toIso(d)
            if (iso.endsWith("-01-01") || d == x0) {
                val yr = iso.substring(0, 4)
                if (yr != lastYear && x(d) - lastX >= 34) {
                    lastYear = yr; lastX = x(d)
                    sb.append("<text class=tick x=\"${Num.fixed(x(d), 1)}\" y=\"${h - 6}\">$yr</text>")
                }
            }
            d++
        }
        tr.points.forEach { (dd, vv) -> sb.append("<circle class=pt cx=\"${Num.fixed(x(dd), 1)}\" cy=\"${Num.fixed(y(vv), 1)}\" r=1.8 />") }
        val path = StringBuilder()
        tr.rolling.forEachIndexed { i, (dd, vv) ->
            val move = i == 0 || dd - tr.rolling[i - 1].first > 28
            path.append(if (move) "M" else "L").append(Num.fixed(x(dd), 1)).append(',').append(Num.fixed(y(vv), 1))
        }
        sb.append("<path class=line d=\"$path\"/></svg>")
        return sb.toString()
    }

    private fun StringBuilder.fig(label: String, value: String, note: String) {
        append("<div class=fig><span class=lab>${esc(label)}</span><span class=val>${esc(value)}</span><span class=note>${esc(note)}</span></div>")
    }

    private fun StringBuilder.marker(m: MarkerSection) {
        append("<section class=band><h2>${esc(m.name)}</h2>")
        append("<p class=sub>${esc(m.description)}. ${m.blocks} overlapping 4-week blocks, about ${m.independentBlocks} independent")
        m.baselinePct?.let { append("; in a typical block it changed ${esc(Num.signed(it, 1))}%") }
        append(".</p>")
        if (m.blocks < 8) {
            append("<p class=empty>Not enough blocks yet. This needs at least 8, which is about 3 months of rides with this marker.</p></section>")
            return
        }
        val leads = m.typeEffects.filter { it.evidence.graded }
        val passing = m.correlations.filter { it.significant }
        if (m.madeByHardEfforts) {
            // The intervals produce this number, so it can't say which training worked: trend only.
            append("<p class=nothing>Shown as a trend only. ${esc(m.name)} comes from your hardest efforts, and interval sessions are where those efforts happen, so it would always favour intervals. It isn't used to judge which training worked.</p>")
            append("<details><summary>Show the block numbers anyway</summary>")
            correlations(m, m.correlations.take(8)); blocks(m)
            append("</details>")
        } else if (leads.isEmpty() && passing.isEmpty()) {
            // Nothing useful: say so in one line and keep the numbers out of the way.
            append("<p class=nothing>Nothing stands out for ${esc(m.name)} yet. No kind of training has a return per hour clear of the noise, and none of the ${m.featuresTested} training features passes the significance test.</p>")
            append("<details><summary>Show the numbers anyway</summary>")
            forest(m); correlations(m, m.correlations.take(8)); blocks(m)
            append("</details>")
        } else {
            forest(m)
            if (passing.isNotEmpty()) correlations(m, passing)
            append("<details><summary>More detail: all features tested, best and worst blocks</summary>")
            correlations(m, m.correlations.take(8)); blocks(m)
            append("</details>")
        }
        append("</section>")
    }

    private fun StringBuilder.forest(m: MarkerSection) {
        if (m.typeEffects.isNotEmpty()) {
            append("<h3>Return per hour of each kind of training</h3>")
            append("<p class=sub>Change in ${esc(m.name)} per hour spent on it in a 4-week block, holding the other kinds fixed. The line is the 95% confidence range: if it crosses zero, the data can't tell the effect from nothing.</p>")
            val scale = max(1.0, m.typeEffects.maxOf { abs(it.perHourPct) + it.ci95 }) * 1.05
            append("<div class=forest>")
            m.typeEffects.sortedByDescending { it.perHourPct }.forEach { t ->
                val lo = pos(t.perHourPct - t.ci95, scale); val hi = pos(t.perHourPct + t.ci95, scale); val c = pos(t.perHourPct, scale)
                val cls = when { !t.evidence.graded -> "unc"; t.perHourPct >= 0 -> "pos"; else -> "neg" }
                append("<div class=frow><span class=fl>${esc(t.label)}<small>${esc(Num.fixed(t.hoursPerBlock, 1))} h per block</small></span>")
                append("<span class=\"ftrack $cls\"><i class=zero></i><i class=ci style=\"left:${pc(lo)};width:${pc(hi - lo)}\"></i><i class=dot style=\"left:${pc(c)}\"></i></span>")
                append("<span class=fv>${esc(Num.signed(t.perHourPct, 1))}%<small>±${esc(Num.fixed(t.ci95, 1))}</small></span>")
                append("<span class=\"ev ${t.evidence.name.lowercase()}\">${esc(t.evidence.label)}</span></div>")
            }
            append("</div>")
        }
    }

    private fun StringBuilder.correlations(m: MarkerSection, rows: List<CorrelationRow>) {
        if (rows.isNotEmpty()) {
            append("<h3>Which training features went with gains</h3>")
            append("<p class=sub>${m.featuresTested} features tested. p is after correcting for testing them all; it needs to be under 0.05 to count.</p>")
            append("<div class=scroll><table><thead><tr><th>Feature</th><th>ρ</th><th>p</th><th>Most ⅓</th><th>Least ⅓</th></tr></thead><tbody>")
            rows.forEach { c ->
                append("<tr${if (c.significant) " class=sig" else ""}><td>${esc(c.feature)}${if (c.significant) " <span class=\"ev clear\">Passes</span>" else ""}</td>")
                append("<td>${esc(Num.signed(c.rho, 2))}</td><td>${esc(pFmt(c.pAdjusted))}</td>")
                append("<td>${esc(Num.signed(c.topThirdPct, 1))}%</td><td>${esc(Num.signed(c.bottomThirdPct, 1))}%</td></tr>")
            }
            append("</tbody></table></div>")
            append("<p class=sub>ρ is the rank correlation with the change in ${esc(m.name)} (−1 to +1). \"Most ⅓\" and \"Least ⅓\" are the average change in blocks with the most and least of each feature.</p>")
        }
    }

    private fun StringBuilder.blocks(m: MarkerSection) {
        if (m.best != null || m.worst != null) {
            append("<h3>Best and worst blocks</h3><div class=scroll><table class=blocks><thead><tr><th></th><th>Best</th><th>Worst</th></tr></thead><tbody>")
            val b = m.best; val w = m.worst
            row("Dates", b?.let { range(it.startDay, it.endDay) }, w?.let { range(it.startDay, it.endDay) })
            row("Change after", b?.let { Num.signed(it.responsePct, 1) + "%" }, w?.let { Num.signed(it.responsePct, 1) + "%" })
            row("Rides", b?.rides?.toString(), w?.rides?.toString())
            row("Hours", b?.let { Num.fixed(it.hours, 1) }, w?.let { Num.fixed(it.hours, 1) })
            row("TSS", b?.let { Num.fixed(it.tss, 0) }, w?.let { Num.fixed(it.tss, 0) })
            row("Fitness at start (CTL)", b?.let { Num.fixed(it.startCtl, 0) }, w?.let { Num.fixed(it.startCtl, 0) })
            row("Hours Z1–2 / Z3 / Z4 / Z5+", b?.let(::zones), w?.let(::zones))
            row("Sessions", b?.let(::sessions), w?.let(::sessions))
            append("</tbody></table></div>")
        }
    }

    /**
     * The ride-by-ride training-response model: one combined score from four ride measures.
     * Brief unless it found something: a finding gets the chart and per-measure table; "nothing
     * stands out" is one sentence, with the numbers folded away for anyone who wants them.
     */
    private fun StringBuilder.model(m: ResponseModelReport?, recent: ResponseModelReport? = null) {
        append("<section class=band id=model><h2>What the model learned</h2>")
        if (m == null) {
            append("<p class=empty>Not enough history yet: it needs about 5 months and 60 or more rides with power and heart rate.</p></section>")
            return
        }
        val found = m.responses.filter { it.evidence.graded }
        val early = m.responses.filter { it.evidence == Evidence.LEANING }
        if (found.isEmpty()) {
            append("<p class=nothing>Nothing clear yet. Across ${m.rides} rides, no kind of training came before better rides (efficiency, heart rate at the same power, drift) by more than chance would give. For one rider this usually takes 2 to 3 years of varied training.</p>")
            earlySigns(early, "across your history")
            recentLook(recent)
            append("<details><summary>Show the numbers anyway</summary>")
            modelNumbers(m, m.responses)
            append("</details></section>")
            return
        }
        append("<p class=sub>Ride by ride: which training in the previous 6 weeks came before better rides, judged by higher efficiency, lower heart rate at the same power, less drift and less power fade, after allowing for heat, indoor riding, intensity, ride length, climbing and how tired you were.</p>")
        modelNumbers(m, found + early)
        val rest = m.responses - found.toSet() - early.toSet()
        if (rest.isNotEmpty()) append("<p class=sub>No clear effect yet from: ${esc(rest.joinToString { ZoneDose.label(it.type).lowercase() })}.</p>")
        m.notes.filter { "not proof" !in it }.forEach { append("<p class=sub>${esc(it)}</p>") }
        recentLook(recent)
        append("</section>")
    }

    /** Early signs: shown so the rider sees what the data leans toward, labelled as not yet clear of chance. */
    private fun StringBuilder.earlySigns(rows: List<dev.cyclelab.core.response.TypeResponse>, where: String) {
        val up = rows.filter { it.scorePerHourWeek > 0 }
        val down = rows.filter { it.scorePerHourWeek < 0 }
        if (up.isEmpty() && down.isEmpty()) return
        append("<p class=early><span class=\"ev leaning\">Early sign</span> ")
        fun names(l: List<dev.cyclelab.core.response.TypeResponse>) = l.mapIndexed { i, t -> if (i == 0) ZoneDose.label(t.type) else ZoneDose.label(t.type).lowercase() }.joinToString(" and ")
        if (up.isNotEmpty()) append("${esc(names(up))} went with better rides $where. ")
        if (down.isNotEmpty()) append("${esc(names(down))} went with slightly worse ones. ")
        append("Not clear of chance yet, so the coach doesn't change your plan for ${if (rows.size == 1) "it" else "them"}.</p>")
    }

    /** The last 12 months on their own: a second look, so early signs at most. */
    private fun StringBuilder.recentLook(r: ResponseModelReport?) {
        if (r == null) return
        append("<h3>Last 12 months only</h3>")
        val early = r.responses.filter { it.evidence == Evidence.LEANING }
        if (early.isEmpty()) append("<p class=sub>Nothing stands out in your last 12 months on their own either (${r.rides} rides).</p>")
        else earlySigns(early, "in the last 12 months (${r.rides} rides)")
    }

    private fun StringBuilder.modelNumbers(m: ResponseModelReport, rows: List<dev.cyclelab.core.response.TypeResponse>) {
        append("<div class=figs>")
        fig("Rides used", m.rides.toString(), m.outcomeRides.entries.joinToString(" · ") { "${it.value} ${shortOutcome(it.key)}" })
        m.validation?.let { v ->
            fig("Tested on unseen weeks", "${v.folds}", "4-week periods; training mix ${if (v.skill > 0) "improved" else "did not improve"} predictions by ${Num.signed(v.skill * 100, 1)}%")
        }
        append("</div>")
        if (rows.isEmpty()) return
        append("<h3>Effect of more time in each zone</h3>")
        append("<p class=sub>Training is counted as time in each power zone, weighted by how hard it is: 1 hour aerobic counts the same as 15 minutes of sweet spot, 7.5 of threshold, 5 of VO2max or 4 anaerobic. The bars show the change in your combined ride score per extra aerobic-equivalent hour a week, kept up for about 6 weeks, so zones are compared for the same training load. Units are standard deviations of your ride-to-ride variation (+0.2 is a small but real lift). The line is the 95% range.</p>")
        val scale = maxOf(0.2, rows.maxOf { abs(it.scorePerHourWeek) + 1.96 * it.scoreStdErr }) * 1.05
        append("<div class=forest>")
        rows.forEach { t ->
            val ci = 1.96 * t.scoreStdErr
            val lo = pos(t.scorePerHourWeek - ci, scale); val hi = pos(t.scorePerHourWeek + ci, scale); val c = pos(t.scorePerHourWeek, scale)
            val cls = when { !t.evidence.graded -> "unc"; t.scorePerHourWeek >= 0 -> "pos"; else -> "neg" }
            append("<div class=frow><span class=fl>${esc(ZoneDose.label(t.type))}<small>${esc(Num.fixed(t.meanHoursPerWeek, 1))} h/week in zone</small></span>")
            append("<span class=\"ftrack $cls\"><i class=zero></i><i class=ci style=\"left:${pc(lo)};width:${pc(hi - lo)}\"></i><i class=dot style=\"left:${pc(c)}\"></i></span>")
            append("<span class=fv>${esc(Num.signed(t.scorePerHourWeek, 2))}<small>±${esc(Num.fixed(ci, 2))}</small></span>")
            append("<span class=\"ev ${t.evidence.name.lowercase()}\">${esc(t.evidence.label)}</span></div>")
        }
        append("</div>")

        val outs = m.outcomeRides.keys.toList()
        append("<h3>In each measure</h3>")
        append("<p class=sub>Per extra aerobic-equivalent hour a week. Better is up for efficiency and down for heart rate, drift and fade.</p>")
        append("<div class=scroll><table><thead><tr><th>Zone</th>")
        outs.forEach { append("<th>${esc(shortOutcome(it).replaceFirstChar { c -> c.uppercase() })}</th>") }
        append("</tr></thead><tbody>")
        rows.forEach { t ->
            append("<tr><td>${esc(ZoneDose.label(t.type))}</td>")
            outs.forEach { o ->
                val v = t.perOutcome[o]
                val text = when {
                    v == null -> "–"
                    o == Outcome.EFFICIENCY -> t.efficiencyPctPerHourWeek?.let { Num.signed(it, 1) + "%" } ?: Num.signed(v, 3)
                    o == Outcome.HR_AT_POWER -> Num.signed(v, 1) + " bpm"
                    o == Outcome.DECOUPLING -> Num.signed(v, 1) + " pts"
                    o == Outcome.POWER_AT_HR -> Num.signed(v, 1) + " W"
                    o == Outcome.SPEED_PER_HR -> Num.signed(v, 2)
                    else -> Num.signed(v, 1) + " W/h"
                }
                append("<td>${esc(text)}</td>")
            }
            append("</tr>")
        }
        append("</tbody></table></div>")
        val credit = rows.filter { abs(it.contribution12w) >= 0.02 }.sortedByDescending { abs(it.contribution12w) }
        if (m.scoreChange12w != null && credit.isNotEmpty()) {
            append("<p class=sub>Over the last 12 weeks the model credits: ${esc(credit.joinToString("; ") { "${ZoneDose.label(it.type).lowercase()} ${Num.signed(it.contribution12w, 2)}" })}.</p>")
        }
    }

    private fun shortOutcome(o: Outcome) = when (o) {
        Outcome.EFFICIENCY -> "efficiency"
        Outcome.HR_AT_POWER -> "HR at power"
        Outcome.DECOUPLING -> "drift"
        Outcome.POWER_FADE -> "power fade"
        Outcome.POWER_AT_HR -> "power at HR"
        Outcome.SPEED_PER_HR -> "speed per heartbeat"
    }

    private fun StringBuilder.row(label: String, a: String?, b: String?) {
        append("<tr><th>${esc(label)}</th><td>${esc(a ?: "–")}</td><td>${esc(b ?: "–")}</td></tr>")
    }

    private fun zones(b: TrainingBlock): String {
        val z = b.powerZoneHours
        fun s(from: Int, to: Int) = (from..to).sumOf { z.getOrElse(it) { 0.0 } }
        return listOf(s(0, 1), s(2, 2), s(3, 3), s(4, 6)).joinToString(" / ") { Num.fixed(it, 1) }
    }

    private fun sessions(b: TrainingBlock): String =
        b.sessionCounts.entries.sortedByDescending { it.value }.joinToString(", ") { (t, n) -> "$n× ${label(t)}" }

    private fun label(t: SessionType) = t.label.lowercase()

    private fun pFmt(p: Double): String = when {
        p >= 0.995 -> "1"
        p < 0.001 -> "<0.001"
        p < 0.01 -> Num.fixed(p, 3)
        else -> Num.fixed(p, 2)
    }

    /** 0..1 position of [v] on a symmetric axis −scale..+scale. */
    private fun pos(v: Double, scale: Double) = ((v / scale + 1) / 2).coerceIn(0.0, 1.0)
    private fun pc(f: Double) = Num.fixed(f * 100, 2) + "%"

    private val MON = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private fun monthYear(day: Long): String { val iso = EpochDays.toIso(day); return MON[iso.substring(5, 7).toInt() - 1] + " " + iso.substring(0, 4) }
    private fun dayMonthYear(day: Long): String = EpochDays.dayMonth(day) + " " + EpochDays.toIso(day).substring(0, 4)
    private fun range(a: Long, b: Long) = "${dayMonthYear(a)} – ${dayMonthYear(b)}"

    private fun eftpChart(pts: List<Pair<Long, Double>>, best: TrainingBlock?, worst: TrainingBlock?): String {
        val w = 720.0; val h = 260.0; val l = 44.0; val rgt = 12.0; val t = 12.0; val b = 28.0
        val x0 = pts.first().first; val x1 = max(pts.last().first, x0 + 1)
        val vals = pts.map { it.second }
        val step = niceStep((vals.max() - vals.min()).coerceAtLeast(20.0) / 4)
        val lo = kotlin.math.floor(vals.min() / step) * step; val hi = kotlin.math.ceil(vals.max() / step) * step
        fun x(d: Long) = l + (d - x0).toDouble() / (x1 - x0) * (w - l - rgt)
        fun y(v: Double) = t + (1 - (v - lo) / (hi - lo).coerceAtLeast(1.0)) * (h - t - b)
        val sb = StringBuilder("<svg viewBox=\"0 0 ${w.toInt()} ${h.toInt()}\" role=img aria-label=\"eFTP over time\">")
        fun band(bl: TrainingBlock?, cls: String) {
            if (bl == null) return
            val a = x(bl.startDay.coerceIn(x0, x1)); val e = x(bl.endDay.coerceIn(x0, x1))
            sb.append("<rect class=$cls x=\"${Num.fixed(a, 1)}\" y=\"$t\" width=\"${Num.fixed(max(2.0, e - a), 1)}\" height=\"${Num.fixed(h - t - b, 1)}\"/>")
        }
        band(best, "bpos"); band(worst, "bneg")
        var v = lo
        while (v <= hi + 1e-9) {
            sb.append("<line class=grid x1=\"$l\" x2=\"${w - rgt}\" y1=\"${Num.fixed(y(v), 1)}\" y2=\"${Num.fixed(y(v), 1)}\"/>")
            sb.append("<text class=tick x=\"${l - 6}\" y=\"${Num.fixed(y(v) + 4, 1)}\" text-anchor=end>${Num.fixed(v, 0)}</text>")
            v += step
        }
        // Calendar-aligned ticks: every 1/2/3/6 months so labels don't crowd.
        val spanMonths = ((x1 - x0) / 30.44).toInt().coerceAtLeast(1)
        val every = listOf(1, 2, 3, 6, 12).first { spanMonths / it <= 6 }
        var d = x0
        var lastMonth = ""
        while (d <= x1) {
            val iso = EpochDays.toIso(d)
            val key = iso.substring(0, 7)
            if (iso.endsWith("-01") && key != lastMonth && (iso.substring(5, 7).toInt() - 1) % every == 0) {
                lastMonth = key
                sb.append("<text class=tick x=\"${Num.fixed(x(d), 1)}\" y=\"${h - 8}\" text-anchor=middle>${esc(monthYear(d))}</text>")
            }
            d++
        }
        // Break the line across gaps of more than 28 days.
        val path = StringBuilder()
        pts.forEachIndexed { i, (dd, vv) ->
            val move = i == 0 || dd - pts[i - 1].first > 28
            path.append(if (move) "M" else "L").append(Num.fixed(x(dd), 1)).append(',').append(Num.fixed(y(vv), 1))
        }
        sb.append("<path class=line d=\"$path\"/>")
        val (ld, lv) = pts.last()
        sb.append("<circle class=end cx=\"${Num.fixed(x(ld), 1)}\" cy=\"${Num.fixed(y(lv), 1)}\" r=4 />")
        sb.append("<text class=lbl x=\"${Num.fixed(x(ld) - 8, 1)}\" y=\"${Num.fixed(y(lv) - 10, 1)}\" text-anchor=end>${Num.fixed(lv, 0)} W</text>")
        sb.append("</svg>")
        return sb.toString()
    }

    private fun niceStep(raw: Double): Double {
        val mag = 10.0.pow(kotlin.math.floor(kotlin.math.log10(raw)))
        return listOf(1.0, 2.0, 5.0, 10.0).map { it * mag }.first { it >= raw }
    }

    private fun StringBuilder.recovery(c: RecoveryCost) {
        append("<section class=band><h2>Recovery cost and rebound</h2>")
        append("<p class=sub>How your morning readings moved over the week after each kind of session, compared with your own normal (the median of the previous ${c.baselineDays} days). ")
        append("Every session in the previous 7 days is accounted for at once, so back-to-back sessions are separated rather than double-counted. ")
        append("Unlike fitness, these react overnight, so every single session counts.</p>")
        if (c.hasHrv) curveTable("HRV", "%", c.hrv, c.hrvMornings, higherIsBetter = true)
        if (c.hasRestingHr) curveTable("Resting heart rate", " bpm", c.restingHr, c.rhrMornings, higherIsBetter = false)
        append("<p class=sub>Each cell: the effect of one session on that morning, ± its 95% range. ")
        append("<span class=keyneg>Orange</span> = clearly worse than normal, <span class=keypos>blue</span> = clearly better (a rebound), grey = within the noise. ")
        append("A type needs at least ${Estimate.MIN_N} sessions before it can count as clear, and the ranges allow for bad weeks running together. ")
        append("Sleep, alcohol, illness and stress move these readings too, and a rebound can partly be the easy days you usually take after a hard one.</p>")
        append("</section>")
    }

    private fun StringBuilder.curveTable(title: String, unit: String, curves: List<ResponseCurve>, mornings: Int, higherIsBetter: Boolean) {
        append("<h3>${esc(title)}</h3>")
        val (shown, quiet) = curves.partition { cv -> cv.lags.any { it.clear } }
        if (shown.isEmpty()) {
            append("<p class=nothing>No clear change in your ${esc(title.lowercase())} after any kind of session yet ($mornings mornings).</p>")
            append("<details><summary>Show the numbers anyway</summary>")
            curveRows(unit, curves, higherIsBetter)
            append("</details>")
            return
        }
        append("<p class=sub>$mornings mornings.</p>")
        curveRows(unit, shown, higherIsBetter)
        if (quiet.isNotEmpty()) {
            append("<p class=sub>No clear change after ${esc(quiet.joinToString(", ") { it.type.label.lowercase() })}.</p>")
            append("<details><summary>Show those too</summary>")
            curveRows(unit, quiet, higherIsBetter)
            append("</details>")
        }
    }

    private fun StringBuilder.curveRows(unit: String, curves: List<ResponseCurve>, higherIsBetter: Boolean) {
        append("<div class=scroll><table class=recov><thead><tr><th>After</th>")
        RecoveryCostAnalyzer.LAG_LABELS.forEach { append("<th>${esc(it)}</th>") }
        append("<th>Pattern</th></tr></thead><tbody>")
        curves.forEach { cv ->
            append("<tr><td>${esc(cv.type.label)}<small> · ${cv.sessions}</small></td>")
            cv.lags.forEach { e ->
                val worse = if (higherIsBetter) e.mean < 0 else e.mean > 0
                val cls = when { !e.clear -> "unc"; worse -> "neg"; else -> "pos" }
                val ci = if (e.ci95.isFinite()) "±" + Num.fixed(e.ci95, 1) else ""
                append("<td class=$cls>${esc(Num.signed(e.mean, 1))}$unit <small>${esc(ci)}</small></td>")
            }
            val sign = if (higherIsBetter) 1 else -1
            val dip = cv.lags.take(3).any { it.clear && it.mean * sign < 0 }
            val up = cv.lags.drop(1).any { it.clear && it.mean * sign > 0 }
            val pattern = when {
                dip && up -> "Dip, then rebound"
                dip -> "Dip, back to normal"
                up -> "Rebound"
                else -> "No clear change"
            }
            append("<td>${esc(pattern)}</td></tr>")
        }
        append("</tbody></table></div>")
    }

    fun esc(s: String): String = buildString(s.length) {
        s.forEach { c ->
            when (c) {
                '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;")
                '"' -> append("&quot;"); '\'' -> append("&#39;"); else -> append(c)
            }
        }
    }

    private const val HEAD = """<!doctype html><html lang=en><head><meta charset=utf-8>
<meta name=viewport content="width=device-width,initial-scale=1">
<title>Training response report</title>
<style>
:root{color-scheme:light dark;--bg:#fff;--ink:#14212b;--mut:#5a6873;--rule:#dfe4e8;--soft:#f3f6f8;--pos:#1f6fb4;--neg:#c75b12;--posb:rgba(31,111,180,.13);--negb:rgba(199,91,18,.13)}
@media(prefers-color-scheme:dark){:root{--bg:#10171c;--ink:#e8eef2;--mut:#9aa8b2;--rule:#2a353d;--soft:#18222a;--pos:#6fb1ec;--neg:#f0954f;--posb:rgba(111,177,236,.16);--negb:rgba(240,149,79,.16)}}
*{box-sizing:border-box;min-width:0}
body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.55 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;overflow-x:clip}
main{max-width:920px;margin:0 auto}
.band{padding:28px max(4vw,16px)}
section.band{border-top:1px solid var(--rule)}
.kicker{margin:0 0 8px;color:var(--mut);font-size:14px}
h1{font-size:clamp(24px,4.2vw,34px);line-height:1.15;letter-spacing:-.015em;margin:0 0 20px;font-weight:700}
h2{font-size:24px;margin:0 0 4px;letter-spacing:-.01em}
h3{font-size:17px;margin:22px 0 4px}
.sub{color:var(--mut);font-size:14px;margin:0 0 10px}
.empty{color:var(--mut)}
.figs{display:grid;grid-template-columns:repeat(auto-fit,minmax(9.5em,1fr));gap:12px;margin-bottom:18px}
.fig{display:flex;flex-direction:column;padding:10px 12px;background:var(--soft);border-radius:8px}
.fig .lab{font-size:13px;color:var(--mut)}
.fig .val{font-size:26px;font-weight:700;font-variant-numeric:tabular-nums;white-space:nowrap}
.fig .note{font-size:13px;color:var(--mut)}
figure{margin:0}
svg{width:100%;height:auto;display:block}
svg text{font-size:12px;fill:var(--mut)}
svg .lbl{fill:var(--ink);font-weight:700;font-size:13px}
.grid{stroke:var(--rule);stroke-width:1}
.line{fill:none;stroke:var(--ink);stroke-width:2.2;stroke-linejoin:round}
.end{fill:var(--ink)}
.bpos{fill:var(--posb)}.bneg{fill:var(--negb)}
figcaption{font-size:13px;color:var(--mut);margin-top:6px}
.keypos{color:var(--pos);font-weight:600}.keyneg{color:var(--neg);font-weight:600}
.forest{display:flex;flex-direction:column;gap:10px;margin-top:8px}
.frow{display:grid;grid-template-columns:minmax(0,11em) minmax(0,1fr) 5.2em 5.6em;gap:10px;align-items:center}
.fl{font-size:15px;line-height:1.25}.fl small,.fv small{display:block;font-size:13px;color:var(--mut)}
.fv{font-variant-numeric:tabular-nums;text-align:right;white-space:nowrap;font-weight:600}
.ftrack{position:relative;height:26px}
.ftrack i{position:absolute;display:block}
.ftrack .zero{left:50%;top:0;bottom:0;width:1px;background:var(--mut)}
.ftrack .ci{top:11px;height:4px;border-radius:2px;background:currentColor;opacity:.45}
.ftrack .dot{top:6px;width:14px;height:14px;margin-left:-7px;border-radius:50%;background:currentColor}
.ftrack.pos{color:var(--pos)}.ftrack.neg{color:var(--neg)}.ftrack.unc{color:var(--mut)}
.ev{display:inline-block;font-size:13px;padding:1px 8px;border-radius:10px;border:1px solid var(--rule);color:var(--mut);text-align:center;white-space:nowrap}
.ev.clear{border-color:var(--pos);color:var(--pos);font-weight:600}
.ev.possible{border-color:var(--pos);color:var(--pos)}
.ev.leaning{border-style:dashed;border-color:var(--pos);color:var(--pos)}.early{margin:8px 0}
.scroll{overflow-x:auto}
table{border-collapse:collapse;width:100%;font-size:14px;font-variant-numeric:tabular-nums}
th,td{text-align:left;padding:7px 8px;border-bottom:1px solid var(--rule);vertical-align:top}
thead th{color:var(--mut);font-weight:600;font-size:13px}
tbody th{font-weight:500;color:var(--mut)}
td:not(:first-child){white-space:nowrap}
table.blocks td{white-space:normal}
tr.sig td{font-weight:600}
.trust{padding-left:0;list-style:none;margin:0}
.trust li{padding:10px 0 10px 18px;border-bottom:1px solid var(--rule);position:relative}
.trust li::before{content:"";position:absolute;left:0;top:18px;width:8px;height:8px;border-radius:50%}
.trust li.ok::before{background:var(--pos)}.trust li.warn::before{background:var(--neg)}
.recov td small{font-weight:400;color:var(--mut)}
.recov td.neg{color:var(--neg);font-weight:600}.recov td.pos{color:var(--pos);font-weight:600}.recov td.unc{color:var(--ink)}.recov td.na{color:var(--mut)}
.nothing{font-size:17px;margin:8px 0 12px}
details{margin-top:10px}
summary{cursor:pointer;color:var(--pos);font-weight:600;padding:6px 0}
.method{padding-left:20px;color:var(--mut);font-size:15px}
.method li{margin-bottom:6px}
.lede{font-size:19px;color:var(--mut);margin:0 0 18px;max-width:46em}
.loose{color:var(--neg);font-weight:700}
.warnbox{border-left:3px solid var(--neg);padding:6px 12px;background:var(--negb);font-size:15px}
.finding{border-left:3px solid var(--pos);padding:2px 0 2px 14px;margin:14px 0}
.finding h3{margin:0 0 4px}.finding p{margin:0}
.legend{display:flex;flex-wrap:wrap;gap:14px;font-size:13px;color:var(--mut);margin:6px 0 8px}
.legend i{display:inline-block;width:12px;height:12px;border-radius:3px;margin-right:6px;vertical-align:-2px}
.multiples{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,300px),1fr));gap:18px}
.multiples h3{margin:6px 0 2px;font-size:15px}.multiples h3 small{font-weight:400;color:var(--mut)}
.pt{fill:var(--mut);opacity:.35}
footer{color:var(--mut);font-size:13px;border-top:1px solid var(--rule)}
@media(max-width:600px){.frow{grid-template-columns:minmax(0,1fr) 4.8em 5.2em;row-gap:2px}.ftrack{grid-column:1/-1;grid-row:2}table{font-size:13px}th,td{padding:6px 4px}}
</style></head><body>"""
}
