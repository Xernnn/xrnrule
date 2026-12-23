package com.xern.xrnrule.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/** I1: an earned unlock about to be lost is said once, ten minutes before, and only when it would open something. */
class LapseNoticesTest {
    private val engine = BlockEngine()
    private val min = 60_000L
    private val noon = Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()

    private val item = ChecklistItem("i", "c", "Read", 0)

    /** A block whose one item was ticked here at [clock]'s now, so its unlock is earned. */
    private fun earned(clock: FakeClock, block: Block = checklistBlock("c", unlockMs = 20 * min).copy(name = "Games")): World {
        val world = buildWorld(listOf(block), mapOf(block.id to listOf(item)), clock).copy(deviceKind = DeviceKind.PHONE)
        return engine.reduce(world, BlockEvent.ToggleChecklistItem(item.id, true), clock).world.also {
            assertEquals(BlockState.EARNED, it.block(block.id)!!.state)
        }
    }

    private fun tick(world: World, clock: Clock) = engine.reduce(world, BlockEvent.Tick, clock).world

    @Test
    fun i1_itIsSaidOnceTenMinutesBefore() {
        val clock = FakeClock(1_000, noon)
        val world = earned(clock)
        val notices = LapseNotices(engine)
        assertEquals(noon + 110 * min, notices.nextAtWall(world, clock))
        clock.advance(110 * min - 1)
        assertEquals(emptyList<Lapse>(), notices.due(world, clock))
        clock.advance(1)
        val said = notices.due(world, clock).single()
        assertEquals("Games: 20 min earned", said.title)
        assertEquals("Lost at 14:00", said.text(clock))
        assertEquals(emptyList<Lapse>(), notices.due(world, clock))
        assertNull(notices.nextAtWall(world, clock))
    }

    @Test
    fun i1_theMomentSaidIsTheMomentItIsLost() {
        for (start in listOf(noon, noon + 11 * 60 * min)) { // two hours on, and midnight where that comes first
            val clock = FakeClock(1_000, start)
            val world = earned(clock)
            val at = engine.lapseAtWall(world, world.block("c")!!, clock)!!
            clock.advance(at - clock.nowWallMs() - 1)
            assertEquals(BlockState.EARNED, tick(world, clock).block("c")!!.state)
            clock.advance(1)
            assertEquals(BlockState.ARMED, tick(world, clock).block("c")!!.state)
        }
    }

    @Test
    fun i1_theNextUnlockIsSaidAgain() {
        val clock = FakeClock(1_000, noon - 11 * 60 * min)
        var world = earned(clock)
        val notices = LapseNotices(engine)
        clock.advance(115 * min)
        assertEquals(1, notices.due(world, clock).size)
        clock.advance(5 * min)
        world = tick(world, clock)
        assertNull(notices.nextAtWall(world, clock))
        world = engine.reduce(world, BlockEvent.ToggleChecklistItem(item.id, true), clock).world
        clock.advance(110 * min)
        assertEquals(1, notices.due(world, clock).size)
    }

    @Test
    fun i1_notWhereOpeningItWouldDoNothing() {
        val clock = FakeClock(1_000, noon)
        val world = earned(clock)
        clock.advance(115 * min)
        fun said(w: World) = LapseNotices(engine).due(w, clock).size
        assertEquals(1, said(world))
        assertEquals("the day's unlock time is used up", 0, said(world.copy(settings = world.settings.copy(dailyCapMs = 10 * min))))
        assertEquals("opened already", 0, said(engine.reduce(world, BlockEvent.Redeem("c"), clock).world))
        assertEquals("another device's block", 0, said(world.copy(blocks = world.blocks.map { it.copy(devices = Devices.LAPTOP) })))
        val evening = Schedule((1..7).toSet(), activeWindow = TimeWindow(20 * 60, 22 * 60))
        assertEquals("its hours are later", 0, said(world.copy(blocks = world.blocks.map { it.copy(schedule = evening) })))
    }

    /** Entries on the habit server aren't spent by the unlock lapsing: they earn it again in the same tick. */
    @Test
    fun i1_habitsAloneLoseNothing() {
        val clock = FakeClock(1_000, noon)
        val block = checklistBlock("c", unlockMs = 20 * min)
        val habit = Habit(id = "h", name = "Read")
        var world = buildWorld(listOf(block), mapOf("c" to listOf(item.copy(habitId = "h"))), clock)
            .copy(deviceKind = DeviceKind.PHONE, habits = listOf(habit))
        world = engine.reduce(world, BlockEvent.LogHabit("h", 1_000), clock).world
        assertEquals(BlockState.EARNED, world.block("c")!!.state)
        assertNull(engine.lapseAtWall(world, world.block("c")!!, clock))
        clock.advance(121 * min)
        assertEquals(BlockState.EARNED, tick(world, clock).block("c")!!.state)
    }
}
