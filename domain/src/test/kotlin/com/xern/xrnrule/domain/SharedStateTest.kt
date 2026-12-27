package com.xern.xrnrule.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The projection and the merge table of contract §2.4 (I26). Scenarios across devices are in `InvariantTests`. */
class SharedStateTest {

    private val t = BASE_WALL

    private fun credit(id: String, earnedAt: Long) = EarnedCredit(id, 0, earnedAt, earnedAt + Defaults.CREDIT_TTL_MS, 5L * 60_000)
    private fun session(id: String, start: Long, ms: Long = 5L * 60_000) = UnlockSession(id, 0, start, ms)
    private fun lockdown(id: String, start: Long, ms: Long) = Lockdown(id, 0, start, ms)

    private fun merge(base: SharedState?, local: SharedState, remote: SharedState) = SharedState.merge(base, local, remote, nowWall = t)

    @Test
    fun projection_dropsMonotonicStampsAndHabitTicks() {
        val clock = FakeClock(mono = 123_456)
        val block = checklistBlock("c1")
        var world = buildWorld(listOf(block), mapOf("c1" to items("c1", 1) + habitItem("c1", "meditate", order = 1)), clock)
            .copy(habits = listOf(habit("meditate", HabitKind.CHECK)))
        val engine = BlockEngine()
        world = engine.reduce(world, BlockEvent.ToggleChecklistItem("c1-i0", true), clock).world
        world = engine.reduce(world, BlockEvent.LogHabit("meditate", 1), clock).world
        assertEquals(BlockState.EARNED, world.block("c1")!!.state)

        val shared = SharedState.of(world)

        assertEquals(BlockState.ARMED, shared.blocks.getValue("c1").state)
        assertEquals(0L, shared.credits.getValue("c1").earnedAtMonotonic)
        assertEquals(world.credits.getValue("c1").earnedAtWall, shared.credits.getValue("c1").earnedAtWall)
        val manual = shared.items.getValue("c1-i0")
        assertTrue(manual.done)
        assertNull(manual.doneAtMonotonic)
        assertFalse("a habit item's tick is each device's own", shared.items.getValue("c1-meditate").done)
    }

    @Test
    fun oneSidedChangesWinIncludingDeletes() {
        val base = SharedState(credits = mapOf("c1" to credit("c1", t)), lockdowns = mapOf("l1" to lockdown("l1", t, 60_000)))
        val local = base.copy(credits = emptyMap()) // spent here
        val remote = base.copy(sessions = mapOf("c2" to session("c2", t))) // something else happened there
        val merged = merge(base, local, remote)
        assertTrue(merged.credits.isEmpty())
        assertEquals(setOf("c2"), merged.sessions.keys)
        assertEquals(base.lockdowns, merged.lockdowns)
    }

    @Test
    fun firstSyncHasNoBaseSoNothingIsDeleted() {
        val local = SharedState(credits = mapOf("c1" to credit("c1", t)))
        val remote = SharedState(sessions = mapOf("c2" to session("c2", t)))
        val merged = merge(null, local, remote)
        assertEquals(setOf("c1"), merged.credits.keys)
        assertEquals(setOf("c2"), merged.sessions.keys)
    }

    @Test
    fun sessions_laterEndWins_andNewBeatsEnded() {
        val base = SharedState()
        val early = session("c1", t)
        val late = session("c1", t + 60_000)
        assertEquals(late, merge(base, SharedState(sessions = mapOf("c1" to early)), SharedState(sessions = mapOf("c1" to late))).sessions["c1"])
        assertEquals(late, merge(base, SharedState(sessions = mapOf("c1" to late)), SharedState(sessions = mapOf("c1" to early))).sessions["c1"])

        val ended = SharedState(sessions = mapOf("c1" to early))
        val replaced = merge(ended, SharedState(), SharedState(sessions = mapOf("c1" to late)))
        assertEquals(late, replaced.sessions["c1"])
    }

    @Test
    fun credits_earlierWins_andSpentBeatsChanged() {
        val first = credit("c1", t)
        val second = credit("c1", t + 1_000)
        assertEquals(first, merge(null, SharedState(credits = mapOf("c1" to second)), SharedState(credits = mapOf("c1" to first))).credits["c1"])
        val base = SharedState(credits = mapOf("c1" to first))
        assertTrue(merge(base, SharedState(), SharedState(credits = mapOf("c1" to second))).credits.isEmpty())
    }

    @Test
    fun lockdowns_laterEndWins() {
        val short = lockdown("l1", t, 30L * 60_000)
        val long = lockdown("l1", t, 60L * 60_000)
        assertEquals(long, merge(null, SharedState(lockdowns = mapOf("l1" to short)), SharedState(lockdowns = mapOf("l1" to long))).lockdowns["l1"])
    }

    @Test
    fun pause_firstBreakOfTheDayStands() {
        val first = Pause(0, t, Defaults.PAUSE_MS)
        val second = Pause(0, t + 60_000, Defaults.PAUSE_MS)
        val merged = merge(SharedState(), SharedState(pause = second, lastPauseEpochDay = 5), SharedState(pause = first, lastPauseEpochDay = 4))
        assertEquals(first, merged.pause)
        assertEquals(5L, merged.lastPauseEpochDay)
    }

    @Test
    fun blocks_laterEditWins_andEditBeatsDelete() {
        val block = checklistBlock("c1")
        val base = SharedState(blocks = mapOf("c1" to block))
        val renamedHere = block.copy(name = "here", editedAtWall = t + 2)
        val renamedThere = block.copy(name = "there", editedAtWall = t + 1)
        assertEquals("here", merge(base, base.copy(blocks = mapOf("c1" to renamedHere)), base.copy(blocks = mapOf("c1" to renamedThere))).blocks.getValue("c1").name)

        val deletedHere = SharedState()
        assertEquals("there", merge(base, deletedHere, base.copy(blocks = mapOf("c1" to renamedThere))).blocks.getValue("c1").name)
        assertTrue("deleted, untouched elsewhere: gone", merge(base, deletedHere, base).blocks.isEmpty())
    }

    @Test
    fun blocks_aLooseningEditMadeUnawareOfALockIsRefused() {
        val minutes = 60_000L
        val block = modeBlock("a1", BlockMode.ALLOWANCE, dailyAllowanceMs = 30 * minutes).copy(editedAtWall = t)
        val base = SharedState(blocks = mapOf("a1" to block))
        val lock = BlockLock(untilWall = t + 7 * DAY_MS, setAtWall = t + 1_000)
        val lockedThere = SharedState(blocks = mapOf("a1" to block.copy(lock = lock, editedAtWall = t + 1_000)))
        fun here(edit: Block) = SharedState(blocks = mapOf("a1" to edit))

        // Offline here, after the lock was set there: an hour a day instead of half an hour.
        val loosened = merge(base, here(block.copy(dailyAllowanceMs = 60 * minutes, editedAtWall = t + 2_000)), lockedThere).blocks.getValue("a1")
        assertEquals(30 * minutes, loosened.dailyAllowanceMs)
        assertEquals(lock, loosened.lock)
        assertEquals("the same either way round", loosened, merge(base, lockedThere, here(block.copy(dailyAllowanceMs = 60 * minutes, editedAtWall = t + 2_000))).blocks.getValue("a1"))

        // A stricter one made the same way stands, under the lock.
        val tightened = merge(base, here(block.copy(dailyAllowanceMs = 20 * minutes, editedAtWall = t + 2_000)), lockedThere).blocks.getValue("a1")
        assertEquals(20 * minutes, tightened.dailyAllowanceMs)
        assertEquals(lock, tightened.lock)

        // After an emergency unlock here (I40) the lock ended: a loosening edit stands.
        val agreed = lockedThere
        val unlockedHere = here(agreed.blocks.getValue("a1").copy(lock = BlockLock(t + 3_000, t + 3_000), dailyAllowanceMs = 60 * minutes, editedAtWall = t + 3_000))
            .copy(emergencyLog = mapOf("a1@${t + 3_000}" to t + 3_000))
        val renamedThere = SharedState(blocks = mapOf("a1" to agreed.blocks.getValue("a1").copy(name = "renamed", editedAtWall = t + 2_500)))
        assertEquals(60 * minutes, merge(agreed, unlockedHere, renamedThere).blocks.getValue("a1").dailyAllowanceMs)
    }

    /** Block a1, half an hour a day, locked for a month in what both sides agreed on. */
    private inner class LockedBlock {
        val minutes = 60_000L
        val lock = BlockLock(untilWall = t + 30 * DAY_MS, setAtWall = t - DAY_MS)
        val block = modeBlock("a1", BlockMode.ALLOWANCE, dailyAllowanceMs = 30 * minutes).copy(editedAtWall = t - DAY_MS, lock = lock)
        val todos = items("a1", 3)
        val base = state(block, todos)

        fun state(block: Block?, items: List<ChecklistItem> = todos, emergencies: Map<String, Long> = emptyMap()) = SharedState(
            blocks = listOfNotNull(block).associateBy { it.id },
            items = items.associateBy { it.id },
            emergencyLog = emergencies,
        )

        /** The merge with [changed] on one side and [base] on the other, both ways round: they must agree. */
        fun oneSided(changed: SharedState): SharedState {
            val fromThere = merge(base, base, changed)
            assertEquals("the same either way round", fromThere, merge(base, changed, base))
            return fromThere
        }
    }

    @Test
    fun locks_aOneSidedLooseningOfALockedBlockIsRefused() {
        with(LockedBlock()) {
            // Written into the laptop's world.json while its daemon was stopped, or PUT to the server with curl.
            val loosenings = listOf(
                block.copy(dailyAllowanceMs = 120 * minutes, editedAtWall = t),
                block.copy(lock = lock.copy(untilWall = 0), editedAtWall = t),
                block.copy(lock = BlockLock(untilWall = t, setAtWall = t), editedAtWall = t), // looks like an emergency unlock, never logged
                block.copy(enabled = false, editedAtWall = t),
            )
            for (loosened in loosenings) {
                val merged = oneSided(state(loosened)).blocks.getValue("a1")
                assertEquals(30 * minutes, merged.dailyAllowanceMs)
                assertEquals(lock, merged.lock)
                assertTrue(merged.enabled)
            }
            val deleted = oneSided(state(null, items = emptyList()))
            assertEquals("a deleted block comes back", block, deleted.blocks["a1"])
            assertEquals("and its checklist", todos.map { it.id }.toSet(), deleted.items.keys)

            // Stricter goes through, lock and all.
            val stricter = block.copy(dailyAllowanceMs = 20 * minutes, lock = BlockLock(t + 60 * DAY_MS, t), editedAtWall = t)
            assertEquals(stricter, oneSided(state(stricter)).blocks.getValue("a1"))

            // Once the lock has ended by this device's clock, it's an edit like any other.
            val later = SharedState.merge(base, base, state(loosenings[0]), nowWall = lock.untilWall)
            assertEquals(120 * minutes, later.blocks.getValue("a1").dailyAllowanceMs)
        }
    }

    @Test
    fun locks_aOneSidedChecklistLooseningOfALockedBlockIsRefused() {
        with(LockedBlock()) {
            val removed = state(block.copy(checklistEditedAtWall = t), todos.take(2).map { it.copy(done = true) })
            val merged = oneSided(removed)
            assertEquals("the to-do is back", todos.map { it.id }.toSet(), merged.items.keys)
            assertEquals("what was ticked still counts", listOf(true, true, false), todos.map { merged.items.getValue(it.id).done })

            val added = todos + ChecklistItem(id = "a1-new", blockId = "a1", text = "one more", order = 3)
            assertEquals("adding one stands", 4, oneSided(state(block.copy(checklistEditedAtWall = t), added)).items.size)
        }
    }

    @Test
    fun locks_aHabitItemPointedAtAnotherHabitIsRefused() {
        with(LockedBlock()) {
            val gym = ChecklistItem(id = "a1-gym", blockId = "a1", text = "gym", order = 3, habitId = "gym")
            val agreed = state(block, todos + gym)
            for (easier in listOf(gym.copy(habitId = "water"), gym.copy(habitId = null))) {
                val handWritten = state(block.copy(checklistEditedAtWall = t), todos + easier)
                for (merged in listOf(SharedState.merge(agreed, agreed, handWritten, nowWall = t), SharedState.merge(agreed, handWritten, agreed, nowWall = t))) {
                    assertEquals("gym", merged.items.getValue("a1-gym").habitId)
                }
            }
        }
    }

    @Test
    fun locks_aOneSidedHabitBlockThatOpensALockedOneIsRefused() {
        // I6: any UNLOCKED HABIT block opens its targets for every HABIT block on them. Both forms
        // refuse a block that would open a locked one (BlockEdits.opens), but a block written into
        // the laptop's world.json, or the server's copy, came through: one with a task you tick
        // yourself, on the locked block's app, opened that app in a tap for the rest of the lock.
        val lock = BlockLock(untilWall = t + 30 * DAY_MS, setAtWall = t - DAY_MS)
        val strict = timerBlock("strict", target = "com.insta", requiredMs = 60L * 60_000).copy(editedAtWall = t - DAY_MS, lock = lock)
        val other = checklistBlock("other", target = "com.other").copy(editedAtWall = t - DAY_MS)
        val otherItems = items("other", 1)
        val base = SharedState(blocks = mapOf("strict" to strict, "other" to other), items = otherItems.associateBy { it.id })
        fun oneSided(changed: SharedState): SharedState {
            val fromThere = merge(base, base, changed)
            assertEquals("the same either way round", fromThere, merge(base, changed, base))
            return fromThere
        }

        val easy = checklistBlock("easy", target = "com.insta").copy(editedAtWall = t)
        val easyItems = items("easy", 1)
        val made = oneSided(base.copy(blocks = base.blocks + ("easy" to easy), items = base.items + easyItems.associateBy { it.id }))
        assertNull("a new block on its app is refused", made.blocks["easy"])
        assertTrue("with its tasks", made.items.keys.none { it.startsWith("easy") })

        val given = other.copy(targetPackages = setOf("com.other", "com.insta"), editedAtWall = t)
        val widened = oneSided(base.copy(blocks = base.blocks + ("other" to given)))
        assertEquals("another block given its app is back as it was", other, widened.blocks.getValue("other"))

        // What doesn't reach the locked block's targets stands, and so does all of it once the lock ends.
        val apart = easy.copy(targetPackages = setOf("com.apart"))
        val elsewhere = oneSided(base.copy(blocks = base.blocks + ("easy" to apart), items = base.items + easyItems.associateBy { it.id }))
        assertEquals(apart, elsewhere.blocks["easy"])
        val after = SharedState.merge(base, base, base.copy(blocks = base.blocks + ("easy" to easy)), nowWall = lock.untilWall)
        assertEquals(easy, after.blocks["easy"])
    }

    @Test
    fun hardcore_onlyThePhoneLoosensAHardcoreBlockOrRaisesTheDailyLimit() {
        // The phone asks its password for these, and the laptop's page sends them to the phone;
        // but written into the laptop's world.json, or PUT to the server with curl, they went through.
        val minutes = 60_000L
        val block = modeBlock("a1", BlockMode.ALLOWANCE, dailyAllowanceMs = 30 * minutes)
            .copy(enforcementTier = EnforcementTier.HARDCORE, editedAtWall = t - DAY_MS)
        val todos = items("a1", 2)
        val base = SharedState(blocks = mapOf("a1" to block), items = todos.associateBy { it.id }, settings = Settings(dailyCapMs = 60 * minutes))
        fun state(b: Block?, items: List<ChecklistItem> = todos, cap: Long = 60 * minutes) =
            SharedState(blocks = listOfNotNull(b).associateBy { it.id }, items = items.associateBy { it.id }, settings = Settings(dailyCapMs = cap))
        /** As the phone takes [changed] from the server, and as the laptop starts with it in its own world.json. */
        fun fromElsewhere(changed: SharedState): SharedState {
            val phone = SharedState.merge(base, base, changed, t, DeviceKind.PHONE)
            assertEquals("the laptop refuses its own the same way", phone, SharedState.merge(base, changed, base, t, DeviceKind.LAPTOP))
            return phone
        }

        val raised = fromElsewhere(state(block.copy(dailyAllowanceMs = 120 * minutes, editedAtWall = t), cap = 180 * minutes))
        assertEquals(30 * minutes, raised.blocks.getValue("a1").dailyAllowanceMs)
        assertEquals(60 * minutes, raised.settings.dailyCapMs)
        assertEquals(EnforcementTier.HARDCORE, fromElsewhere(state(block.copy(enforcementTier = EnforcementTier.SOFT, editedAtWall = t))).blocks.getValue("a1").enforcementTier)
        assertEquals("a deleted one comes back", block, fromElsewhere(state(null, emptyList())).blocks["a1"])
        assertEquals("a task taken off comes back", todos.map { it.id }.toSet(), fromElsewhere(state(block.copy(checklistEditedAtWall = t), todos.take(1))).items.keys)
        val opener = checklistBlock("easy", target = "com.target").copy(mode = BlockMode.HABIT, editedAtWall = t)
        val strictHabit = timerBlock("h1", target = "com.target").copy(enforcementTier = EnforcementTier.HARDCORE, editedAtWall = t - DAY_MS)
        val habitBase = base.copy(blocks = base.blocks + ("h1" to strictHabit))
        val opened = habitBase.copy(blocks = habitBase.blocks + ("easy" to opener), items = habitBase.items + items("easy", 1).associateBy { it.id })
        assertNull("a habit block on its app (I6) is refused", SharedState.merge(habitBase, habitBase, opened, t, DeviceKind.PHONE).blocks["easy"])

        // The phone's own goes through, there and when the laptop hears of it; stricter goes through from anywhere.
        val phones = state(block.copy(dailyAllowanceMs = 120 * minutes, editedAtWall = t), cap = 180 * minutes)
        for (merged in listOf(SharedState.merge(base, phones, base, t, DeviceKind.PHONE), SharedState.merge(base, base, phones, t, DeviceKind.LAPTOP))) {
            assertEquals(120 * minutes, merged.blocks.getValue("a1").dailyAllowanceMs)
            assertEquals(180 * minutes, merged.settings.dailyCapMs)
        }
        val stricter = state(block.copy(dailyAllowanceMs = 20 * minutes, editedAtWall = t), cap = 30 * minutes)
        assertEquals(stricter.blocks, fromElsewhere(stricter).blocks)
        assertEquals(30 * minutes, fromElsewhere(stricter).settings.dailyCapMs)

        // A soft block, and a hardcore lockdown that isn't running, are free to change from anywhere.
        val soft = block.copy(enforcementTier = EnforcementTier.SOFT)
        val softBase = base.copy(blocks = mapOf("a1" to soft))
        val looserSoft = softBase.copy(blocks = mapOf("a1" to soft.copy(dailyAllowanceMs = 120 * minutes, editedAtWall = t)))
        assertEquals(120 * minutes, SharedState.merge(softBase, softBase, looserSoft, t, DeviceKind.PHONE).blocks.getValue("a1").dailyAllowanceMs)
        val idle = modeBlock("d1", BlockMode.LOCKDOWN, lockdownMs = 60 * minutes).copy(enforcementTier = EnforcementTier.HARDCORE, editedAtWall = t - DAY_MS)
        val idleBase = SharedState(blocks = mapOf("d1" to idle))
        val shorter = SharedState(blocks = mapOf("d1" to idle.copy(lockdownMs = 10 * minutes, editedAtWall = t)))
        assertEquals(10 * minutes, SharedState.merge(idleBase, idleBase, shorter, t, DeviceKind.PHONE).blocks.getValue("d1").lockdownMs)
        val running = idleBase.copy(lockdowns = mapOf("d1" to lockdown("d1", t - minutes, 60 * minutes)))
        assertEquals(60 * minutes, SharedState.merge(running, running, shorter.copy(lockdowns = running.lockdowns), t, DeviceKind.PHONE).blocks.getValue("d1").lockdownMs)
    }

    @Test
    fun locks_anEmergencyUnlockWithItsLogEntryGoesThrough() {
        with(LockedBlock()) {
            val ended = block.copy(lock = BlockLock(t, t), dailyAllowanceMs = 120 * minutes, editedAtWall = t + 1)
            val merged = oneSided(state(ended, emergencies = mapOf("a1@$t" to t)))
            assertEquals(120 * minutes, merged.blocks.getValue("a1").dailyAllowanceMs)
            assertEquals(BlockLock(t, t), merged.blocks.getValue("a1").lock)

            // A sixth entry written into the log is no sixth emergency unlock (I40).
            val used = (1..5).associate { "other$it@${t - it}" to t - it }
            val sixth = oneSided(state(ended, emergencies = used + ("a1@$t" to t))).blocks.getValue("a1")
            assertEquals(lock, sixth.lock)
            assertEquals(30 * minutes, sixth.dailyAllowanceMs)
        }
    }

    @Test
    fun locks_aLockSetLaterDoesNotEndALongerOneThatHolds() {
        with(LockedBlock()) {
            // Both sides changed the block: here it was renamed; there a "newer" lock ending today was made up.
            val renamedHere = state(block.copy(name = "renamed", editedAtWall = t))
            val madeUp = state(block.copy(lock = BlockLock(untilWall = t + 1, setAtWall = t), editedAtWall = t - 1))
            for (merged in listOf(merge(base, renamedHere, madeUp), merge(base, madeUp, renamedHere))) {
                assertEquals(lock, merged.blocks.getValue("a1").lock)
            }
        }
    }

    @Test
    fun locks_aStampFromTheFutureIsReadAsTwoMinutesAhead() {
        val soon = t + Defaults.FUTURE_STAMP_MS
        val block = modeBlock("s1", BlockMode.SCHEDULE).copy(editedAtWall = t - DAY_MS)
        // An ended lock, stamped a year ahead: as it was, it beat every lock set before then.
        val farAhead = block.copy(lock = BlockLock(untilWall = t - 1, setAtWall = t + 365 * DAY_MS), editedAtWall = t + 365 * DAY_MS, checklistEditedAtWall = t + 365 * DAY_MS)
        val read = merge(null, SharedState(), SharedState(blocks = mapOf("s1" to farAhead))).blocks.getValue("s1")
        assertEquals(BlockLock(untilWall = t - 1, setAtWall = soon), read.lock)
        assertEquals(soon, read.editedAtWall)
        assertEquals(soon, read.checklistEditedAtWall)

        // So a real lock set past those two minutes, while the other side renamed the block, holds.
        val agreed = SharedState(blocks = mapOf("s1" to read))
        val later = soon + 1
        val lockedHere = SharedState(blocks = mapOf("s1" to read.copy(lock = BlockLock(later + 7 * DAY_MS, later), editedAtWall = later)))
        val renamedThere = SharedState(blocks = mapOf("s1" to farAhead.copy(name = "renamed")))
        val merged = SharedState.merge(agreed, lockedHere, renamedThere, nowWall = later).blocks.getValue("s1")
        assertEquals(BlockLock(later + 7 * DAY_MS, later), merged.lock)
    }

    /** Block c1 with three to-dos, as both sides agreed, and the other side's lock set at t + 1 s. */
    private inner class LockedChecklist {
        val block = checklistBlock("c1").copy(editedAtWall = t, checklistEditedAtWall = t)
        val todos = items("c1", 3)
        val base = state(block, todos)
        val lock = BlockLock(untilWall = t + 7 * DAY_MS, setAtWall = t + 1_000)
        val lockedThere = state(block.copy(lock = lock, editedAtWall = t + 1_000), todos)

        fun state(block: Block, items: List<ChecklistItem>) = SharedState(blocks = mapOf(block.id to block), items = items.associateBy { it.id })

        /** This side, offline, with its checklist changed to [items] at [at]. */
        fun here(items: List<ChecklistItem>, at: Long) = state(block.copy(checklistEditedAtWall = at), items)
    }

    @Test
    fun items_aRemovalMadeUnawareOfALockIsRefused() {
        with(LockedChecklist()) {
            // Offline here, after the lock was set there: the hardest to-do deleted.
            val removed = here(todos.take(2), at = t + 2_000)
            for (merged in listOf(merge(base, removed, lockedThere), merge(base, lockedThere, removed))) {
                assertEquals("the to-do is back", todos.map { it.id }.toSet(), merged.items.keys)
                assertEquals(lock, merged.blocks.getValue("c1").lock)
                assertEquals("the stamp of the change that stood", t, merged.blocks.getValue("c1").checklistEditedAtWall)
            }

            // Made before the lock, the same removal stands: that device's own check let it through.
            val before = here(todos.take(2), at = t + 500)
            assertEquals(todos.take(2).map { it.id }.toSet(), merge(base, before, lockedThere).items.keys)
        }
    }

    @Test
    fun items_whatARefusedSideTickedStillCounts() {
        with(LockedChecklist()) {
            // Two ticked here, then the third deleted, all offline: the ticks were use, not a change to the checklist.
            val tickedAndRemoved = here(todos.take(2).map { it.copy(done = true) }, at = t + 2_000)
            val merged = merge(base, tickedAndRemoved, lockedThere)
            assertEquals(3, merged.items.size)
            assertEquals(listOf(true, true, false), todos.map { merged.items.getValue(it.id).done })
        }
    }

    @Test
    fun items_aStricterChecklistMadeUnawareOfALockStands() {
        with(LockedChecklist()) {
            val added = todos + ChecklistItem(id = "c1-new", blockId = "c1", text = "one more", order = 3)
            val merged = merge(base, here(added, at = t + 2_000), lockedThere)
            assertEquals(4, merged.items.size)
            assertEquals(lock, merged.blocks.getValue("c1").lock)
            assertEquals(t + 2_000, merged.blocks.getValue("c1").checklistEditedAtWall)

            // And with no lock at all, a removal here and a rename there both stand.
            val renamedThere = state(block.copy(name = "renamed", editedAtWall = t + 1_000), todos)
            val both = merge(base, here(todos.take(2), at = t + 2_000), renamedThere)
            assertEquals("renamed", both.blocks.getValue("c1").name)
            assertEquals(2, both.items.size)
        }
    }

    @Test
    fun blocks_keepThisDevicesOrder() {
        val a = checklistBlock("a")
        val b = checklistBlock("b")
        val c = checklistBlock("c")
        val merged = merge(null, SharedState(blocks = linkedMapOf("b" to b, "a" to a)), SharedState(blocks = linkedMapOf("a" to a, "c" to c)))
        assertEquals(listOf("b", "a", "c"), merged.blocks.keys.toList())
    }

    @Test
    fun items_configFromTheSideThatChangedIt_tickOred_spentMaxed() {
        val item = items("c1", 1).single()
        val base = SharedState(items = mapOf(item.id to item))
        val here = item.copy(done = true)
        val there = item.copy(text = "renamed", spentEpochDay = 9)
        val merged = merge(base, SharedState(items = mapOf(item.id to here)), SharedState(items = mapOf(item.id to there))).items.getValue(item.id)
        assertEquals("renamed", merged.text)
        assertTrue(merged.done)
        assertEquals(9L, merged.spentEpochDay)

        val renamedHere = item.copy(text = "mine", spentEpochDay = 3)
        val tickedThere = item.copy(done = true)
        val merged2 = merge(base, SharedState(items = mapOf(item.id to renamedHere)), SharedState(items = mapOf(item.id to tickedThere))).items.getValue(item.id)
        assertEquals("mine", merged2.text)
        assertTrue(merged2.done)
        assertEquals(3L, merged2.spentEpochDay)
    }

    @Test
    fun settings_stricterValueWinsPerField() {
        val base = SharedState(settings = Settings())
        val here = base.copy(settings = Settings(dailyCapMs = 90L * 60_000, unlockWarningMs = 10_000))
        val there = base.copy(settings = Settings(dailyCapMs = 45L * 60_000, unlockWarningMs = 60_000))
        val merged = merge(base, here, there).settings
        assertEquals(45L * 60_000, merged.dailyCapMs)
        assertEquals(60_000L, merged.unlockWarningMs)
        assertEquals(Defaults.SKEW_TOLERANCE_MS, merged.skewToleranceMs)
    }

    @Test
    fun overrideSettings_stricterValueWinsPerField() {
        val base = SharedState(settings = Settings())
        val here = base.copy(settings = Settings(overridePhrase = "I really do choose to keep scrolling", overrideWaitMs = 30_000, overridesPerDay = 1, showClock = false))
        val there = base.copy(settings = Settings(overridePhrase = "ok fine", overrideWaitMs = 90_000, overrideGrantMs = 4L * 60_000, overridesPerDay = 3))
        val merged = merge(base, here, there).settings
        assertEquals("I really do choose to keep scrolling", merged.overridePhrase)
        assertEquals(90_000L, merged.overrideWaitMs)
        assertEquals(4L * 60_000, merged.overrideGrantMs)
        assertEquals(1, merged.overridesPerDay)
        assertFalse(merged.showClock)
    }

    @Test
    fun overrides_laterEndWins_andTheLogIsUnionedPerDay() {
        val early = OverrideGrant("s1", 0, t, 4L * 60_000, "phone")
        val late = OverrideGrant("s1", 0, t + 60_000, 4L * 60_000, "laptop")
        val here = SharedState(overrides = mapOf("s1" to early), overrideEpochDay = 9, overrideLog = mapOf(early.key to early.durationMs))
        val there = SharedState(overrides = mapOf("s1" to late), overrideEpochDay = 9, overrideLog = mapOf(late.key to late.durationMs))
        val merged = merge(null, here, there)
        assertEquals(late, merged.overrides["s1"])
        assertEquals(setOf(early.key, late.key), merged.overrideLog.keys)
        assertEquals(mapOf(late.key to late.durationMs), merge(null, here, there.copy(overrideEpochDay = 10)).overrideLog)
    }

    @Test
    fun unlockLog_unionOnTheSameDay_newerDayWins() {
        val here = SharedState(unlockEpochDay = 10, unlockLog = mapOf("a@1" to 100L, "b@2" to 50L))
        val there = SharedState(unlockEpochDay = 10, unlockLog = mapOf("a@1" to 100L, "c@3" to 70L))
        assertEquals(mapOf("a@1" to 100L, "b@2" to 50L, "c@3" to 70L), merge(null, here, there).unlockLog)

        val tomorrow = SharedState(unlockEpochDay = 11, unlockLog = mapOf("d@4" to 10L))
        val merged = merge(null, here, tomorrow)
        assertEquals(11L, merged.unlockEpochDay)
        assertEquals(mapOf("d@4" to 10L), merged.unlockLog)
        assertEquals("the day left behind is the evening's (I9)", here.unlockLog, merged.eveningLog)
        assertEquals("but not one from long ago", emptyMap<String, Long>(), merge(null, here, tomorrow.copy(unlockEpochDay = 13)).eveningLog)
    }

    @Test
    fun eveningLog_whatOneSideDroppedStaysDropped() {
        // Kept by a union, an entry too old would come back with every round, and be dropped and sent again.
        val both = SharedState(unlockEpochDay = 10, eveningLog = mapOf("a@1" to 100L, "b@2" to 50L))
        val pruned = both.copy(eveningLog = mapOf("b@2" to 50L))
        assertEquals(pruned.eveningLog, merge(both, pruned, both).eveningLog)
        assertEquals(mapOf("b@2" to 50L, "c@3" to 7L), merge(both, pruned, both.copy(eveningLog = both.eveningLog + ("c@3" to 7L))).eveningLog)
    }

    @Test
    fun allowance_perDevice_newerDayThenMore() {
        val here = SharedState(allowance = mapOf("a1" to mapOf("phone" to AllowanceUse(t, 5), "laptop" to AllowanceUse(t, 9))))
        val there = SharedState(allowance = mapOf("a1" to mapOf("phone" to AllowanceUse(t, 7), "laptop" to AllowanceUse(t - 86_400_000, 30))))
        val merged = merge(null, here, there).allowance.getValue("a1")
        assertEquals(AllowanceUse(t, 7), merged["phone"])
        assertEquals(AllowanceUse(t, 9), merged["laptop"])
    }

    @Test
    fun allowance_aDayThatHasNotBegunLosesToOneThatHas() {
        val today = AllowanceUse(t - 12 * 60 * 60_000, 20L * 60_000)
        val tomorrow = AllowanceUse(t + 12 * 60 * 60_000, 0) // from a clock 13 h ahead
        val here = SharedState(allowance = mapOf("a1" to mapOf("laptop" to today)))
        val there = SharedState(allowance = mapOf("a1" to mapOf("laptop" to tomorrow)))
        assertEquals(today, merge(here, here, there).allowance.getValue("a1").getValue("laptop"))
        assertEquals(today, merge(there, there, here).allowance.getValue("a1").getValue("laptop"))
        // Once that day has come, it is the newer one.
        assertEquals(tomorrow, SharedState.merge(here, here, there, nowWall = tomorrow.dayStartWall).allowance.getValue("a1").getValue("laptop"))
    }

    @Test
    fun allowance_aGoneDevicesReportsAreDropped() {
        // Each block kept the reports of two earlier installs, and every reinstall added another.
        val day = 86_400_000L
        val today = t - t % day
        val rows = mapOf(
            "phone" to AllowanceUse(today, 5),
            "old-phone" to AllowanceUse(today - 31 * day, 9),
            "tablet" to AllowanceUse(today - 29 * day, 3),
        )
        val merged = merge(null, SharedState(allowance = mapOf("a1" to rows)), SharedState()).allowance.getValue("a1")
        assertEquals(setOf("phone", "tablet"), merged.keys)
    }

    @Test
    fun allowance_aClockAheadDoesntDropTheOthers() {
        val day = 86_400_000L
        val today = t - t % day
        val rows = mapOf("phone" to AllowanceUse(today - 29 * day, 5), "laptop" to AllowanceUse(today + 5 * day, 9))
        val merged = merge(null, SharedState(allowance = mapOf("a1" to rows)), SharedState()).allowance.getValue("a1")
        assertEquals(setOf("phone", "laptop"), merged.keys)
    }

    @Test
    fun allowance_aGoneDeviceIsDroppedOnceAndForAll() {
        val server = FakeServer()
        val clock = FakeClock()
        val block = modeBlock("a1", BlockMode.ALLOWANCE, dailyAllowanceMs = 30L * 60_000)
        val phone = Device("phone", buildWorld(listOf(block), clock = clock), clock)
        val laptop = Device("laptop", buildWorld(listOf(block), clock = clock), clock)
        val gone = clock.startOfLocalDayMs() - 40 * 86_400_000L
        server.write(SharedState.of(phone.world).let { it.copy(allowance = mapOf("a1" to mapOf("old-phone" to AllowanceUse(gone, 60_000)))) })
        repeat(2) {
            phone.sync(server)
            laptop.sync(server)
        }
        assertEquals(setOf("phone", "laptop"), server.state.allowance.getValue("a1").keys)
        assertFalse("settled", phone.sync(server))
        assertFalse("settled", laptop.sync(server))
    }

    @Test
    fun allowance_aDeletedBlocksReportsGoAndTheDevicesSettle() {
        // A block deleted with both devices' reports on the server: each kept the other's report and
        // dropped its own, so the two wrote it back and forth every minute (found 2026-12-12).
        val server = FakeServer()
        val clock = FakeClock()
        val blocks = listOf(modeBlock("a1", BlockMode.ALLOWANCE, dailyAllowanceMs = 30L * 60_000), modeBlock("a2", BlockMode.ALLOWANCE, dailyAllowanceMs = 30L * 60_000))
        val phone = Device("phone", buildWorld(blocks, clock = clock), clock)
        val laptop = Device("laptop", buildWorld(blocks, clock = clock), clock)
        repeat(2) {
            phone.sync(server)
            laptop.sync(server)
        }
        assertEquals(setOf("phone", "laptop"), server.state.allowance.getValue("a1").keys)

        phone.world = phone.world.deleteBlock("a1")
        repeat(3) {
            phone.sync(server)
            laptop.sync(server)
        }
        assertFalse("settled", phone.sync(server))
        assertFalse("settled", laptop.sync(server))
        assertEquals(setOf("a2"), server.state.allowance.keys)
        assertEquals(setOf("phone", "laptop"), server.state.allowance.getValue("a2").keys)
    }

    @Test
    fun allowance_reportsOfABlockGoneBeforeThisDeviceCameAreDroppedToo() {
        // As on the owner's server: four devices' reports, two of them from installs before the
        // current ones, of a block that no longer exists.
        val server = FakeServer()
        val clock = FakeClock()
        val block = modeBlock("a2", BlockMode.ALLOWANCE, dailyAllowanceMs = 30L * 60_000)
        val day = clock.startOfLocalDayMs()
        val gone = mapOf("old-laptop" to AllowanceUse(day - 15 * 86_400_000L, 0), "old-phone" to AllowanceUse(day - 14 * 86_400_000L, 0),
            "phone" to AllowanceUse(day, 60_000), "laptop" to AllowanceUse(day, 0))
        val phone = Device("phone", buildWorld(listOf(block), clock = clock), clock)
        val laptop = Device("laptop", buildWorld(listOf(block), clock = clock), clock)
        server.write(SharedState.of(phone.world).let { it.copy(allowance = it.allowance + ("a1" to gone)) })
        repeat(2) {
            phone.sync(server)
            laptop.sync(server)
        }
        assertFalse("settled", phone.sync(server))
        assertFalse("settled", laptop.sync(server))
        assertEquals(setOf("a2"), server.state.allowance.keys)
    }

    @Test
    fun roundTripsThroughJson() {
        val json = Json { encodeDefaults = true }
        val state = SharedState(
            blocks = mapOf("c1" to checklistBlock("c1").copy(targetDesktopApps = setOf("steam"), editedAtWall = t)),
            items = mapOf("c1-i0" to items("c1", 1).single()),
            credits = mapOf("c1" to credit("c1", t)),
            sessions = mapOf("c2" to session("c2", t)),
            lockdowns = mapOf("l1" to lockdown("l1", t, 60_000)),
            pause = Pause(0, t, Defaults.PAUSE_MS),
            lastPauseEpochDay = 3,
            unlockEpochDay = 3,
            unlockLog = mapOf("c2@$t" to 1_000L),
            allowance = mapOf("a1" to mapOf("phone" to AllowanceUse(t, 5, RunUse(5, t, t + 60_000), t))),
            overrides = mapOf("s1" to OverrideGrant("s1", 0, t, 60_000, "phone")),
            overrideEpochDay = 3,
            overrideLog = mapOf("s1@$t" to 60_000L),
        )
        val decoded = json.decodeFromString(SharedState.serializer(), json.encodeToString(SharedState.serializer(), state))
        assertEquals(state, decoded)
        // Unknown fields from a newer device must not break an older one.
        val lenient = Json { ignoreUnknownKeys = true }
        assertEquals(SharedState(), lenient.decodeFromString(SharedState.serializer(), """{"somethingNew":1}"""))
    }

    /** [state] as a device running an older xrnrule writes it back: without the fields it doesn't know. */
    private fun asAnOlderDeviceWritesIt(state: SharedState, blockFields: Set<String>, useFields: Set<String> = emptySet()): String {
        val json = Json { encodeDefaults = true }
        val doc = json.encodeToJsonElement(SharedState.serializer(), state).jsonObject
        fun JsonObject.without(fields: Set<String>) = JsonObject(this - fields)
        val blocks = JsonObject(doc.getValue("blocks").jsonObject.mapValues { it.value.jsonObject.without(blockFields) })
        val allowance = JsonObject(doc.getValue("allowance").jsonObject.mapValues { (_, byDevice) ->
            JsonObject(byDevice.jsonObject.mapValues { it.value.jsonObject.without(useFields) })
        })
        return JsonObject(doc + ("blocks" to blocks) + ("allowance" to allowance)).toString()
    }

    @Test
    fun aFieldAnOlderDeviceLeftOutIsNotTakenAsChanged() {
        val lock = BlockLock(untilWall = t + 7 * DAY_MS, setAtWall = t)
        val limit = modeBlock("a1", BlockMode.ALLOWANCE, dailyAllowanceMs = 30L * 60_000)
            .copy(opensPerDay = 3, openWaitS = 10, lock = lock, editedAtWall = t)
        val other = checklistBlock("c1").copy(editedAtWall = t)
        val agreed = SharedState(
            blocks = mapOf("a1" to limit, "c1" to other),
            allowance = mapOf("a1" to mapOf("phone" to AllowanceUse(t, 60_000, opens = 2))),
        )
        // The older device renamed the limit, deleted the other block, made one of its own, and
        // wrote back what it knows: no opens, no wait (before 628cb07), no lock (before Oct 24).
        val itsOwn = checklistBlock("new").copy(editedAtWall = t + 2)
        val older = agreed.copy(blocks = mapOf("a1" to limit.copy(name = "renamed", editedAtWall = t + 1), "new" to itsOwn))
        val text = asAnOlderDeviceWritesIt(older, setOf("opensPerDay", "openWaitS", "lock"), setOf("opens"))

        // Once the lock has ended (while it holds, the whole change would be refused as a loosening).
        val naive = SharedState.merge(agreed, agreed, Json { ignoreUnknownKeys = true }.decodeFromString(SharedState.serializer(), text), nowWall = t + 8 * DAY_MS)
        assertEquals("how it went before: the limit's opens were gone", 0, naive.blocks.getValue("a1").opensPerDay)

        val merged = merge(agreed, agreed, SharedState.fromServer(text, agreed, agreed))
        val a1 = merged.blocks.getValue("a1")
        assertEquals("renamed", a1.name)
        assertEquals(3, a1.opensPerDay)
        assertEquals(10, a1.openWaitS)
        assertEquals(lock, a1.lock)
        assertEquals(2, merged.allowance.getValue("a1").getValue("phone").opens)
        assertEquals("a block missing from the map is still deleted", setOf("a1", "new"), merged.blocks.keys)
        assertEquals("nothing to keep for a block it made", itsOwn, merged.blocks.getValue("new"))
    }

    @Test
    fun withoutABaseWhatAnOlderDeviceLeftOutComesFromHere() {
        val limit = modeBlock("a1", BlockMode.ALLOWANCE, dailyAllowanceMs = 30L * 60_000).copy(opensPerDay = 3, editedAtWall = t)
        val here = SharedState(blocks = mapOf("a1" to limit))
        val text = asAnOlderDeviceWritesIt(SharedState(blocks = mapOf("a1" to limit.copy(name = "renamed", editedAtWall = t + 1))), setOf("opensPerDay"))
        val merged = merge(null, here, SharedState.fromServer(text, null, here))
        assertEquals("renamed", merged.blocks.getValue("a1").name)
        assertEquals(3, merged.blocks.getValue("a1").opensPerDay)
    }

    @Test
    fun anotherRecordUnderTheSameKeyKeepsNothingOfTheOld() {
        val json = Json { encodeDefaults = true }
        val agreed = SharedState(sessions = mapOf("c1" to session("c1", t).copy(selfPaced = true, usedMs = mapOf("phone" to 60_000L))))
        fun older(s: UnlockSession): String {
            val doc = json.encodeToJsonElement(SharedState.serializer(), SharedState(sessions = mapOf("c1" to s))).jsonObject
            val sessions = JsonObject(doc.getValue("sessions").jsonObject.mapValues { JsonObject(it.value.jsonObject - setOf("selfPaced", "usedMs")) })
            return JsonObject(doc + ("sessions" to sessions)).toString()
        }
        // The same unlock, written back by a device that doesn't know self-paced ones: still self-paced.
        assertEquals(agreed.sessions, SharedState.fromServer(older(session("c1", t)), agreed, agreed).sessions)
        // A new unlock it made: nothing of the old one.
        val new = session("c1", t + 60 * 60_000)
        assertEquals(new, SharedState.fromServer(older(new), agreed, agreed).sessions.getValue("c1"))
    }

    @Test
    fun aCopyWithEveryFieldIsReadAsItIs() {
        val json = Json { encodeDefaults = true }
        val limit = modeBlock("a1", BlockMode.ALLOWANCE, dailyAllowanceMs = 30L * 60_000).copy(opensPerDay = 3, editedAtWall = t)
        val there = SharedState(blocks = mapOf("a1" to limit.copy(opensPerDay = 0, lock = null)))
        val here = SharedState(blocks = mapOf("a1" to limit.copy(lock = BlockLock(t + DAY_MS, t))))
        assertEquals(there, SharedState.fromServer(json.encodeToString(SharedState.serializer(), there), here, here))
    }

    @Test
    fun habitItemsSpendTheLaterDayOrTheMostThatDay() {
        val item = habitItem("c1", "push")
        val base = SharedState(items = mapOf(item.id to item))
        fun spent(day: Long, amount: Long) = SharedState(items = mapOf(item.id to item.copy(spentEpochDay = day, spentAmount = amount)))
        assertEquals(20L, merge(base, spent(5, 20), spent(5, 10)).items.getValue(item.id).spentAmount)
        assertEquals(10L, merge(base, spent(5, 20), spent(6, 10)).items.getValue(item.id).spentAmount)
        assertEquals(6L, merge(base, spent(5, 20), spent(6, 10)).items.getValue(item.id).spentEpochDay)
    }

    @Test
    fun aNumberBelowZeroFromElsewhereIsReadAsWhatItMeans() {
        // No form makes these; another device's could, or a copy edited on the server. An unlock
        // of negative length, once redeemed, couldn't be ended by the sweep (an empty range to
        // coerce into), so every event after it threw, at every start too: the engine was down.
        val clock = FakeClock()
        val block = checklistBlock("c1")
        val phone = Device("phone", buildWorld(listOf(block), mapOf("c1" to items("c1", 1)), clock), clock)
        val server = FakeServer()
        phone.sync(server)
        val there = block.copy(
            reward = block.reward.copy(unlockDurationMs = -60_000),
            dailyAllowanceMs = -1,
            opensPerDay = -1,
            lockdownMs = -1,
            editedAtWall = t + 1,
        )
        server.write(server.state.copy(blocks = mapOf("c1" to there)))
        phone.sync(server)
        val got = phone.block("c1")
        assertEquals("an unlock of no length", 0L, got.reward.unlockDurationMs)
        assertEquals("no daily limit", 0L, got.dailyAllowanceMs)
        assertEquals("no opens rule", 0, got.opensPerDay)
        assertEquals(0L, got.lockdownMs)
        phone.on(BlockEvent.ToggleChecklistItem("c1-i0", true))
        phone.on(BlockEvent.Redeem("c1"))
        clock.advance(1_000)
        phone.on(BlockEvent.Tick)
        assertEquals(BlockState.ARMED, phone.block("c1").state)

        // A session sent as one, and a wait timer below zero, the same.
        server.write(SharedState.of(phone.world).copy(sessions = mapOf("c1" to session("c1", clock.nowWallMs(), ms = -60_000))))
        phone.sync(server)
        phone.on(BlockEvent.Tick)
        assertEquals(BlockState.ARMED, phone.block("c1").state)
        val timer = timerBlock("t1")
        assertEquals(0L, BlockEdits.sane(timer.copy(trigger = timer.trigger.copy(requiredAmount = -5))).trigger.requiredAmount)
        assertEquals("all items stays all items", Defaults.ALL_ITEMS, BlockEdits.sane(block).trigger.requiredAmount)
    }
}
