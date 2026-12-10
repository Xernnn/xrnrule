package com.xern.xrnrule.domain

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * I57: a loosening of the buy-minutes settings or of "Block other browsers" that comes from
 * elsewhere waits a minute on the device it reaches, whoever made it. It used to hold there at
 * once, so one written into the server's copy by hand skipped the wait both forms ask for.
 */
class SettingsWaitTest {

    private val minute = 60_000L
    private val json = SharedState.json

    private val strict = Settings(overridePhrase = "I choose to keep scrolling", overrideWaitMs = 45_000, overrideGrantMs = 10 * minute, overridesPerDay = 2, blockOtherBrowsers = true)
    private val loose = strict.copy(overridePhrase = "ok", overrideWaitMs = 0, overrideGrantMs = 60 * minute, overridesPerDay = 9, blockOtherBrowsers = false)

    private val server = FakeServer()
    private val phone = Device("phone", World(settings = strict, deviceKind = DeviceKind.PHONE), FakeClock(mono = 9_000_000))
    private val laptop = Device("laptop", World(settings = strict, deviceKind = DeviceKind.LAPTOP), FakeClock(mono = 2_000_000))

    init {
        phone.sync(server)
        laptop.sync(server)
    }

    /** An edit as both stores make one: on this device, its own wait sat through. */
    private fun Device.edit(change: (Settings) -> Settings) {
        world = BlockEdits.stamped(world, world.copy(settings = change(world.settings)), clock.nowWallMs())
    }

    private fun Device.pass(ms: Long) {
        clock.advance(ms)
        on(BlockEvent.Tick)
    }

    private fun byHand(change: (Settings) -> Settings) = server.write(server.state.copy(settings = change(server.state.settings)))

    /** The process gone and back: the world as its file has it, then a cold start. */
    private fun Device.restart() {
        world = json.decodeFromString(World.serializer(), json.encodeToString(World.serializer(), world))
        on(BlockEvent.BootOrColdStart)
    }

    @Test
    fun i57_aLooseningWaitsAMinuteOnTheOtherDeviceWhoeverMadeIt() {
        for ((maker, other) in listOf(phone to laptop, laptop to phone)) {
            maker.edit { loose }
            assertEquals("the device that made it waited already", loose, maker.world.settings)
            maker.sync(server)
            assertEquals("no second wait there", loose, maker.world.settings)

            other.sync(server)
            assertEquals(strict, other.world.settings)
            other.pass(59_000)
            assertEquals(strict, other.world.settings)
            other.pass(1_000)
            assertEquals(loose, other.world.settings)

            maker.edit { strict }
            maker.sync(server)
            other.sync(server)
            assertEquals("tighter holds at once", strict, other.world.settings)
        }
        // Into the server's copy by hand: no device made it, so it waits on both.
        byHand { loose }
        for (d in listOf(phone, laptop)) {
            d.sync(server)
            assertEquals(strict, d.world.settings)
            d.pass(minute)
            assertEquals(loose, d.world.settings)
        }
    }

    @Test
    fun i57_eachSettingWaitsAndTheRestGoesThroughAtOnce() {
        val changes = listOf<(Settings) -> Settings>(
            { it.copy(overridePhrase = "ok") }, { it.copy(overrideWaitMs = 1_000) }, { it.copy(overrideGrantMs = 11 * minute) },
            { it.copy(overridesPerDay = 3) }, { it.copy(blockOtherBrowsers = false) },
        )
        for (change in changes) {
            byHand { change(strict).copy(showClock = false) }
            laptop.sync(server)
            assertEquals("the corner clock loosens nothing", strict.copy(showClock = false), laptop.world.settings)
            byHand { strict }
            laptop.sync(server)
            laptop.pass(2 * minute)
            assertEquals(strict, laptop.world.settings)
        }
    }

    @Test
    fun i57_aTighteningCancelsTheLooseningWaiting() {
        byHand { it.copy(overrideGrantMs = 60 * minute, overridesPerDay = 9) }
        laptop.sync(server)
        assertEquals(strict, laptop.world.settings)
        laptop.pass(30_000)
        // One put back, and below where it was; the other goes on waiting from when it was first seen.
        phone.sync(server)
        phone.edit { it.copy(overrideGrantMs = 5 * minute) }
        phone.sync(server)
        laptop.sync(server)
        assertEquals(strict.copy(overrideGrantMs = 5 * minute), laptop.world.settings)
        laptop.pass(30_000)
        assertEquals(strict.copy(overrideGrantMs = 5 * minute, overridesPerDay = 9), laptop.world.settings)
        laptop.pass(10 * minute)
        assertEquals(5 * minute, laptop.world.settings.overrideGrantMs)
    }

    @Test
    fun i57_aSecondLooseningNeitherHoldsUpTheFirstNorGoesOnItsWait() {
        byHand { it.copy(overridesPerDay = 3) }
        laptop.sync(server)
        laptop.pass(40_000)
        byHand { it.copy(overridesPerDay = 9, blockOtherBrowsers = false) }
        laptop.sync(server)
        assertEquals(strict, laptop.world.settings)
        laptop.pass(20_000)
        assertEquals("the first, a minute after it came", strict.copy(overridesPerDay = 3), laptop.world.settings)
        laptop.pass(39_000)
        assertEquals(strict.copy(overridesPerDay = 3), laptop.world.settings)
        laptop.pass(1_000)
        assertEquals("the second, a minute after that came", strict.copy(overridesPerDay = 9, blockOtherBrowsers = false), laptop.world.settings)
    }

    @Test
    fun i57_lessLooseThanTheOneWaitingKeepsItsWait() {
        byHand { it.copy(overrideGrantMs = 60 * minute) }
        laptop.sync(server)
        laptop.pass(40_000)
        byHand { it.copy(overrideGrantMs = 20 * minute) }
        laptop.sync(server)
        assertEquals(10 * minute, laptop.world.settings.overrideGrantMs)
        laptop.pass(20_000)
        assertEquals("20 minutes or more were allowed for the whole minute", 20 * minute, laptop.world.settings.overrideGrantMs)
        laptop.pass(minute)
        assertEquals(20 * minute, laptop.world.settings.overrideGrantMs)
    }

    @Test
    fun i57_loosenedTightenedAndLoosenedAgainWaitsInFull() {
        byHand { loose }
        laptop.sync(server)
        laptop.pass(50_000)
        byHand { strict }
        laptop.sync(server)
        laptop.pass(5_000)
        byHand { loose }
        laptop.sync(server)
        laptop.pass(59_000)
        assertEquals(strict, laptop.world.settings)
        laptop.pass(1_000)
        assertEquals(loose, laptop.world.settings)
    }

    @Test
    fun i57_seenAgainAtEachSyncItNeitherStartsOverNorComesUndone() {
        phone.edit { loose }
        phone.sync(server)
        repeat(59) {
            assertFalse("the laptop has nothing to send back", laptop.sync(server))
            assertFalse(phone.sync(server))
            assertEquals("the phone's change stands", loose, phone.world.settings)
            assertEquals(strict, laptop.world.settings)
            laptop.pass(1_000)
        }
        // A change of the laptop's own meanwhile goes out with the loosening in it, not against it.
        laptop.world = laptop.world.copy(lastPauseEpochDay = 1)
        assertTrue(laptop.sync(server))
        phone.sync(server)
        assertEquals(loose, phone.world.settings)
        assertEquals(loose, server.state.settings)
        laptop.pass(1_000)
        assertEquals(loose, laptop.world.settings)
        assertFalse("and they agree", laptop.sync(server) || phone.sync(server))
    }

    @Test
    fun i57_anEditHereMeanwhileKeepsTheOtherSettingsWaiting() {
        phone.edit { it.copy(overridesPerDay = 9, overrideGrantMs = 60 * minute) }
        phone.sync(server)
        laptop.sync(server)
        laptop.pass(30_000)
        // Loosened on the laptop after its own minute: that one holds there at once, in place of the one waiting.
        laptop.edit { it.copy(overrideGrantMs = 20 * minute) }
        assertEquals(strict.copy(overrideGrantMs = 20 * minute), laptop.world.settings)
        laptop.sync(server)
        assertEquals(strict.copy(overrideGrantMs = 20 * minute), laptop.world.settings)
        assertEquals(strict.copy(overrideGrantMs = 20 * minute, overridesPerDay = 9), server.state.settings)
        laptop.pass(30_000)
        assertEquals(strict.copy(overrideGrantMs = 20 * minute, overridesPerDay = 9), laptop.world.settings)
        phone.sync(server)
        assertEquals(laptop.world.settings, phone.world.settings)
    }

    @Test
    fun i57_noRestartAndNoClockSetByHandShortensIt() {
        for (d in listOf(phone, laptop)) {
            byHand { loose }
            d.sync(server)
            d.pass(20_000)
            d.clock.advanceWallOnly(DAY_MS) // a day ahead, then killed and started
            d.restart()
            assertEquals(strict, d.world.settings)
            d.sync(server)
            assertEquals(strict, d.world.settings)
            d.clock.advanceWallOnly(-3 * DAY_MS) // and back
            d.restart()
            d.pass(39_000)
            assertEquals(strict, d.world.settings)
            d.pass(1_000)
            assertEquals("nor do they make it longer", loose, d.world.settings)
            byHand { strict }
            d.sync(server)
        }
    }

    @Test
    fun i57_aRebootCountsOnlyTheTimeSinceIt() {
        // Into the new boot by less than into the last one, then by more: its uptime is all that surely passed.
        byHand { loose }
        laptop.sync(server)
        laptop.clock.setMono(15_000)
        laptop.clock.advanceWallOnly(30 * DAY_MS)
        laptop.restart()
        assertEquals(strict, laptop.world.settings)
        laptop.pass(44_000)
        assertEquals(strict, laptop.world.settings)
        laptop.pass(1_000)
        assertEquals("a minute into the boot", loose, laptop.world.settings)

        byHand { strict }
        laptop.sync(server)
        byHand { loose }
        laptop.sync(server)
        laptop.clock.advanceMonoOnly(30_000) // a boot that has run half a minute longer than the last had
        laptop.restart()
        assertEquals(strict, laptop.world.settings)
        laptop.pass(30_000)
        assertEquals(loose, laptop.world.settings)
    }

    @Test
    fun i57_aFirstSyncOrAReinstallWaitsToo() {
        // Everything is new to it: what is stricter than the settings it starts with holds at once,
        // what is looser in a minute. Taken at once, a world file deleted would have skipped the wait.
        byHand { it.copy(overridesPerDay = 9, overrideWaitMs = 90_000) }
        val again = Device("laptop-2", World(deviceKind = DeviceKind.LAPTOP), FakeClock(mono = 500))
        assertFalse("nothing of its own to send", again.sync(server))
        assertEquals(Defaults.OVERRIDES_PER_DAY, again.world.settings.overridesPerDay)
        assertEquals(90_000L, again.world.settings.overrideWaitMs)
        again.pass(minute)
        assertEquals(server.state.settings, again.world.settings)

        // I45: the server back at an older version, so the round has no base.
        server.wentBack(server.state.copy(settings = loose), atVersion = 1)
        phone.sync(server)
        assertEquals(strict, phone.world.settings)
    }

    @Test
    fun i57_aDeviceOnAnOlderXrnruleLeavesTheWaitAlone() {
        phone.edit { it.copy(blockOtherBrowsers = false) }
        phone.sync(server)
        laptop.sync(server)
        // It writes the settings back without the field it doesn't know: no change of it (§2.4).
        val sent = json.encodeToJsonElement(SharedState.serializer(), server.state.copy(lastPauseEpochDay = 3)).jsonObject
        val older = JsonObject(sent + ("settings" to JsonObject(sent.getValue("settings").jsonObject - "blockOtherBrowsers")))
        val base = laptop.base
        server.write(SharedState.fromServer(older.toString(), base, SharedState.of(laptop.world)))
        laptop.pass(30_000)
        laptop.sync(server)
        assertTrue(laptop.world.settings.blockOtherBrowsers)
        laptop.pass(30_000)
        assertFalse(laptop.world.settings.blockOtherBrowsers)
        assertFalse(server.state.settings.blockOtherBrowsers)
    }

    @Test
    fun i57_minutesAreBoughtByTheSettingsThatHoldHere() {
        val block = modeBlock("a1", BlockMode.SCHEDULE)
        laptop.world = buildWorld(listOf(block), clock = laptop.clock, settings = strict).copy(deviceId = "laptop", deviceKind = DeviceKind.LAPTOP)
        laptop.sync(server)
        byHand { loose }
        laptop.sync(server)
        laptop.on(BlockEvent.BeginOverride(setOf("a1")))
        val early = laptop.on(BlockEvent.ClaimOverride("ok"))
        assertEquals(listOf(Effect.OverrideRejected(OverrideRejection.TOO_EARLY)), early.effects)
        laptop.pass(45_000)
        assertTrue(laptop.on(BlockEvent.ClaimOverride("ok")).effects.contains(Effect.OverrideRejected(OverrideRejection.WRONG_PHRASE)))
        laptop.on(BlockEvent.ClaimOverride(strict.overridePhrase))
        assertEquals(10 * minute, laptop.world.overrides.getValue("a1").durationMs)
    }
}
