package com.xern.xrnrule.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BlockTextsTest {
    private val engine = BlockEngine()
    private val all = (1..7).toSet()
    private fun window(startHour: Int, endHour: Int) = TimeWindow(startHour * 60, endHour * 60)

    private fun strict(id: String = "s", schedule: Schedule = Schedule.ALWAYS) =
        modeBlock(id, BlockMode.SCHEDULE, schedule = schedule)

    @Test
    fun daysReadAsNamesAndRanges() {
        assertEquals("Every day", BlockTexts.days(all))
        assertEquals("Weekdays", BlockTexts.days((1..5).toSet()))
        assertEquals("Weekends", BlockTexts.days(setOf(6, 7)))
        assertEquals("Mon–Thu", BlockTexts.days((1..4).toSet()))
        assertEquals("Mon, Tue", BlockTexts.days(setOf(1, 2)))
        assertEquals("Mon–Wed, Sat", BlockTexts.days(setOf(1, 2, 3, 6)))
    }

    @Test
    fun scheduleJoinsDaysWithTheSameTimes() {
        val week = (2..7).map { DayWindow(setOf(it), window(21, 22)) }
        assertEquals("Every day 21:00–22:00", BlockTexts.schedule(Schedule(setOf(1), window(21, 22), week)))
    }

    @Test
    fun scheduleJoinsTimesOnTheSameDays() {
        val s = Schedule(all, window(21, 23), listOf(DayWindow(all, window(8, 9))))
        assertEquals("Every day 08:00–09:00, 21:00–23:00", BlockTexts.schedule(s))
    }

    @Test
    fun scheduleKeepsDifferentDaysApart() {
        val s = Schedule((1..5).toSet(), window(9, 17), listOf(DayWindow(setOf(6), window(10, 12))))
        assertEquals("Weekdays 09:00–17:00 · Sat 10:00–12:00", BlockTexts.schedule(s))
    }

    @Test
    fun scheduleAllDay() {
        assertEquals("All the time", BlockTexts.schedule(Schedule.ALWAYS))
        assertEquals("Weekends", BlockTexts.schedule(Schedule(setOf(6, 7), null)))
    }

    @Test
    fun durations() {
        assertEquals("< 1 min", BlockTexts.duration(30_000))
        assertEquals("45 min", BlockTexts.duration(45 * 60_000L))
        assertEquals("2 h", BlockTexts.duration(120 * 60_000L))
        assertEquals("3 h 12 min", BlockTexts.duration(192 * 60_000L))
    }

    @Test
    fun headlineOfBlockedHoursSaysUntilWhen() {
        val clock = FakeClock() // 12:00 UTC
        val block = strict(schedule = Schedule(all, window(9, 17)))
        val world = buildWorld(listOf(block), clock = clock)
        assertEquals(BlockTexts.Headline("Blocked until 17:00", BlockTexts.Tone.BLOCKED), BlockTexts.headline(engine, world, block, clock))
    }

    @Test
    fun headlineOutsideItsHoursSaysWhenTheyStart() {
        val clock = FakeClock()
        val block = strict(schedule = Schedule(all, window(21, 23)))
        val world = buildWorld(listOf(block), clock = clock)
        assertEquals(BlockTexts.Headline("Open · blocks at 21:00", BlockTexts.Tone.OPEN), BlockTexts.headline(engine, world, block, clock))
    }

    /** Thursday 15 January 2026 is [FakeClock]'s day; [ahead] days later at noon. */
    private fun tomorrow(block: Block, ahead: Int = 0) = BlockTexts.tomorrow(block, FakeClock(wall = BASE_WALL + ahead * DAY_MS))

    @Test
    fun tomorrowSaysItsMinutesWhereTheyDiffer() {
        val block = modeBlock("a", BlockMode.ALLOWANCE, dailyAllowanceMs = 30 * 60_000L).copy(limitByDay = mapOf(6 to 2 * 3_600_000L))
        assertNull("Thursday: Friday is the same", tomorrow(block))
        assertEquals("Tomorrow 2 h", tomorrow(block, 1))
        assertEquals("Tomorrow 30 min", tomorrow(block, 2))
        // A limit on its way down (I65), the day before its step.
        val down = modeBlock("a", BlockMode.ALLOWANCE, dailyAllowanceMs = 30 * 60_000L)
            .copy(stepDown = StepDown(10 * 60_000L, 5 * 60_000L, FakeClock().epochDay()))
        assertNull(tomorrow(down, 5))
        assertEquals("Tomorrow 25 min", tomorrow(down, 6))
        // Only on weekdays: Saturday has none.
        val weekdays = block.copy(limitByDay = emptyMap(), schedule = Schedule((1..5).toSet()))
        assertEquals("Tomorrow no limit", tomorrow(weekdays, 1))
        assertNull(tomorrow(weekdays, 2))
        assertEquals("Tomorrow 30 min", tomorrow(weekdays, 3))
    }

    @Test
    fun tomorrowSaysTheNextHoursWhereTheyDiffer() {
        val block = strict(schedule = Schedule((1..5).toSet(), window(9, 17), listOf(DayWindow(setOf(5), window(20, 22)))))
        assertEquals("Tomorrow 09:00–17:00, 20:00–22:00", tomorrow(block))
        assertEquals("Friday: nothing until Monday", "Mon 09:00–17:00", tomorrow(block, 1))
        assertNull("Saturday: Sunday is as free", tomorrow(block, 2))
        assertEquals("Tomorrow 09:00–17:00", tomorrow(block, 3))
        assertEquals("Tomorrow all day", tomorrow(strict(schedule = Schedule(setOf(5))), 0))
        assertNull(tomorrow(strict(schedule = Schedule(all, window(9, 17)))))
        assertNull(tomorrow(strict()))
        assertNull("no days at all", tomorrow(strict(schedule = Schedule(emptySet()))))
        assertEquals("its one day is today: the same in a week", "Thu 09:00–17:00", tomorrow(strict(schedule = Schedule(setOf(4), window(9, 17)))))
    }

    @Test
    fun tomorrowSaysBothTogether() {
        val block = modeBlock("a", BlockMode.ALLOWANCE, dailyAllowanceMs = 30 * 60_000L)
            .copy(limitByDay = mapOf(5 to 45 * 60_000L, 6 to 60 * 60_000L), blockedHours = Schedule((1..5).toSet(), window(9, 17), listOf(DayWindow(setOf(5), window(18, 19)))))
        assertEquals("Tomorrow 45 min · 09:00–17:00, 18:00–19:00", tomorrow(block))
        assertEquals("Tomorrow 1 h · Mon 09:00–17:00", tomorrow(block, 1))
        assertNull("off", tomorrow(block.copy(enabled = false)))
        assertNull("only watching", tomorrow(block.copy(watchSinceWall = 1)))
        assertNull(tomorrow(modeBlock("l", BlockMode.LOCKDOWN, lockdownMs = 60_000)))
    }

    @Test
    fun headlineOfALimit() {
        val clock = FakeClock()
        val block = modeBlock("a", BlockMode.ALLOWANCE, dailyAllowanceMs = 30 * 60_000L)
        var world = buildWorld(listOf(block), clock = clock, foregroundPkg = "com.target")
        assertEquals("Open · 30 min left today", BlockTexts.headline(engine, world, block, clock).text)
        clock.advance(31 * 60_000L)
        world = engine.reduce(world, BlockEvent.Tick, clock).world
        val now = BlockTexts.headline(engine, world, world.block("a")!!, clock)
        assertEquals(BlockTexts.Headline("Limit reached · back tomorrow", BlockTexts.Tone.BLOCKED), now)
    }

    @Test
    fun aBreakIsntWhyALockedBlockIsOpen() {
        val clock = FakeClock()
        val block = modeBlock("a", BlockMode.ALLOWANCE, dailyAllowanceMs = 30L * 60_000)
        val resting = engine.reduce(buildWorld(listOf(block), clock = clock), BlockEvent.StartPause(), clock).world
        assertEquals("Open · break ends in 15 min", BlockTexts.headline(engine, resting, block, clock).text)

        val at = clock.nowWallMs()
        val locked = block.copy(lock = BlockLock(untilWall = at + 60_000, setAtWall = at))
        val world = resting.copy(blocks = listOf(locked))
        assertEquals("Open · 30 min left today", BlockTexts.headline(engine, world, locked, clock).text)
    }

    @Test
    fun headlineOfAHabitBlock() {
        val clock = FakeClock()
        val armed = checklistBlock("c")
        assertEquals("Blocked until you do the habit", BlockTexts.headline(engine, buildWorld(listOf(armed), clock = clock), armed, clock).text)
        val earned = armed.copy(state = BlockState.EARNED)
        assertEquals(
            BlockTexts.Headline("Ready to open", BlockTexts.Tone.READY),
            BlockTexts.headline(engine, buildWorld(listOf(earned), clock = clock), earned, clock),
        )
    }

    /** A limit used up, its hours as given: the state a block screen most often has to explain. */
    private fun spentLimit(clock: FakeClock, hours: Schedule? = null): Pair<World, Block> {
        val block = modeBlock("a", BlockMode.ALLOWANCE, dailyAllowanceMs = 30 * 60_000L).copy(blockedHours = hours)
        var world = buildWorld(listOf(block), clock = clock, foregroundPkg = "com.target")
        clock.advance(31 * 60_000L)
        world = engine.reduce(world, BlockEvent.Tick, clock).world
        return world to world.block("a")!!
    }

    @Test
    fun aLimitOverAtMidnightStillWaitsOutHoursThatStartThen() {
        val clock = FakeClock() // 12:31 by then, a Thursday, outside its hours: they'd have stopped the limit counting
        val (world, block) = spentLimit(clock, Schedule(all, window(0, 6)))
        assertEquals("Fri 06:00", BlockTexts.clockTime(BlockTexts.freeAtWall(engine, world, block, clock)!!, clock))
    }

    @Test
    fun blockedHoursSayWhenTheyAreBack() {
        val clock = FakeClock() // 12:00 UTC
        val block = strict(schedule = Schedule(all, window(9, 17)))
        val world = buildWorld(listOf(block), clock = clock)
        assertEquals(BlockTexts.Back("Back at 17:00", "Blocked hours · 5 h to go"), BlockTexts.back(engine, world, block, clock))
    }

    // It said "Blocked hours", of a block that has none.
    @Test
    fun aBlockThatNeverOpensSaysAllTheTime() {
        val clock = FakeClock()
        val block = strict(schedule = Schedule.ALWAYS)
        val world = buildWorld(listOf(block), clock = clock)
        assertEquals(BlockTexts.Back("Blocked for now", "All the time"), BlockTexts.back(engine, world, block, clock))
    }

    @Test
    fun aSpentLimitIsBackAtMidnight() {
        val clock = FakeClock()
        val (world, block) = spentLimit(clock)
        assertEquals(BlockTexts.Back("Back at midnight", "Today's 30 min is used up · 11 h 29 min to go"), BlockTexts.back(engine, world, block, clock))
    }

    @Test
    fun aSpentLimitBeforeHoursIsBackWhenBothAreOver() {
        val clock = FakeClock()
        val (world, block) = spentLimit(clock, Schedule(all, window(0, 6)))
        assertEquals("Back Fri 06:00", BlockTexts.back(engine, world, block, clock)!!.at)
    }

    @Test
    fun aHabitHasNoTimeToBeBackBy() {
        val clock = FakeClock()
        val block = timerBlock("h")
        assertNull(BlockTexts.back(engine, buildWorld(listOf(block), clock = clock), block, clock))
    }

    @Test
    fun aHabitBlockSaysWhatItWants() {
        val clock = FakeClock()
        val block = checklistBlock("c", unlockMs = 60 * 60_000L)
        val armed = buildWorld(listOf(block), mapOf("c" to items("c", 1)), clock)
        fun why(world: World) = BlockTexts.why(engine, world, null, world.block("c"), clock)
        assertEquals("Do its habits to open it.", why(armed))
        val earned = engine.reduce(armed, BlockEvent.ToggleChecklistItem("c-i0", true), clock).world
        assertEquals("Its habits are done: it's ready to open.", why(earned))
        assertNull(BlockTexts.why(engine, armed, null, null, clock))
    }

    // The block page said "ready to open" with no way to open it: the day's unlock time was used up.
    @Test
    fun anEarnedUnlockTheDayHasNoTimeForIsNotReadyToOpen() {
        val clock = FakeClock()
        val block = checklistBlock("c", unlockMs = 60 * 60_000L).copy(targetPackages = emptySet(), targetSites = setOf("a.example"))
        val earned = engine.reduce(buildWorld(listOf(block), mapOf("c" to items("c", 1)), clock), BlockEvent.ToggleChecklistItem("c-i0", true), clock).world
        val used = earned.copy(unlockLog = mapOf("x@1" to 15 * 60_000L), dailyUsageEpochDay = clock.epochDay())
        val spent = "Its habits are done, but there isn't enough unlock time left today."
        assertEquals(spent, BlockTexts.why(engine, used, null, used.block("c"), clock))
        assertEquals(spent, ExtensionApi.verdict(engine, used, "a.example", clock, null).why)
    }

    @Test
    fun anOpenBlockHasNothingToSay() {
        val clock = FakeClock()
        val block = strict(schedule = Schedule(all, window(21, 23)))
        assertNull(BlockTexts.back(engine, buildWorld(listOf(block), clock = clock), block, clock))
    }

    @Test
    fun theScreenSpeaksForWhatHoldsLongest() {
        val clock = FakeClock() // 12:00 UTC
        val soon = strict("soon", Schedule(all, window(9, 13)))
        val late = strict("late", Schedule(all, window(9, 20)))
        val habit = timerBlock("habit")
        val world = buildWorld(listOf(habit, soon, late), clock = clock)
        assertEquals("late", BlockTexts.leading(engine, world, listOf(habit, soon, late), clock)?.id)
        assertEquals("habit", BlockTexts.leading(engine, world, listOf(habit), clock)?.id)
        assertNull(BlockTexts.leading(engine, world, emptyList(), clock))
    }

    @Test
    fun anOffBlockIsOff() {
        val clock = FakeClock()
        val off = strict().copy(enabled = false)
        assertEquals(BlockTexts.Headline("Off", BlockTexts.Tone.OFF), BlockTexts.headline(engine, buildWorld(listOf(off), clock = clock), off, clock))
    }

    @Test
    fun nextHoursLookAtEveryWindow() {
        val clock = FakeClock() // 12:00 UTC, a Thursday
        val block = strict(schedule = Schedule(setOf(1), window(9, 10), listOf(DayWindow(setOf(5), window(18, 19)))))
        assertEquals("Fri 18:00", BlockTexts.clockTime(BlockTexts.nextHoursAtWall(block, clock)!!, clock))
        assertNull(BlockTexts.nextHoursAtWall(modeBlock("a", BlockMode.ALLOWANCE), clock))
    }

    @Test
    fun summaryCountsOnlyWhatHoldsHere() {
        val clock = FakeClock()
        val blocked = strict("1")
        val open = strict("2", schedule = Schedule(all, window(21, 23))).copy(targetPackages = setOf("com.other"))
        val off = strict("3").copy(enabled = false)
        val laptop = strict("4").copy(devices = Devices.LAPTOP)
        val world = buildWorld(listOf(blocked, open, off, laptop), clock = clock).copy(deviceKind = DeviceKind.PHONE)
        assertEquals("1 blocked · 1 open", BlockTexts.summary(engine, world, clock))
        assertNull(BlockTexts.summary(engine, buildWorld(listOf(off), clock = clock), clock))
    }

    @Test
    fun anEarnedUnlockSaysWhatItSpendsOfTodayBeforeItsTaken() {
        assertEquals("Today 0 → 15 / 60 min", BlockTexts.unlockCost(15 * 60_000L, 0, 60 * 60_000L))
        assertEquals("Today 15 → 30 / 60 min", BlockTexts.unlockCost(15 * 60_000L, 15 * 60_000L, 60 * 60_000L))

        // From the world: open unlocks count at their full length (I9), and the credit is what opens.
        val clock = FakeClock()
        val blocks = listOf("a", "b").map { checklistBlock(it, target = "com.$it", unlockMs = 20L * 60_000) }
        var world = buildWorld(blocks, blocks.associate { it.id to items(it.id, 1) }, clock = clock)
        assertNull("nothing earned yet", BlockTexts.unlockCost(engine, world, "a", clock))
        for (id in listOf("a", "b")) world = engine.reduce(world, BlockEvent.ToggleChecklistItem("$id-i0", true), clock).world
        assertEquals("Today 0 → 20 / 60 min", BlockTexts.unlockCost(engine, world, "a", clock))
        world = engine.reduce(world, BlockEvent.Redeem("a"), clock).world
        assertEquals("Today 20 → 40 / 60 min", BlockTexts.unlockCost(engine, world, "b", clock))

        // Past the daily limit it can't be taken: the refusal says so instead.
        val full = world.copy(settings = world.settings.copy(dailyCapMs = 30L * 60_000))
        assertNull(BlockTexts.unlockCost(engine, full, "b", clock))
    }

    // "Blocked until 17:00" of a block that then still asks for its habit read as a promise.
    @Test
    fun hoursOfAHabitBlockSayTheHabitIsStillToDo() {
        val clock = FakeClock()
        val block = checklistBlock("c", target = "com.target").copy(blockedHours = Schedule(all, window(9, 17)))
        val world = buildWorld(listOf(block), mapOf("c" to items("c", 1)), clock)
        assertEquals("Blocked until 17:00, then do the habit", BlockTexts.headline(engine, world, block, clock).text)
        assertEquals("Blocked hours · 5 h to go, then do the habit", BlockTexts.back(engine, world, block, clock)!!.why)
        val limitFirst = block.copy(dailyAllowanceMs = 30 * 60_000L)
        assertEquals("free minutes come first", "Blocked until 17:00", BlockTexts.headline(engine, buildWorld(listOf(limitFirst), clock = clock), limitFirst, clock).text)
    }

    // On a day left out of its schedule it said "1 h left today", of a limit that stops nothing that day.
    @Test
    fun aDayWithoutItsRulesSaysSo() {
        val clock = FakeClock() // a Thursday
        val block = modeBlock("a", BlockMode.ALLOWANCE, dailyAllowanceMs = 3_600_000L, schedule = Schedule(all - 4, null))
        val world = buildWorld(listOf(block), clock = clock)
        assertEquals(BlockTexts.Headline("Open · its rules start tomorrow", BlockTexts.Tone.OPEN), BlockTexts.headline(engine, world, block, clock))
    }

    // Its card said "4 min left today" while another block over the same site kept it shut.
    @Test
    fun anOpenBlockWhoseSitesAreAllShutByAnotherSaysWhich() {
        val clock = FakeClock()
        val a = modeBlock("a", BlockMode.ALLOWANCE, targetPackages = emptySet(), targetSites = setOf("a.example"), dailyAllowanceMs = 600_000)
        val both = strict("both").copy(name = "Social", targetPackages = emptySet(), targetSites = setOf("a.example", "b.example"))
        val world = engine.reduce(buildWorld(listOf(a, both), clock = clock), BlockEvent.Tick, clock).world
        assertEquals(BlockTexts.Headline("Blocked by Social", BlockTexts.Tone.BLOCKED), BlockTexts.headline(engine, world, a, clock))
        val more = a.copy(targetSites = setOf("a.example", "c.example"))
        val part = engine.reduce(buildWorld(listOf(more, both), clock = clock), BlockEvent.Tick, clock).world
        assertEquals("c.example is open", "Open · 10 min left today", BlockTexts.headline(engine, part, more, clock).text)
    }

    @Test
    fun anEarnedUnlockTooLongForTheDaySaysSo() {
        val clock = FakeClock()
        val block = checklistBlock("c", unlockMs = 60 * 60_000L)
        val earned = engine.reduce(buildWorld(listOf(block), mapOf("c" to items("c", 1)), clock), BlockEvent.ToggleChecklistItem("c-i0", true), clock).world
        assertEquals("Ready to open", BlockTexts.headline(engine, earned, earned.block("c")!!, clock).text)
        val used = earned.copy(unlockLog = mapOf("x@1" to 15 * 60_000L), dailyUsageEpochDay = clock.epochDay())
        assertEquals("Done · not enough unlock time left today", BlockTexts.headline(engine, used, used.block("c")!!, clock).text)
    }

    // A block still asking for its habit came first in the list, so the block screen said "finish
    // your habits first" and offered no way to open the one that was ready.
    @Test
    fun theBlockScreenSpeaksForTheOneThatCanOpen() {
        val clock = FakeClock()
        val target = Target(site = "a.example")
        val asking = checklistBlock("asking").copy(targetPackages = emptySet(), targetSites = setOf("a.example"))
        val ready = asking.copy(id = "ready", state = BlockState.EARNED)
        fun world(vararg b: Block) = buildWorld(b.toList(), clock = clock)
            .copy(credits = mapOf("ready" to EarnedCredit("ready", clock.nowMonotonicMs(), clock.nowWallMs(), clock.nowWallMs() + 3_600_000, 300_000)))
        fun leads(w: World) = BlockTexts.leading(engine, w, w.blocks, clock, target)?.id
        assertEquals("ready", leads(world(asking, ready)))
        // Its unlock doesn't open the other's hold (a whole-site rule beside one on everything, I6): the habit still to do leads.
        assertEquals("asking", leads(world(ready, asking.copy(targetSites = emptySet(), everything = true))))
        // Nor can one open with the day's unlock time spent.
        assertEquals("asking", leads(world(asking, ready).copy(unlockLog = mapOf("x@1" to 60 * 60_000L), dailyUsageEpochDay = clock.epochDay())))
    }

    /** A spent limit, resting too when [row]; FakeClock starts at the given hour. */
    private fun spent(block: Block, clock: FakeClock, row: Boolean = false) = buildWorld(listOf(block), clock = clock).let { w ->
        w.copy(
            progress = w.progress + (block.id to w.progress.getValue(block.id).copy(accumulatedMs = block.dailyAllowanceMs, limitUsedMs = block.dailyAllowanceMs)),
            runs = if (row) mapOf(block.id to RunUse(breakUntilWall = clock.nowWallMs() + 14 * 60_000L)) else emptyMap(),
        )
    }

    private fun noon() = FakeClock(wall = java.time.Instant.parse("2026-01-15T12:00:00Z").toEpochMilli())

    @Test
    fun aLimitLetsGoWhenItsScheduleEnds() {
        val clock = noon()
        val block = modeBlock("a", BlockMode.ALLOWANCE, dailyAllowanceMs = 10 * 60_000L, schedule = Schedule(all, window(9, 17)))
        val w = spent(block, clock)
        assertEquals("Back at 17:00", BlockTexts.back(engine, w, block, clock)?.at)
        assertEquals("Limit reached · back 17:00", BlockTexts.headline(engine, w, block, clock).text)
    }

    @Test
    fun theHeadlineAndTheScreenGiveTheSameTime() {
        val clock = noon()
        val limit = modeBlock("a", BlockMode.ALLOWANCE, dailyAllowanceMs = 30 * 60_000L).copy(sessionMs = 15 * 60_000L, sessionBreakMs = 14 * 60_000L)
        val both = spent(limit, clock, row = true)
        assertEquals(BlockTexts.Back("Back at midnight", "Today's 30 min is used up · 12 h to go"), BlockTexts.back(engine, both, limit, clock))
        assertEquals("Limit reached · back tomorrow", BlockTexts.headline(engine, both, limit, clock).text)

        // Hours over at 13:00 free nothing with the limit gone.
        val hours = limit.copy(sessionMs = 0, sessionBreakMs = 0, blockedHours = Schedule(all, window(11, 13)))
        assertEquals("Back at midnight", BlockTexts.back(engine, spent(hours, clock), hours, clock)?.at)

        val habit = checklistBlock("h").copy(dailyAllowanceMs = 30 * 60_000L, habitFirst = true)
        assertEquals("Limit reached · back tomorrow, then do the habit", BlockTexts.headline(engine, spent(habit, clock), habit, clock).text)
    }

    @Test
    fun aHabitThatCanOpenNothingTodayIsNotAskedFor() {
        val clock = noon()
        val block = checklistBlock("c")
        val w = buildWorld(listOf(block), clock = clock)
        fun why(w: World) = BlockTexts.why(engine, w, null, w.block("c"), clock)
        assertEquals("Do its habits to open it.", why(w))
        val full = w.copy(unlockLog = mapOf("x@1" to w.settings.dailyCapMs), dailyUsageEpochDay = clock.epochDay())
        assertEquals("Not enough unlock time left today.", why(full))
        assertEquals("Not enough unlock time left today", BlockTexts.headline(engine, full, block, clock).text)
        val done = w.copy(
            habits = listOf(Habit("m", "Meditate", HabitKind.CHECK)),
            checklist = mapOf("c" to listOf(ChecklistItem("i", "c", "Meditate", 0, habitId = "m", spentEpochDay = w.habitDay(clock), spentAmount = 1))),
        )
        assertEquals("Done for today", BlockTexts.headline(engine, done, block, clock).text)
        assertEquals("Its habits are done, and used up for today.", why(done))
    }
}
