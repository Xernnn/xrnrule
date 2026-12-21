package com.xern.xrnrule.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** Contract I70-I76: everything but a list, channels and videos, earning by amounts and for the weekend, focus and bedtime. */
class EarningTest {

    private val engine = BlockEngine()
    private val min = 60_000L
    private val hour = 60 * min

    /** 00:00 on Thursday 15 January 2026, in UTC. */
    private val midnight = Instant.parse("2026-01-15T00:00:00Z").toEpochMilli()
    private fun at(h: Int, m: Int = 0, day: Int = 0) = midnight + day * DAY_MS + h * hour + m * min
    private fun clockAt(h: Int, m: Int = 0, day: Int = 0, mono: Long = 50_000) = FakeClock(mono, at(h, m, day))

    /** One device's world, sent events the way the outer layers do. */
    private inner class One(
        blocks: List<Block>,
        val clock: FakeClock = clockAt(12),
        kind: DeviceKind = DeviceKind.PHONE,
        checklist: Map<String, List<ChecklistItem>> = emptyMap(),
    ) {
        var world = buildWorld(blocks, checklist, clock).copy(deviceKind = kind, deviceId = "here")

        init {
            tick()
        }

        fun on(event: BlockEvent) {
            world = engine.reduce(world, event, clock).world
        }

        fun tick() = on(BlockEvent.Tick)
        fun open(pkg: String?, site: String? = null, channels: Set<String> = emptySet()) = on(BlockEvent.ForegroundChanged(pkg, site, channels))
        fun pass(ms: Long) {
            var left = ms
            while (left > 0) {
                val step = minOf(left, 1_000)
                clock.advance(step)
                tick()
                left -= step
            }
        }

        fun video(key: String, leftMs: Long) = on(BlockEvent.VideoChanged(VideoNow(key, clock.nowMonotonicMs() + leftMs)))
        fun block(id: String = "b") = world.block(id)!!
        fun blocked(pkg: String) = pkg in world.appliedShield.blockedPackages
        fun siteBlocked(site: String) = world.appliedShield.siteBlocked(site)
        fun reason(id: String = "b") = engine.blockReason(world, block(id), clock)
        fun used(id: String = "b") = engine.allowanceUsedMs(world, block(id), clock)
        fun headline(id: String = "b") = BlockTexts.headline(engine, world, block(id), clock).text
    }

    private fun limited(minutes: Long, id: String = "b", apps: Set<String> = emptySet(), sites: Set<String> = emptySet()) =
        modeBlock(id, BlockMode.ALLOWANCE, targetPackages = apps, targetSites = sites, dailyAllowanceMs = minutes * min)

    private fun always(id: String = "b", apps: Set<String> = emptySet(), sites: Set<String> = emptySet()) =
        modeBlock(id, BlockMode.SCHEDULE, targetPackages = apps, targetSites = sites)

    private fun everything(id: String = "b", except: Set<String> = emptySet(), exceptSites: Set<String> = emptySet()) =
        always(id).copy(everything = true, exceptApps = except, exceptSites = exceptSites)

    /** A HABIT block open since [clock]'s now, as if its habit had been done and redeemed. */
    private fun World.unlocked(id: String, clock: Clock): World = copy(
        blocks = blocks.map { if (it.id == id) it.copy(state = BlockState.UNLOCKED) else it },
        sessions = sessions + (id to UnlockSession(id, clock.nowMonotonicMs(), clock.nowWallMs(), hour)),
    )

    // ---- several devices -------------------------------------------------------------

    private fun pair(vararg blocks: Block, at: Long = at(12), checklist: Map<String, List<ChecklistItem>> = emptyMap()): Triple<Device, Device, FakeServer> {
        val phoneClock = FakeClock(1_000, at)
        val laptopClock = FakeClock(77_000_000, at)
        val phone = Device("phone", buildWorld(blocks.toList(), checklist, phoneClock).copy(deviceKind = DeviceKind.PHONE), phoneClock)
        val laptop = Device("laptop", buildWorld(blocks.toList(), checklist, laptopClock).copy(deviceKind = DeviceKind.LAPTOP), laptopClock)
        val server = FakeServer()
        settle(server, phone, laptop)
        return Triple(phone, laptop, server)
    }

    private fun settle(server: FakeServer, vararg devices: Device) {
        repeat(6) { if (devices.map { it.sync(server) }.none { it }) return }
        throw AssertionError("still pushing after 6 rounds")
    }

    /** [ms] on [device], ticking it each second; the others' clocks move on too. */
    private fun pass(ms: Long, device: Device, vararg others: Device) {
        var left = ms
        while (left > 0) {
            val step = minOf(left, 1_000)
            advanceAll(step, device, *others)
            device.on(BlockEvent.Tick)
            left -= step
        }
    }

    // ---- I70: everything but a list ------------------------------------------------------

    @Test
    fun i70_everyAppButTheListIsBlocked() {
        val one = One(listOf(everything(except = setOf("com.maps"))))
        one.on(BlockEvent.AppCategories(mapOf(Defaults.ALL_APPS to setOf("com.game", "com.maps", "com.chat"))))
        assertTrue(one.blocked("com.game"))
        assertTrue(one.blocked("com.chat"))
        assertFalse("on the list", one.blocked("com.maps"))
        assertFalse("the phone never lists what is always free", one.blocked("com.launcher"))

        one.on(BlockEvent.AppCategories(mapOf(Defaults.ALL_APPS to setOf("com.game", "com.maps", "com.chat", "com.new"))))
        assertTrue("installed since", one.blocked("com.new"))
        one.open("com.new")
        assertEquals(BlockReason.HOURS, one.reason())
    }

    @Test
    fun i70_anAppItNamesStaysBlockedThoughOnTheList() {
        val one = One(listOf(everything(except = setOf("com.maps")).copy(targetPackages = setOf("com.maps"))))
        one.on(BlockEvent.AppCategories(mapOf(Defaults.ALL_APPS to setOf("com.maps", "com.game"))))
        assertTrue(one.blocked("com.maps"))

        val named = always("n", apps = setOf("com.maps"))
        val merged = BlockEdits.strictest(everything("n", except = setOf("com.maps")), named)!!
        val two = One(listOf(merged))
        two.on(BlockEvent.AppCategories(mapOf(Defaults.ALL_APPS to setOf("com.maps", "com.game"))))
        assertTrue("two edits taken together never free what one named", two.blocked("com.maps"))
        assertTrue(two.blocked("com.game"))
    }

    @Test
    fun i70_everySiteButTheListAndItsOwnPages() {
        val one = One(listOf(everything(exceptSites = setOf("docs.example.org"))))
        assertTrue(one.siteBlocked("news.example.com"))
        assertTrue(one.siteBlocked("news.example.com/today"))
        assertFalse(one.siteBlocked("docs.example.org"))
        assertFalse(one.siteBlocked("api.docs.example.org/v1"))
        assertFalse("xrnrule's own pages", one.siteBlocked("127.0.0.1/blocked"))
        assertFalse(one.siteBlocked("localhost"))
        assertTrue(one.world.appliedShield.allSites)
        assertEquals(setOf("docs.example.org"), one.world.appliedShield.allExcept)
    }

    @Test
    fun i70_theLaptopBlocksSitesOnly() {
        val one = One(listOf(everything().copy(targetDesktopApps = emptySet())), kind = DeviceKind.LAPTOP)
        one.on(BlockEvent.AppCategories(mapOf(Defaults.ALL_APPS to setOf("code", "zen"))))
        assertTrue("no window is closed", one.world.appliedShield.blockedPackages.isEmpty())
        assertTrue(one.siteBlocked("news.example.com"))
        val rules = ExtensionApi.rules(one.world, null)
        assertTrue(rules.all)
        assertTrue(rules.blocked.isEmpty())
    }

    @Test
    fun i70_whileXrnruleIsGoneTheExtensionBlocksEverySite() {
        val one = One(listOf(everything(exceptSites = setOf("docs.example.org", "maps.example.org")), everything("e2", exceptSites = setOf("docs.example.org")), always("yt", sites = setOf("youtube.com"))))
        val rules = ExtensionApi.rules(one.world, null)
        assertEquals(ExtensionApi.SiteRule(Sites.ALL, listOf("docs.example.org")), rules.watchedAll)
        assertEquals("apart from the list an older extension reads", listOf("youtube.com"), rules.watched.map { it.domain })
        val off = One(listOf(always("yt", sites = setOf("youtube.com"))))
        assertNull(ExtensionApi.rules(off.world, null).watchedAll)
    }

    @Test
    fun i70_everythingAndANamedBlockDontOpenEachOther() {
        val clock = clockAt(12)
        val habits = listOf(checklistBlock("all").copy(targetPackages = emptySet(), everything = true), checklistBlock("yt").copy(targetPackages = emptySet(), targetSites = setOf("youtube.com")))
        val one = One(habits, clock)
        one.on(BlockEvent.AppCategories(mapOf(Defaults.ALL_APPS to setOf("com.game"))))
        assertTrue(one.siteBlocked("youtube.com"))
        assertTrue(one.siteBlocked("news.example.com"))

        one.world = one.world.unlocked("all", clock)
        one.tick()
        assertFalse(one.siteBlocked("news.example.com"))
        assertFalse(one.blocked("com.game"))
        assertTrue("its own block still asks for its habit", one.siteBlocked("youtube.com"))

        val two = One(habits, clockAt(12))
        two.world = two.world.unlocked("yt", two.clock)
        two.tick()
        assertTrue("the block on everything still asks for its habit", two.siteBlocked("youtube.com"))
    }

    @Test
    fun i70_twoBlocksOnEverythingOpenForEachOther() {
        val clock = clockAt(12)
        val one = One(listOf(checklistBlock("a").copy(targetPackages = emptySet(), everything = true), checklistBlock("z").copy(targetPackages = emptySet(), everything = true, exceptApps = setOf("com.maps"))), clock)
        one.on(BlockEvent.AppCategories(mapOf(Defaults.ALL_APPS to setOf("com.game", "com.maps"))))
        assertTrue(one.blocked("com.game"))
        assertTrue("a still covers it", one.blocked("com.maps"))
        one.world = one.world.unlocked("a", clock)
        one.tick()
        assertFalse(one.blocked("com.game"))
        assertFalse(one.blocked("com.maps"))
        assertFalse(one.siteBlocked("news.example.com"))
    }

    @Test
    fun i70_loosening() {
        val every = everything(except = setOf("com.maps"))
        assertTrue(BlockEdits.loosens(every, every.copy(everything = false)))
        assertTrue(BlockEdits.loosens(every, every.copy(exceptApps = setOf("com.maps", "com.chat"))))
        assertTrue(BlockEdits.loosens(every, every.copy(exceptSites = setOf("docs.example.org"))))
        assertFalse(BlockEdits.loosens(every, every.copy(exceptApps = emptySet())))
        assertFalse(BlockEdits.loosens(always(), always().copy(everything = true)))
        assertFalse("without everything the list frees nothing", BlockEdits.loosens(always(), always().copy(exceptApps = setOf("com.chat"))))
    }

    @Test
    fun i70_twoEditsTakenTogether() {
        val a = everything(except = setOf("com.maps", "com.chat"))
        val b = everything(except = setOf("com.maps"))
        assertEquals(setOf("com.maps"), BlockEdits.strictest(a, b)!!.exceptApps)
        val c = BlockEdits.strictest(always(apps = setOf("com.game")), a)!!
        assertTrue(c.everything)
        assertEquals(setOf("com.maps", "com.chat"), c.exceptApps)
        assertEquals(setOf("com.game"), c.targetPackages)
    }

    // ---- I71: channels that don't count ----------------------------------------------------

    @Test
    fun i71_aFreeChannelCostsThatBlockNoMinutes() {
        val one = One(listOf(limited(30, sites = setOf("youtube.com")).copy(freeChannels = setOf("@calm")), limited(30, "o", sites = setOf("youtube.com"))))
        one.open("com.browser", "youtube.com/watch", setOf("@calm", "uc123"))
        one.pass(10 * min)
        assertEquals(0L, one.used())
        assertEquals("another block counts it", 10 * min, one.used("o"))

        one.open("com.browser", "youtube.com/watch", setOf("@loud"))
        one.pass(5 * min)
        assertEquals(5 * min, one.used())
        assertEquals(15 * min, one.used("o"))

        one.open("com.browser", "youtube.com/feed")
        one.pass(min)
        assertEquals("a page of no channel counts", 6 * min, one.used())
    }

    @Test
    fun i71_aMarkInAnotherCaseIsTheSameChannel() {
        val one = One(listOf(limited(30, sites = setOf("youtube.com")).copy(freeChannels = setOf("@calm"))))
        one.open("com.browser", "youtube.com/watch", setOf("@Calm"))
        one.pass(10 * min)
        assertEquals(0L, one.used())
    }

    @Test
    fun i71_aSpentLimitBlocksItsFreeChannelsToo() {
        val one = One(listOf(limited(10, sites = setOf("youtube.com")).copy(freeChannels = setOf("@calm"))))
        one.open("com.browser", "youtube.com/watch", setOf("@loud"))
        one.pass(10 * min)
        assertTrue(one.siteBlocked("youtube.com"))
        one.open("com.browser", "youtube.com/watch", setOf("@calm"))
        assertTrue(one.siteBlocked("youtube.com"))
        assertEquals(BlockReason.LIMIT, one.reason())
    }

    @Test
    fun i71_anAppInFrontCarriesNoChannel() {
        val one = One(listOf(limited(30, sites = setOf("youtube.com"), apps = setOf("com.tube")).copy(freeChannels = setOf("@calm"))))
        one.open("com.browser", "youtube.com/watch", setOf("@calm"))
        one.open("com.tube", null, setOf("@calm"))
        assertTrue(one.world.foregroundChannels.isEmpty())
        one.pass(2 * min)
        assertEquals(2 * min, one.used())
    }

    @Test
    fun i71_aMarkOffYouTubeIsNoChannel() {
        val one = One(listOf(limited(30, sites = setOf("reddit.com", "youtube.com")).copy(freeChannels = setOf("@calm"))))
        one.open("com.browser", "reddit.com/r/x", setOf("@calm"))
        assertTrue(one.world.foregroundChannels.isEmpty())
        one.pass(2 * min)
        assertEquals(2 * min, one.used())
        one.open("com.browser", "m.youtube.com/watch", setOf("@calm"))
        one.pass(2 * min)
        assertEquals("on YouTube, in Quetta's address too", 2 * min, one.used())
    }

    @Test
    fun i71_addingAChannelLoosens() {
        val b = limited(30, sites = setOf("youtube.com")).copy(freeChannels = setOf("@calm"))
        assertTrue(BlockEdits.loosens(b, b.copy(freeChannels = setOf("@calm", "@more"))))
        assertFalse(BlockEdits.loosens(b, b.copy(freeChannels = emptySet())))
        assertEquals(emptySet<String>(), BlockEdits.strictest(b, b.copy(freeChannels = setOf("@more")))!!.freeChannels)
    }

    // ---- I72: finish the video --------------------------------------------------------------

    private fun finishing(minutes: Long = 10, finish: Long = 5) = limited(minutes, sites = setOf("youtube.com")).copy(finishVideoMs = finish * min)

    @Test
    fun i72_theVideoPlayingAsTheMinutesRunOutFinishes() {
        val one = One(listOf(finishing()))
        one.open("com.browser", "youtube.com/watch")
        one.pass(9 * min)
        one.video("v1", 4 * min)
        one.pass(min)
        assertFalse("its last 3 minutes", one.siteBlocked("youtube.com"))
        assertNull(one.reason())
        assertEquals("Open · 4 min to finish", one.headline())
        assertEquals(TimeLeft(3 * min + Defaults.FINISH_SLACK_MS, ClockKind.UNLOCK, "b"), engine.timeLeft(one.world, "com.browser", "youtube.com/watch", one.clock))

        one.pass(3 * min)
        assertFalse(one.siteBlocked("youtube.com"))
        one.pass(Defaults.FINISH_SLACK_MS)
        assertTrue(one.siteBlocked("youtube.com"))
        assertEquals(BlockReason.LIMIT, one.reason())
        assertTrue(one.world.finishing.isEmpty())
    }

    @Test
    fun i72_anotherVideoOrPageIsBlockedAtOnce() {
        val one = One(listOf(finishing()))
        one.open("com.browser", "youtube.com/watch")
        one.video("v1", 14 * min)
        one.pass(10 * min)
        assertFalse(one.siteBlocked("youtube.com"))
        one.video("v2", 3 * min)
        assertTrue(one.siteBlocked("youtube.com"))
        one.on(BlockEvent.VideoChanged(null))
        assertTrue(one.siteBlocked("youtube.com"))
        one.open("com.browser", "news.example.com")
        assertTrue(one.siteBlocked("youtube.com"))
    }

    @Test
    fun i72_aLongerVideoIsBlocked() {
        val one = One(listOf(finishing()))
        one.open("com.browser", "youtube.com/watch")
        one.pass(9 * min)
        one.video("v1", 6 * min + 1_000)
        one.pass(min)
        assertTrue(one.siteBlocked("youtube.com"))
        assertTrue(one.world.finishing.isEmpty())
    }

    @Test
    fun i72_notWhileLockedNorWhenTheMinutesRanOutElsewhere() {
        val locked = One(listOf(finishing().copy(lock = BlockLock(untilWall = at(23), setAtWall = at(11)))))
        locked.open("com.browser", "youtube.com/watch")
        locked.pass(9 * min)
        locked.video("v1", 4 * min)
        locked.pass(min)
        assertTrue(locked.siteBlocked("youtube.com"))

        val away = One(listOf(finishing()))
        away.open("com.browser", "youtube.com/watch")
        away.pass(10 * min)
        away.video("v2", 4 * min)
        assertTrue("spent already: no new video finishes", away.siteBlocked("youtube.com"))

        val elsewhere = One(listOf(finishing()))
        elsewhere.open("com.browser", "news.example.com")
        elsewhere.video("n1", 4 * min)
        elsewhere.open("com.browser", "youtube.com/watch")
        assertNull("another page's video", elsewhere.world.video)
        elsewhere.pass(10 * min)
        assertTrue(elsewhere.siteBlocked("youtube.com"))
    }

    @Test
    fun i72_onceADayAcrossDevices() {
        val (phone, laptop, server) = pair(finishing(10, 10))
        phone.on(BlockEvent.ForegroundChanged("com.browser", "youtube.com/watch"))
        pass(9 * min, phone, laptop)
        phone.on(BlockEvent.ForegroundChanged(null))
        settle(server, phone, laptop)

        laptop.on(BlockEvent.ForegroundChanged("zen", "youtube.com/watch"))
        laptop.on(BlockEvent.VideoChanged(VideoNow("l1", laptop.clock.nowMonotonicMs() + 8 * min)))
        phone.on(BlockEvent.ForegroundChanged("com.browser", "youtube.com/watch"))
        phone.on(BlockEvent.VideoChanged(VideoNow("p1", phone.clock.nowMonotonicMs() + 8 * min)))
        pass(min, phone)
        assertFalse(phone.world.appliedShield.siteBlocked("youtube.com"))
        assertTrue(phone.world.progress.getValue("b").finishedAtWall > 0)

        phone.sync(server)
        laptop.sync(server)
        assertTrue("the phone had today's", laptop.world.appliedShield.siteBlocked("youtube.com"))
        assertTrue(laptop.world.finishing.isEmpty())
    }

    @Test
    fun i72_loosening() {
        val b = finishing()
        assertTrue(BlockEdits.loosens(b.copy(finishVideoMs = 0), b))
        assertTrue(BlockEdits.loosens(b, b.copy(finishVideoMs = 10 * min)))
        assertFalse(BlockEdits.loosens(b, b.copy(finishVideoMs = 0)))
    }

    // ---- I73: an item's own amount per unlock --------------------------------------------

    @Test
    fun i73_eachUnlockTakesTheItemsOwnAmount() {
        val clock = FakeClock(mono = 5_000, wall = at(9))
        val item = habitItem("c1", "steps").copy(unitAmount = units(2000))
        var world = buildWorld(listOf(checklistBlock("c1")), mapOf("c1" to listOf(item)), clock)
            .copy(habits = listOf(habit("steps", goal = 10000)), deviceId = "here")
        fun on(event: BlockEvent) { world = engine.reduce(world, event, clock).world }
        fun state() = world.block("c1")!!.state

        on(BlockEvent.LogHabit("steps", units(5000)))
        assertEquals(BlockState.EARNED, state())
        on(BlockEvent.Redeem("c1"))
        clock.advance(5 * min + 1_000)
        on(BlockEvent.Tick)
        assertEquals("3,000 left: another unlock", BlockState.EARNED, state())
        on(BlockEvent.Redeem("c1"))
        clock.advance(5 * min + 1_000)
        on(BlockEvent.Tick)
        assertEquals("1,000 left", BlockState.ARMED, state())
        on(BlockEvent.LogHabit("steps", units(1000)))
        assertEquals(BlockState.EARNED, state())
    }

    @Test
    fun i73_aSmallerAmountLoosens() {
        val item = habitItem("c1", "steps").copy(unitAmount = units(2000))
        assertTrue(itemsLoosen(listOf(item), listOf(item.copy(unitAmount = units(1000)))))
        assertTrue("back to the habit's own", itemsLoosen(listOf(item), listOf(item.copy(unitAmount = 0))))
        assertTrue("the habit's is unknown here", itemsLoosen(listOf(item.copy(unitAmount = 0)), listOf(item)))
        assertFalse(itemsLoosen(listOf(item), listOf(item.copy(unitAmount = units(3000)))))
    }

    // ---- I74: saved for the weekend ---------------------------------------------------------

    private fun saver(id: String = "b") = checklistBlock(id, unlockMs = 15 * min).copy(bank = true)
    private fun saverItems(id: String = "b") = mapOf(id to items(id, 1))

    private fun One.earnAndSave(id: String = "b") {
        on(BlockEvent.ToggleChecklistItem("$id-i0", true))
        assertEquals(BlockState.EARNED, block(id).state)
        on(BlockEvent.SaveCredit(id))
    }

    @Test
    fun i74_savedOnWednesdayOpensOnSaturday() {
        val one = One(listOf(saver()), clockAt(18, day = -1), checklist = saverItems())
        one.earnAndSave()
        assertEquals(BlockState.ARMED, one.block().state)
        assertTrue(one.world.credits.isEmpty())
        assertEquals(15 * min, engine.bankLeftMs(one.world, one.block(), one.clock))

        one.clock.advance(2 * DAY_MS)
        one.tick()
        assertEquals("Friday", 0L, engine.bankOpenMs(one.world, "b", one.clock))
        one.on(BlockEvent.OpenBank("b"))
        assertEquals(BlockState.ARMED, one.block().state)

        one.clock.advance(DAY_MS)
        one.tick()
        one.on(BlockEvent.OpenBank("b"))
        assertEquals(BlockState.UNLOCKED, one.block().state)
        assertEquals(15 * min, one.world.sessions.getValue("b").durationMs)
        assertEquals(0L, engine.bankLeftMs(one.world, one.block(), one.clock))
    }

    @Test
    fun i74_noMoreThanAnHourForAWeekend() {
        val one = One(listOf(saver()), clockAt(9, day = -1), checklist = saverItems())
        repeat(4) { one.earnAndSave() }
        assertEquals(60 * min, engine.bankLeftMs(one.world, one.block(), one.clock))
        one.on(BlockEvent.ToggleChecklistItem("b-i0", true))
        assertEquals(0L, engine.bankSaveMs(one.world, "b", one.clock))
        one.on(BlockEvent.SaveCredit("b"))
        assertEquals("kept to open now", BlockState.EARNED, one.block().state)
    }

    @Test
    fun i74_withinTodaysUnlockTimeAndGoneTheWeekAfter() {
        val one = One(listOf(saver()), clockAt(9, day = -1), checklist = saverItems())
        one.earnAndSave()
        one.clock.advance(3 * DAY_MS + hour)
        one.tick()
        one.world = one.world.copy(dailyUnlockUsedMs = 50 * min, dailyUsageEpochDay = one.clock.epochDay())
        one.on(BlockEvent.OpenBank("b"))
        assertEquals(10 * min, one.world.sessions.getValue("b").durationMs)
        assertEquals("Sunday's", 5 * min, engine.bankLeftMs(one.world, one.block(), one.clock))

        one.clock.advance(7 * DAY_MS)
        one.tick()
        assertEquals(0L, engine.bankLeftMs(one.world, one.block(), one.clock))
    }

    @Test
    fun i74_bothDevicesShareIt() {
        val (phone, laptop, server) = pair(saver(), at = at(9, day = -1), checklist = saverItems())
        phone.on(BlockEvent.ToggleChecklistItem("b-i0", true))
        phone.on(BlockEvent.SaveCredit("b"))
        settle(server, phone, laptop)
        advanceAll(3 * DAY_MS, phone, laptop)
        laptop.on(BlockEvent.Tick)
        laptop.on(BlockEvent.OpenBank("b"))
        assertEquals(BlockState.UNLOCKED, laptop.block("b").state)
        settle(server, phone, laptop)
        assertEquals(0L, engine.bankLeftMs(phone.world, phone.block("b"), phone.clock))
    }

    @Test
    fun i74_aGuardedBlockOnThePhoneOpensOnlyWhatThePhoneSaved() {
        val guarded = saver().copy(enforcementTier = EnforcementTier.HARDCORE)
        val (phone, laptop, server) = pair(guarded, at = at(9, day = -1), checklist = saverItems())
        laptop.on(BlockEvent.ToggleChecklistItem("b-i0", true))
        laptop.on(BlockEvent.SaveCredit("b"))
        settle(server, phone, laptop)
        assertEquals(15 * min, engine.bankLeftMs(laptop.world, laptop.block("b"), laptop.clock))
        assertEquals(0L, engine.bankLeftMs(phone.world, phone.block("b"), phone.clock))

        phone.on(BlockEvent.ToggleChecklistItem("b-i0", true))
        phone.on(BlockEvent.SaveCredit("b"))
        settle(server, phone, laptop)
        assertEquals(15 * min, engine.bankLeftMs(phone.world, phone.block("b"), phone.clock))

        // A copy edited elsewhere: a saving under the phone's name, and what was opened gone.
        advanceAll(3 * DAY_MS, phone, laptop)
        phone.on(BlockEvent.Tick)
        phone.on(BlockEvent.OpenBank("b"))
        phone.sync(server)
        val forged = server.state.copy(bank = server.state.bank + ("b@phone@${at(10, day = -1)}" to 60 * min), bankUsed = emptyMap())
        server.write(forged)
        phone.sync(server)
        assertEquals(0L, engine.bankLeftMs(phone.world, phone.block("b"), phone.clock))
    }

    @Test
    fun i74_onlyAHabitBlockAndTurningItOnLoosens() {
        assertTrue(BlockEdits.loosens(saver().copy(bank = false), saver()))
        assertFalse(BlockEdits.loosens(saver(), saver().copy(bank = false)))
        val limit = One(listOf(limited(30, apps = setOf("com.target")).copy(bank = true)), clockAt(9, day = -1))
        limit.on(BlockEvent.SaveCredit("b"))
        assertTrue(limit.world.bank.isEmpty())
    }

    // ---- I75: entries written by the server ----------------------------------------------

    @Test
    fun i75_anEntryTheServerWroteKeepsItsSourceUntilWrittenHere() {
        val server = FakeHabitServer()
        val steps = habit("steps", goal = 10000)
        server.put(HabitRecord("steps", HabitRecords.data(steps), BASE_WALL))
        val clock = FakeClock(mono = 5_000)
        val phone = Device("phone", buildWorld(emptyList(), clock = clock).copy(deviceKind = DeviceKind.PHONE), clock)
        val day = clock.localDate().toString()
        server.put(EntryRecord("steps", day, units(4200), mtime = BASE_WALL, auto = "steps"))
        phone.syncHabits(server)
        assertEquals("steps", phone.world.entry("steps", clock.epochDay())!!.auto)

        clock.advance(min)
        phone.on(BlockEvent.LogHabit("steps", units(100)))
        assertEquals("", phone.world.entry("steps", clock.epochDay())!!.auto)
        phone.syncHabits(server)
        assertEquals(units(4300), server.entries.getValue("steps@$day").value)
        assertEquals("", phone.world.entry("steps", clock.epochDay())!!.auto)
    }

    // ---- I76: focus events and nights -----------------------------------------------------

    private fun focus(id: String, from: Long, to: Long) = "focus:$id" to OutsideHours(OutsideHours.FOCUS, from, to)
    private fun bed(id: String, from: Long, to: Long) = "bed:$id" to OutsideHours(OutsideHours.BED, from, to)

    @Test
    fun i76_aFocusEventBlocksWhatFollowsIt() {
        val one = One(listOf(limited(60, "f", apps = setOf("com.target")).copy(followFocus = true), limited(60, "o", apps = setOf("com.other"))), clockAt(13))
        one.on(BlockEvent.OutsideRead(OutsideHours.FOCUS, mapOf(focus("e1", at(14), at(15)))))
        assertFalse(one.blocked("com.target"))
        assertEquals(hour, engine.outsideBeginInMs(one.world, one.block("f"), one.clock))

        one.clock.advance(hour)
        one.tick()
        assertTrue(one.blocked("com.target"))
        assertFalse(one.blocked("com.other"))
        assertEquals(BlockReason.HOURS, one.reason("f"))
        assertEquals(BlockTexts.Back("Back at 15:00", "Focus time · 1 h to go"), BlockTexts.back(engine, one.world, one.block("f"), one.clock))

        one.clock.advance(10 * min)
        one.on(BlockEvent.OutsideRead(OutsideHours.FOCUS, emptyMap()))
        assertTrue("deleted once begun: it stays", one.blocked("com.target"))

        one.clock.advance(50 * min)
        one.tick()
        assertFalse(one.blocked("com.target"))
    }

    @Test
    fun i76_movedBeforeItBeginsItFollows() {
        val one = One(listOf(limited(60, "f", apps = setOf("com.target")).copy(followFocus = true)), clockAt(13))
        one.on(BlockEvent.OutsideRead(OutsideHours.FOCUS, mapOf(focus("e1", at(14), at(15)))))
        one.clock.advance(30 * min)
        one.on(BlockEvent.OutsideRead(OutsideHours.FOCUS, mapOf(focus("e1", at(16), at(17)))))
        one.clock.advance(30 * min)
        one.tick()
        assertFalse(one.blocked("com.target"))
        one.clock.advance(2 * hour)
        one.tick()
        assertTrue(one.blocked("com.target"))

        one.on(BlockEvent.OutsideRead(OutsideHours.FOCUS, mapOf(focus("e1", at(16), at(16, 30)), focus("e2", at(17), at(18)))))
        assertEquals("begun: it only grows", at(17), one.world.outside.getValue("focus:e1").endWall)
        one.on(BlockEvent.OutsideRead(OutsideHours.FOCUS, mapOf(focus("e1", at(16), at(19)))))
        assertEquals(at(19), one.world.outside.getValue("focus:e1").endWall)
        assertNull("not begun, not read again", one.world.outside["focus:e2"])
    }

    @Test
    fun i76_bedtimeAndWhatCantBeRight() {
        val one = One(listOf(limited(60, "f", apps = setOf("com.target")).copy(followBed = true)), clockAt(21))
        one.on(BlockEvent.OutsideRead(OutsideHours.FOCUS, mapOf(focus("e1", at(21, 30), at(22)))))
        one.on(
            BlockEvent.OutsideRead(
                OutsideHours.BED,
                mapOf(
                    bed("night", at(22), at(7, day = 1)),
                    bed("long", at(22), at(22) + 25 * hour),
                    bed("over", at(18), at(19)),
                    bed("far", at(22, day = 3), at(7, day = 4)),
                    bed("backwards", at(23), at(22)),
                    "focus:x" to OutsideHours(OutsideHours.BED, at(22), at(23)),
                    "bed:kind" to OutsideHours(OutsideHours.FOCUS, at(22), at(23)),
                ),
            ),
        )
        assertEquals(setOf("focus:e1", "bed:night"), one.world.outside.keys)
        one.clock.advance(45 * min)
        one.tick()
        assertFalse("it follows nights only", one.blocked("com.target"))
        one.clock.advance(hour)
        one.tick()
        assertTrue(one.blocked("com.target"))
        assertEquals("Bedtime · 8 h 15 min to go", BlockTexts.back(engine, one.world, one.block("f"), one.clock)!!.why)
    }

    @Test
    fun i76_theServersCopyCantDropOneBegun() {
        val follows = limited(60, "f", sites = setOf("reddit.com")).copy(followFocus = true)
        val (phone, laptop, server) = pair(follows, at = at(13))
        phone.on(BlockEvent.OutsideRead(OutsideHours.FOCUS, mapOf(focus("e1", at(14), at(15)))))
        settle(server, phone, laptop)
        advanceAll(70 * min, phone, laptop)
        phone.on(BlockEvent.Tick)
        laptop.on(BlockEvent.Tick)
        assertTrue(laptop.world.appliedShield.siteBlocked("reddit.com"))

        server.write(server.state.copy(outside = emptyMap()))
        settle(server, phone, laptop)
        assertTrue(phone.world.appliedShield.siteBlocked("reddit.com"))
        assertTrue(laptop.world.appliedShield.siteBlocked("reddit.com"))
        assertNotNull(server.state.outside["focus:e1"])
    }

    @Test
    fun i76_turningItOffLoosens() {
        val b = limited(60).copy(followFocus = true, followBed = true)
        assertTrue(BlockEdits.loosens(b, b.copy(followFocus = false)))
        assertTrue(BlockEdits.loosens(b, b.copy(followBed = false)))
        assertFalse(BlockEdits.loosens(b.copy(followFocus = false, followBed = false), b))
    }

    // ---- an older device ------------------------------------------------------------------

    @Test
    fun whatAnOlderDeviceLeavesOutStays() {
        val t = at(12)
        val block = everything("a1").copy(exceptApps = setOf("com.maps"), freeChannels = setOf("@calm"), finishVideoMs = 5 * min, bank = true, followFocus = true, editedAtWall = t)
        val item = habitItem("a1", "steps").copy(unitAmount = units(2000))
        val agreed = SharedState(
            blocks = mapOf("a1" to block),
            items = mapOf(item.id to item),
            allowance = mapOf("a1" to mapOf("phone" to AllowanceUse(at(0), 60_000, finishedAtWall = t))),
            bank = mapOf("a1@phone@$t" to 15 * min),
            bankUsed = mapOf("a1@$t" to 5 * min),
            outside = mapOf(focus("e1", t, t + hour)),
        )
        val json = Json { encodeDefaults = true }
        val doc = json.encodeToJsonElement(SharedState.serializer(), agreed.copy(blocks = mapOf("a1" to block.copy(name = "renamed", editedAtWall = t + 1)))).jsonObject
        fun JsonObject.without(vararg fields: String) = JsonObject(this - fields.toSet())
        fun JsonObject.each(field: String, vararg fields: String) = JsonObject(getValue(field).jsonObject.mapValues { it.value.jsonObject.without(*fields) })
        val allowance = JsonObject(doc.getValue("allowance").jsonObject.mapValues { (_, byDevice) -> JsonObject(byDevice.jsonObject.mapValues { it.value.jsonObject.without("finishedAtWall") }) })
        val older = JsonObject(
            doc.without("bank", "bankUsed", "outside") +
                ("blocks" to doc.each("blocks", "everything", "exceptApps", "freeChannels", "finishVideoMs", "bank", "followFocus", "followBed")) +
                ("items" to doc.each("items", "unitAmount")) +
                ("allowance" to allowance),
        ).toString()

        val merged = SharedState.merge(agreed, agreed, SharedState.fromServer(older, agreed, agreed), nowWall = t + min)
        assertEquals(block.copy(name = "renamed", editedAtWall = t + 1), merged.blocks.getValue("a1"))
        assertEquals(item, merged.items.getValue(item.id))
        assertEquals(t, merged.allowance.getValue("a1").getValue("phone").finishedAtWall)
        assertEquals(agreed.bank, merged.bank)
        assertEquals(agreed.bankUsed, merged.bankUsed)
        assertEquals(agreed.outside, merged.outside)
    }

    @Test
    fun savingsAndHoursMerge() {
        val t = at(12)
        val base = SharedState(outside = mapOf(focus("on", t - hour, t + hour), focus("later", t + hour, t + 2 * hour)))
        val local = base.copy(bank = mapOf("a@phone@$t" to 5 * min), outside = base.outside + focus("on", t - hour, t + 2 * hour))
        val remote = base.copy(bank = mapOf("a@laptop@$t" to 10 * min), outside = emptyMap())
        val merged = SharedState.merge(base, local, remote, nowWall = t)
        assertEquals(setOf("a@phone@$t", "a@laptop@$t"), merged.bank.keys)
        assertEquals("one begun stays, and the longer", OutsideHours(OutsideHours.FOCUS, t - hour, t + 2 * hour), merged.outside["focus:on"])
        assertNull("one not begun goes", merged.outside["focus:later"])
    }
}
