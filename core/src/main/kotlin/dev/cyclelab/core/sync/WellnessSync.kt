package dev.cyclelab.core.sync

import dev.cyclelab.core.wellness.WellnessDay
import dev.cyclelab.core.wellness.WellnessSource
import dev.cyclelab.core.wellness.mergeWellness

/**
 * Downloads daily wellness data. Each run re-fetches the last two weeks (devices sync late and
 * values get revised), then backfills history a year per request toward the history start,
 * checkpointing the cursor so an interrupted backfill resumes. Wellness is optional: a failure is
 * recorded in [SyncState.wellnessError] and never stops ride sync.
 */
object WellnessSync {
    const val RECENT_DAYS = 14
    private const val CHUNK_DAYS = 365
    private const val MAX_CHUNKS_PER_RUN = 6

    data class Result(val days: List<WellnessDay>, val state: SyncState, val fetched: Int)

    fun run(source: WellnessSource, stored: List<WellnessDay>, state: SyncState, today: Long, historyFromDay: Long): Result {
        var days = stored
        var st = state.copy(wellnessError = null)
        var fetched = 0
        try {
            val recentFrom = maxOf(today - RECENT_DAYS, historyFromDay)
            val recent = source.listWellness(recentFrom, today + 1)
            fetched += recent.size
            days = mergeWellness(days, recent)
            st = st.copy(wellnessBackfilledToDay = st.wellnessBackfilledToDay ?: recentFrom)
            var chunks = 0
            while ((st.wellnessBackfilledToDay ?: 0) > historyFromDay && chunks < MAX_CHUNKS_PER_RUN) {
                val cursor = st.wellnessBackfilledToDay!!
                val from = maxOf(historyFromDay, cursor - CHUNK_DAYS)
                val got = source.listWellness(from, cursor - 1)
                fetched += got.size
                days = mergeWellness(days, got)
                st = st.copy(wellnessBackfilledToDay = from)
                chunks++
            }
        } catch (e: Exception) {
            st = st.copy(wellnessError = e.message ?: e::class.simpleName ?: "Wellness download failed")
        }
        return Result(days, st, fetched)
    }
}
