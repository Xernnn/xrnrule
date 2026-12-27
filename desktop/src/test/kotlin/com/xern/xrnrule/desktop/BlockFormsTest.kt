package com.xern.xrnrule.desktop

import com.xern.xrnrule.desktop.BlockForms.Form
import com.xern.xrnrule.desktop.BlockForms.LinkedHabit
import com.xern.xrnrule.desktop.BlockForms.Result
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.BlockState
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.CombineMode
import com.xern.xrnrule.domain.DayWindow
import com.xern.xrnrule.domain.Devices
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.LinkedDay
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.StepDown
import com.xern.xrnrule.domain.TargetCap
import com.xern.xrnrule.domain.TimeWindow
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.epochDay
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockFormsTest {

    private val clock = object : Clock {
        override fun nowMonotonicMs() = 5_000_000L
        override fun nowWallMs() = 1_800_000_000_000L
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private fun ok(r: Result) = (r as? Result.Ok) ?: error("expected Ok, got $r")

    private fun reason(r: Result) = (r as? Result.Invalid)?.reason ?: error("expected Invalid, got $r")

    @Test
    fun aHabitBlockGetsItsTasksAndLinkedHabits() {
        val r = ok(
            BlockForms.create(
                World(),
                Form(
                    name = " Games ",
                    desktopApps = listOf("steam"),
                    sites = listOf("https://www.Reddit.com/r/x"),
                    items = listOf("Stretch", " "),
                    linked = listOf(LinkedHabit("u1", "Plank", yesterday = true, goal = true)),
                ),
                clock,
            ),
        )
        val b = r.block
        assertEquals("Games", b.name)
        assertEquals(setOf("steam"), b.targetDesktopApps)
        assertEquals(setOf("reddit.com/r/x"), b.targetSites) // I46
        assertEquals(TriggerType.CHECKLIST, b.trigger.type)
        assertEquals(EnforcementTier.SOFT, b.enforcementTier)
        val items = r.world.items(b.id)
        assertEquals(listOf("Stretch", "Plank"), items.map { it.text })
        assertEquals("u1", items[1].habitId)
        assertEquals(LinkedDay.YESTERDAY, items[1].linkedDay)
        assertTrue(items[1].countsGoal)
    }

    @Test
    fun theFormSaysWhatsMissing_inThePhonesWords() {
        assertEquals("Pick an app, add a website, or block everything", reason(BlockForms.create(World(), Form(name = "x", items = listOf("a")), clock)))
        assertEquals("Give the block a name", reason(BlockForms.create(World(), Form(sites = listOf("a.com"), items = listOf("a")), clock)))
        assertEquals("Add at least one task", reason(BlockForms.create(World(), Form(name = "x", sites = listOf("a.com")), clock)))
        assertEquals(
            "An unlock can't be longer than your daily unlock limit (60 min)",
            reason(BlockForms.create(World(), Form(name = "x", sites = listOf("a.com"), items = listOf("a"), unlockMin = 90), clock)),
        )
        assertEquals(
            "Start and end time can't be the same",
            reason(BlockForms.create(World(), Form(name = "x", sites = listOf("a.com"), mode = BlockMode.SCHEDULE, startMin = 600, endMin = 600), clock)),
        )
    }

    @Test
    fun aBlockCanHoldOnOneDevice() {
        val phoneOnly = ok(BlockForms.create(World(), Form(name = "x", sites = listOf("a.com"), items = listOf("a"), devices = Devices.PHONE), clock))
        assertEquals(Devices.PHONE, phoneOnly.block.devices)
        assertEquals(
            "Nothing here is blocked on that device: add a website, or one of its apps",
            reason(BlockForms.create(World(), Form(name = "y", desktopApps = listOf("steam"), items = listOf("a"), devices = Devices.PHONE), clock)),
        )
        val both = ok(BlockForms.edit(phoneOnly.world, Form(id = phoneOnly.block.id, name = "x", sites = listOf("a.com"), items = listOf("a")), clock))
        assertEquals(Devices.BOTH, both.block.devices)
    }

    @Test
    fun selfPacedIsForHabitBlocksOnly() {
        val habit = ok(BlockForms.create(World(), Form(name = "x", sites = listOf("a.com"), items = listOf("a"), selfPaced = true), clock))
        assertTrue(habit.block.selfPaced)
        val limit = ok(BlockForms.create(World(), Form(name = "y", sites = listOf("b.com"), mode = BlockMode.ALLOWANCE, selfPaced = true), clock))
        assertFalse(limit.block.selfPaced)
        val back = ok(BlockForms.edit(habit.world, Form(id = habit.block.id, name = "x", sites = listOf("a.com"), items = listOf("a"), selfPaced = false), clock))
        assertFalse(back.block.selfPaced)
    }

    @Test
    fun aLockdownStartsWhenMade_andATimerAndTasksCombine() {
        val lockdown = ok(BlockForms.create(World(), Form(name = "Focus", sites = listOf("a.com"), mode = BlockMode.LOCKDOWN, lockdownMin = 45), clock))
        assertEquals(45 * 60_000L, lockdown.world.lockdowns[lockdown.block.id]?.durationMs)

        val both = ok(BlockForms.create(World(), Form(name = "Both", sites = listOf("a.com"), timer = true, timerMin = 20, combineOr = true, items = listOf("a")), clock))
        assertEquals(TriggerType.COMBINED, both.block.trigger.type)
        assertEquals(CombineMode.OR, both.block.trigger.combineMode)
        assertEquals(20 * 60_000L, both.block.trigger.requiredAmount)
    }

    @Test
    fun anEditKeepsKindMethodPhoneAppsAndState_andTakingASiteAwayLoosens() {
        val made = ok(BlockForms.create(World(), Form(name = "Games", sites = listOf("a.com", "b.com"), items = listOf("a")), clock))
        val world = made.world.copy(
            blocks = made.world.blocks.map { it.copy(targetPackages = setOf("com.game"), state = BlockState.EARNED) },
        )
        val edited = ok(BlockForms.edit(world, Form(id = made.block.id, name = "Games", mode = BlockMode.LOCKDOWN, timer = true, sites = listOf("a.com")), clock))
        assertEquals(BlockMode.HABIT, edited.block.mode)
        assertEquals(TriggerType.CHECKLIST, edited.block.trigger.type)
        assertEquals(setOf("com.game"), edited.block.targetPackages)
        assertEquals(BlockState.EARNED, edited.block.state)
        assertTrue(BlockEdits.loosens(world.block(made.block.id)!!, edited.block))
        assertFalse(BlockEdits.loosens(world.block(made.block.id)!!, edited.block.copy(targetSites = setOf("a.com", "b.com", "c.com"))))
    }

    @Test
    fun minutesTooManyToCountAreRefused() {
        val made = ok(BlockForms.create(World(), Form(name = "Feeds", mode = BlockMode.ALLOWANCE, sites = listOf("a.com"), allowanceMin = 30), clock))
        // Times 60 000 this wraps around a Long to a limit below zero, which the engine reads as no
        // limit and BlockEdits.loosens doesn't take for a bigger one: it was saved at once, lock or not.
        val huge = Form(id = made.block.id, name = "Feeds", mode = BlockMode.ALLOWANCE, sites = listOf("a.com"), allowanceMin = 200_000_000_000_000)
        assertEquals("That's more minutes than there are in a year", reason(BlockForms.edit(made.world, huge, clock)))
        assertEquals("That's more minutes than there are in a year", reason(BlockForms.create(World(), huge.copy(id = null), clock)))
        ok(BlockForms.edit(made.world, huge.copy(allowanceMin = 24 * 60), clock))
    }

    @Test
    fun aTaskIsRemovedOnlyFromTheBlockItWasAskedOf() {
        val a = ok(BlockForms.create(World(), Form(name = "A", sites = listOf("a.com"), items = listOf("easy")), clock))
        val b = ok(BlockForms.create(a.world, Form(name = "B", sites = listOf("b.com"), items = listOf("hard")), clock))
        val hard = b.world.items(b.block.id)[0].id
        // The wait, the lock and hardcore were checked for the block named: not a way into another's tasks.
        assertEquals(b.world, BlockForms.removeItem(b.world, a.block.id, hard))
        assertTrue(BlockForms.removeItem(b.world, b.block.id, hard).items(b.block.id).isEmpty())
    }

    @Test
    fun itemsComeAndGo_andDeletingClearsEverything() {
        val made = ok(BlockForms.create(World(), Form(name = "G", sites = listOf("a.com"), items = listOf("a")), clock))
        var w = BlockForms.addItem(made.world, made.block.id, " Read ")
        w = BlockForms.linkHabit(w, made.block.id, LinkedHabit("u1", "Plank"))
        w = BlockForms.linkHabit(w, made.block.id, LinkedHabit("u1", "Plank")) // once only
        assertEquals(listOf("a", "Read", "Plank"), w.items(made.block.id).map { it.text })
        w = BlockForms.removeItem(w, made.block.id, w.items(made.block.id)[0].id)
        assertEquals(listOf(0, 1), w.items(made.block.id).map { it.order })
        w = BlockForms.delete(w, made.block.id)
        assertTrue(w.blocks.isEmpty())
        assertNotNull(w.checklist)
        assertTrue(made.block.id !in w.checklist)
    }

    @Test
    fun aLimitCanHaveARowRuleExceptionsAndItsOwnPerDevice() {
        val r = ok(
            BlockForms.create(
                World(),
                Form(
                    name = "YouTube",
                    mode = BlockMode.ALLOWANCE,
                    sites = listOf("https://www.youtube.com/"),
                    exceptSites = listOf("music.youtube.com"),
                    allowanceMin = 30,
                    rowMin = 15,
                    rowBreakMin = 10,
                    perDevice = true,
                ),
                clock,
            ),
        )
        assertEquals(setOf("youtube.com"), r.block.targetSites)
        assertEquals(setOf("music.youtube.com"), r.block.exceptSites)
        assertEquals(30L * 60_000, r.block.dailyAllowanceMs)
        assertEquals(15L * 60_000, r.block.sessionMs)
        assertEquals(10L * 60_000, r.block.sessionBreakMs)
        assertTrue(r.block.perDevice)

        // No daily limit, only the row rule; but not neither.
        val rowOnly = ok(BlockForms.create(World(), Form(name = "X", mode = BlockMode.ALLOWANCE, sites = listOf("x.com"), dailyOn = false, rowMin = 20), clock))
        assertEquals(0L, rowOnly.block.dailyAllowanceMs)
        assertEquals("Set minutes a day, minutes in a row, or opens a day", reason(BlockForms.create(World(), Form(name = "X", mode = BlockMode.ALLOWANCE, sites = listOf("x.com"), dailyOn = false), clock)))

        // Turning the row rule off loosens the block.
        val edited = ok(BlockForms.edit(r.world, Form(id = r.block.id, name = "YouTube", sites = listOf("youtube.com"), exceptSites = listOf("music.youtube.com"), allowanceMin = 30, rowMin = 0, perDevice = true), clock))
        assertEquals(0L, edited.block.sessionMs)
        assertTrue(BlockEdits.loosens(r.block, edited.block))
    }

    @Test
    fun aLimitCanBeOpensAloneWithAPause_andLeavingItOutLoosens() {
        val form = Form(name = "Insta", mode = BlockMode.ALLOWANCE, sites = listOf("instagram.com"), dailyOn = false, opensPerDay = 3, openWaitS = 5)
        val r = ok(BlockForms.create(World(), form, clock))
        assertEquals(3, r.block.opensPerDay)
        assertEquals(5, r.block.openWaitS)
        assertEquals(0L, r.block.dailyAllowanceMs)

        val nothing = form.copy(opensPerDay = 0, openWaitS = 0)
        assertTrue(reason(BlockForms.create(World(), nothing, clock)).startsWith("Set minutes a day"))
        val edited = ok(BlockForms.edit(r.world, form.copy(id = r.block.id, openWaitS = 0), clock))
        assertTrue(BlockEdits.loosens(r.block, edited.block))
    }

    @Test
    fun aHabitBlockCanHoldALimitAndHours_andAnEditKeepsThem() {
        val form = Form(
            name = "YouTube", sites = listOf("youtube.com"), items = listOf("Read"),
            limitOn = true, allowanceMin = 30, rowMin = 15, rowBreakMin = 10, perDevice = true, habitFirst = true,
            hoursOn = true, hoursDays = (1..6).toSet(), hoursStartMin = 0, hoursEndMin = 840,
            hoursMore = listOf(BlockForms.Window((1..7).toSet(), 1080, 1320)),
        )
        val made = ok(BlockForms.create(World(), form, clock))
        val block = made.block
        assertEquals(BlockMode.HABIT, block.mode)
        assertEquals(30L * 60_000, block.dailyAllowanceMs)
        assertEquals(15L * 60_000, block.sessionMs)
        assertEquals(10L * 60_000, block.sessionBreakMs)
        assertTrue(block.perDevice)
        assertTrue(block.habitFirst)
        val hours = Schedule((1..6).toSet(), TimeWindow(0, 840), listOf(DayWindow((1..7).toSet(), TimeWindow(1080, 1320))))
        assertEquals(hours, block.blockedHours)
        assertEquals(Schedule.ALWAYS, block.schedule)

        val same = ok(BlockForms.edit(made.world, form.copy(id = block.id), clock)).block
        assertEquals("nothing lost in an edit", block, same)
        assertFalse(BlockEdits.loosens(block, same))

        val fewer = ok(BlockForms.edit(made.world, form.copy(id = block.id, hoursOn = false), clock)).block
        assertEquals(null, fewer.blockedHours)
        assertTrue("dropping the hours loosens", BlockEdits.loosens(block, fewer))

        val noLimit = ok(BlockForms.edit(made.world, form.copy(id = block.id, limitOn = false), clock)).block
        assertFalse(noLimit.hasLimit)
        assertFalse(noLimit.habitFirst)
        assertTrue("dropping the limit loosens", BlockEdits.loosens(block, noLimit))

        val limitFirst = ok(BlockForms.edit(made.world, form.copy(id = block.id, habitFirst = false), clock)).block
        assertTrue("so does putting the limit first", BlockEdits.loosens(block, limitFirst))
    }

    @Test
    fun aLimitBlockCanHoldHours_butAScheduleKeepsItsOwn() {
        val limit = Form(name = "Reddit", mode = BlockMode.ALLOWANCE, sites = listOf("reddit.com"), hoursOn = true, hoursAllDay = true, hoursDays = setOf(6, 7))
        val made = ok(BlockForms.create(World(), limit, clock)).block
        assertEquals(Schedule(setOf(6, 7), null), made.blockedHours)

        val schedule = Form(name = "Nights", mode = BlockMode.SCHEDULE, sites = listOf("reddit.com"), hoursOn = true, limitOn = true)
        val strict = ok(BlockForms.create(World(), schedule, clock)).block
        assertEquals(null, strict.blockedHours)
        assertFalse(strict.hasLimit)
    }

    @Test
    fun blockedHoursAreChecked() {
        val form = Form(name = "X", sites = listOf("x.com"), items = listOf("Read"), hoursOn = true)
        assertEquals("Pick at least one day for the blocked hours", reason(BlockForms.create(World(), form.copy(hoursDays = emptySet()), clock)))
        assertEquals("Blocked hours can't start and end at the same time", reason(BlockForms.create(World(), form.copy(hoursStartMin = 60, hoursEndMin = 60), clock)))
        assertEquals("Those times don't make sense", reason(BlockForms.create(World(), form.copy(hoursEndMin = 2000), clock)))
        assertEquals("Set how long the break is", reason(BlockForms.create(World(), form.copy(limitOn = true, rowMin = 10, rowBreakMin = 0), clock)))
    }

    @Test
    fun aScheduleCanHaveMoreTimes() {
        val r = ok(
            BlockForms.create(
                World(),
                Form(
                    name = "Social",
                    mode = BlockMode.SCHEDULE,
                    sites = listOf("reddit.com"),
                    days = (1..7).toSet(),
                    startMin = 0,
                    endMin = 14 * 60,
                    moreWindows = listOf(BlockForms.Window((1..7).toSet(), 18 * 60, 23 * 60 + 59)),
                ),
                clock,
            ),
        )
        assertEquals(1, r.block.schedule.moreWindows.size)
        assertEquals(18 * 60, r.block.schedule.moreWindows.single().window.startMinuteOfDay)
        assertEquals(
            "Pick at least one day for each time",
            reason(BlockForms.create(World(), Form(name = "S", mode = BlockMode.SCHEDULE, sites = listOf("reddit.com"), moreWindows = listOf(BlockForms.Window(emptySet()))), clock)),
        )
    }

    /** A daily limit with every new setting on. */
    private val full = Form(
        name = "Video", mode = BlockMode.ALLOWANCE, desktopApps = listOf("vlc"), sites = listOf("youtube.com", "twitch.tv"), allowanceMin = 60,
        byDay = mapOf(6 to 120, 9 to 5), stepTo = 30, stepBy = 5, carryHalf = true,
        caps = listOf(BlockForms.Cap(15, listOf("site:https://www.twitch.tv/", "desk:vlc", "site:elsewhere.example")), BlockForms.Cap(0)),
        hoursOn = true, hoursStartMin = 22 * 60, hoursEndMin = 6 * 60, windDownMin = 10,
        lockOn = true, lockDays = setOf(7, 1), lockStartMin = 21 * 60, lockEndMin = 7 * 60,
    )

    @Test
    fun everyLimitSettingGoesOntoTheBlock() {
        val b = ok(BlockForms.create(World(), full, clock)).block
        assertEquals(60 * 60_000L, b.dailyAllowanceMs)
        assertEquals("a Saturday of its own; there is no ninth day", mapOf(6 to 120 * 60_000L), b.limitByDay)
        assertEquals(StepDown(30 * 60_000L, 5 * 60_000L, fromDay = clock.epochDay()), b.stepDown)
        assertTrue(b.carryHalf)
        assertEquals("only what the block blocks, named as it names it", listOf(TargetCap(15 * 60_000L, desktopApps = setOf("vlc"), sites = setOf("twitch.tv"))), b.caps)
        assertEquals(10 * 60_000L, b.windDownMs)
        assertEquals(Schedule(setOf(7, 1), TimeWindow(21 * 60, 7 * 60)), b.lockHours)
        assertEquals(0L, b.watchSinceWall)
        // A limit each has nothing to carry between, and without hours there is nothing to ease into.
        val plain = ok(BlockForms.create(World(), full.copy(perDevice = true, hoursOn = false, watch = true), clock)).block
        assertFalse(plain.carryHalf)
        assertEquals(0L, plain.windDownMs)
        assertEquals(clock.nowWallMs(), plain.watchSinceWall)
    }

    @Test
    fun aFormThatDoesntSayLeavesTheNewSettingsAlone() {
        // A page still open from before an update sends none of them.
        val made = ok(BlockForms.create(World(), full, clock))
        val old = Form(
            id = made.block.id, name = "Video", desktopApps = listOf("vlc"), sites = listOf("youtube.com", "twitch.tv"), allowanceMin = 60,
            hoursOn = true, hoursStartMin = 22 * 60, hoursEndMin = 6 * 60,
        )
        assertEquals(made.block, ok(BlockForms.edit(made.world, old, clock)).block)
        // Each off when it says so, which loosens.
        val off = ok(BlockForms.edit(made.world, old.copy(byDay = emptyMap(), stepTo = 0, carryHalf = false, caps = emptyList(), windDownMin = 0, lockOn = false), clock)).block
        assertEquals(Block(off.id, off.name, trigger = off.trigger).let { listOf(it.limitByDay, it.stepDown, it.carryHalf, it.caps, it.windDownMs, it.lockHours) },
            listOf(off.limitByDay, off.stepDown, off.carryHalf, off.caps, off.windDownMs, off.lockHours))
        assertTrue(BlockEdits.loosens(made.block, off))
        // A site taken off goes from its group too.
        val fewer = ok(BlockForms.edit(made.world, old.copy(sites = listOf("youtube.com"), desktopApps = emptyList()), clock)).block
        assertEquals(emptyList<TargetCap>(), fewer.caps)
    }

    @Test
    fun theNewSettingsSayWhatsMissingToo() {
        fun why(f: Form) = reason(BlockForms.create(World(), f, clock))
        val limit = full.copy(dailyOn = false)
        ok(BlockForms.create(World(), limit, clock)) // minutes of some of it are a limit
        assertEquals("Set minutes a day, minutes in a row, or opens a day", why(limit.copy(caps = null)))
        assertEquals("Set how many minutes each of those gets", why(limit.copy(caps = listOf(BlockForms.Cap(0, listOf("desk:vlc")), BlockForms.Cap(5, listOf("desk:vlc"))))))
        assertEquals("That's more minutes than there are in a year", why(full.copy(byDay = mapOf(1 to Long.MAX_VALUE / 10))))
        assertEquals("That's more minutes than there are in a year", why(full.copy(caps = listOf(BlockForms.Cap(Long.MAX_VALUE / 10, listOf("desk:vlc"))))))
        assertEquals("Locked hours can't start and end at the same time", why(full.copy(lockStartMin = 60, lockEndMin = 60)))
        // Around the clock would be a lock only an emergency unlock ends.
        assertEquals("Leave some time unlocked", why(full.copy(lockAllDay = true, lockDays = (1..7).toSet())))
        val halves = full.copy(lockDays = (1..7).toSet(), lockStartMin = 0, lockEndMin = 720, lockMore = listOf(BlockForms.Window((1..7).toSet(), 720, 0)))
        assertEquals("Leave some time unlocked", why(halves))
        ok(BlockForms.create(World(), full.copy(lockAllDay = true, lockDays = (1..6).toSet()), clock))
        assertEquals("Pick at least one day for each of the locked hours", why(full.copy(lockDays = emptySet())))
    }

    /** The phone's "always" and whole days: saved here, such a schedule became 9 to 5. */
    @Test
    fun aScheduleOfWholeDaysStaysOne() {
        val whole = Block("b", "B", targetSites = setOf("reddit.com"), mode = BlockMode.SCHEDULE, schedule = Schedule(setOf(6, 7), null), trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS))
        val form = Form(id = "b", name = "B", sites = listOf("reddit.com"), days = setOf(6, 7), allDay = true)
        assertEquals(whole.schedule, ok(BlockForms.edit(World(blocks = listOf(whole)), form, clock)).block.schedule)
    }

    private val limit = Block(
        "b", "Video", targetSites = setOf("a.com"), targetPackages = setOf("com.video"), mode = BlockMode.ALLOWANCE, dailyAllowanceMs = 600_000,
        trigger = Trigger(TriggerType.CHECKLIST, -1, TriggerUnit.ITEMS),
    )
    private val edit = Form(id = "b", name = "Video", sites = listOf("a.com"), allowanceMin = 10, limitOn = true, shape = true, mode = BlockMode.ALLOWANCE)

    @Test
    fun anEditAddsPhoneAppsAndKinds_andTakingOneAwayLoosens() {
        val world = World(blocks = listOf(limit))
        val more = ok(BlockForms.edit(world, edit.copy(phoneApps = listOf("com.video", "com.photos"), kinds = listOf("game")), clock)).block
        assertEquals(setOf("com.video", "com.photos"), more.targetPackages)
        assertEquals(setOf("game"), more.targetCategories)
        assertFalse(BlockEdits.loosens(limit, more))
        assertTrue(BlockEdits.loosens(limit, ok(BlockForms.edit(world, edit.copy(phoneApps = emptyList()), clock)).block))
        assertEquals("a form that doesn't say keeps them", limit.targetPackages, ok(BlockForms.edit(world, edit, clock)).block.targetPackages)
        val made = ok(BlockForms.create(World(), Form(name = "New", phoneApps = listOf("com.photos"), items = listOf("Stretch")), clock)).block
        assertEquals(setOf("com.photos"), made.targetPackages)
    }

    @Test
    fun anEditCanAddAndDropAHabit() {
        val world = World(blocks = listOf(limit))
        val habit = edit.copy(mode = BlockMode.HABIT, checklist = true, habitFirst = true, linked = listOf(LinkedHabit("u1", "Plank")))
        assertEquals("Add at least one task", reason(BlockForms.edit(world, habit.copy(linked = emptyList()), clock)))
        val r = ok(BlockForms.edit(world, habit, clock))
        assertEquals(BlockMode.HABIT, r.block.mode)
        assertEquals(TriggerType.CHECKLIST, r.block.trigger.type)
        assertEquals(600_000L, r.block.dailyAllowanceMs)
        assertEquals(listOf("u1"), r.world.items("b").map { it.habitId })
        assertFalse("a habit before the limit only tightens", BlockEdits.loosens(limit, r.block))
        // Its tasks stay through an edit, and go with the habit.
        assertEquals(1, ok(BlockForms.edit(r.world, habit.copy(linked = emptyList()), clock)).world.items("b").size)
        val back = ok(BlockForms.edit(r.world, edit, clock))
        assertEquals(BlockMode.ALLOWANCE, back.block.mode)
        assertTrue(back.world.items("b").isEmpty())
        assertTrue(BlockEdits.loosens(r.block, back.block))
    }

    @Test
    fun anEditCanCountTimeInPhoneApps() {
        val timed = ok(BlockForms.edit(World(blocks = listOf(limit)), edit.copy(mode = BlockMode.HABIT, checklist = false, timer = true, timerMin = 15, timerApps = listOf("com.study")), clock)).block
        assertEquals(Trigger(TriggerType.TIMER, 900_000, TriggerUnit.MS, habitPackages = setOf("com.study")), timed.trigger)
        // Another app that counts is another way to earn it.
        val other = edit.copy(mode = BlockMode.HABIT, checklist = false, timer = true, timerMin = 15, timerApps = listOf("com.game"))
        assertTrue(BlockEdits.loosens(timed, ok(BlockForms.edit(World(blocks = listOf(timed)), other, clock)).block))
    }

    @Test
    fun hoursStayHoursAsRulesComeAndGo() {
        val hours = limit.copy(mode = BlockMode.SCHEDULE, dailyAllowanceMs = 0, schedule = Schedule(setOf(1, 2), TimeWindow(540, 1020)))
        val limited = ok(BlockForms.edit(World(blocks = listOf(hours)), edit.copy(hoursOn = true, hoursDays = setOf(1, 2), hoursStartMin = 540, hoursEndMin = 1020, rulesOn = false), clock)).block
        assertEquals(Schedule.ALWAYS, limited.schedule)
        assertEquals(hours.schedule, limited.blockedHours)
        assertFalse(BlockEdits.loosens(hours, limited))
        val dropped = ok(BlockForms.edit(World(blocks = listOf(hours)), edit.copy(rulesOn = false), clock)).block
        assertTrue("its hours left out", BlockEdits.loosens(hours, dropped))
        val back = ok(BlockForms.edit(World(blocks = listOf(limited)), edit.copy(mode = BlockMode.SCHEDULE, limitOn = false, days = setOf(1, 2), startMin = 540, endMin = 1020), clock)).block
        assertEquals(hours, back.copy(trigger = hours.trigger, state = hours.state))
    }

    @Test
    fun theDaysItsRulesCountCanChange() {
        val world = World(blocks = listOf(limit))
        val weekdays = ok(BlockForms.edit(world, edit.copy(rulesOn = true, allDay = true, days = (1..5).toSet()), clock)).block
        assertEquals(Schedule((1..5).toSet(), null), weekdays.schedule)
        assertTrue(BlockEdits.loosens(limit, weekdays))
        assertEquals(weekdays.schedule, ok(BlockForms.edit(World(blocks = listOf(weekdays)), edit, clock)).block.schedule)
        assertEquals(Schedule.ALWAYS, ok(BlockForms.edit(World(blocks = listOf(weekdays)), edit.copy(rulesOn = false), clock)).block.schedule)
        assertEquals("Pick at least one day", reason(BlockForms.edit(world, edit.copy(rulesOn = true, days = emptySet()), clock)))
    }

    @Test
    fun aLockdownKeepsItsKindWhateverTheFormSays() {
        val lockdown = limit.copy(mode = BlockMode.LOCKDOWN, dailyAllowanceMs = 0, lockdownMs = 600_000)
        assertEquals(BlockMode.LOCKDOWN, ok(BlockForms.edit(World(blocks = listOf(lockdown)), edit.copy(lockdownMin = 10), clock)).block.mode)
        assertEquals(BlockMode.ALLOWANCE, ok(BlockForms.edit(World(blocks = listOf(limit)), edit.copy(mode = BlockMode.LOCKDOWN), clock)).block.mode)
    }

    @Test
    fun aWebsiteThatIsNoneIsSaid_notDropped() {
        // The form closed as saved and the site stayed open; on an edit, a typo took it off the block.
        val form = Form(name = "x", mode = BlockMode.ALLOWANCE, sites = listOf("a.com", "reddit,com"), allowanceMin = 10)
        assertEquals("\"reddit,com\" isn't a website", reason(BlockForms.create(World(), form, clock)))
        val made = ok(BlockForms.create(World(), form.copy(sites = listOf("a.com", "")), clock))
        assertEquals("\"b\" isn't a website", reason(BlockForms.edit(made.world, form.copy(id = made.block.id, sites = listOf("a.com"), exceptSites = listOf("b")), clock)))
    }

    @Test
    fun minutesForNothingAreAskedAbout() {
        val form = Form(name = "x", mode = BlockMode.ALLOWANCE, sites = listOf("a.com"), allowanceMin = 10, caps = listOf(BlockForms.Cap(5, emptyList())))
        assertEquals("Pick what those minutes are for", reason(BlockForms.create(World(), form, clock)))
    }
}
