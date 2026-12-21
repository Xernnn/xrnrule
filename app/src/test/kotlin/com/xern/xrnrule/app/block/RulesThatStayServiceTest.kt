package com.xern.xrnrule.app.block

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockLock
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Finishing
import com.xern.xrnrule.domain.Pause
import com.xern.xrnrule.domain.PendingEdit
import com.xern.xrnrule.domain.PendingSettings
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.Settings
import com.xern.xrnrule.domain.TimeWindow
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** What the service has to notice about blocks that are off, only watch, or change by themselves. */
class RulesThatStayServiceTest {
    private object TestClock : Clock {
        override fun nowMonotonicMs() = 10_000_000L
        override fun nowWallMs() = 1_800_000_000_000L
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private val now = TestClock.nowWallMs()

    /** A habit block: the one kind that needs no tick of its own. */
    private val habit = Block("a", "A", targetPackages = setOf("com.example.feed"), trigger = Trigger(TriggerType.CHECKLIST, 1, TriggerUnit.ITEMS))
    private val limit = habit.copy(mode = BlockMode.ALLOWANCE, dailyAllowanceMs = 60_000)

    @Test
    fun itKeepsTimeForWhatComesDueByItself() {
        assertFalse(needsTicking(World(blocks = listOf(habit))))
        // Nothing would have turned it back on, or locked it, before the phone was next unlocked.
        assertTrue(needsTicking(World(blocks = listOf(habit.copy(enabled = false, offUntilWall = now + 1)))))
        assertTrue(needsTicking(World(blocks = listOf(habit.copy(lockHours = Schedule((1..7).toSet(), TimeWindow(0, 60)))))))
        assertTrue(needsTicking(World(blocks = listOf(habit), pendingEdits = mapOf("a" to PendingEdit(habit, null, madeAtWall = now, dueWall = now + 1)))))
        assertTrue(needsTicking(World(blocks = listOf(habit), pendingSettings = PendingSettings(Settings(), Settings(dailyCapMs = 1), now + 1))))
    }

    @Test
    fun i76_aBlockFollowingFocusOrBedtimeKeepsTime() {
        // A focus event beginning blocked nothing until something else moved the world.
        assertTrue(needsTicking(World(blocks = listOf(habit.copy(followFocus = true)))))
        assertTrue(needsTicking(World(blocks = listOf(habit.copy(followBed = true)))))
    }

    @Test
    fun i72_aVideoLetFinishKeepsTime() {
        assertTrue(needsTicking(World(blocks = listOf(habit), finishing = mapOf("a" to Finishing("v", 1)))))
    }

    @Test
    fun i70_aBlockOnEverythingLooksClosely() {
        // Before this phone's apps are sorted (or with only its sites to go by), every app may meet it.
        val everything = limit.copy(targetPackages = emptySet(), everything = true)
        assertTrue(World(blocks = listOf(everything)).foregroundMatters(now))
        assertFalse(World(blocks = listOf(everything.copy(enabled = false))).foregroundMatters(now))
    }

    @Test
    fun aBlockThatOnlyWatchesLooksAsClosely() {
        assertTrue("it says what it would have blocked", World(blocks = listOf(limit.copy(watchSinceWall = now))).foregroundMatters(now))
        val off = limit.copy(enabled = false)
        assertFalse(World(blocks = listOf(off)).foregroundMatters(now))
        assertTrue("Settings is guarded while it's locked", World(blocks = listOf(off.copy(lock = BlockLock(now + 1, now)))).foregroundMatters(now))
    }

    @Test
    fun aBlockOnAKindOfAppMattersOnceThereIsSuchAnApp() {
        val games = limit.copy(targetPackages = emptySet(), targetCategories = setOf("game"))
        assertFalse(World(blocks = listOf(games)).foregroundMatters(now))
        assertTrue(World(blocks = listOf(games), categoryApps = mapOf("game" to setOf("com.example.chess"))).foregroundMatters(now))
    }

    @Test
    fun theBreakTileOffersOnlyWhatTheAppWould() {
        val engine = BlockEngine()
        fun look(world: World) = BreakTileService.look(world, engine, TestClock)
        assertEquals(BreakTileService.Look(on = false, offered = true, "15 min"), look(World(blocks = listOf(limit))))
        assertFalse("nothing a break lifts", look(World(blocks = listOf(limit.copy(lock = BlockLock(now + 1, now))))).offered)
        assertFalse(look(World()).offered)
        val on = World(blocks = listOf(limit), pause = Pause(TestClock.nowMonotonicMs() - 60_000, now - 60_000, 15 * 60_000))
        assertTrue(look(on).on)
        assertFalse("one a day", look(on).offered)
    }
}
