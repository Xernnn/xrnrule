package com.xern.xrnrule.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random

/** Contract I58-I69: rules that don't quietly stay off, and limits that fit what a block covers. */
class RulesThatStayTest {

    private val engine = BlockEngine()
    private val utc = ZoneId.of("UTC")
    private val min = 60_000L
    private val hour = 60 * min

    /** 00:00 on Thursday 15 January 2026, in UTC. */
    private val midnight = Instant.parse("2026-01-15T00:00:00Z").toEpochMilli()
    private fun at(h: Int, m: Int = 0, day: Int = 0) = midnight + day * DAY_MS + h * hour + m * min
    private fun clockAt(h: Int, m: Int = 0, day: Int = 0, mono: Long = 50_000) = FakeClock(mono, at(h, m, day))

    /** Keeps one world, sends events through it, and edits it the way a device does. */
    private inner class One(blocks: List<Block>, val clock: FakeClock = FakeClock(), kind: DeviceKind = DeviceKind.PHONE, settings: Settings = Settings()) {
        var world = buildWorld(blocks, clock = clock, settings = settings).copy(deviceKind = kind)
        val lines = mutableListOf<String>()
        val telemetry = object : Telemetry by NoopTelemetry {
            override fun onBlockedImpression(pkg: String, atWallMs: Long) { lines += "app $pkg" }
            override fun onRuleChanged(change: RuleChange, atWallMs: Long) { lines += "${change.what} ${change.blockId}" }
            override fun onWouldBlock(blockId: String, target: String, atWallMs: Long) { lines += "would $blockId $target" }
        }

        fun on(event: BlockEvent) {
            val out = engine.reduce(world, event, clock)
            world = out.world
            applyOutcome(out, InMemoryPersist(out.world), RecordingShield(mutableListOf()), telemetry, clock.nowWallMs())
        }

        fun tick() = on(BlockEvent.Tick)
        fun open(pkg: String? = "com.target", site: String? = null) = on(BlockEvent.ForegroundChanged(pkg, site))
        fun leave() = on(BlockEvent.ForegroundChanged("com.launcher"))
        fun pass(ms: Long) {
            var left = ms
            while (left > 0) {
                val step = minOf(left, 1_000)
                clock.advance(step)
                tick()
                left -= step
            }
        }

        /** Away for a long time: one tick at the end of it. */
        fun skip(ms: Long) {
            leave()
            clock.advance(ms)
            tick()
        }

        /** Buys minutes past [id] (I34). */
        fun buy(id: String) {
            on(BlockEvent.BeginOverride(setOf(id)))
            pass(world.settings.overrideWaitMs)
            on(BlockEvent.ClaimOverride(world.settings.overridePhrase))
        }

        fun edit(change: (World) -> World) {
            val before = world
            val made = change(world)
            world = BlockEdits.stamped(before, made, clock.nowWallMs())
            tick()
        }

        fun editBlock(id: String, change: (Block) -> Block) = edit { w -> w.copy(blocks = w.blocks.map { if (it.id == id) change(it) else it }) }

        /** An edit with "Loosened blocks change the next morning" on (I61). */
        fun editLater(change: (World) -> World) = edit { BlockEdits.postponed(it, change(it), clock) }

        fun block(id: String = "b") = world.block(id)!!
        fun blocked(pkg: String = "com.target") = pkg in world.appliedShield.blockedPackages
        fun siteBlocked(site: String) = world.appliedShield.siteBlocked(site)
        fun reason(id: String = "b") = engine.blockReason(world, block(id), clock)
        fun used(id: String = "b") = engine.allowanceUsedMs(world, block(id), clock)
        fun limit(id: String = "b") = engine.limitTodayMs(world, block(id), clock)
    }

    private fun limited(minutes: Long, id: String = "b", apps: Set<String> = setOf("com.target"), sites: Set<String> = emptySet()) =
        modeBlock(id, BlockMode.ALLOWANCE, targetPackages = apps, targetSites = sites, dailyAllowanceMs = minutes * min)

    private fun always(id: String = "b", apps: Set<String> = setOf("com.target")) = modeBlock(id, BlockMode.SCHEDULE, targetPackages = apps)

    private fun world(vararg blocks: Block, clock: Clock, kind: DeviceKind? = null) =
        buildWorld(blocks.toList(), clock = clock).copy(deviceKind = kind)

    /** Two devices that have agreed on [blocks]. */
    private fun pair(vararg blocks: Block, at: Long = BASE_WALL, checklist: Map<String, List<ChecklistItem>> = emptyMap()): Triple<Device, Device, FakeServer> {
        val phoneClock = FakeClock(1_000, at)
        val laptopClock = FakeClock(77_000_000, at)
        val phone = Device("phone", world(*blocks, clock = phoneClock, kind = DeviceKind.PHONE).copy(checklist = checklist), phoneClock)
        val laptop = Device("laptop", world(*blocks, clock = laptopClock, kind = DeviceKind.LAPTOP).copy(checklist = checklist), laptopClock)
        val server = FakeServer()
        settle(server, phone, laptop)
        return Triple(phone, laptop, server)
    }

    /** Sync rounds until neither writes; fails if they go on pushing each other, saying what over. */
    private fun settle(server: FakeServer, vararg devices: Device) {
        repeat(6) { if (devices.map { it.sync(server) }.none { it }) return }
        throw AssertionError("still pushing after 6 rounds: ${fight(server, devices.toList())}")
    }

    /** What each device changes in a round, field by field, for a failure's message. */
    private fun fight(server: FakeServer, devices: List<Device>): String = devices.joinToString("; ") { d ->
        val json = SharedState.json
        val was = json.encodeToJsonElement(SharedState.serializer(), server.state).jsonObject
        d.sync(server)
        val now = json.encodeToJsonElement(SharedState.serializer(), server.state).jsonObject
        d.id + ": " + different("", was, now).joinToString()
    }

    private fun different(at: String, was: JsonElement?, now: JsonElement?): List<String> = when {
        was == now -> emptyList()
        was is JsonObject && now is JsonObject -> (was.keys + now.keys).flatMap { different("$at.$it", was[it], now[it]) }
        else -> listOf("$at $was -> $now")
    }

    private fun Device.edit(change: (World) -> World) {
        world = BlockEdits.stamped(world, change(world), clock.nowWallMs())
        on(BlockEvent.Tick)
    }

    private fun Device.editBlock(id: String, change: (Block) -> Block) =
        edit { w -> w.copy(blocks = w.blocks.map { if (it.id == id) change(it) else it }) }

    private fun Device.use(pkg: String?, site: String?, minutes: Int) {
        on(BlockEvent.ForegroundChanged(pkg, site))
        repeat(minutes) { clock.advance(min); on(BlockEvent.Tick) }
        on(BlockEvent.ForegroundChanged(null))
    }

    // ---- I58: off until --------------------------------------------------------------

    @Test
    fun i58_aBlockTurnedOffForThreeDaysComesBackByItself() {
        val clock = clockAt(15)
        val one = One(listOf(always()), clock)
        one.editBlock("b") { it.copy(enabled = false, offUntilWall = BlockEdits.offUntil(clock.nowWallMs(), 3, clock)) }
        assertFalse(one.blocked())
        assertEquals(at(0, day = 3), one.block().offUntilWall)
        assertEquals(at(15), one.block().offAtWall)
        assertEquals("Off until Sun", BlockTexts.headline(engine, one.world, one.block(), clock).text)

        one.skip(2 * DAY_MS + 8 * hour)
        assertFalse("not before its time", one.blocked())
        one.skip(hour)
        assertTrue(one.blocked())
        assertEquals(always().copy(editedAtWall = at(15)), one.block())
    }

    @Test
    fun i58_bothDevicesTurnItBackOnAndAgree() {
        val (phone, laptop, server) = pair(always().copy(devices = Devices.BOTH))
        phone.editBlock("b") { it.copy(enabled = false, offUntilWall = phone.clock.nowWallMs() + hour) }
        settle(server, phone, laptop)
        assertFalse(laptop.block("b").enabled)

        advanceAll(2 * hour, phone, laptop)
        phone.on(BlockEvent.Tick)
        laptop.on(BlockEvent.Tick)
        assertTrue(phone.block("b").enabled)
        assertEquals(phone.block("b"), laptop.block("b"))
        settle(server, phone, laptop)
        assertTrue(server.state.blocks.getValue("b").enabled)
        assertFalse("nothing left to say", phone.sync(server) || laptop.sync(server))
    }

    @Test
    fun i58_keptOffForLongerStaysOffThoughTheOtherDeviceTurnedItOn() {
        val (phone, laptop, server) = pair(always())
        phone.editBlock("b") { it.copy(enabled = false, offUntilWall = phone.clock.nowWallMs() + hour) }
        settle(server, phone, laptop)
        phone.clock.advance(50 * min)
        laptop.clock.advance(70 * min) // its clock runs ahead, or the phone is offline
        laptop.on(BlockEvent.Tick)
        laptop.sync(server)
        phone.editBlock("b") { it.copy(offUntilWall = phone.clock.nowWallMs() + DAY_MS) }
        settle(server, phone, laptop)
        assertFalse(phone.block("b").enabled)
        assertFalse(laptop.block("b").enabled)
    }

    @Test
    fun i58_offForLongerIsALooseningAndBackSoonerIsNot() {
        val on = always()
        val today = on.copy(enabled = false, offUntilWall = at(0, day = 1))
        val week = on.copy(enabled = false, offUntilWall = at(0, day = 7))
        val ever = on.copy(enabled = false)
        assertTrue(BlockEdits.loosens(on, today))
        assertTrue(BlockEdits.loosens(today, week))
        assertTrue(BlockEdits.loosens(week, ever))
        assertFalse(BlockEdits.loosens(ever, week))
        assertFalse(BlockEdits.loosens(week, today))
        assertFalse(BlockEdits.loosens(today, on))
    }

    @Test
    fun i58_turnedOnByHandForgetsWhenItWouldHaveComeBack() {
        val one = One(listOf(always()), clockAt(15))
        one.editBlock("b") { it.copy(enabled = false, offUntilWall = at(0, day = 1)) }
        one.editBlock("b") { it.copy(enabled = true) }
        assertEquals(0L, one.block().offUntilWall)
        assertEquals(0L, one.block().offAtWall)
        assertTrue(one.blocked())
    }

    @Test
    fun i58_offForTodayEndsAtMidnight() {
        val clock = clockAt(23, 50)
        assertEquals(at(0, day = 1), BlockEdits.offUntil(clock.nowWallMs(), 1, clock))
        assertEquals(at(0, day = 7), BlockEdits.offUntil(clock.nowWallMs(), 7, clock))
    }

    // ---- I59: the history of rules ---------------------------------------------------

    private fun changes(before: World, after: World) = BlockEdits.ruleChanges(before, after, at(12)).map { "${it.what} ${it.blockId} ${it.ms / min}" }

    @Test
    fun i59_eachKindOfChangeIsNamed() {
        val clock = clockAt(12)
        val b = limited(30)
        val w = world(b, clock = clock)
        fun to(c: Block) = w.copy(blocks = listOf(c))
        assertEquals(listOf("off b 60"), changes(w, to(b.copy(enabled = false, offUntilWall = at(13)))))
        assertEquals(listOf("off b 0"), changes(w, to(b.copy(enabled = false))))
        assertEquals(listOf("on b 0"), changes(to(b.copy(enabled = false)), w))
        assertEquals(listOf("watch b 0"), changes(w, to(b.copy(watchSinceWall = at(12)))))
        assertEquals(listOf("on b 0"), changes(to(b.copy(watchSinceWall = at(1))), w))
        assertEquals(listOf("lock b 120"), changes(w, to(b.copy(lock = BlockLock(at(14), at(12))))))
        assertEquals(listOf("unlock b 0"), changes(to(b.copy(lock = BlockLock(at(14), at(9)))), to(b.copy(lock = BlockLock(at(12), at(12))))))
        assertEquals(listOf("ease b 0"), changes(w, to(b.copy(dailyAllowanceMs = 45 * min))))
        assertEquals(listOf("edit b 0"), changes(w, to(b.copy(dailyAllowanceMs = 15 * min))))
        assertEquals(listOf("edit b 0"), changes(w, to(b.copy(name = "Other"))))
        assertEquals(listOf("delete b 0"), changes(w, w.copy(blocks = emptyList())))
        assertEquals(listOf("add c 0"), changes(w, w.copy(blocks = listOf(b, always("c")))))
        assertEquals(emptyList<String>(), changes(w, w))
        assertEquals("saving it as it was isn't a change", emptyList<String>(), changes(w, BlockEdits.stamped(w, w, at(13))))
    }

    @Test
    fun i59_aTickOnItsChecklistIsNotAChangeOfItsRules() {
        val clock = clockAt(12)
        val w = buildWorld(listOf(checklistBlock("c")), mapOf("c" to items("c", 2)), clock)
        val ticked = engine.reduce(w, BlockEvent.ToggleChecklistItem("c-i0", true), clock).world
        assertEquals(emptyList<String>(), changes(w, ticked))
        assertEquals(listOf("ease c 0"), changes(w, w.copy(checklist = mapOf("c" to items("c", 1)))))
    }

    // ---- I60: a lock that comes round --------------------------------------------------

    private val workdays = Schedule(setOf(1, 2, 3, 4, 5), TimeWindow(9 * 60, 17 * 60))

    @Test
    fun i60_itLocksItselfForItsHours() {
        val clock = clockAt(8, 59)
        val one = One(listOf(limited(30).copy(lockHours = workdays)), clock)
        one.tick()
        assertFalse(BlockEdits.locked(one.block(), clock.nowWallMs()))
        one.skip(2 * min)
        assertEquals(BlockLock(at(17), at(9)), one.block().lock)
        assertTrue(BlockEdits.locked(one.block(), clock.nowWallMs()))
        one.skip(8 * hour)
        assertFalse(BlockEdits.locked(one.block(), clock.nowWallMs()))
        one.skip(16 * hour)
        assertEquals("Friday's", BlockLock(at(17, day = 1), at(9, day = 1)), one.block().lock)
    }

    @Test
    fun i60_anEmergencyUnlockLastsUntilTheHoursComeRoundAgain() {
        val clock = clockAt(10)
        val one = One(listOf(limited(30).copy(lockHours = workdays)), clock)
        one.tick()
        val now = clock.nowWallMs()
        one.edit { w ->
            w.copy(blocks = w.blocks.map { it.copy(lock = BlockLock(now, now)) }, emergencyLog = w.emergencyLog + ("b@$now" to now))
        }
        assertFalse(BlockEdits.locked(one.block(), clock.nowWallMs()))
        one.pass(5_000)
        assertFalse("not locked again in the same hours", BlockEdits.locked(one.block(), clock.nowWallMs()))
        one.skip(DAY_MS)
        assertTrue(BlockEdits.locked(one.block(), clock.nowWallMs()))
    }

    @Test
    fun i60_aLongerLockStandsAndAShorterOneIsMadeLonger() {
        val clock = clockAt(8)
        val long = BlockLock(at(0, day = 3), at(8))
        val one = One(listOf(always().copy(lockHours = workdays, lock = long)), clock)
        one.skip(2 * hour)
        assertEquals(long, one.block().lock)

        val short = BlockLock(at(12), at(9, 30))
        val other = One(listOf(always().copy(lockHours = workdays, lock = short)), clockAt(10))
        other.tick()
        assertEquals("the later stamp stays, so no device takes the older lock", BlockLock(at(17), at(9, 30)), other.block().lock)
    }

    @Test
    fun i60_everyDeviceMakesTheSameLock() {
        val (phone, laptop, server) = pair(limited(30).copy(lockHours = workdays), at = at(8, 50))
        phone.clock.advance(15 * min)
        laptop.clock.advance(40 * min)
        phone.on(BlockEvent.Tick)
        laptop.on(BlockEvent.Tick)
        assertEquals(phone.block("b").lock, laptop.block("b").lock)
        settle(server, phone, laptop)
        assertEquals(BlockLock(at(17), at(9)), server.state.blocks.getValue("b").lock)
    }

    @Test
    fun i60_itsHoursCanOnlyBeLoosenedLikeAnyRuleAndNotWhileLocked() {
        val b = limited(30).copy(lockHours = workdays)
        assertTrue(BlockEdits.loosens(b, b.copy(lockHours = null)))
        assertTrue(BlockEdits.loosens(b, b.copy(lockHours = workdays.copy(activeDays = setOf(1, 2)))))
        assertFalse(BlockEdits.loosens(b, b.copy(lockHours = workdays.copy(activeDays = (1..7).toSet()))))
        assertFalse(BlockEdits.loosens(b.copy(lockHours = null), b))

        // The laptop takes them off, unaware the phone's clock has reached them: refused (I39).
        val (phone, laptop, server) = pair(b, at = at(10))
        phone.on(BlockEvent.Tick)
        settle(server, phone, laptop)
        assertTrue(BlockEdits.locked(laptop.block("b"), laptop.clock.nowWallMs()))
        laptop.world = BlockEdits.stamped(laptop.world, laptop.world.copy(blocks = laptop.world.blocks.map { it.copy(lockHours = null, lock = null) }), laptop.clock.nowWallMs())
        settle(server, laptop, phone)
        assertEquals(workdays, phone.block("b").lockHours)
        assertTrue(BlockEdits.locked(phone.block("b"), phone.clock.nowWallMs()))
    }

    // ---- I61: the next morning ---------------------------------------------------------

    private val morning = Settings(loosenNextDay = true)

    @Test
    fun i61_turningABlockOffWaitsForTheMorning() {
        val clock = clockAt(22)
        val one = One(listOf(always()), clock, settings = morning)
        one.editLater { w -> w.copy(blocks = w.blocks.map { it.copy(enabled = false) }) }
        assertTrue(one.blocked())
        assertTrue(one.block().enabled)
        assertEquals(at(6, day = 1), one.world.pendingEdits.getValue("b").dueWall)

        one.skip(7 * hour + 59 * min)
        assertTrue(one.blocked())
        one.skip(2 * min)
        assertFalse(one.blocked())
        assertTrue(one.world.pendingEdits.isEmpty())
        assertEquals("the history says when it took effect", "off b", one.lines.last())
        assertEquals(1, one.world.loosenLog.size)
    }

    @Test
    fun i61_afterMidnightItIsStillTheNextMorning() {
        assertEquals(at(6, day = 1), BlockEdits.nextMorning(clockAt(1)))
        assertEquals(at(6, day = 1), BlockEdits.nextMorning(clockAt(23, 59)))
    }

    @Test
    fun i61_whatMakesItTighterHoldsAtOnceAndTheRestWaits() {
        val one = One(listOf(limited(30), limited(30, "c", setOf("com.other"))), clockAt(22), settings = morning)
        one.editLater { w ->
            w.copy(blocks = w.blocks.map { if (it.id == "b") it.copy(dailyAllowanceMs = 10 * min) else it.copy(dailyAllowanceMs = 50 * min) })
        }
        assertEquals(10 * min, one.block("b").dailyAllowanceMs)
        assertEquals(30 * min, one.block("c").dailyAllowanceMs)
        assertEquals(setOf("c"), one.world.pendingEdits.keys)
    }

    @Test
    fun i61_whatTheOtherDeviceTightenedInTheNightStays() {
        val one = One(listOf(limited(30, sites = setOf("reddit.com"))), clockAt(22), settings = morning)
        one.editLater { w -> w.copy(blocks = w.blocks.map { it.copy(dailyAllowanceMs = 60 * min) }) }
        one.editBlock("b") { it.copy(targetSites = it.targetSites + "x.com", opensPerDay = 5) }
        one.skip(9 * hour)
        assertEquals(60 * min, one.block().dailyAllowanceMs)
        assertEquals(setOf("reddit.com", "x.com"), one.block().targetSites)
        assertEquals(5, one.block().opensPerDay)
    }

    @Test
    fun i61_aLockSetMeanwhileDropsIt() {
        val one = One(listOf(always()), clockAt(22), settings = morning)
        one.editLater { w -> w.deleteBlock("b") }
        assertNotNull(one.world.block("b"))
        one.editBlock("b") { it.copy(lock = BlockLock(at(22, day = 5), one.clock.nowWallMs())) }
        assertTrue(one.world.pendingEdits.isEmpty())
        one.skip(9 * hour)
        assertNotNull(one.world.block("b"))
    }

    @Test
    fun i61_aDeletedBlockGoesInTheMorningAndOneAlreadyGoneIsNoTrouble() {
        val one = One(listOf(always(), always("c")), clockAt(22), settings = morning)
        one.editLater { w -> w.deleteBlock("b") }
        one.editLater { w -> w.copy(blocks = w.blocks.map { if (it.id == "c") it.copy(enabled = false) else it }) }
        one.edit { it.deleteBlock("c") } // the other device deleted it
        one.skip(9 * hour)
        assertTrue(one.world.blocks.isEmpty())
        assertTrue(one.world.pendingEdits.isEmpty())
    }

    @Test
    fun i61_turningTheSwitchOffWaitsToo() {
        val one = One(listOf(always()), clockAt(22), settings = morning)
        one.editLater { it.copy(settings = it.settings.copy(loosenNextDay = false, overridesPerDay = 0)) }
        assertTrue(one.world.settings.loosenNextDay)
        assertEquals("fewer is tighter", 0, one.world.settings.overridesPerDay)
        one.skip(9 * hour)
        assertFalse(one.world.settings.loosenNextDay)
        assertNull(one.world.pendingSettings)
    }

    @Test
    fun i61_aNewBlockThatOpensAnotherWaitsAsWell() {
        // I6: a HABIT block's unlock opens an app another one of them blocks.
        val one = One(listOf(checklistBlock("b")), clockAt(22), settings = morning)
        val opens = checklistBlock("n")
        val needs = BlockEdits.opens(one.world, null, opens, loosened = false)
        one.editLater { w -> w.withBlock(opens, items("n", 1)) }
        assertEquals(needs.isNotEmpty(), one.world.block("n") == null)
        one.skip(9 * hour)
        assertNotNull(one.world.block("n"))
        assertEquals(1, one.world.items("n").size)
    }

    @Test
    fun i61_itIsNeverSentToAnotherDevice() {
        val (phone, laptop, server) = pair(always(), at = at(22))
        phone.edit { w -> w.copy(settings = w.settings.copy(loosenNextDay = true)) }
        phone.edit { w -> BlockEdits.postponed(w, w.copy(blocks = w.blocks.map { it.copy(enabled = false) }), phone.clock) }
        settle(server, phone, laptop)
        assertTrue(laptop.block("b").enabled)
        assertEquals(setOf("b"), phone.world.pendingEdits.keys)
        assertTrue(laptop.world.settings.loosenNextDay)
        advanceAll(9 * hour, phone, laptop)
        phone.on(BlockEvent.Tick)
        settle(server, phone, laptop)
        assertFalse(laptop.block("b").enabled)
    }

    @Test
    fun i61_aBlockThatOnlyWatchesStillWaitsWhenItWouldOpenAnother() {
        val watching = checklistBlock("w").copy(targetPackages = setOf("com.other"), watchSinceWall = at(9))
        val one = One(listOf(checklistBlock("b"), watching), clockAt(22), settings = morning)
        one.editLater { w -> w.copy(blocks = w.blocks.map { if (it.id == "w") it.copy(targetPackages = it.targetPackages + "com.target") else it }) }
        assertEquals("its unlock would open b's app", setOf("w"), one.world.pendingEdits.keys)
        assertEquals(setOf("com.other"), one.block("w").targetPackages)

        one.editLater { w -> w.copy(blocks = w.blocks.map { if (it.id == "w") it.copy(targetPackages = setOf("com.third")) else it }) }
        assertEquals("its own rules hold nothing back, so they change at once", setOf("com.third"), one.block("w").targetPackages)
    }

    @Test
    fun i61_whatIsAddedWhileAChangeWaitsIsStillThereInTheMorning() {
        val reddit = TargetCap(10 * min, sites = setOf("reddit.com"))
        val tube = TargetCap(5 * min, sites = setOf("youtube.com"))
        val evening = DayWindow((1..7).toSet(), TimeWindow(20 * 60, 21 * 60))
        val noon = DayWindow((1..7).toSet(), TimeWindow(12 * 60, 13 * 60))
        val b = limited(60, sites = setOf("reddit.com", "youtube.com")).copy(
            caps = listOf(reddit), blockedHours = Schedule((1..7).toSet(), TimeWindow(2 * 60, 3 * 60), listOf(evening)),
        )
        val one = One(listOf(b), clockAt(22), settings = morning)
        one.editLater { w ->
            w.copy(blocks = w.blocks.map { it.copy(caps = listOf(reddit.copy(ms = 20 * min)), blockedHours = it.blockedHours!!.copy(moreWindows = emptyList())) })
        }
        assertEquals("both wait", listOf(reddit), one.block().caps)
        one.editBlock("b") { it.copy(caps = it.caps + tube, blockedHours = it.blockedHours!!.copy(moreWindows = it.blockedHours.moreWindows + noon)) }
        one.skip(9 * hour)
        assertEquals(listOf(reddit.copy(ms = 20 * min), tube), one.block().caps)
        assertEquals(listOf(noon), one.block().blockedHours!!.moreWindows)
    }

    @Test
    fun i61_aLimitGivenAnotherSiteKeepsTheMinutesItHasByTheMorning() {
        val reddit = TargetCap(10 * min, sites = setOf("reddit.com"))
        val b = limited(60, sites = setOf("reddit.com", "youtube.com")).copy(caps = listOf(reddit))
        val both = reddit.copy(sites = setOf("reddit.com", "youtube.com"))
        fun later(made: TargetCap): List<TargetCap> {
            val one = One(listOf(b), clockAt(22), settings = morning)
            one.editLater { w -> w.copy(blocks = w.blocks.map { it.copy(dailyAllowanceMs = 90 * min, caps = listOf(made)) }) }
            one.editBlock("b") { it.copy(caps = listOf(reddit.copy(ms = 5 * min))) }
            one.skip(9 * hour)
            assertEquals(90 * min, one.block().dailyAllowanceMs)
            return one.block().caps
        }
        assertEquals(listOf(both.copy(ms = 5 * min)), later(both))
        assertEquals("the minutes the form did change are the form's", listOf(both.copy(ms = 20 * min)), later(both.copy(ms = 20 * min)))
    }

    @Test
    fun i61_aShorterChecklistDoesNotOpenABlockLockedMeanwhile() {
        val one = One(listOf(checklistBlock("a"), checklistBlock("b")), clockAt(22), settings = morning)
        one.world = one.world.copy(checklist = mapOf("a" to items("a", 5), "b" to items("b", 5)))
        one.editLater { w -> w.copy(checklist = w.checklist + ("a" to w.items("a").take(1))) }
        assertEquals(setOf("a"), one.world.pendingEdits.keys)
        one.editBlock("b") { it.copy(lock = BlockLock(at(0, day = 9), one.clock.nowWallMs())) }
        one.skip(9 * hour)
        assertEquals("its one item would open the locked one", 5, one.world.items("a").size)
        assertTrue(one.world.pendingEdits.isEmpty())
    }

    @Test
    fun i61_lockHoursNobodySawBeginStillHoldAChangeBack() {
        val b = always().copy(lockHours = everyDay(22 * 60, 8 * 60))
        val one = One(listOf(b), clockAt(21, 40), settings = morning)
        one.editLater { w -> w.copy(blocks = w.blocks.map { it.copy(enabled = false) }) }
        assertEquals(setOf("b"), one.world.pendingEdits.keys)
        one.skip(9 * hour + 20 * min) // asleep from before the hours until 07:00
        assertTrue("locked since 22:00, so nothing eased it at 06:00", one.block().enabled)
        assertTrue(one.world.pendingEdits.isEmpty())
    }

    // ---- I62: the growing wait --------------------------------------------------------

    @Test
    fun i62_eachLooseningMakesTheNextWaitLonger() {
        val one = One(listOf(limited(10), limited(10, "c", setOf("com.other"))))
        val waits = mutableListOf<Long>()
        repeat(6) { i ->
            waits += BlockEdits.loosenWaitMs(one.world, setOf("b"), one.clock.nowWallMs()) / min
            one.editBlock("b") { it.copy(dailyAllowanceMs = (11L + i) * min) }
            one.skip(hour)
        }
        assertEquals(listOf(1L, 2L, 5L, 10L, 10L, 10L), waits)
        assertEquals("another block has its own count", min, BlockEdits.loosenWaitMs(one.world, setOf("c"), one.clock.nowWallMs()))
        assertEquals("two at once wait for the worse of them", 10 * min, BlockEdits.loosenWaitMs(one.world, setOf("b", "c"), one.clock.nowWallMs()))
        one.skip(8 * DAY_MS)
        assertEquals(min, BlockEdits.loosenWaitMs(one.world, setOf("b"), one.clock.nowWallMs()))
        assertTrue(one.world.loosenLog.isEmpty())
    }

    @Test
    fun i62_tighteningAndTickingDoNotCount() {
        val one = One(listOf(limited(30), modeBlock("l", BlockMode.LOCKDOWN, lockdownMs = hour)))
        one.editBlock("b") { it.copy(dailyAllowanceMs = 10 * min) }
        one.editBlock("b") { it.copy(name = "New") }
        one.editBlock("l") { it.copy(lockdownMs = 10 * min) } // not running: free to change
        assertTrue(one.world.loosenLog.isEmpty())
        one.edit { it.copy(settings = it.settings.copy(overridesPerDay = it.settings.overridesPerDay + 1)) }
        assertEquals(2 * min, BlockEdits.loosenWaitMs(one.world, setOf(BlockEdits.SETTINGS), one.clock.nowWallMs()))
    }

    @Test
    fun i62_twoDevicesCountTogetherAndSettleWhenTheLogRunsOut() {
        val (phone, laptop, server) = pair(limited(10))
        phone.editBlock("b") { it.copy(dailyAllowanceMs = 20 * min) }
        settle(server, phone, laptop)
        advanceAll(hour, phone, laptop)
        laptop.editBlock("b") { it.copy(dailyAllowanceMs = 30 * min) }
        settle(server, phone, laptop)
        for (d in listOf(phone, laptop)) assertEquals(5 * min, BlockEdits.loosenWaitMs(d.world, setOf("b"), d.clock.nowWallMs()))

        // The phone's clock is a little ahead, so a week ends there first: nothing fills its log again.
        phone.clock.advance(7 * DAY_MS - 55 * min)
        laptop.clock.advance(7 * DAY_MS - 65 * min)
        phone.on(BlockEvent.Tick)
        laptop.on(BlockEvent.Tick)
        assertEquals(1, phone.world.loosenLog.size)
        settle(server, phone, laptop)
        advanceAll(2 * hour, phone, laptop)
        phone.on(BlockEvent.Tick)
        laptop.on(BlockEvent.Tick)
        settle(server, phone, laptop)
        assertTrue(server.state.loosenLog.isEmpty())
    }

    // ---- I63: watching only -----------------------------------------------------------

    @Test
    fun i63_itCountsAndSaysWhatItWouldHaveBlocked() {
        val one = One(listOf(limited(2).copy(watchSinceWall = 1)))
        one.open()
        one.pass(90_000)
        assertEquals(emptyList<String>(), one.lines)
        one.pass(60_000)
        assertFalse(one.blocked())
        assertEquals(listOf("would b com.target"), one.lines)
        one.pass(5 * min)
        assertEquals("once for one go", 1, one.lines.size)
        assertEquals("past its limit too", 450_000L, one.used())
        assertNull("no clock counts down to nothing happening", engine.timeLeft(one.world, "com.target", null, one.clock))

        one.leave()
        one.pass(Defaults.BLOCKED_AGAIN_MS + 1_000)
        one.open()
        assertEquals(2, one.lines.size)

        one.editBlock("b") { it.copy(watchSinceWall = 0) }
        assertTrue("turned on, it goes by what was used", one.blocked())
        assertEquals(BlockReason.LIMIT, one.reason())
    }

    @Test
    fun i63_whatAnotherBlockStopsIsNotItsToCount() {
        val one = One(listOf(always("w").copy(watchSinceWall = 1), always("b")))
        one.open()
        assertEquals(listOf("app com.target"), one.lines)
    }

    @Test
    fun i63_watchingIsALooseningAndEditingAWatcherIsFree() {
        val clock = FakeClock()
        val b = always()
        val watcher = b.copy(watchSinceWall = 1)
        assertTrue(BlockEdits.loosens(b, watcher))
        assertFalse(BlockEdits.loosens(watcher, b))
        assertTrue(BlockEdits.guardNeeded(engine, world(b, clock = clock), b, clock))
        assertFalse(BlockEdits.guardNeeded(engine, world(watcher, clock = clock), watcher, clock))
        val locked = watcher.copy(lock = BlockLock(BASE_WALL + hour, BASE_WALL))
        assertTrue(BlockEdits.guardNeeded(engine, world(locked, clock = clock), locked, clock))
        assertEquals("Watching", BlockTexts.headline(engine, world(watcher, clock = clock), watcher, clock).text)
    }

    @Test
    fun i63_opensPastTheLastOneAreWhatItWouldHaveStopped() {
        val one = One(listOf(modeBlock("b", BlockMode.ALLOWANCE).copy(opensPerDay = 1, watchSinceWall = 1)))
        one.open()
        one.pass(min)
        assertEquals("the one open it allows", emptyList<String>(), one.lines)
        one.leave()
        one.pass(Defaults.OPEN_GRACE_MS + 1_000)
        one.open()
        assertEquals(listOf("would b com.target"), one.lines)
        assertFalse(one.blocked())
    }

    // ---- I64: minutes for some of the targets --------------------------------------------

    private val social = limited(45, apps = setOf("com.gram"), sites = setOf("reddit.com", "x.com", "facebook.com")).copy(
        caps = listOf(
            TargetCap(6 * min, sites = setOf("reddit.com")),
            TargetCap(6 * min, sites = setOf("x.com")),
            TargetCap(20 * min, apps = setOf("com.gram"), sites = setOf("facebook.com")),
        ),
    )

    @Test
    fun i64_oneSitesMinutesRunOutAndTheOthersStayOpen() {
        val one = One(listOf(social), kind = DeviceKind.LAPTOP)
        one.open("browser", "old.reddit.com")
        one.pass(6 * min)
        assertTrue(one.siteBlocked("reddit.com"))
        assertFalse(one.siteBlocked("x.com"))
        assertEquals(6 * min, one.used())
        assertNull("the block as a whole isn't blocking", one.reason())
        assertEquals(BlockReason.LIMIT, engine.blockReason(one.world, one.block(), one.clock, Target(site = "reddit.com")))
        val back = BlockTexts.back(engine, one.world, one.block(), one.clock, Target(site = "reddit.com"))!!
        assertTrue(back.why, back.why.startsWith("Today's 6 min here is used up"))

        one.open("browser", "x.com")
        assertEquals(6 * min, engine.timeLeft(one.world, "browser", "x.com", one.clock)!!.ms)
        one.pass(6 * min)
        one.open("browser", "facebook.com")
        one.pass(20 * min)
        assertTrue(one.siteBlocked("facebook.com") && one.siteBlocked("x.com"))
        assertEquals(32 * min, one.used())
    }

    @Test
    fun i64_theBlocksOwnMinutesStopThemAll() {
        val one = One(listOf(social.copy(dailyAllowanceMs = 10 * min)), kind = DeviceKind.LAPTOP)
        one.open("browser", "reddit.com")
        one.pass(6 * min)
        one.open("browser", "x.com")
        assertEquals("the sooner of the two", 4 * min, engine.timeLeft(one.world, "browser", "x.com", one.clock)!!.ms)
        one.pass(4 * min)
        for (site in social.targetSites) assertTrue(site, one.siteBlocked(site))
    }

    @Test
    fun i64_devicesAddUpTheirShareOfACap() {
        val (phone, laptop, server) = pair(social)
        phone.use("browser", "reddit.com", 4)
        laptop.clock.advance(4 * min)
        settle(server, phone, laptop)
        laptop.use("browser", "reddit.com", 2)
        settle(server, laptop, phone)
        phone.on(BlockEvent.Tick)
        for (d in listOf(phone, laptop)) {
            assertEquals(6 * min, engine.capUsedMs(d.world, d.block("b"), d.block("b").caps[0], d.clock))
            assertTrue(d.id, d.world.appliedShield.siteBlocked("reddit.com"))
            assertFalse(d.id, d.world.appliedShield.siteBlocked("x.com"))
        }
    }

    @Test
    fun i64_takingACapOffAndPuttingItBackGivesNothingBack() {
        val one = One(listOf(social), kind = DeviceKind.LAPTOP)
        one.open("browser", "reddit.com")
        one.pass(6 * min)
        one.editBlock("b") { it.copy(caps = it.caps.drop(1)) }
        assertFalse(one.siteBlocked("reddit.com"))
        one.editBlock("b") { it.copy(caps = social.caps) }
        assertTrue(one.siteBlocked("reddit.com"))
    }

    @Test
    fun i64_whatMakesACapEasier() {
        fun with(vararg caps: TargetCap) = social.copy(caps = caps.toList())
        val (reddit, x, face) = social.caps
        assertTrue("gone", BlockEdits.loosens(social, with(x, face)))
        assertTrue("more", BlockEdits.loosens(social, with(reddit.copy(ms = 9 * min), x, face)))
        assertTrue("split", BlockEdits.loosens(social, with(reddit, x, face.copy(apps = emptySet()), TargetCap(20 * min, apps = setOf("com.gram")))))
        assertFalse("less", BlockEdits.loosens(social, with(reddit.copy(ms = 5 * min), x, face)))
        assertFalse("two under one", BlockEdits.loosens(social, with(TargetCap(6 * min, sites = setOf("reddit.com", "x.com")), face)))
        assertFalse("another", BlockEdits.loosens(with(reddit), social.copy(caps = listOf(reddit, x))))
        assertTrue("the limit gone", BlockEdits.loosens(social, social.copy(dailyAllowanceMs = 0)))
    }

    @Test
    fun i64_aHabitBlockAsksOnceACapIsGone() {
        val b = checklistBlock("b").copy(targetPackages = setOf("com.one", "com.two"), caps = listOf(TargetCap(5 * min, apps = setOf("com.one"))))
        val clock = FakeClock()
        val one = One(listOf(b), clock)
        one.world = one.world.copy(checklist = mapOf("b" to items("b", 1)))
        assertTrue(b.limitComesFirst)
        one.open("com.one")
        one.pass(5 * min)
        assertTrue(one.blocked("com.one"))
        assertFalse(one.blocked("com.two"))
        assertEquals(BlockReason.HABIT, engine.blockReason(one.world, one.block(), clock, Target(pkg = "com.one")))
    }

    @Test
    fun i64_minutesBoughtOpenACapToo() {
        val one = One(listOf(social), kind = DeviceKind.LAPTOP)
        one.open("browser", "reddit.com")
        one.pass(6 * min)
        one.buy("b")
        assertFalse(one.siteBlocked("reddit.com"))
        one.pass(one.world.settings.overrideGrantMs + 1_000)
        assertTrue(one.siteBlocked("reddit.com"))
    }

    // ---- I64: several blocks made into one -------------------------------------------------

    @Test
    fun i64_combiningKeepsEveryRuleAndWhatWasUsed() {
        val evenings = Schedule((1..7).toSet(), TimeWindow(17 * 60, 0), listOf(DayWindow((1..7).toSet(), TimeWindow(0, 11 * 60))))
        val whole = limited(45, "all", setOf("com.gram"), setOf("reddit.com", "x.com", "instagram.com", "facebook.com"))
        val reddit = limited(6, "r", emptySet(), setOf("reddit.com")).copy(blockedHours = evenings)
        val x = limited(6, "x", emptySet(), setOf("x.com")).copy(blockedHours = evenings)
        val face = limited(20, "f", emptySet(), setOf("facebook.com")).copy(blockedHours = evenings)
        val other = limited(60, "o", setOf("com.other"))
        val clock = clockAt(15)
        val one = One(listOf(other, whole, reddit, x, face), clock, DeviceKind.LAPTOP)
        one.open("browser", "reddit.com")
        one.pass(6 * min)
        one.open("browser", "facebook.com")
        one.pass(5 * min)
        one.leave()

        val draft = BlockDraft.combining(listOf(whole, reddit, x, face), emptyList(), clock.epochDay())
        assertEquals(45L, draft.dailyMinutes)
        assertEquals(listOf(6L, 6L, 20L), draft.caps.map { it.minutes })
        assertEquals(setOf("all", "r", "x", "f"), draft.replaces)
        assertNull(draft.hint(60))
        val block = draft.toBlock("new", "Social")
        assertEquals(evenings, block.blockedHours)
        assertEquals(whole.targetSites, block.targetSites)
        assertEquals(setOf("com.gram"), block.targetPackages)

        one.edit { it.withCombined(engine, block, draft.replaces, clock) }
        assertEquals(listOf("o", "new"), one.world.blocks.map { it.id })
        assertEquals("the minutes of today go with it", 11 * min, one.used("new"))
        assertEquals(6 * min, engine.capUsedMs(one.world, one.block("new"), one.block("new").caps[0], clock))
        assertEquals(5 * min, engine.capUsedMs(one.world, one.block("new"), one.block("new").caps[2], clock))
        assertTrue(one.siteBlocked("reddit.com"))
        assertFalse(one.siteBlocked("facebook.com"))
        one.skip(3 * hour)
        assertTrue("its hours begin", one.siteBlocked("instagram.com"))
    }

    @Test
    fun i64_combiningBlocksNoneOfWhichCoversTheOthersKeepsTheirMinutesApart() {
        val draft = BlockDraft.combining(listOf(limited(10, "r", sites = setOf("reddit.com"), apps = emptySet()), limited(20, "v", setOf("com.video"))), emptyList())
        assertFalse(draft.dailyOn)
        val block = draft.toBlock("new", "Social")
        assertEquals(0L, block.dailyAllowanceMs)
        assertEquals(setOf(10 * min, 20 * min), block.caps.map { it.ms }.toSet())
        assertTrue(block.hasLimit)
    }

    @Test
    fun i64_combiningKeepsABlocksOwnCapsAndItsLaptopApps() {
        val video = limited(55, "v", setOf("com.video"), setOf("twitch.tv", "netflix.com")).copy(
            targetDesktopApps = setOf("vlc"),
            caps = listOf(TargetCap(15 * min, sites = setOf("twitch.tv")), TargetCap(30 * min, apps = setOf("com.video"), sites = setOf("netflix.com"))),
        )
        val tube = limited(20, "y", emptySet(), setOf("youtube.com"))
        val clock = clockAt(15)
        val one = One(listOf(video, tube), clock, DeviceKind.LAPTOP)
        for ((site, minutes) in listOf("twitch.tv" to 12, "netflix.com" to 9, "youtube.com" to 4)) {
            one.open("browser", site)
            one.pass(minutes * min)
        }
        one.open("vlc")
        one.pass(5 * min)
        one.leave()
        assertEquals("the phone's and the laptop's apps alike", 26 * min, one.used("v"))

        val draft = BlockDraft.combining(listOf(video, tube), emptyList(), clock.epochDay())
        assertEquals(listOf(55L, 20L, 15L, 30L), draft.caps.map { it.minutes })
        val block = draft.toBlock("new", "Video")
        assertEquals(setOf("vlc"), block.targetDesktopApps)
        one.edit { it.withCombined(engine, block, draft.replaces, clock) }
        assertEquals("what each had used", listOf(26L, 4L, 12L, 9L), one.block("new").caps.map { engine.capUsedMs(one.world, one.block("new"), it, clock) / min })
        assertFalse(one.siteBlocked("twitch.tv"))
        one.open("browser", "twitch.tv")
        one.pass(3 * min)
        assertTrue("its own 15 min still hold", one.siteBlocked("twitch.tv"))
        assertFalse(one.siteBlocked("netflix.com"))
    }

    @Test
    fun i64_ofTwoLimitsForTheSameSiteCombiningKeepsTheFewer() {
        val whole = limited(60, "all", setOf("com.gram"), setOf("reddit.com", "x.com")).copy(caps = listOf(TargetCap(10 * min, sites = setOf("reddit.com")), TargetCap(5 * min, sites = setOf("x.com"))))
        val reddit = limited(7, "r", emptySet(), setOf("reddit.com"))
        val clock = clockAt(15)
        val one = One(listOf(whole, reddit), clock, DeviceKind.LAPTOP)
        one.open("browser", "reddit.com")
        one.pass(6 * min)
        one.leave()
        val draft = BlockDraft.combining(listOf(whole, reddit), emptyList(), clock.epochDay())
        assertEquals(listOf(7L, 5L), draft.caps.map { it.minutes })
        one.edit { it.withCombined(engine, draft.toBlock("new", "Social"), draft.replaces, clock) }
        assertEquals("the same six minutes, not twice", 6 * min, engine.capUsedMs(one.world, one.block("new"), one.block("new").caps[0], clock))
        assertEquals(6 * min, one.used("new"))
    }

    /** A cap has the same minutes every day: the ones of the block's strictest, whichever day they are combined on. */
    @Test
    fun i64_combiningOnAGenerousDayDoesntMakeItEveryDays() {
        val tuesday = LocalDate.of(2027, 1, 19).toEpochDay()
        val video = limited(20, "v", setOf("com.video")).copy(limitByDay = mapOf(6 to 60 * min, 7 to 90 * min))
        val chat = limited(45, "c", setOf("com.chat")).copy(limitByDay = mapOf(1 to 10 * min))
        val everyDayItsOwn = limited(5, "d", setOf("com.daily")).copy(limitByDay = (1..7).associateWith { (10L + it) * min })
        val goingDown = limited(40, "g", setOf("com.game")).copy(stepDown = StepDown(toMs = 15 * min, stepMs = 5 * min, fromDay = tuesday - 14))
        for (day in tuesday..tuesday + 6) {
            val made = BlockDraft.combining(listOf(video, chat, everyDayItsOwn), emptyList(), day)
            assertEquals("day $day", listOf(20L, 10L, 11L), made.caps.map { it.minutes })
        }
        val made = BlockDraft.combining(listOf(video, goingDown), emptyList(), tuesday)
        assertEquals("where it has come down to", listOf(20L, 30L), made.caps.map { it.minutes })
    }

    // ---- I65: what a day's limit is --------------------------------------------------------

    @Test
    fun i65_theSharedCases() {
        val json = Json { ignoreUnknownKeys = true }
        val file = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "docs/limit-cases.json") }.first { it.exists() }
        val cases = json.parseToJsonElement(file.readText()).jsonObject.getValue("cases").jsonArray
        assertTrue(cases.size > 10)
        val bare = json.encodeToJsonElement(Block.serializer(), limited(1)).jsonObject
        for (case in cases.map { it.jsonObject }) {
            val block = json.decodeFromJsonElement<Block>(JsonObject(bare + case.getValue("block").jsonObject))
            assertEquals(case["name"].toString(), case.getValue("limitMs").jsonPrimitive.long, block.limitOn(case.getValue("day").jsonPrimitive.long))
        }
    }

    @Test
    fun i65_halfOfWhatIsLeftGoesToTheNextDay() {
        val clock = clockAt(12)
        val one = One(listOf(limited(30).copy(carryHalf = true)), clock)
        one.open()
        one.pass(10 * min)
        one.skip(DAY_MS)
        assertEquals(40 * min, one.limit())
        one.open()
        one.pass(39 * min)
        assertFalse(one.blocked())
        one.pass(min)
        assertTrue(one.blocked())
        val back = BlockTexts.back(engine, one.world, one.block(), clock)!!.why
        assertTrue(back, back.startsWith("Today's 40 min is used up"))
        one.skip(DAY_MS)
        assertEquals("nothing was left", 30 * min, one.limit())
        one.skip(DAY_MS)
        assertEquals("only its own minutes carry, not what came over", 45 * min, one.limit())
        one.skip(3 * DAY_MS)
        assertEquals("days it wasn't running are unused days", 45 * min, one.limit())
    }

    @Test
    fun i65_theDeviceThatKnowsOfMoreUseHasTheLastWord() {
        val (phone, laptop, server) = pair(limited(30).copy(carryHalf = true, targetSites = setOf("reddit.com")))
        laptop.use("browser", "reddit.com", 20) // not told yet: it goes to sleep
        phone.clock.advance(20 * min)
        advanceAll(DAY_MS, phone, laptop)
        phone.on(BlockEvent.Tick)
        phone.sync(server)
        assertEquals(45 * min, engine.limitTodayMs(phone.world, phone.block("b"), phone.clock))
        laptop.on(BlockEvent.Tick)
        settle(server, laptop, phone)
        for (d in listOf(phone, laptop)) assertEquals(35 * min, engine.limitTodayMs(d.world, d.block("b"), d.clock))
    }

    @Test
    fun i65_aLimitGoingDownNeverTakesBackWhatWasCounted() {
        val one = One(listOf(limited(30)))
        one.open()
        one.pass(25 * min)
        one.editBlock("b") { it.copy(dailyAllowanceMs = 10 * min) }
        one.open()
        one.pass(min)
        assertEquals(25 * min, one.used())
        assertTrue(one.blocked())
    }

    @Test
    fun i65_whatMakesADaysLimitEasier() {
        val b = limited(30)
        fun loosens(o: Block, n: Block) = BlockEdits.loosens(o, n)
        assertTrue(loosens(b, b.copy(limitByDay = mapOf(6 to 60 * min))))
        assertFalse(loosens(b, b.copy(limitByDay = mapOf(6 to 10 * min))))
        assertTrue(loosens(b.copy(limitByDay = mapOf(6 to 10 * min)), b))
        assertTrue(loosens(b, b.copy(carryHalf = true)))
        assertFalse(loosens(b.copy(carryHalf = true), b))
        val down = b.copy(stepDown = StepDown(10 * min, 5 * min, 20_000))
        assertFalse(loosens(b, down))
        assertTrue(loosens(down, b))
        assertTrue("a slower way down", loosens(down, b.copy(stepDown = StepDown(10 * min, 2 * min, 20_000))))
        assertFalse("a faster one", loosens(down, b.copy(stepDown = StepDown(10 * min, 10 * min, 20_000))))
        assertTrue("stopping sooner", loosens(down, b.copy(stepDown = StepDown(20 * min, 5 * min, 20_000))))
        assertFalse("lower still", loosens(down, b.copy(stepDown = StepDown(5 * min, 5 * min, 20_000))))
        assertTrue("starting again", loosens(down, b.copy(stepDown = StepDown(10 * min, 5 * min, 20_014))))
        assertFalse("made of what it is today", loosens(down, b.copy(dailyAllowanceMs = 20 * min, stepDown = StepDown(10 * min, 5 * min, 20_014))))
    }

    @Test
    fun i65_theFormShowsTodaysMinutesAndLeavesAnUntouchedLimitGoingDown() {
        val b = limited(60).copy(stepDown = StepDown(30 * min, 5 * min, 20_000), limitByDay = mapOf(6 to 90 * min))
        val draft = BlockDraft.of(b, emptyList(), emptyList(), today = 20_015)
        assertEquals(50L, draft.dailyMinutes)
        assertEquals(mapOf(6 to 80L), draft.byDay)
        assertEquals(b.copy(name = "x"), draft.copy(name = "x").toBlock("b", ""))
        val changed = draft.copy(dailyMinutes = 40).toBlock("b", "")
        assertEquals(40 * min, changed.dailyAllowanceMs)
        assertEquals(StepDown(30 * min, 5 * min, 20_015), changed.stepDown)
        assertFalse("from 50 to 40 is tighter", changed.limitOn(20_015) > b.limitOn(20_015))
    }

    // ---- I66: winding down -----------------------------------------------------------------

    private val nights = limited(60).copy(blockedHours = everyDay(22 * 60, 6 * 60), windDownMs = 20 * min)

    @Test
    fun i66_someMinutesAreFreeInTheFirstHour() {
        val one = One(listOf(nights), clockAt(21, 59))
        one.open()
        one.pass(2 * min)
        assertFalse(one.blocked())
        assertEquals(19 * min, engine.windDownLeftMs(one.world, one.block(), one.clock))
        assertTrue(BlockTexts.headline(engine, one.world, one.block(), one.clock).text.startsWith("Open · 19 min to wind down"))
        one.pass(19 * min)
        assertTrue(one.blocked())
        assertEquals(BlockReason.HOURS, one.reason())
        one.skip(DAY_MS)
        assertFalse("the next evening has its own", one.blocked())
    }

    @Test
    fun i66_theHourEndsItThoughMinutesAreLeft() {
        val one = One(listOf(nights), clockAt(22, 55))
        one.open()
        one.pass(min)
        assertEquals(TimeLeft(4 * min, ClockKind.HOURS, "b"), engine.timeLeft(one.world, "com.target", null, one.clock))
        one.pass(4 * min)
        assertTrue(one.blocked())
        assertEquals(BlockReason.HOURS, one.reason())
    }

    @Test
    fun i66_hoursThatBeginLateKeepTheirMinutesAcrossMidnight() {
        val one = One(listOf(nights.copy(blockedHours = everyDay(23 * 60 + 30, 6 * 60), dailyAllowanceMs = 0, mode = BlockMode.SCHEDULE, schedule = everyDay(23 * 60 + 30, 6 * 60))), clockAt(23, 45))
        one.open()
        one.pass(14 * min)
        one.pass(2 * min) // 00:01
        assertEquals(4 * min, engine.windDownLeftMs(one.world, one.block(), one.clock))
        one.pass(4 * min)
        assertTrue(one.blocked())
    }

    @Test
    fun i66_devicesShareThem() {
        val (phone, laptop, server) = pair(nights.copy(targetSites = setOf("reddit.com")), at = at(22))
        phone.use("com.target", null, 12)
        laptop.clock.advance(12 * min)
        settle(server, phone, laptop)
        assertEquals(8 * min, engine.windDownLeftMs(laptop.world, laptop.block("b"), laptop.clock))
        laptop.use("browser", "reddit.com", 8)
        settle(server, laptop, phone)
        phone.on(BlockEvent.Tick)
        assertTrue("com.target" in phone.world.appliedShield.blockedPackages)
        assertTrue(laptop.world.appliedShield.siteBlocked("reddit.com"))
    }

    @Test
    fun i66_moreOfThemIsALoosening() {
        assertTrue(BlockEdits.loosens(nights.copy(windDownMs = 0), nights))
        assertTrue(BlockEdits.loosens(nights, nights.copy(windDownMs = 30 * min)))
        assertFalse(BlockEdits.loosens(nights, nights.copy(windDownMs = 0)))
        assertFalse("new hours take nothing away", BlockEdits.loosens(limited(60), nights))
    }

    @Test
    fun i66_hoursThatFollowOnAreOneEvening() {
        // 21:00-00:00, then 00:00-09:00: midnight begins no new first hour.
        val b = limited(60).copy(
            blockedHours = Schedule((1..7).toSet(), TimeWindow(21 * 60, 0), listOf(DayWindow((1..7).toSet(), TimeWindow(0, 9 * 60)))),
            windDownMs = 20 * min,
        )
        val one = One(listOf(b), clockAt(23, 50))
        one.tick()
        assertTrue(one.blocked())
        one.skip(20 * min)
        assertTrue(one.blocked())
        assertEquals(at(21) to at(9, day = 1), Hours.around(b.blockedHours!!, clockAt(23, 50)))
    }

    @Test
    fun i66_hoursMovedEarlierGiveNoNewMinutes() {
        val one = One(listOf(nights), clockAt(22))
        one.open()
        one.pass(20 * min)
        assertTrue(one.blocked())
        one.editBlock("b") { it.copy(blockedHours = everyDay(21 * 60 + 50, 6 * 60)) }
        assertFalse("from earlier is only stricter", BlockEdits.loosens(nights, nights.copy(blockedHours = everyDay(21 * 60 + 50, 6 * 60))))
        assertEquals(0L, engine.windDownLeftMs(one.world, one.block(), one.clock))
        one.pass(min)
        assertTrue(one.blocked())

        val (phone, laptop, server) = pair(nights.copy(targetSites = setOf("reddit.com")), at = at(22))
        phone.use("com.target", null, 20)
        laptop.clock.advance(20 * min)
        settle(server, phone, laptop)
        laptop.editBlock("b") { it.copy(blockedHours = everyDay(21 * 60 + 50, 6 * 60)) }
        laptop.use("browser", "reddit.com", 1)
        settle(server, laptop, phone)
        for (d in listOf(phone, laptop)) assertEquals(d.id, 0L, engine.windDownLeftMs(d.world, d.block("b"), d.clock))
    }

    // ---- I67: kinds of app --------------------------------------------------------------------

    @Test
    fun i67_aNewlyInstalledGameIsBlocked() {
        val b = always(apps = emptySet()).copy(targetCategories = setOf("game"))
        val one = One(listOf(b))
        one.on(BlockEvent.AppCategories(mapOf("game" to setOf("com.chess"), "social" to setOf("com.gram"))))
        assertTrue(one.blocked("com.chess"))
        assertFalse(one.blocked("com.gram"))
        one.on(BlockEvent.AppCategories(mapOf("game" to setOf("com.chess", "com.go"))))
        assertTrue(one.blocked("com.go"))
        assertTrue(BlockEdits.loosens(b, b.copy(targetCategories = emptySet())))
        assertFalse(BlockEdits.loosens(b.copy(targetCategories = emptySet()), b))

        val laptop = One(listOf(b), kind = DeviceKind.LAPTOP)
        laptop.on(BlockEvent.AppCategories(mapOf("game" to setOf("com.chess"))))
        assertFalse(laptop.blocked("com.chess"))
    }

    @Test
    fun i67_aKindOpensNothingAnotherBlockNamesAsAnApp() {
        val chess = checklistBlock("b", target = "com.chess")
        val games = checklistBlock("g").copy(targetPackages = emptySet(), targetCategories = setOf("game"))
        val clock = FakeClock(wall = at(10))
        fun blocks(open: String, vararg all: Block): List<String> {
            val w = World(blocks = all.map { if (it.id == open) it.copy(state = BlockState.UNLOCKED) else it }, deviceKind = DeviceKind.PHONE, categoryApps = mapOf("game" to setOf("com.chess", "com.go")))
            return engine.blockersOf(w, "com.chess", null, clock).map { it.id }
        }
        assertEquals(listOf("b"), blocks("g", chess, games))
        assertEquals("nor the other way round", listOf("g"), blocks("b", chess, games))
        assertEquals("two on one kind open for each other", emptyList<String>(), blocks("g", games, games.copy(id = "h")))
        assertEquals("as do two that name the app", emptyList<String>(), blocks("b", chess, games.copy(targetPackages = setOf("com.chess"))))

        // So the form asks only about what both name alike, on either device, whatever is installed.
        fun opened(there: Block, old: Block?, new: Block) = BlockEdits.opens(World(blocks = listOf(there)), old, new).map { it.id }
        assertEquals(emptyList<String>(), opened(chess, null, games))
        assertEquals("the app itself, beside its kind", listOf("b"), opened(chess, games, games.copy(targetPackages = setOf("com.chess"))))
        assertEquals(listOf("h"), opened(games.copy(id = "h"), null, games))
    }

    @Test
    fun i63_aHardcoreBlockThatOnlyWatchesCanBeChangedOnTheLaptop() {
        val watching = limited(30).copy(enforcementTier = EnforcementTier.HARDCORE, watchSinceWall = at(9))
        val (phone, laptop, server) = pair(watching, limited(30, "c").copy(enforcementTier = EnforcementTier.HARDCORE))
        assertFalse(BlockEdits.guardNeeded(engine, laptop.world, laptop.block("b"), laptop.clock))
        laptop.edit { it.copy(blocks = it.blocks.map { b -> b.copy(dailyAllowanceMs = 60 * min) }) }
        settle(server, laptop, phone)
        for (d in listOf(phone, laptop)) {
            assertEquals(d.id, 60 * min, d.block("b").dailyAllowanceMs)
            assertEquals("${d.id}: one that blocks is the phone's to ease", 30 * min, d.block("c").dailyAllowanceMs)
        }
    }

    @Test
    fun i63_aHardcoreBlockTurnedOnByThePhoneIsNotEasedByALaptopThatHasNotHeard() {
        val watching = limited(30).copy(enforcementTier = EnforcementTier.HARDCORE, watchSinceWall = at(9))
        val (phone, laptop, server) = pair(watching)
        phone.editBlock("b") { it.copy(watchSinceWall = 0) }
        phone.clock.advance(min); laptop.clock.advance(min)
        laptop.editBlock("b") { it.copy(dailyAllowanceMs = 60 * min) }
        settle(server, laptop, phone)
        for (d in listOf(phone, laptop)) {
            assertEquals(d.id, 30 * min, d.block("b").dailyAllowanceMs)
            assertEquals(d.id, 0, d.block("b").watchSinceWall)
        }
    }

    // ---- I39: what only the phone may take back ----------------------------------------------

    @Test
    fun i39_aBlockThePhoneMadeBeforeItHeardOfALockSettles() {
        for (made in listOf(
            checklistBlock("n").copy(enforcementTier = EnforcementTier.HARDCORE),
            checklistBlock("n").copy(lock = BlockLock(at(0, day = 9), at(21, 50))),
            checklistBlock("n"),
        )) {
            val (phone, laptop, server) = pair(checklistBlock("b").copy(lockHours = everyDay(22 * 60, 8 * 60)), at = at(21, 50))
            phone.edit { it.withBlock(made, items("n", 1)) } // offline
            for (d in listOf(phone, laptop)) { d.clock.advance(15 * min); d.on(BlockEvent.Tick) }
            laptop.sync(server)
            settle(server, phone, laptop)
            assertEquals(made.toString(), phone.world.block("n"), laptop.world.block("n"))
        }
    }

    @Test
    fun i39_oneWrittenByHandIsStillRefusedByThePhone() {
        val (phone, laptop, server) = pair(checklistBlock("b").copy(lock = BlockLock(at(0, day = 99), at(9))))
        val forged = checklistBlock("n").copy(enforcementTier = EnforcementTier.HARDCORE)
        server.write(server.state.copy(blocks = server.state.blocks + ("n" to forged)))
        settle(server, laptop, phone)
        for (d in listOf(phone, laptop)) assertEquals(d.id, null, d.world.block("n"))
    }

    // ---- I68: calls --------------------------------------------------------------------------

    @Test
    fun i68_aCallGetsThroughAndCostsNothing() {
        val one = One(listOf(limited(5), always("s", setOf("com.target", "com.other")).copy(enforcementTier = EnforcementTier.HARDCORE)))
        assertTrue(one.blocked())
        one.on(BlockEvent.CallChanged("com.target"))
        assertFalse(one.blocked())
        assertTrue("only the app that rings", one.blocked("com.other"))
        one.open()
        one.pass(10 * min)
        assertEquals(0L, one.used())
        assertEquals(emptyList<String>(), one.lines)
        one.on(BlockEvent.CallChanged(null))
        assertTrue(one.blocked())
    }

    @Test
    fun i68_aRestartForgetsTheCall() {
        val one = One(listOf(always()))
        one.on(BlockEvent.CallChanged("com.target"))
        one.on(BlockEvent.BootOrColdStart)
        assertNull(one.world.callPkg)
        assertTrue(one.blocked())
    }

    // ---- I69: held until ----------------------------------------------------------------------

    @Test
    fun i69_aBlockWithMinutesLeftIsHeldUntilThen() {
        val one = One(listOf(limited(30)), clockAt(22))
        assertFalse(one.blocked())
        one.on(BlockEvent.StartLockdown("b", at(7, day = 1)))
        assertTrue(one.blocked())
        assertEquals(BlockReason.LOCKDOWN, one.reason())
        one.on(BlockEvent.StartLockdown("b", at(23)))
        assertEquals("never sooner", 9 * hour, engine.lockdownRemainingMs(one.world, "b", one.clock))
        one.on(BlockEvent.StartLockdown("b", at(8, day = 1)))
        assertEquals(10 * hour, engine.lockdownRemainingMs(one.world, "b", one.clock))
        one.skip(10 * hour + 1_000)
        assertFalse(one.blocked())
        assertTrue(one.world.lockdowns.isEmpty())
    }

    @Test
    fun i69_nothingOpensItSooner() {
        val one = One(listOf(limited(30)), clockAt(22))
        one.on(BlockEvent.StartLockdown("b", at(23)))
        assertNotNull(engine.overrideRejection(one.world, listOf(one.block()), one.clock))
        one.buy("b")
        one.on(BlockEvent.StartPause(10 * min))
        assertTrue(one.blocked())

        val habit = One(listOf(checklistBlock("b", state = BlockState.UNLOCKED)), clockAt(22))
        habit.world = habit.world.copy(sessions = mapOf("b" to UnlockSession("b", habit.clock.nowMonotonicMs(), habit.clock.nowWallMs(), hour)))
        habit.tick()
        assertFalse(habit.blocked())
        habit.on(BlockEvent.StartLockdown("b", at(22, 30)))
        assertTrue("though its habit opened it", habit.blocked())
    }

    @Test
    fun i69_onlyForABlockInForceAndNoFurtherThanADay() {
        val one = One(listOf(always("off").copy(enabled = false), always("w").copy(watchSinceWall = 1), limited(30)), clockAt(22))
        one.on(BlockEvent.StartLockdown("off", at(23)))
        one.on(BlockEvent.StartLockdown("w", at(23)))
        one.on(BlockEvent.StartLockdown("b", at(21)))
        one.on(BlockEvent.StartLockdown("b", at(22, 1, day = 1)))
        one.on(BlockEvent.StartLockdown("gone", at(23)))
        one.on(BlockEvent.StartLockdown("b"))
        assertTrue("a bare start is a lockdown block's own", one.world.lockdowns.isEmpty())
    }

    @Test
    fun i69_theOtherDeviceHoldsItToo() {
        val (phone, laptop, server) = pair(limited(30).copy(targetSites = setOf("reddit.com")), at = at(22))
        phone.on(BlockEvent.StartLockdown("b", at(7, day = 1)))
        settle(server, phone, laptop)
        assertTrue(laptop.world.appliedShield.siteBlocked("reddit.com"))
        laptop.on(BlockEvent.StartLockdown("b", at(8, day = 1)))
        settle(server, laptop, phone)
        assertEquals(10 * hour, engine.lockdownRemainingMs(phone.world, "b", phone.clock))
        advanceAll(11 * hour, phone, laptop)
        phone.on(BlockEvent.Tick); laptop.on(BlockEvent.Tick)
        settle(server, phone, laptop)
        assertTrue(server.state.lockdowns.isEmpty())
    }

    // ---- what Insights offers, and the words ---------------------------------------------------

    @Test
    fun onlyWhatTakesTimeAndHasNoRuleIsOffered() {
        val today = java.time.LocalDate.of(2026, 1, 15)
        val use = mapOf("app:com.gram" to 60 * min, "app:com.ruled" to 90 * min, "site:www.comics.org" to 41 * min, "site:old.reddit.com" to 50 * min, "app:com.bus" to 10 * min, "app:com.home" to 80 * min, "desk:tunes" to 20 * min, "app:com.read" to 30 * min)
        val days = (1L..14L).associate { today.minusDays(it) to use }
        val blocks = listOf(limited(10, apps = setOf("com.ruled")).copy(enabled = false), limited(10, "r", emptySet(), setOf("reddit.com")))
        fun offered(days: Map<java.time.LocalDate, Map<String, Long>>, dismissed: Set<String> = emptySet()) =
            Suggestions.of(days, blocks, today, dismissed, never = setOf("app:com.home")).map { "${it.target} ${it.limitMinutes}" }
        assertEquals(listOf("app:com.gram 30", "site:comics.org 25", "app:com.read 15"), offered(days))
        assertEquals(listOf("app:com.gram 30", "app:com.read 15", "desk:tunes 10"), offered(days, setOf("site:comics.org")))
        assertEquals("too little known", emptyList<String>(), offered(days.filterKeys { it.isAfter(today.minusDays(8)) }))
        assertEquals("today isn't over", emptyList<String>(), offered(mapOf(today to use)))
    }

    @Test
    fun whatTookHoursOnOneDayLatelyIsOfferedToo() {
        // Blocked elsewhere, an evening goes to a site never opened before: 8 minutes a day over two weeks.
        val today = java.time.LocalDate.of(2026, 1, 15)
        fun days(back: Long, site: String, ms: Long) = (1L..14L).associate { today.minusDays(it) to mapOf("app:com.bus" to 10 * min) + if (it == back) mapOf(site to ms) else emptyMap() }
        val offered = Suggestions.of(days(3, "site:anime.example", 2 * hour), emptyList(), today).single()
        assertEquals(Suggestions.Suggestion("site:anime.example", 2 * hour / 14, 15, mostMs = 2 * hour), offered)
        assertEquals("a short visit", emptyList<Any>(), Suggestions.of(days(3, "site:anime.example", 50 * min), emptyList(), today))
        assertEquals("long ago", emptyList<Any>(), Suggestions.of(days(9, "site:anime.example", 2 * hour), emptyList(), today))
    }

    @Test
    fun theNewRulesInWords() {
        assertEquals(listOf("Today", "3 days", "A week", "Until I turn it on"), BlockEdits.OFF_DAYS.map(BlockTexts::offFor))
        assertEquals("Weekends 1 h", BlockTexts.byDay(mapOf(6 to hour, 7 to hour)))
        assertEquals("Fri 45 min · Sun 1 h 30 min", BlockTexts.byDay(mapOf(7 to 90 * min, 5 to 45 * min)))
        assertNull(BlockTexts.byDay(emptyMap()))
        assertEquals("5 min less each week, to 15 min", BlockTexts.stepDown(StepDown(15 * min, 5 * min, 0)))
        assertEquals("Off for 3 days", BlockTexts.ruleChange(RuleChange.OFF, 2 * DAY_MS + 15 * hour))
        assertEquals("Off for 9 h", BlockTexts.ruleChange(RuleChange.OFF, 9 * hour))
        assertEquals("Turned off", BlockTexts.ruleChange(RuleChange.OFF, 0))
        assertEquals("Off until tomorrow", "Off until ${BlockTexts.dayTime(at(0, day = 1), clockAt(15))}")
        assertEquals("Thu 5 Feb", BlockTexts.dayTime(at(0, day = 21), clockAt(15)))
    }

    // ---- two edits and a lock (I39, I60) ------------------------------------------------------

    @Test
    fun i60_editsMadeApartBeforeTheirLockBeginsComeOutAsTheStricterOfBoth() {
        // Each takes something off and adds something: neither is simply the stricter.
        val b = limited(30, sites = setOf("reddit.com", "x.com")).copy(lockHours = workdays)
        for (laptopFirst in listOf(true, false)) {
            val (phone, laptop, server) = pair(b, at = at(8, 30))
            phone.editBlock("b") { it.copy(targetSites = setOf("reddit.com", "facebook.com"), dailyAllowanceMs = 20 * min) }
            laptop.clock.advance(5 * min)
            laptop.editBlock("b") { it.copy(targetSites = setOf("x.com", "imgur.com"), opensPerDay = 4) }
            phone.clock.advance(hour)
            laptop.clock.advance(55 * min)
            phone.on(BlockEvent.Tick)
            laptop.on(BlockEvent.Tick)
            if (laptopFirst) settle(server, laptop, phone) else settle(server, phone, laptop)
            for (d in listOf(phone, laptop)) {
                val now = d.block("b")
                assertEquals(setOf("reddit.com", "x.com", "facebook.com", "imgur.com"), now.targetSites)
                assertEquals(20 * min, now.dailyAllowanceMs)
                assertEquals(4, now.opensPerDay)
                assertEquals(BlockLock(at(17), at(9)), now.lock)
            }
        }
    }

    @Test
    fun theStricterOfTwoBlocksLoosensNeither() {
        var made = 0
        for (seed in 0 until 400) {
            val random = Random(seed)
            fun <T> one(vararg of: T): T = of[random.nextInt(of.size)]
            val mode = one(BlockMode.ALLOWANCE, BlockMode.SCHEDULE, BlockMode.HABIT)
            fun block() = modeBlock("b", mode, setOf("a", "b", "c").filterTo(mutableSetOf()) { random.nextBoolean() }, setOf("x.com", "y.com").filterTo(mutableSetOf()) { random.nextBoolean() }).copy(
                dailyAllowanceMs = one(0, 10, 30, 60) * min,
                limitByDay = if (random.nextBoolean()) mapOf(random.nextInt(1, 8) to one(5, 20, 90) * min) else emptyMap(),
                stepDown = one(null, StepDown(5 * min, 5 * min, 20_000), StepDown(10 * min, 2 * min, 20_010)),
                carryHalf = random.nextBoolean(), perDevice = random.nextBoolean(), selfPaced = random.nextBoolean(), habitFirst = random.nextBoolean(),
                sessionMs = one(0, 5, 10) * min, sessionBreakMs = one(0, 5, 10) * min,
                opensPerDay = one(0, 3, 9), openWaitS = one(0, 10, 30),
                caps = listOf("x.com", "y.com").filter { random.nextBoolean() }.map { TargetCap(one(3, 6) * min, sites = setOf(it)) },
                schedule = one(Schedule.ALWAYS, workdays, everyDay(22 * 60, 6 * 60)),
                blockedHours = if (mode == BlockMode.SCHEDULE) null else one(null, workdays, everyDay(18 * 60, 0), everyDay(17 * 60, 0)),
                lockHours = one(null, workdays, everyDay(0, 600)),
                windDownMs = one(0, 10, 20) * min,
                enabled = random.nextInt(4) > 0, offUntilWall = one(0, 5, 9), watchSinceWall = one(0, 0, 3),
                devices = one(Devices.BOTH, Devices.PHONE, Devices.LAPTOP), enforcementTier = one(EnforcementTier.SOFT, EnforcementTier.HARDCORE),
                reward = Reward(one(5, 10) * min),
                everything = random.nextInt(3) == 0, exceptApps = setOf("a", "m").filterTo(mutableSetOf()) { random.nextBoolean() },
                exceptSites = setOf("docs.x.com", "z.com").filterTo(mutableSetOf()) { random.nextBoolean() },
                freeChannels = setOf("@calm", "@news").filterTo(mutableSetOf()) { random.nextBoolean() }, finishVideoMs = one(0, 3, 5) * min,
                bank = mode == BlockMode.HABIT && random.nextBoolean(), followFocus = random.nextBoolean(), followBed = random.nextBoolean(),
            )
            val (a, b) = block() to block()
            val both = BlockEdits.strictest(a, b) ?: continue
            made++
            assertFalse("seed $seed", BlockEdits.loosens(a, both) || BlockEdits.loosens(b, both))
        }
        assertTrue("only $made of 400 could be put together", made > 380)
    }

    @Test
    fun hoursAreComparedByTheMomentsTheyHold() {
        val evening = always().copy(schedule = everyDay(18 * 60, 0))
        assertFalse("earlier", BlockEdits.loosens(evening, evening.copy(schedule = everyDay(17 * 60, 0))))
        assertTrue("later", BlockEdits.loosens(evening, evening.copy(schedule = everyDay(19 * 60, 0))))
        assertFalse("the same hours in two windows", BlockEdits.loosens(evening, evening.copy(schedule = Schedule((1..7).toSet(), TimeWindow(18 * 60, 20 * 60), listOf(DayWindow((1..7).toSet(), TimeWindow(20 * 60, 0)))))))
        assertFalse("all day", BlockEdits.loosens(evening, evening.copy(schedule = Schedule.ALWAYS)))
        assertTrue("not all day any more", BlockEdits.loosens(evening.copy(schedule = Schedule.ALWAYS), evening))
        val late = everyDay(22 * 60, 6 * 60)
        assertTrue("Sunday night is Monday morning too", 5 * 60 in Hours.week(late.copy(activeDays = setOf(7))))
        assertEquals(Hours.week(late) + Hours.week(workdays), Hours.week(Hours.both(late, workdays)))
        assertEquals(Hours.week(Schedule.ALWAYS.copy(activeDays = setOf(1))) + Hours.week(late), Hours.week(Hours.both(late, Schedule(setOf(1)))))
    }

    /**
     * Two devices whose habit blocks, locks and lock hours are edited while apart, each by what its
     * own forms let through; with [forging], the server's copy is written by hand too. They always
     * settle, and nothing the phone held when both agreed on it comes out of a sync easier.
     */
    private fun apart(seed: Int, forging: Boolean) {
        val random = Random(seed)
        fun now(d: Device) = d.clock.nowWallMs()
        fun firm(b: Block, now: Long) = BlockEdits.locked(b, now) || (b.enforcementTier == EnforcementTier.HARDCORE && b.watchSinceWall == 0L)
        fun made(id: String) = checklistBlock(id).copy(
            targetPackages = setOf("com.chess").filterTo(mutableSetOf()) { random.nextBoolean() },
            targetCategories = setOf("game").filterTo(mutableSetOf()) { random.nextBoolean() },
            targetSites = setOf("x.com").filterTo(mutableSetOf()) { random.nextBoolean() },
            enforcementTier = if (random.nextInt(3) == 0) EnforcementTier.HARDCORE else EnforcementTier.SOFT,
            watchSinceWall = if (random.nextInt(4) == 0) 1 else 0,
            lockHours = if (random.nextInt(3) == 0) everyDay(22 * 60, 8 * 60) else null,
        )
        fun changed(b: Block, now: Long) = when (random.nextInt(7)) {
            0 -> b.copy(targetSites = setOf("x.com"), caps = listOf(TargetCap((1L + random.nextInt(9)) * min, sites = setOf("x.com"))))
            1 -> b.copy(targetPackages = b.targetPackages + "com.chess")
            2 -> b.copy(targetCategories = if (random.nextBoolean()) setOf("game") else setOf("news"))
            3 -> b.copy(reward = b.reward.copy(unlockDurationMs = (1L + random.nextInt(9)) * min))
            4 -> b.copy(watchSinceWall = if (b.watchSinceWall == 0L) now else 0)
            5 -> b.copy(enabled = !b.enabled)
            else -> b.copy(lock = BlockLock(now + (1 + random.nextInt(20)) * hour, now))
        }
        val (phone, laptop, server) = pair(made("b"), made("c"), made("d"), checklist = listOf("b", "c", "d").associateWith { items(it, 3) })
        val both = listOf(phone, laptop)
        phone.on(BlockEvent.AppCategories(mapOf("game" to setOf("com.chess"))))
        repeat(40) { step ->
            val d = both.random(random)
            val b = d.world.blocks.randomOrNull(random)
            when (random.nextInt(if (forging) 7 else 6)) {
                0, 1 -> { // what its form lets through: a lock refuses, and the laptop what is hardcore
                    val new = if (b == null || random.nextInt(4) == 0) made("n$step") else changed(b, now(d))
                    val was = d.world.block(new.id)
                    val list = if (was == null) items(new.id, 2) else d.world.items(new.id).let { if (random.nextInt(4) == 0) it.drop(1) else it }
                    val eased = was != null && (BlockEdits.loosens(was, new) || itemsLoosen(d.world.items(new.id), list))
                    val asked = listOfNotNull(was.takeIf { eased }) + BlockEdits.opens(d.world, was, new, eased)
                    if (asked.none { if (d === phone) BlockEdits.locked(it, now(d)) else firm(it, now(d)) }) d.edit { it.withBlock(new, list) }
                }
                2 -> if (b != null && !(if (d === phone) BlockEdits.locked(b, now(d)) else firm(b, now(d)))) d.edit { it.deleteBlock(b.id) }
                3 -> random.nextInt(1, 10).let { h -> both.forEach { it.clock.advance(h * hour); it.on(BlockEvent.Tick) } }
                6 -> server.state.blocks.values.randomOrNull(random)?.let { x ->
                    val with = when (random.nextInt(4)) {
                        0 -> server.state.blocks - x.id
                        1 -> server.state.blocks + (x.id to x.copy(lock = null, enabled = false, editedAtWall = now(d)))
                        2 -> server.state.blocks + (x.id to changed(x, now(d)).copy(editedAtWall = now(d)))
                        else -> server.state.blocks + made("f$step").copy(editedAtWall = x.editedAtWall).let { it.id to it }
                    }
                    server.write(server.state.copy(blocks = with))
                }
                else -> {
                    val (agreed, was) = phone.base!! to phone.world
                    d.sync(server)
                    fun same(x: Block?, y: Block?) = x?.copy(state = BlockState.ARMED) == y?.copy(state = BlockState.ARMED)
                    fun sent(id: String) = same(was.block(id), agreed.blocks[id]) &&
                        agreed.items.values.filter { it.blockId == id }.mapTo(mutableSetOf()) { it.id } == was.items(id).mapTo(mutableSetOf()) { it.id }
                    if (d === phone) for (held in was.blocks.filter { firm(it, now(phone)) && sent(it.id) }) {
                        val after = phone.block(held.id)
                        assertFalse("seed $seed: ${held.id} is easier", BlockEdits.loosens(held, after.copy(lock = held.lock)) || itemsLoosen(was.items(held.id), phone.world.items(held.id)))
                        for (o in phone.world.blocks.filter { sent(it.id) }) {
                            val old = was.block(o.id)
                            val eased = old != null && (BlockEdits.loosens(old, o.copy(lock = old.lock)) || itemsLoosen(was.items(o.id), phone.world.items(o.id)))
                            assertTrue("seed $seed: ${o.id} opens ${held.id}", BlockEdits.opens(World(blocks = listOf(held)), old, o, eased).isEmpty())
                        }
                    }
                }
            }
        }
        both.forEach { it.on(BlockEvent.Tick) }
        try { settle(server, phone, laptop) } catch (e: AssertionError) { throw AssertionError("seed $seed: ${e.message}") }
        assertEquals("seed $seed", SharedState.of(phone.world).blocks, SharedState.of(laptop.world).blocks)
    }

    @Test
    fun i39_devicesEditedApartSettleWhateverWasLockedMeanwhile() = repeat(1500) { apart(it, forging = false) }

    @Test
    fun i39_aCopyWrittenByHandEasesNothingThePhoneHolds() = repeat(1500) { apart(it, forging = true) }

    // ---- everything at once, on two devices ----------------------------------------------------

    /** What a device on a build from before these rules leaves out of what it writes. */
    private val newFields = setOf(
        "offUntilWall", "offAtWall", "watchSinceWall", "lockHours", "caps", "limitByDay", "stepDown", "carryHalf", "windDownMs",
        "loosenLog", "carry", "loosenNextDay", "targets", "windStartWall", "windMs",
        // Release 2 (I70-I76).
        "everything", "exceptApps", "freeChannels", "finishVideoMs", "bank", "followFocus", "followBed", "unitAmount",
        "finishedAtWall", "bankUsed", "outside",
    )

    private fun old(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.filterKeys { it !in newFields }.mapValues { old(it.value) })
        is JsonArray -> JsonArray(element.map(::old))
        else -> element
    }

    @Test
    fun oldAndNewDevicesSyncWithoutLosingWhatTheOldOneDoesNotKnow() {
        val (phone, laptop, server) = pair(
            social.copy(
                carryHalf = true, lockHours = workdays, windDownMs = 10 * min, stepDown = StepDown(20 * min, 5 * min, 20_000),
                freeChannels = setOf("@calm"), finishVideoMs = 5 * min, followFocus = true,
            ),
        )
        phone.use("browser", "reddit.com", 3)
        phone.editBlock("b") { it.copy(dailyAllowanceMs = 40 * min) }
        val now = phone.clock.nowWallMs()
        phone.on(BlockEvent.OutsideRead(OutsideHours.FOCUS, mapOf("focus:e1" to OutsideHours(OutsideHours.FOCUS, now + hour, now + 2 * hour))))
        settle(server, phone, laptop)
        val json = SharedState.json
        val was = server.state
        // An old laptop writes the same state back, with a name it changed and without what it doesn't know.
        val text = json.encodeToString(
            JsonObject.serializer(),
            old(json.encodeToJsonElement(SharedState.serializer(), was.copy(blocks = was.blocks.mapValues { it.value.copy(name = "Renamed", editedAtWall = phone.clock.nowWallMs() + 1) }))) as JsonObject,
        )
        assertFalse("reddit.com\":" in text && "caps" in text)
        val read = SharedState.fromServer(text, was, SharedState.of(phone.world))
        assertEquals(was.loosenLog, read.loosenLog)
        assertEquals(was.allowance, read.allowance)
        assertEquals(1, read.outside.size)
        assertEquals(was.outside, read.outside)
        val b = read.blocks.getValue("b")
        assertEquals("Renamed", b.name)
        assertEquals(was.blocks.getValue("b").copy(name = "Renamed", editedAtWall = b.editedAtWall), b)
    }

    /**
     * A round of a laptop still on 0.11 against the server's [text]: it reads the fields it knows, has no
     * use of a block it sees no limit on and no hold on one that isn't a LOCKDOWN block, and writes when
     * that isn't what it read. Null if it has nothing to write.
     */
    private fun olderRound(text: String): String? {
        val read = old(SharedState.json.parseToJsonElement(text)).jsonObject.let { JsonObject(it - setOf("moreUse", "holds")) }
        val blocks = read.getValue("blocks").jsonObject.mapValues { SharedState.json.decodeFromJsonElement(Block.serializer(), it.value) }
        fun only(name: String, keep: (Block) -> Boolean) =
            name to JsonObject(read.getValue(name).jsonObject.filterKeys { id -> blocks[id]?.let(keep) == true })
        val own = JsonObject(read + only("allowance") { it.hasOwnLimit } + only("lockdowns") { it.mode == BlockMode.LOCKDOWN })
        return own.toString().takeIf { own != read }
    }

    @Test
    fun anOlderDeviceAndANewerOneStopWritingToEachOther() {
        val hours = everyDay(22 * 60, 6 * 60)
        val phone = One(
            listOf(
                always("wind", setOf("com.wind")).copy(schedule = hours, windDownMs = 10 * min),
                checklistBlock("caps").copy(targetSites = setOf("reddit.com"), caps = listOf(TargetCap(5 * min, sites = setOf("reddit.com")))),
                limited(30, "held", setOf("com.held")),
            ),
            clockAt(22),
        )
        phone.world = phone.world.copy(deviceId = "phone")
        phone.open("com.wind")
        phone.pass(3 * min)
        phone.open("browser", "reddit.com")
        phone.pass(2 * min)
        phone.on(BlockEvent.StartLockdown("held", at(23)))

        var text = SharedState.toServer(SharedState())
        var base: SharedState? = null
        fun round(): Boolean {
            val remote = SharedState.fromServer(text, base, SharedState.of(phone.world))
            phone.on(BlockEvent.SharedStateMerged(base, remote))
            base = remote
            val merged = SharedState.of(phone.world)
            if (merged == SharedState.asSent(text)) return false
            text = SharedState.toServer(merged)
            base = merged
            return true
        }
        repeat(3) {
            round()
            olderRound(text)?.let { text = it }
        }
        assertFalse("the newer one has nothing to add", round())
        assertNull("nor has the older one anything to take out", olderRound(text))

        // And nothing is lost on the way: another newer device reads it all.
        val there = SharedState.asSent(text)
        assertEquals(3 * min, there.allowance.getValue("wind").getValue("phone").windMs)
        assertEquals(2 * min, there.allowance.getValue("caps").getValue("phone").targets["site:reddit.com"])
        assertEquals(hour - 5 * min, there.lockdowns.getValue("held").durationMs)
        assertEquals(SharedState.of(phone.world), there)
    }

    @Test
    fun aTargetOpenedForNoTimeDoesNotKeepTheDevicesWriting() {
        val (phone, laptop, server) = pair(social)
        phone.on(BlockEvent.ForegroundChanged("browser", "reddit.com"))
        phone.on(BlockEvent.ForegroundChanged("com.launcher"))
        assertEquals(emptyMap<String, Long>(), SharedState.of(phone.world).allowance.getValue("b").getValue("phone").targets)
        settle(server, phone, laptop)
        // Nor does a copy that has it as 0, or the same minutes on other targets: both devices take the same one.
        val use = server.state.allowance.getValue("b").getValue("phone")
        for ((one, other) in listOf(
            use to use.copy(targets = mapOf("site:x.com" to 0L)),
            use.copy(targets = mapOf("site:x.com" to min, "site:reddit.com" to 2 * min)) to use.copy(targets = mapOf("site:x.com" to 2 * min, "site:reddit.com" to min)),
        )) {
            val newer = SharedState.newerUse(at(23, 59))
            assertEquals(listOf(one, other).maxWith(newer), listOf(other, one).maxWith(newer))
        }
    }

    @Test
    fun useInBothPlacesKeepsEachDevicesNewer() {
        // An older device gave a block of caps daily minutes: it counts there, and the rest comes from the base.
        val caps = checklistBlock("b").copy(targetSites = setOf("reddit.com"), caps = listOf(TargetCap(5 * min, sites = setOf("reddit.com"))))
        val use = AllowanceUse(midnight, 2 * min, targets = mapOf("site:reddit.com" to 2 * min))
        val agreed = SharedState(blocks = mapOf("b" to caps), allowance = mapOf("b" to mapOf("phone" to use)))
        val doc = old(SharedState.json.parseToJsonElement(SharedState.toServer(agreed.copy(blocks = mapOf("b" to caps.copy(dailyAllowanceMs = 30 * min)))))).jsonObject
        val text = JsonObject(doc - setOf("moreUse", "holds") + ("allowance" to SharedState.json.parseToJsonElement("""{"b":{"laptop":{"dayStartWall":$midnight,"ms":60000}}}"""))).toString()
        val read = SharedState.fromServer(text, agreed, agreed)
        assertEquals(mapOf("phone" to use, "laptop" to AllowanceUse(midnight, min)), read.allowance.getValue("b"))
        assertTrue(read.moreUse.isEmpty())
    }

    @Test
    fun twoDevicesAlwaysSettleWhateverIsDone() {
        val from = System.getProperty("mixed.from")?.toInt() ?: 0
        for (seed in from until from + (System.getProperty("mixed")?.toInt() ?: 150)) mixed(seed)
    }

    /** Random edits, use and time on two devices that sync now and then: they end up the same, and quiet. */
    private fun mixed(seed: Int) {
        val random = Random(seed)
        val hours = listOf(null, everyDay(22 * 60, 6 * 60), everyDay(0, 11 * 60), workdays)
        fun block(id: String): Block {
            val sites = listOf("reddit.com", "x.com", "facebook.com").shuffled(random).take(1 + random.nextInt(3)).toSet()
            return limited(5L * (1 + random.nextInt(8)), id, setOf("com.$id"), sites).copy(
                caps = sites.filter { random.nextBoolean() }.map { TargetCap((2L + random.nextInt(10)) * min, sites = setOf(it)) },
                limitByDay = if (random.nextInt(3) == 0) mapOf(1 + random.nextInt(7) to 50 * min) else emptyMap(),
                stepDown = if (random.nextInt(3) == 0) StepDown(5 * min, 5 * min, BASE_WALL / DAY_MS - random.nextInt(20)) else null,
                carryHalf = random.nextBoolean(),
                windDownMs = if (random.nextInt(3) == 0) 10 * min else 0,
                blockedHours = hours[random.nextInt(hours.size)],
                lockHours = if (random.nextInt(4) == 0) hours[random.nextInt(hours.size)] else null,
                watchSinceWall = if (random.nextInt(6) == 0) 1 else 0,
                perDevice = random.nextInt(5) == 0,
                freeChannels = if (random.nextBoolean()) setOf("@calm") else emptySet(),
                finishVideoMs = if (random.nextBoolean()) 5 * min else 0,
                followFocus = random.nextInt(3) == 0,
            )
        }
        val habit = checklistBlock("h", "com.h").copy(
            blockedHours = hours[random.nextInt(hours.size)],
            lockHours = if (random.nextBoolean()) workdays else null,
            bank = random.nextBoolean(),
            followFocus = random.nextInt(3) == 0,
        )
        val (phone, laptop, server) = pair(block("a"), block("b"), habit, checklist = mapOf("h" to items("h", 3)))
        val devices = listOf(phone, laptop)
        repeat(40) {
            val d = devices[random.nextInt(2)]
            when (random.nextInt(15)) {
                11 -> {
                    val now = d.clock.nowWallMs()
                    val events = (0 until random.nextInt(3)).associate { n ->
                        val from = now + (random.nextInt(-60, 180)) * min
                        "focus:e$n" to OutsideHours(OutsideHours.FOCUS, from, from + random.nextInt(10, 120) * min)
                    }
                    d.on(BlockEvent.OutsideRead(OutsideHours.FOCUS, events))
                }
                12 -> {
                    val site = listOf("reddit.com", "x.com", "facebook.com").random(random)
                    d.on(BlockEvent.ForegroundChanged("browser", site, if (random.nextBoolean()) setOf("@calm") else emptySet()))
                    if (random.nextBoolean()) d.on(BlockEvent.VideoChanged(VideoNow("v${random.nextInt(4)}", d.clock.nowMonotonicMs() + random.nextInt(1, 8) * min)))
                    repeat(1 + random.nextInt(6)) { d.clock.advance(min); d.on(BlockEvent.Tick) }
                    d.on(BlockEvent.ForegroundChanged(null))
                }
                13 -> {
                    d.world.items("h").forEach { d.on(BlockEvent.ToggleChecklistItem(it.id, true)) }
                    d.on(if (random.nextBoolean()) BlockEvent.SaveCredit("h") else BlockEvent.Redeem("h"))
                }
                14 -> d.on(BlockEvent.OpenBank("h"))
                10 -> if (d.world.block("h")?.let { !BlockEdits.locked(it, d.clock.nowWallMs()) } == true) d.edit { w ->
                    val had = w.items("h")
                    val made = when (random.nextInt(3)) {
                        0 -> had.drop(1)
                        1 -> had + ChecklistItem("h-n${random.nextInt(100)}", "h", "more", order = had.size)
                        else -> had.map { it.copy(text = "t${random.nextInt(9)}") }
                    }
                    w.copy(checklist = w.checklist + ("h" to made.mapIndexed { i, item -> item.copy(order = i) }))
                }
                0, 1, 2 -> d.use(if (random.nextBoolean()) "com.a" else "browser", listOf("reddit.com", "x.com", "facebook.com").random(random), 1 + random.nextInt(6))
                3 -> advanceAll(random.nextInt(1, 20) * hour, phone, laptop)
                4 -> d.clock.advance(random.nextInt(90) * 1_000L)
                5 -> {
                    val id = listOf("a", "b").random(random)
                    val now = d.clock.nowWallMs()
                    if (d.world.block(id)?.let { !BlockEdits.locked(it, now) } == true) {
                        d.editBlock(id) { b ->
                            when (random.nextInt(5)) {
                                0 -> b.copy(enabled = !b.enabled, offUntilWall = if (b.enabled) BlockEdits.offUntil(now, 1 + random.nextInt(3), d.clock) else 0)
                                1 -> block(id).copy(editedAtWall = b.editedAtWall, checklistEditedAtWall = b.checklistEditedAtWall, lock = b.lock)
                                2 -> b.copy(lock = BlockLock(now + random.nextInt(1, 30) * hour, now))
                                3 -> b.copy(caps = b.caps.drop(1))
                                else -> b.copy(watchSinceWall = if (b.watchSinceWall == 0L) now else 0)
                            }
                        }
                    }
                }
                6 -> d.on(BlockEvent.StartLockdown(listOf("a", "b").random(random), d.clock.nowWallMs() + random.nextInt(1, 20) * hour))
                7 -> d.edit { w -> BlockEdits.postponed(w, w.copy(blocks = w.blocks.map { if (BlockEdits.locked(it, d.clock.nowWallMs())) it else it.copy(dailyAllowanceMs = it.dailyAllowanceMs + 5 * min) }), d.clock) }
                else -> d.sync(server)
            }
        }
        // Clocks a little apart, as real ones are, then both awake and in touch.
        val ahead = maxOf(phone.clock.nowWallMs(), laptop.clock.nowWallMs())
        devices.forEach { it.clock.advance(ahead - it.clock.nowWallMs()); it.on(BlockEvent.Tick) }
        repeat(8) { devices.forEach { it.sync(server) } }
        val quiet = devices.none { it.sync(server) }
        assertTrue("seed $seed goes on pushing: ${if (quiet) "" else fight(server, devices)}", quiet)
        assertEquals("seed $seed", SharedState.of(phone.world).copy(zones = emptyMap()), SharedState.of(laptop.world).copy(zones = emptyMap()))
        assertEquals("seed $seed", server.state, SharedState.of(phone.world))
        for (id in listOf("a", "b")) {
            val (p, l) = devices.map { engine.limitTodayMs(it.world, it.block(id), it.clock) }
            assertEquals("seed $seed, $id's limit today", p, l)
            if (!phone.block(id).perDevice) {
                assertEquals("seed $seed, $id's use", engine.allowanceUsedMs(phone.world, phone.block(id), phone.clock), engine.allowanceUsedMs(laptop.world, laptop.block(id), laptop.clock))
            }
        }
    }
}
