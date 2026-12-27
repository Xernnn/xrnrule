package com.xern.xrnrule.domain

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class HoursDayTest {
    @Test
    fun aDaysStretchesAreMergedAndRunOverMidnight() {
        val nights = Schedule((1..5).toSet(), TimeWindow(22 * 60, 7 * 60), listOf(DayWindow(setOf(1), TimeWindow(6 * 60, 9 * 60))))
        assertEquals(listOf(6 * 60 to 9 * 60, 22 * 60 to 1440), Hours.day(nights, 1)) // Sunday night isn't one
        assertEquals(listOf(0 to 7 * 60, 22 * 60 to 1440), Hours.day(nights, 2))
        assertEquals(listOf(0 to 7 * 60), Hours.day(nights, 6))
        assertEquals(emptyList<Pair<Int, Int>>(), Hours.day(nights, 7))
        assertEquals(listOf(0 to 1440), Hours.day(Schedule.ALWAYS, 3))
    }

    /** Any schedule: the days' stretches together are the week's minutes ([Hours.week]), apart and in order. */
    @Test
    fun sevenDaysMakeTheWeek() {
        val random = Random(28)
        fun window() = TimeWindow(random.nextInt(0, 24) * 60, random.nextInt(0, 25) * 60)
        fun days() = (1..7).filter { random.nextBoolean() }.toSet()
        repeat(300) {
            val s = Schedule(days(), window().takeIf { random.nextInt(8) > 0 }, List(random.nextInt(3)) { DayWindow(days(), window()) })
            val minutes = (1..7).flatMap { day ->
                val spans = Hours.day(s, day)
                spans.zipWithNext().forEach { (a, b) -> assert(a.second < b.first) { "$s: $spans" } }
                spans.flatMap { (from, to) -> (from until to).map { (day - 1) * 1440 + it } }
            }
            assertEquals("$s", Hours.week(s), minutes.toSet())
        }
    }
}
