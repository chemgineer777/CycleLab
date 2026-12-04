package dev.cyclelab.core

import dev.cyclelab.core.util.EpochDays
import dev.cyclelab.core.util.Num
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PortableTest {
    @Test
    fun epochDaysMatchJavaTimeAcrossCenturiesAndLeapYears() {
        var d = LocalDate.of(1899, 12, 25)
        while (d.isBefore(LocalDate.of(2104, 3, 5))) {
            val e = d.toEpochDay()
            assertEquals(d.toString(), EpochDays.toIso(e))
            assertEquals(e, EpochDays.fromIso(d.toString()))
            assertEquals(d.dayOfWeek.value, EpochDays.dayOfWeek(e))
            d = d.plusDays(13)
        }
        assertEquals(LocalDate.of(2026, 12, 4).toEpochDay(), EpochDays.fromIso("2026-12-04T07:30:00"))
        assertEquals("Fri 4 Dec", EpochDays.short(LocalDate.of(2026, 12, 4).toEpochDay()))
        assertEquals(LocalDate.of(2026, 11, 30).toEpochDay(), EpochDays.weekStart(LocalDate.of(2026, 12, 4).toEpochDay()))
    }

    @Test
    fun invalidDatesAreRejected() {
        listOf("2026-02-29", "2026-13-01", "2026-00-10", "26-1-1", "", "2026/01/01", "2026-04-31").forEach { assertNull(EpochDays.fromIso(it), it) }
        assertEquals(LocalDate.of(2024, 2, 29).toEpochDay(), EpochDays.fromIso("2024-02-29"))
    }

    @Test
    fun numberFormatting() {
        assertEquals("3.1", Num.fixed(3.14159, 1))
        assertEquals("-2.50", Num.fixed(-2.5, 2))
        assertEquals("0.0", Num.fixed(-0.04, 1))
        assertEquals("10", Num.fixed(9.6, 0))
        assertEquals("0", Num.fixed(-0.3, 0))
        assertEquals("+3", Num.signed(3.2))
        assertEquals("-3", Num.signed(-3.2))
        assertEquals("0", Num.signed(-0.2))
        assertEquals("+0.5", Num.signed(0.5, 1))
        assertEquals("6", Num.h1(6.0))
        assertEquals("6.5", Num.h1(6.5))
    }
}
