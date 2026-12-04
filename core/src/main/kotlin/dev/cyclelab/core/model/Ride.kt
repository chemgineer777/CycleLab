package dev.cyclelab.core.model

import java.time.Instant

/**
 * One ride, resampled to a regular 1 Hz "moving" timeline.
 *
 * Index i is the i-th recorded second. Pauses (auto-pause / stopped recording, i.e. gaps in
 * the FIT record stream longer than [dev.cyclelab.core.fit.FitParser.MAX_FILL_GAP_SEC]) are
 * removed, so the arrays are contiguous riding time. [elapsedSec] keeps the wall-clock offset
 * from the start of the ride for each sample, which matters for fatigue analysis.
 *
 * Missing values: power and cadence missing -> 0 (coasting); hr missing -> 0 (treat as no data);
 * float streams missing -> NaN. A whole stream is null when the sensor was absent.
 */
class RideStreams(
    val elapsedSec: IntArray,
    val power: IntArray?,
    val heartRate: IntArray?,
    val cadence: IntArray?,
    val speed: FloatArray?,        // m/s
    val altitude: FloatArray?,     // m
    val temperature: FloatArray?,  // deg C (device sensor - biased by sun/body heat, but useful for trends)
) {
    val size: Int get() = elapsedSec.size
    val hasPower: Boolean get() = power != null && power.any { it > 0 }
    val hasHeartRate: Boolean get() = heartRate != null && heartRate.count { it > 0 } > size / 2
}

/** Values the device itself recorded about the athlete, when present in the FIT file. */
data class DeviceReportedProfile(
    val weightKg: Double? = null,
    val ftp: Int? = null,
    val maxHr: Int? = null,
    val thresholdHr: Int? = null,
    val vo2Max: Double? = null,       // Garmin's own VO2max estimate (MaxMetData message), if written
)

class Ride(
    /** Stable id derived from the start time, so the same activity imported twice dedupes. */
    val id: String,
    val startTime: Instant,
    val sport: String,
    val subSport: String,
    val indoor: Boolean,
    val streams: RideStreams,
    val totalDistanceM: Double?,
    val totalAscentM: Double?,
    val totalElapsedSec: Int,
    val device: DeviceReportedProfile,
    /** Local time offset where the ride happened (from the device), if recorded. */
    val utcOffsetSec: Int? = null,
    /** The power meter (or smart trainer) that measured power, if the file says. */
    val powerSource: PowerSource? = null,
)

/** A power-measuring sensor: [id] is stable across rides (maker + serial), [name] is for people. */
data class PowerSource(val id: String, val name: String)
