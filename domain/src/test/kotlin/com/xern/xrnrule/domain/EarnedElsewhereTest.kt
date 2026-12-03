package com.xern.xrnrule.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * I55: what was earned on another device (a credit, an unlock, a tag item's tick) opens a guarded
 * block on the phone only when the phone backs it with its own evidence. The laptop's `world.json`
 * and the server's copy can be written by hand; the phone's world can't.
 */
class EarnedElsewhereTest {

    private val engine = BlockEngine()
    private val minute = 60_000L
    private val day = 24L * 60 * minute
    private val kitchen = Tags.id(byteArrayOf(1, 2, 3, 4))

    private class Devices(val phone: Device, val laptop: Device, val server: FakeServer, val habits: FakeHabitServer) {
        fun syncBlocks() {
            phone.sync(server)
            laptop.sync(server)
            phone.sync(server)
        }

        /** The server's copy written by hand, with the sync password. */
        fun forge(change: (SharedState) -> SharedState) = server.write(change(server.state))
    }

    /** A phone and a laptop sharing [blocks] (locked for a week when [locked]) and the habits [habits]. */
    private fun devices(
        blocks: List<Block>,
        items: Map<String, List<ChecklistItem>> = emptyMap(),
        habits: List<Habit> = emptyList(),
        locked: Boolean = true,
    ): Devices {
        val habitServer = FakeHabitServer()
        habits.forEach { habitServer.put(HabitRecord(it.id, HabitRecords.data(it), BASE_WALL)) }
        val phoneClock = FakeClock(mono = 7_000_000)
        val shared = if (locked) blocks.map { it.copy(lock = BlockLock(BASE_WALL + 7 * day, BASE_WALL)) } else blocks
        val phone = Device("phone", buildWorld(shared, items, phoneClock).copy(deviceKind = DeviceKind.PHONE), phoneClock)
        val laptop = Device("laptop", World(deviceKind = DeviceKind.LAPTOP), FakeClock(mono = 300_000))
        val d = Devices(phone, laptop, FakeServer(), habitServer)
        phone.syncHabits(habitServer)
        laptop.syncHabits(habitServer)
        d.syncBlocks()
        return d
    }

    private fun meditateBlock() = devices(
        listOf(checklistBlock("c1")),
        mapOf("c1" to listOf(habitItem("c1", "meditate"))),
        listOf(habit("meditate", HabitKind.CHECK)),
    )

    private fun blocked(device: Device, pkg: String = "com.target") = pkg in engine.blockedPackages(device.world, device.clock)

    @Test
    fun i55_aCreditWrittenIntoTheServersCopyDoesNotOpenALockedBlock() {
        val d = meditateBlock()
        val now = d.phone.clock.nowWallMs()
        d.forge { it.copy(credits = it.credits + ("c1" to EarnedCredit("c1", 0, now, now + Defaults.CREDIT_TTL_MS, 5 * minute))) }
        d.phone.sync(d.server)

        assertEquals(BlockState.ARMED, d.phone.block("c1").state)
        d.phone.on(BlockEvent.Redeem("c1"))
        assertEquals(BlockState.ARMED, d.phone.block("c1").state)
        assertTrue(blocked(d.phone))
        assertTrue("held, not deleted: the phone can't tell it from a real one", "c1" in SharedState.of(d.phone.world).credits)
    }

    @Test
    fun i55_anUnlockWrittenIntoTheServersCopyOrTheLaptopsWorldDoesNotOpenALockedBlock() {
        val d = meditateBlock()
        val now = d.phone.clock.nowWallMs()
        d.forge { it.copy(sessions = it.sessions + ("c1" to UnlockSession("c1", 0, now, 30 * minute))) }
        d.phone.sync(d.server)
        assertEquals(BlockState.ARMED, d.phone.block("c1").state)
        assertTrue(blocked(d.phone))

        // The same through world.json, with the daemon stopped, then a start and a round.
        advanceAll(40 * minute, d.phone, d.laptop)
        d.syncBlocks()
        val at = d.laptop.clock.nowWallMs()
        d.laptop.world = d.laptop.world.copy(sessions = d.laptop.world.sessions + ("c1" to UnlockSession("c1", 0, at, 30 * minute)))
        d.laptop.on(BlockEvent.BootOrColdStart)
        d.laptop.sync(d.server)
        d.phone.sync(d.server)
        assertEquals(BlockState.ARMED, d.phone.block("c1").state)
        assertTrue(blocked(d.phone))
    }

    @Test
    fun i55_aTagTickFromElsewhereNeverTicksItOnThePhoneButThePhonesReachesTheLaptop() {
        val item = ChecklistItem(id = "c1-t", blockId = "c1", text = "kitchen", order = 0, tag = kitchen)
        val d = devices(listOf(checklistBlock("c1")), mapOf("c1" to listOf(item)))
        d.forge { s -> s.copy(items = s.items.mapValues { (_, i) -> i.copy(done = true) }) }
        d.phone.sync(d.server)
        assertFalse(d.phone.world.items("c1").single().done)
        assertEquals(BlockState.ARMED, d.phone.block("c1").state)

        // The phone reads the tag: the laptop takes its tick and its credit, and an unlock
        // redeemed there opens the phone too.
        d.phone.on(BlockEvent.TagScanned(kitchen))
        assertEquals(BlockState.EARNED, d.phone.block("c1").state)
        d.syncBlocks()
        assertEquals(BlockState.EARNED, d.laptop.block("c1").state)
        assertTrue(d.laptop.world.items("c1").single().done)
        d.laptop.on(BlockEvent.Redeem("c1"))
        d.syncBlocks()
        assertEquals(BlockState.UNLOCKED, d.phone.block("c1").state)
        assertFalse(blocked(d.phone))
    }

    @Test
    fun i55_anUnlockRedeemedOnTheLaptopOpensTheLockedBlockOnThePhoneOnceItsTickArrives() {
        val d = meditateBlock()
        d.laptop.on(BlockEvent.LogHabit("meditate", 1))
        d.laptop.syncHabits(d.habits)
        assertEquals(BlockState.EARNED, d.laptop.block("c1").state)
        d.laptop.on(BlockEvent.Redeem("c1"))
        d.syncBlocks()

        assertEquals("the tick hasn't reached the phone yet", BlockState.ARMED, d.phone.block("c1").state)
        assertTrue("and the laptop's unlock stands", "c1" in d.server.state.sessions)
        d.phone.syncHabits(d.habits)
        assertEquals(BlockState.UNLOCKED, d.phone.block("c1").state)
        assertFalse(blocked(d.phone))
        assertEquals("one tick, spent once", 1L, d.phone.world.items("c1").single().spentAmount)

        advanceAll(5 * minute, d.phone, d.laptop)
        d.phone.on(BlockEvent.Tick)
        assertEquals(BlockState.ARMED, d.phone.block("c1").state)
    }

    @Test
    fun i55_aTickSpentAlreadyPaysForNoForgedUnlock() {
        val d = meditateBlock()
        d.phone.on(BlockEvent.LogHabit("meditate", 1))
        d.phone.on(BlockEvent.Redeem("c1"))
        assertEquals(BlockState.UNLOCKED, d.phone.block("c1").state)
        advanceAll(6 * minute, d.phone, d.laptop)
        d.phone.on(BlockEvent.Tick)
        d.syncBlocks()
        assertEquals(BlockState.ARMED, d.phone.block("c1").state)

        // A copy of the phone's own unlock, claiming the tick it already spent, and one claiming a
        // second tick that was never made.
        val today = d.phone.world.habitDay(d.phone.clock)
        val now = d.phone.clock.nowWallMs()
        d.forge { it.copy(sessions = it.sessions + ("c1" to UnlockSession("c1", 0, now, 5 * minute, paid = mapOf("c1-meditate" to PaidUnit(today, 1))))) }
        d.phone.sync(d.server)
        assertEquals(BlockState.ARMED, d.phone.block("c1").state)
        d.forge { s ->
            s.copy(
                sessions = s.sessions + ("c1" to UnlockSession("c1", 0, now + 1, 5 * minute, paid = mapOf("c1-meditate" to PaidUnit(today, 2)))),
                items = s.items.mapValues { (_, i) -> i.copy(spentAmount = 2) },
            )
        }
        d.phone.sync(d.server)
        assertEquals(BlockState.ARMED, d.phone.block("c1").state)
        assertTrue(blocked(d.phone))
    }

    @Test
    fun i55_aSpentDayStillToComeIsNotTakenOnThePhone() {
        val d = meditateBlock()
        d.phone.on(BlockEvent.LogHabit("meditate", 1))
        d.phone.on(BlockEvent.Redeem("c1"))
        advanceAll(6 * minute, d.phone, d.laptop)
        d.phone.on(BlockEvent.Tick)
        d.syncBlocks()
        val today = d.phone.world.habitDay(d.phone.clock)

        d.forge { s -> s.copy(items = s.items.mapValues { (_, i) -> i.copy(spentEpochDay = today + 5, spentAmount = 0) }) }
        d.phone.sync(d.server)
        assertEquals("the tick still paid once", 1L, d.phone.world.items("c1").single().spentOn(today))
        assertEquals(BlockState.ARMED, d.phone.block("c1").state)
    }

    @Test
    fun i55_aTimerUnlockFromTheLaptopOpensTheUnguardedBlockAndWaitsOnTheLockedOne() {
        // Each on a phone app and a laptop app: the laptop counts in its own (I29).
        val soft = timerBlock("t1", target = "com.a", requiredMs = 10 * minute).copy(targetDesktopApps = setOf("steam"))
        val firm = timerBlock("t2", target = "com.b", requiredMs = 10 * minute)
            .copy(targetDesktopApps = setOf("discord"), lock = BlockLock(BASE_WALL + 7 * day, BASE_WALL))
        val d = devices(listOf(soft, firm), locked = false)
        for (id in listOf("t1", "t2")) d.laptop.on(BlockEvent.TimerControl(id, true))
        d.laptop.on(BlockEvent.ForegroundChanged("steam"))
        advanceAll(10 * minute, d.phone, d.laptop)
        d.laptop.on(BlockEvent.ForegroundChanged("discord"))
        advanceAll(10 * minute, d.phone, d.laptop)
        d.laptop.on(BlockEvent.ForegroundChanged(null))
        d.laptop.on(BlockEvent.Redeem("t1"))
        d.laptop.on(BlockEvent.Redeem("t2"))
        assertEquals(BlockState.UNLOCKED, d.laptop.block("t2").state)
        d.syncBlocks()

        assertEquals("trusted where a wait opens it anyway", BlockState.UNLOCKED, d.phone.block("t1").state)
        assertEquals("the phone can't see the laptop's timer", BlockState.ARMED, d.phone.block("t2").state)
        assertTrue(blocked(d.phone, "com.b"))
        assertEquals(BlockState.UNLOCKED, d.laptop.block("t2").state)
        assertEquals("it counts toward the day's limit all the same (I9)", 10 * minute, engine.unlockCommittedMs(d.phone.world, d.phone.clock))

        advanceAll(5 * minute + Defaults.HELD_GRACE_MS, d.phone)
        d.phone.on(BlockEvent.Tick)
        assertTrue(d.phone.world.heldSessions.isEmpty())
        assertEquals("ended as it would have here (I28)", 5 * minute, d.phone.world.unlockLog["t2@${d.server.state.sessions.getValue("t2").startedAtWall}"])
    }

    @Test
    fun i55_aForgedUnlockOfABlockThatOpensALockedOneIsRefused() {
        val locked = checklistBlock("c1").copy(lock = BlockLock(BASE_WALL + 7 * day, BASE_WALL))
        val other = checklistBlock("c2") // the same target, there before the lock (I6)
        val d = devices(listOf(locked, other), mapOf("c1" to items("c1", 1), "c2" to items("c2", 1)), locked = false)
        val now = d.phone.clock.nowWallMs()
        d.forge { it.copy(sessions = it.sessions + ("c2" to UnlockSession("c2", 0, now, 5 * minute))) }
        d.phone.sync(d.server)
        assertEquals(BlockState.ARMED, d.phone.block("c2").state)
        assertTrue(blocked(d.phone))
    }

    @Test
    fun i55_anUnlockThePhoneRunsIsNotLengthenedFromTheCopy() {
        val d = devices(listOf(checklistBlock("c1")), mapOf("c1" to items("c1", 1)), locked = false)
        d.phone.on(BlockEvent.ToggleChecklistItem("c1-i0", true))
        d.phone.on(BlockEvent.Redeem("c1"))
        d.syncBlocks()
        d.forge { s -> s.copy(sessions = s.sessions.mapValues { (_, x) -> x.copy(durationMs = 60 * minute, selfPaced = true) }) }
        d.phone.sync(d.server)
        advanceAll(6 * minute, d.phone, d.laptop)
        d.phone.on(BlockEvent.Tick)
        assertEquals(BlockState.ARMED, d.phone.block("c1").state)
    }
}
