package com.xern.xrnrule.app.tools

import com.xern.xrnrule.app.data.MemoryPrefs
import com.xern.xrnrule.app.data.WorldStore
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.Devices
import com.xern.xrnrule.domain.FocusRun
import com.xern.xrnrule.domain.Habit
import com.xern.xrnrule.domain.HabitEntry
import com.xern.xrnrule.domain.HabitKind
import com.xern.xrnrule.domain.PersistPort
import com.xern.xrnrule.domain.TargetType
import com.xern.xrnrule.domain.Telemetry
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** What the clock app may ask for (I69, I35, I37). */
class ToolsTest {
    private val minute = 60_000L
    private val hour = 60 * minute

    private class TestClock(var ms: Long = 36_000_000L, var handSet: Long = 0) : Clock {
        override fun nowMonotonicMs() = ms
        override fun nowWallMs() = 1_800_000_000_000L + ms
        override fun zone(): ZoneId = ZoneId.of("UTC")

        /** The phone's own clock, which can be set by hand. */
        fun phone() = nowWallMs() + handSet
    }

    private class Saved(private val world: World) : PersistPort {
        override fun loadWorld() = world
        override fun save(world: World) = Unit
    }

    private object NoTelemetry : Telemetry {
        override fun onBlockedImpression(pkg: String, atWallMs: Long) = Unit
        override fun onSiteBlocked(host: String, atWallMs: Long) = Unit
        override fun onHabitCompleted(blockId: String, atWallMs: Long) = Unit
        override fun onUnlockConsumed(blockId: String, ms: Long, atWallMs: Long, startedAtWall: Long) = Unit
        override fun onMinutesBought(blockIds: Set<String>, ms: Long, atWallMs: Long) = Unit
        override fun onBreakTaken(ms: Long, atWallMs: Long) = Unit
    }

    private fun block(id: String, enabled: Boolean = true, devices: Devices = Devices.BOTH) = Block(
        id, id.replaceFirstChar(Char::uppercase), targetSites = setOf("$id.example"), trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
        mode = BlockMode.ALLOWANCE, dailyAllowanceMs = 2 * hour, enabled = enabled, devices = devices,
    )

    private val world = World(
        deviceId = "phone-1", deviceKind = DeviceKind.PHONE,
        blocks = listOf(block("social"), block("video"), block("off", enabled = false), block("desk", devices = Devices.LAPTOP)),
        habits = listOf(
            Habit("deep", "Deep work", HabitKind.TIMER, goal = 60_000, position = 1),
            Habit("read", "Read", position = 0),
            Habit("pages", "Pages", HabitKind.COUNT, goal = 20_000, unit = "pages", position = 2),
            Habit("games", "Games", HabitKind.TIMER, goal = 30_000, targetType = TargetType.AT_MOST, position = 3),
            Habit("old", "Old", archived = true, position = 4),
        ),
    )
    private val clock = TestClock()
    private val prefs = MemoryPrefs()

    private fun store(world: World = this.world) = WorldStore(BlockEngine(), Saved(world), NoTelemetry, clock, CoroutineScope(Dispatchers.Unconfined))
    private fun tools(store: WorldStore) = Tools(store, prefs, clock::phone)
    private fun WorldStore.left(id: String) = engine.lockdownRemainingMs(world.value, id, clock)
    private fun WorldStore.today(id: String) = world.value.entry(id, world.value.habitDay(clock))?.value

    @Test
    fun onlyBlocksInForceOnThePhoneAndHabitsAFocusRoundCanCountTowardsAreListed() {
        val t = tools(store())
        assertEquals(listOf("social", "video"), t.blocks().map { it.id })
        assertEquals(listOf("read", "deep"), t.habits().map { it.id })
    }

    @Test
    fun blocksAreHeldUntilTheTimeAskedForAndOnlyEverForLonger() = runBlocking {
        val s = store()
        val t = tools(s)
        assertEquals(listOf("social", "video"), t.blockUntil(listOf("social", "video"), clock.phone() + 8 * hour))
        assertEquals(8 * hour, s.left("social"))

        // Sooner than it's held already: the hold stays, and it does cover what was asked for.
        assertEquals(listOf("social"), t.blockUntil(listOf("social"), clock.phone() + hour))
        assertEquals(8 * hour, s.left("social"))

        clock.ms += hour
        assertEquals(listOf("social"), t.blockUntil(listOf("social"), clock.phone() + 9 * hour))
        assertEquals(9 * hour, s.left("social"))
        assertEquals(7 * hour, s.left("video"))
    }

    @Test
    fun aBlockThatIsntHeldIsntSaidToBe() = runBlocking {
        val s = store()
        val t = tools(s)
        assertEquals(emptyList<String>(), t.blockUntil(listOf("off", "desk", "gone"), clock.phone() + hour))
        assertEquals("past", emptyList<String>(), t.blockUntil(listOf("social"), clock.phone() - 1))
        assertEquals("further ahead than a block can be held", emptyList<String>(), t.blockUntil(listOf("social"), clock.phone() + 30 * hour))
        assertEquals(0L, s.left("social"))
        assertTrue(s.world.value.lockdowns.isEmpty())
    }

    @Test
    fun theTimeAskedForIsThePhonesOwnAlsoWithItsClockSetByHand() = runBlocking {
        clock.handSet = 3 * hour
        val s = store()
        assertEquals(listOf("social"), tools(s).blockUntil(listOf("social"), clock.phone() + hour))
        assertEquals(hour, s.left("social"))
    }

    @Test
    fun aFocusRoundCountsOnceInMinutesForATimerAndAsATickForACheck() = runBlocking {
        val s = store()
        val t = tools(s)
        assertTrue(t.logHabit("deep", 50 * minute, "run-1"))
        assertEquals(50_000L, s.today("deep"))
        // The answer was lost, and it's told again.
        assertTrue(tools(s).logHabit("deep", 50 * minute, "run-1"))
        assertEquals(50_000L, s.today("deep"))
        assertTrue(t.logHabit("deep", 25 * minute, "run-2"))
        assertEquals(75_000L, s.today("deep"))

        assertTrue(t.logHabit("read", 0, "run-3"))
        assertTrue(t.logHabit("read", 0, "run-4"))
        assertEquals(HabitEntry.YES_MANUAL, s.today("read"))
    }

    @Test
    fun nothingElseIsCounted() = runBlocking {
        val s = store()
        val t = tools(s)
        assertFalse("a count", t.logHabit("pages", minute, "a"))
        assertFalse("one to stay under", t.logHabit("games", minute, "b"))
        assertFalse("archived", t.logHabit("old", minute, "c"))
        assertFalse("not there", t.logHabit("gone", minute, "d"))
        assertFalse("no time", t.logHabit("deep", 0, "e"))
        assertFalse("time taken away", t.logHabit("deep", -minute, "f"))
        assertFalse("more than a day", t.logHabit("deep", 25 * hour, "g"))
        assertFalse("a round without a name can't be told from the next", t.logHabit("deep", minute, ""))
        assertTrue(s.world.value.habitEntries.isEmpty())
        // None of those used its name up.
        assertTrue(t.logHabit("deep", minute, "e"))
    }

    @Test
    fun timeTheHabitsOwnFocusTimerIsCountingIsntCountedTwice() = runBlocking {
        val running = FocusRun("deep", epochDay = 0, startedAtMonotonic = clock.ms, startedAtWall = clock.nowWallMs())
        val s = store(world.copy(focus = running))
        assertFalse(tools(s).logHabit("deep", 50 * minute, "run-1"))
        assertNull(s.today("deep"))
        assertTrue("another habit's does", tools(s).logHabit("read", 0, "run-1"))
    }
}
