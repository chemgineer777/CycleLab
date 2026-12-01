package dev.cyclelab.core.scale

import java.io.File
import kotlin.test.Test

/**
 * Not a check: writes a large fabricated Garmin export for tools/scale/cli-big-export.sh, which runs the CLI on it
 * with a capped heap. Runs only when CYCLELAB_BIG_EXPORT_DIR is set.
 */
class BigExportWriter {
    @Test fun writeBigExport() {
        val dir = System.getenv("CYCLELAB_BIG_EXPORT_DIR") ?: return
        val rides = System.getenv("CYCLELAB_BIG_EXPORT_RIDES")?.toInt() ?: 1500
        val root = File(dir).apply { deleteRecursively(); mkdirs() }
        val m = GarminExport.build(root, rides = rides, rideSeconds = 3 * 3600, extraLargeRides = false)
        File(root, "manifest.txt").writeText(m.toString())
        println(m)
    }
}
