package dev.cyclelab.core.sync

import com.garmin.fit.Sport
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * ~2.7 years of fabricated intervals.icu activities relative to [today], plus awkward cases:
 * rides exactly on every backfill window boundary (first and last second of the day), on
 * [historyFrom] and the day before it, gzipped and plain FIT, non-cycling types, an e-bike, a "Ride"
 * that is really a run, a corrupt file, a duplicate, Strava-sourced 403/422, a 429 with Retry-After.
 */
class FakeSeason(val today: LocalDate, val historyFrom: LocalDate = today.minusDays(730), chunkDays: Int = 120, initialRecentDays: Int = 30) {
    val activities = ArrayList<FakeActivity>()
    private var next = 1000
    private val types = listOf("Ride", "VirtualRide", "GravelRide")

    fun ride(
        start: LocalDateTime,
        type: String = "Ride",
        gzip: Boolean = next % 2 == 0,
        id: String = "i${next++}",
        sport: Sport = Sport.CYCLING,
        file: Resp = Resp.ok(FakeFit.activity(start, sport, gzip)),
    ): FakeActivity = FakeActivity(id, type, start, file).also { activities += it }

    init {
        // Regular rides every 3 days, back to ~2.7 years ago (some before historyFrom).
        var d = 0L
        while (d <= 1000) {
            ride(today.minusDays(d).atTime(6 + (d % 12).toInt(), (d * 7 % 60).toInt()), type = types[(d / 3 % 3).toInt()])
            d += 3
        }
        // Rides on every window boundary, first and last second of the day.
        val recentFrom = today.minusDays(initialRecentDays.toLong())
        var b = recentFrom
        while (b.isAfter(historyFrom)) {
            ride(b.atTime(0, 0, 30)); ride(b.atTime(23, 59, 10))
            b = b.minusDays(chunkDays.toLong())
        }
        ride(historyFrom.atTime(0, 0, 5)); ride(historyFrom.atTime(23, 59, 59))
        ride(historyFrom.minusDays(1).atTime(23, 59, 59)) // out of range by one second
        ride(today.plusDays(1).atTime(0, 30)) // server time zone ahead of ours
    }

    // ---- special cases -------------------------------------------------------------------------
    val run = FakeActivity("i2001", "Run", today.minusDays(40).atTime(18, 1), Resp.ok(FakeFit.activity(today.minusDays(40).atTime(18, 1), Sport.RUNNING))).also { activities += it }
    val ebike = FakeActivity("i2002", "EBikeRide", today.minusDays(41).atTime(18, 2), Resp.ok(FakeFit.activity(today.minusDays(41).atTime(18, 2)))).also { activities += it }
    val rideThatIsARun = FakeActivity("i2003", "Ride", today.minusDays(200).atTime(18, 3), Resp.ok(FakeFit.activity(today.minusDays(200).atTime(18, 3), Sport.RUNNING, gzip = true))).also { activities += it }
    val corrupt = FakeActivity("i2004", "Ride", today.minusDays(300).atTime(18, 4), Resp.ok("this is not a FIT file at all".repeat(20).toByteArray())).also { activities += it }
    val duplicateOf: FakeActivity = activities.first { it.id == "i1010" }
    val duplicate = FakeActivity("i2005", "Ride", duplicateOf.start,
        Resp.ok(FakeFit.activity(duplicateOf.start, gzip = !(duplicateOf.id.removePrefix("i").toInt() % 2 == 0)))).also { activities += it }
    val strava403 = FakeActivity("i2006", "Ride", today.minusDays(10).atTime(18, 6), Resp.status(403, "Strava activities are not available via the API")).also { activities += it }
    val strava422 = FakeActivity("i2007", "Ride", today.minusDays(500).atTime(18, 7), Resp.status(422, "Strava activity")).also { activities += it }
    val rateLimited = FakeActivity("i2008", "Ride", today.minusDays(5).atTime(18, 8), Resp.ok(FakeFit.activity(today.minusDays(5).atTime(18, 8))),
        ArrayDeque(listOf(Resp.status(429, "slow down", mapOf("Retry-After" to "2"))))).also { activities += it }
    val gravel = FakeActivity("i2010", "GravelRide", today.minusDays(600).atTime(18, 10), Resp.ok(FakeFit.activity(today.minusDays(600).atTime(18, 10), gzip = true))).also { activities += it }
    val mtb = FakeActivity("i2011", "MountainBikeRide", today.minusDays(610).atTime(18, 11), Resp.ok(FakeFit.activity(today.minusDays(610).atTime(18, 11)))).also { activities += it }

    val cyclingTypes = setOf("Ride", "VirtualRide", "GravelRide", "MountainBikeRide")

    fun inRange(a: FakeActivity, from: LocalDate = historyFrom, to: LocalDate = today.plusDays(1)) = !a.date.isBefore(from) && !a.date.isAfter(to)

    /** Remote ids the sync should attempt to download. */
    fun expectedAttempts(from: LocalDate = historyFrom, to: LocalDate = today.plusDays(1)) =
        activities.filter { it.type in cyclingTypes && inRange(it, from, to) }.map { it.id }.toSet()

    /** FitParser ride ids that should end up imported. */
    fun expectedRides(from: LocalDate = historyFrom, to: LocalDate = today.plusDays(1)) =
        activities.filter { it.type in cyclingTypes && inRange(it, from, to) && it.id !in setOf("i2003", "i2004", "i2005", "i2006", "i2007") }
            .map { FakeFit.rideIdFor(it.start) }.toSet()

    fun installOn(server: FakeIntervalsIcu) = activities.forEach(server::add)
}
