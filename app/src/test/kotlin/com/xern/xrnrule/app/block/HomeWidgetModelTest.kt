package com.xern.xrnrule.app.block

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.TimeWindow
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class HomeWidgetModelTest {

    /** Thursday 15 Jan 2026 noon UTC. */
    private val noon = Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()
    private val clock = object : Clock {
        override fun nowMonotonicMs() = 50_000L
        override fun nowWallMs() = noon
        override fun zone() = ZoneOffset.UTC
    }
    private val engine = BlockEngine()

    private fun limit(id: String, name: String, ms: Long) = Block(
        id = id,
        name = name,
        mode = BlockMode.ALLOWANCE,
        targetPackages = setOf("com.$id"),
        trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
        dailyAllowanceMs = ms,
    )

    @Test
    fun leastLeftPicksTheTightestLimit() {
        val world = World(blocks = listOf(limit("a", "A", 60 * 60_000), limit("b", "B", 30 * 60_000)))
        val left = HomeWidgetModel.leastLeft(world, engine, clock)!!
        assertEquals("B", left.first.name)
        assertEquals(30 * 60_000L, left.second)
    }

    @Test
    fun nextOpenNamesTheSoonestUnblock() {
        val hours = Schedule((1..7).toSet(), TimeWindow(9 * 60, 17 * 60))
        val block = Block(
            id = "s",
            name = "School",
            mode = BlockMode.SCHEDULE,
            targetPackages = setOf("com.tube"),
            trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
            schedule = hours,
        )
        val world = World(blocks = listOf(block))
        assertTrue(engine.isBlocking(world, block, clock))
        val line = HomeWidgetModel.nextOpen(world, engine, clock) { "YouTube" }
        assertNotNull(line)
        assertTrue(line!!.startsWith("YouTube · "))
    }

    @Test
    fun ofWritesShortLines() {
        val content = HomeWidgetModel.of(World(blocks = listOf(limit("yt", "YouTube", 18 * 60_000))), engine, clock) { "x" }
        assertTrue(content.leftLine.contains("YouTube"))
        assertEquals("—", content.nextLine)
    }

    @Test
    fun onlyLimitsThatHoldTodayAreCounted() {
        val holds = limit("a", "A", 60 * 60_000)
        val watching = limit("b", "B", 5 * 60_000).copy(watchSinceWall = 1)
        val weekend = limit("c", "C", 5 * 60_000).copy(schedule = Schedule(setOf(6, 7)))
        assertEquals("A", HomeWidgetModel.leastLeft(World(blocks = listOf(watching, weekend, holds)), engine, clock)!!.first.name)
    }
}
