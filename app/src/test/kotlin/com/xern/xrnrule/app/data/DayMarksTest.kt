package com.xern.xrnrule.app.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** When the phone was first and last used in a day, and how often it was picked up. */
class DayMarksTest {
    private val zone = ZoneId.of("Australia/Sydney")
    private val date = LocalDate.of(2026, 11, 19)
    private fun at(hour: Int, minute: Int = 0, day: LocalDate = date) = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun useAfterMidnightIsTheNightBeforesNotTheMornings() {
        val marks = DayMarks.of(date, zone, listOf(at(0, 20) to at(1, 5), at(7, 10) to at(7, 15), at(22) to at(22, 40)), listOf(at(0, 19), at(7, 10), at(22)))
        assertEquals(DayMarks(pickups = 3, firstMs = at(7, 10), lastMs = at(22, 40)), marks)
    }

    @Test
    fun useRunningThroughTheEdgesIsCutThere() {
        val marks = DayMarks.of(date, zone, listOf(at(3, 30) to at(4, 30), at(23, 50) to at(0, 10, date.plusDays(1))), listOf(at(23, 50, date.minusDays(1)), at(0, 5, date.plusDays(1))))
        assertEquals("only this day's", 0, marks.pickups)
        assertEquals(at(4), marks.firstMs)
        assertEquals(at(0, 0, date.plusDays(1)) - 1, marks.lastMs)
    }

    @Test
    fun aDayNotUsedHasNone() {
        assertEquals(DayMarks(), DayMarks.of(date, zone, emptyList(), emptyList()))
        assertEquals("asleep by two, never up", DayMarks(0, 0, at(1)), DayMarks.of(date, zone, listOf(at(0) to at(1)), emptyList()))
    }
}
