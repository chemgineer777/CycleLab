package dev.cyclelab.app.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import dev.cyclelab.core.fitness.FitnessReport
import dev.cyclelab.core.report.ResponseReport
import dev.cyclelab.core.report.ResponseReportBuilder
import dev.cyclelab.core.report.ResponseReportHtml
import java.io.File
import java.time.LocalDate

/** The training response report, built on the phone from the current analysis (no AI, no network). */
object TrainingReport {
    const val FILE_NAME = "training-response-report.html"

    fun build(report: FitnessReport?): ResponseReport? = report?.let(ResponseReportBuilder::build)

    fun html(r: ResponseReport): String = ResponseReportHtml.render(r, LocalDate.now().toEpochDay())

    /** Writes the report to the cache and returns a share sheet for it (as a file, plus the verdict as text). */
    fun shareIntent(context: Context, r: ResponseReport): Intent {
        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        val file = File(dir, FILE_NAME)
        file.writeText(html(r))
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.reports", file)
        val send = Intent(Intent.ACTION_SEND).setType("text/html")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "Training response report")
            .putExtra(Intent.EXTRA_TEXT, r.verdict)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, "Share report")
    }
}

/** Shows the same self-contained HTML page that Share sends. Scripts are off: the page has none. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ReportScreen(report: FitnessReport?) {
    val html = remember(report) { TrainingReport.build(report)?.let(TrainingReport::html) }
    if (html == null) { Text("Import rides to see your training response report.", Modifier.padding(24.dp)); return }
    AndroidView(
        modifier = Modifier.fillMaxSize().testTag("report-webview"),
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
            }
        },
        update = { view ->
            if (view.tag != html) { view.tag = html; view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null) }
        },
    )
}
