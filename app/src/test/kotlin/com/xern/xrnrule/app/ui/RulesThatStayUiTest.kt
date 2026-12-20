package com.xern.xrnrule.app.ui

import com.xern.xrnrule.app.data.MemoryPrefs
import com.xern.xrnrule.app.data.TelemetryEvent
import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.BlockLock
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.DayWindow
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.PendingEdit
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.Settings
import com.xern.xrnrule.domain.TimeWindow
import com.xern.xrnrule.domain.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** Off with an end (I58), the next morning (I61), lock hours (I60), and the cards that ask about a block. */
class RulesThatStayUiTest {
    private val day = 24 * 60 * 60_000L
    private fun midnight(date: String) = LocalDate.parse(date).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
    private val everyDay = (1..7).toSet()

    // ---- Off with an end ----------------------------------------------------------------------------

    @Test
    fun turningABlockOffSaysForHowLong() {
        val t = TestStore(World(blocks = listOf(limited("a"), limited("b"))))
        val request = turnOffRequest(t.store, t.world.blocks[0])
        assertEquals(BlockEdits.OFF_DAYS, request.offDays)
        request.apply(3)
        val off = t.world.block("a")!!
        assertFalse(off.enabled)
        assertEquals("today, Friday and Saturday", midnight("2026-11-22"), off.offUntilWall)
        assertEquals(t.now, off.offAtWall)
        assertTrue(t.world.block("b")!!.enabled)
        assertEquals(listOf("off a"), t.logged)
        turnOffRequest(t.store, t.world.blocks[1]).apply(0)
        assertEquals("until it's turned on", 0L, t.world.block("b")!!.offUntilWall)
    }

    /** "Today" would be over before it began: from the morning it's tomorrow. */
    @Test
    fun withTheNextMorningItIsOffFromThereOn() {
        val t = TestStore(World(blocks = listOf(limited("a")), settings = Settings(loosenNextDay = true)))
        turnOffRequest(t.store, t.world.blocks[0]).apply(1)
        assertTrue("still on until then", t.world.block("a")!!.enabled)
        val pending = t.world.pendingEdits.getValue("a")
        assertEquals(midnight("2026-11-20") + 6 * 60 * 60_000, pending.dueWall)
        assertFalse(pending.after!!.enabled)
        assertEquals(midnight("2026-11-21"), pending.after!!.offUntilWall)
        assertEquals("Tomorrow", offForText(1, nextDay = true))
        assertEquals("Today", offForText(1, nextDay = false))
        assertEquals("Off tomorrow 06:00", pendingText(pending, t.clock))
        t.store.edit { BlockEdits.withoutPending(it, "a") }
        assertTrue(t.world.pendingEdits.isEmpty())
    }

    @Test
    fun whatWaitsForTheMorningSaysWhat() {
        val t = TestStore(World())
        val a = limited("a")
        fun text(edit: PendingEdit) = pendingText(edit, t.clock)
        val due = BlockEdits.nextMorning(t.clock)
        assertEquals("Deleted tomorrow 06:00", text(PendingEdit(a, null, madeAtWall = t.now, dueWall = due)))
        assertEquals("Starts tomorrow 06:00", text(PendingEdit(null, a, madeAtWall = t.now, dueWall = due)))
        assertEquals("Changes tomorrow 06:00", text(PendingEdit(a, a.copy(dailyAllowanceMs = 99), madeAtWall = t.now, dueWall = due)))
    }

    /** Stricter edits hold at once; only a looser one is put off. */
    @Test
    fun aGuardedEditIsPutOffOnlyWhenItLoosens() {
        val t = TestStore(World(blocks = listOf(limited("a")), settings = Settings(loosenNextDay = true)))
        fun setLimit(minutes: Long) = t.store.editGuarded { w -> w.copy(blocks = w.blocks.map { it.copy(dailyAllowanceMs = minutes * 60_000) }) }
        setLimit(20)
        assertEquals(20 * 60_000L, t.world.block("a")!!.dailyAllowanceMs)
        assertTrue(t.world.pendingEdits.isEmpty())
        setLimit(60)
        assertEquals(20 * 60_000L, t.world.block("a")!!.dailyAllowanceMs)
        assertEquals(60 * 60_000L, t.world.pendingEdits.getValue("a").after!!.dailyAllowanceMs)
    }

    // ---- Lock hours ---------------------------------------------------------------------------------

    private val evenings = Schedule(everyDay, TimeWindow(22 * 60, 7 * 60))

    @Test
    fun lockHoursAreSetAtOnceAndTakenOffOnlyThroughTheGuard() {
        val t = TestStore(World(blocks = listOf(limited("a"))))
        assertNull("more lock is only stricter", setLockHours(t.store, t.world.blocks[0], evenings))
        assertEquals(evenings, t.world.block("a")!!.lockHours)
        assertNull("longer hours too", setLockHours(t.store, t.world.blocks[0], Schedule(everyDay, TimeWindow(21 * 60, 7 * 60))))
        val off = setLockHours(t.store, t.world.blocks[0], null)
        assertNotNull(off)
        assertEquals(listOf("a"), off!!.blockIds)
        assertNotNull("not before the wait", t.world.block("a")!!.lockHours)
        off.apply(0)
        assertNull(t.world.block("a")!!.lockHours)
    }

    @Test
    fun hoursAroundTheClockAreNoLockHours() {
        assertTrue(lockHoursOk(evenings))
        assertFalse("a lock with no end", lockHoursOk(Schedule(everyDay, null)))
        assertFalse("nor in two halves", lockHoursOk(Schedule(everyDay, TimeWindow(0, 12 * 60), listOf(DayWindow(everyDay, TimeWindow(12 * 60, 0))))))
        assertFalse("or with no day at all", lockHoursOk(Schedule(emptySet(), null)))
        assertTrue(lockHoursOk(Schedule(setOf(6, 7), null)))
    }

    @Test
    fun hoursOnNowSayUntilWhenTheyLock() {
        val night = TestStore(World(), hour = 23)
        assertEquals(midnight("2026-11-20") + 7 * 60 * 60_000, locksUntil(evenings, night.clock))
        assertNull(locksUntil(evenings, TestStore(World(), hour = 10).clock))
    }

    @Test
    fun theCardSaysItsLockHours() {
        assertEquals("Locks 22:00–07:00", lockHoursText(evenings))
        assertEquals("Locks weekdays 22:00–07:00", lockHoursText(evenings.copy(activeDays = (1..5).toSet())))
        assertEquals("Locks Mon 22:00–07:00", lockHoursText(evenings.copy(activeDays = setOf(1))))
    }

    // ---- Which card asks, and in what order -----------------------------------------------------------

    @Test
    fun whatBlocksNowComesFirstAndTheRestKeepTheirOrder() {
        val now = limited("now").copy(mode = BlockMode.SCHEDULE, dailyAllowanceMs = 0, schedule = Schedule(everyDay, null))
        val blocks = listOf(limited("a"), limited("b"), now, limited("c"), now.copy(id = "now2"), now.copy(id = "watches", watchSinceWall = 1))
        val t = TestStore(World(blocks = blocks))
        assertEquals(listOf("now", "now2", "a", "b", "c", "watches"), blockingFirst(t.world, t.store.engine, t.clock).map { it.id })
        assertEquals("the list itself is as it was", blocks.map { it.id }, t.world.blocks.map { it.id })
    }

    @Test
    fun aBlockOffForAWeekIsAskedAboutOnceAWeek() {
        val off = OffBlocks(MemoryPrefs())
        val t0 = 1_800_000_000_000L
        val a = limited("a").copy(enabled = false, offAtWall = t0)
        val back = limited("b").copy(enabled = false, offAtWall = t0, offUntilWall = t0 + 30 * day)
        val blocks = listOf(a, back, limited("on"))
        off.note(blocks, t0)
        assertNull("not yet", off.due(blocks, t0 + 7 * day - 1))
        assertEquals("a", off.due(blocks, t0 + 7 * day)?.id)
        assertEquals(7 * day, off.offForMs(a, t0 + 7 * day))
        assertNull("one that comes back by itself is meant", off.offForMs(back, t0 + 8 * day))
        off.keepOff("a", t0 + 8 * day)
        assertNull("kept off", off.due(blocks, t0 + 14 * day))
        assertEquals("for a week", "a", off.due(blocks, t0 + 15 * day)?.id)
    }

    /** Turned off before that was kept: from when this version first saw it off. */
    @Test
    fun aBlockOffSinceBeforeCountsFromWhenItWasFirstSeenOff() {
        val prefs = MemoryPrefs()
        val off = OffBlocks(prefs)
        val t0 = 1_800_000_000_000L
        val blocks = listOf(limited("a").copy(enabled = false))
        assertNull(off.due(blocks, t0))
        off.note(blocks, t0)
        off.note(blocks, t0 + 3 * day) // again: the first time stands
        assertEquals("a", off.due(blocks, t0 + 7 * day)?.id)
        // Turned on and off again, it starts over, and nothing of it is left behind.
        off.keepOff("a", t0 + 7 * day)
        off.note(listOf(limited("a")), t0 + 8 * day)
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun aWatchersCountComesAfterAWeekAndOnlyItsOwn() {
        val t0 = 1_800_000_000_000L
        val w = limited("w").copy(watchSinceWall = t0)
        assertTrue(watchedAWhile(listOf(w), t0 + 7 * day - 1).isEmpty())
        assertEquals(listOf("w"), watchedAWhile(listOf(w, limited("a"), w.copy(id = "off", enabled = false)), t0 + 7 * day).map { it.id })
        val events = listOf(
            TelemetryEvent.WouldBlock("w", "com.example.w", t0 - 1), // an earlier time it watched
            TelemetryEvent.WouldBlock("w", "com.example.w", t0 + 1),
            TelemetryEvent.WouldBlock("w", "w.example.com", t0 + 2),
            TelemetryEvent.WouldBlock("v", "com.example.v", t0 + 3),
            TelemetryEvent.Blocked("com.example.w", t0 + 4),
        )
        assertEquals(mapOf("w" to 2), wouldCounts(events, listOf(w)))
    }

    @Test
    fun theWaitOfASettingAndOfABlockGrowApart() {
        val t = TestStore(World(blocks = listOf(limited("a"))))
        val setting = LoosenRequest("", "", hardcore = false, settings = true) {}
        assertEquals(listOf(BlockEdits.SETTINGS), setting.waitsFor)
        val block = turnOffRequest(t.store, t.world.blocks[0])
        assertEquals(listOf("a"), block.waitsFor)
        block.apply(1)
        assertEquals("turned off once lately: two minutes", 2 * 60_000L, BlockEdits.loosenWaitMs(t.world, block.waitsFor, t.now))
        assertEquals(60_000L, BlockEdits.loosenWaitMs(t.world, setting.waitsFor, t.now))
    }

    @Test
    fun aLockedBlockOrAHardcoreOneIsNotEasedByItsLockHours() {
        val t = TestStore(World(blocks = listOf(limited("a").copy(lockHours = evenings, lock = BlockLock(1_900_000_000_000L, 1), enforcementTier = EnforcementTier.HARDCORE))))
        val request = setLockHours(t.store, t.world.blocks[0], null)!!
        assertTrue(request.hardcore)
        assertNotNull("the dialog refuses while this is locked", BlockEdits.lockedBy(t.world, request.blockIds, t.now))
    }
}
