package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.BlockLock
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.EarnedCredit
import com.xern.xrnrule.domain.Reward
import com.xern.xrnrule.domain.UnlockSession
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.HabitProgress
import com.xern.xrnrule.domain.Settings
import com.xern.xrnrule.domain.SharedState
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

class PersistTest {

    private object TestClock : Clock {
        override fun nowMonotonicMs() = 1_000_000L
        override fun nowWallMs() = 1_800_000_000_000L
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private val locked = Block(
        id = "b1",
        name = "Hardcore",
        targetSites = setOf("reddit.com"),
        trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
        mode = BlockMode.SCHEDULE,
        enforcementTier = EnforcementTier.HARDCORE,
        lock = BlockLock(untilWall = TestClock.nowWallMs() + 86_400_000L, setAtWall = TestClock.nowWallMs()),
    )

    /** A laptop that synced [locked]: its world, the base it agreed on with the server, and the server's copy. */
    private fun synced(): Triple<File, File, SharedState> {
        val dir = Files.createTempDirectory("xrnrule-persist").toFile()
        val world = World(blocks = listOf(locked), deviceId = "laptop-1")
        val server = SharedState.of(world)
        val worldFile = File(dir, "world.json")
        FilePersist(worldFile, TestClock).apply { save(world) }
        val base = File(dir, SharedSyncClient.BASE_FILE).apply { writeText("""{"etag": "\"7\"", "state": ${json.encodeToString(SharedState.serializer(), server)}}""") }
        return Triple(worldFile, base, server)
    }

    /** The daemon starting on [worldFile] beside [base], with no network: the world as it is before anything is reported. */
    private fun started(worldFile: File, base: File): World {
        val dir = worldFile.parentFile
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val persist = FilePersist(worldFile, TestClock, base)
        val store = Store(BlockEngine(), persist, TestClock, scope)
        val shared = SharedSyncClient(Config("", "", "", 0, dir), store, FileTelemetry(File(dir, "telemetry.log")), scope)
        runBlocking { store.coldStart(locks = { shared.holdLocks(persist.lostWorld) }) {} }
        return store.world.value
    }

    @Test
    fun aWorldDeletedWhileStoppedComesBackFromTheBase() {
        // The daemon stopped and world.json deleted: the base went with it, and the laptop ran
        // with no blocks at all until the server answered (offline, for as long as it was).
        val (worldFile, base, server) = synced()
        assertTrue(worldFile.delete())
        val world = started(worldFile, base)
        assertEquals(locked, world.block("b1")!!.copy(state = locked.state))
        assertTrue("the base stays beside the world that took it in", base.exists())
        // The first round merges against it as ever: nothing reads as deleted, here or there.
        val merged = SharedState.merge(server, SharedState.of(world), server, TestClock.nowWallMs())
        assertEquals(setOf("b1"), merged.blocks.keys)
        worldFile.parentFile.deleteRecursively()
    }

    @Test
    fun aWorldThatCantBeReadComesBackFromTheBaseToo() {
        val (worldFile, base, _) = synced()
        worldFile.writeText("{ not json")
        val world = started(worldFile, base)
        assertEquals(listOf("b1"), world.blocks.map { it.id })
        assertEquals(locked.lock, world.block("b1")!!.lock)
        assertTrue(worldFile.parentFile.listFiles()!!.any { it.name.startsWith("world.unreadable-") })
        worldFile.parentFile.deleteRecursively()
    }

    @Test
    fun bothFilesGoneIsAFreshStart() {
        val (worldFile, base, _) = synced()
        assertTrue(worldFile.delete() && base.delete())
        val persist = FilePersist(worldFile, TestClock, base)
        assertEquals(emptyList<Block>(), persist.loadWorld().blocks)
        assertFalse(persist.lostWorld)
        worldFile.parentFile.deleteRecursively()
    }

    @Test
    fun aWorldReadBackKeepsTheBase() {
        val (worldFile, base, _) = synced()
        val world = FilePersist(worldFile, TestClock, base).loadWorld()
        assertEquals(listOf("b1"), world.blocks.map { it.id })
        assertTrue(base.exists())
    }

    @Test
    fun aWorldEditedWhileStoppedDoesNotGetPastALock() {
        val (worldFile, base, _) = synced()
        // The daemon stopped, the lock and the site taken out of world.json by hand, the daemon started with no network.
        val edited = FilePersist(worldFile, TestClock).loadWorld().let { w ->
            w.copy(blocks = w.blocks.map { it.copy(lock = BlockLock(0, it.lock!!.setAtWall), targetSites = emptySet(), editedAtWall = TestClock.nowWallMs()) })
        }
        FilePersist(worldFile, TestClock).save(edited)
        val dir = worldFile.parentFile
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val store = Store(BlockEngine(), FilePersist(worldFile, TestClock, base), TestClock, scope)
        val shared = SharedSyncClient(Config("", "", "", 0, dir), store, FileTelemetry(File(dir, "telemetry.log")), scope)
        runBlocking { store.coldStart(locks = shared::holdLocks) {} }
        val b1 = store.world.value.block("b1")!!
        assertEquals(locked.lock, b1.lock)
        assertEquals(setOf("reddit.com"), b1.targetSites)
        dir.deleteRecursively()
    }

    @Test
    fun settingsMadeEasierWhileStoppedAreAsInTheBaseAgain() {
        // The page waits 60 s before buying minutes gets easier or other browsers are let in;
        // written into world.json while the daemon was stopped, that went through without one.
        val (worldFile, base, _) = synced()
        val agreed = Settings()
        val handWritten = agreed.copy(overridePhrase = "ok", overridesPerDay = 9, overrideGrantMs = 60 * 60_000L, blockOtherBrowsers = false, overrideWaitMs = 90_000)
        FilePersist(worldFile, TestClock).let { it.save(it.loadWorld().copy(settings = handWritten)) }
        val settings = started(worldFile, base).settings
        assertEquals(agreed.overridePhrase, settings.overridePhrase)
        assertEquals(agreed.overridesPerDay, settings.overridesPerDay)
        assertEquals(agreed.overrideGrantMs, settings.overrideGrantMs)
        assertTrue(settings.blockOtherBrowsers)
        assertEquals("stricter stands", 90_000L, settings.overrideWaitMs)
        worldFile.parentFile.deleteRecursively()
    }

    @Test
    fun i57_aWaitTakenOutOfTheFileWhileStoppedGoesOnWaiting() {
        // A loosening from the phone waiting here (I57), the daemon stopped, and world.json written
        // as if the minute were over, or deleted: the base beside it knows the wait.
        val (worldFile, base, server) = synced()
        val strict = Settings(overridesPerDay = 0)
        val loose = Settings(overridesPerDay = 9, blockOtherBrowsers = false)
        fun start(sinceMs: Long): Settings {
            val at = TestClock.nowMonotonicMs() - sinceMs
            base.writeText(
                """{"etag": "\"8\"", "state": ${json.encodeToString(SharedState.serializer(), server.copy(settings = loose))},""" +
                    """"seen": [${listOf(strict, loose).joinToString { """{"settings": ${json.encodeToString(Settings.serializer(), it)}, "atMonotonic": $at}""" }}]}""",
            )
            return started(worldFile, base).settings
        }
        FilePersist(worldFile, TestClock).let { it.save(it.loadWorld().copy(settings = loose)) }
        assertEquals(strict, start(sinceMs = 30_000))
        worldFile.delete()
        assertEquals(strict, start(sinceMs = 30_000))
        // And it isn't lost either: the minute over, it holds, and is what the laptop shares.
        assertEquals(loose, start(sinceMs = 60_000))
        worldFile.parentFile.deleteRecursively()
    }

    @Test
    fun numbersBelowZeroInTheFileAreReadAsWhatTheyMean() {
        val dir = Files.createTempDirectory("xrnrule-persist").toFile()
        try {
            // Saved by an older build, or edited by hand: what no form makes, as the sync's merge reads it (BlockEdits.sane).
            val odd = Block(
                id = "b2", name = "Limit", targetSites = setOf("youtube.com"), mode = BlockMode.ALLOWANCE,
                trigger = Trigger(TriggerType.TIMER, -5, TriggerUnit.MS), reward = Reward(unlockDurationMs = -60_000),
                dailyAllowanceMs = -1, opensPerDay = -3, lockdownMs = -10,
            )
            val world = World(
                blocks = listOf(odd), deviceId = "laptop-1",
                credits = mapOf("b2" to EarnedCredit("b2", 0, 0, TestClock.nowWallMs() + 60_000, amountMs = -60_000)),
                sessions = mapOf("b2" to UnlockSession("b2", 0, TestClock.nowWallMs(), durationMs = -60_000)),
            )
            val file = File(dir, "world.json")
            FilePersist(file, TestClock).save(world)
            val loaded = FilePersist(file, TestClock).loadWorld()
            val b = loaded.block("b2")!!
            assertEquals(listOf(0L, 0L, 0L, 0L), listOf(b.trigger.requiredAmount, b.reward.unlockDurationMs, b.dailyAllowanceMs, b.lockdownMs))
            assertEquals(0, b.opensPerDay)
            assertEquals(0L, loaded.credits.getValue("b2").amountMs)
            assertEquals(0L, loaded.sessions.getValue("b2").durationMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aDataFileThatCantBeReplacedKeepsTheOldOneAndSaysSo() {
        val dir = Files.createTempDirectory("xrnrule-write").toFile()
        val file = File(dir, "clock.json")
        writeAtomically(file, "old")
        writeAtomically(file, "new")
        assertEquals("new", file.readText())
        // The folder can't take the copy: the old file stays whole, nothing is left beside it, and the caller hears of it.
        dir.setWritable(false)
        try {
            val failed = runCatching { writeAtomically(file, "newer") }.exceptionOrNull()
            assertTrue("$failed", failed is WriteFailed)
            assertEquals("new", file.readText())
            assertEquals(listOf("clock.json"), dir.list()!!.toList())
        } finally {
            dir.setWritable(true)
            dir.deleteRecursively()
        }
    }

    /** A clock the test moves. */
    private class Hands(var mono: Long = 5_000_000) : Clock {
        override fun nowMonotonicMs() = mono
        override fun nowWallMs() = 1_800_000_000_000L + mono
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    @Test
    fun whatIsHeldBackOutlastsAFlushThatCantWriteIt() {
        // The daemon flushes as the screen locks, on its one loop: the failure ended that loop, and
        // with it every tick, while the local server went on telling the extension that all was well.
        val dir = Files.createTempDirectory("xrnrule-flush").toFile()
        try {
            val clock = Hands()
            val file = File(dir, "world.json")
            val persist = FilePersist(file, clock)
            fun used(ms: Long) = World(deviceId = "laptop-1", progress = mapOf("b" to HabitProgress("b", windowStart = 0, lastUpdated = ms, limitUsedMs = ms)))
            persist.save(used(1))
            val ticked = used(1_001)
            clock.mono += 1_000
            persist.save(ticked) // only bookkeeping: held back
            dir.setWritable(false)
            persist.flush()
            dir.setWritable(true)
            assertEquals(used(1).progress, FilePersist(file, clock).loadWorld().progress)
            persist.flush()
            assertEquals(ticked.progress, FilePersist(file, clock).loadWorld().progress)
        } finally {
            dir.setWritable(true)
            dir.deleteRecursively()
        }
    }

    @Test
    fun nothingIsWrittenWhileNothingCountedIsInUse() {
        // Only the marks time is counted from moved, and which app was in front, and world.json was
        // written again and synced to the disk every 30 s, for as long as the laptop was on.
        val dir = Files.createTempDirectory("xrnrule-idle").toFile()
        try {
            val clock = Hands()
            val limit = Block(
                "b", "B", targetSites = setOf("youtube.com"), trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
                mode = BlockMode.ALLOWANCE, dailyAllowanceMs = 60 * 60_000,
            )
            val file = File(dir, "world.json")
            val persist = FilePersist(file, clock)
            persist.save(World(blocks = listOf(limit), deviceId = "laptop-1", deviceKind = DeviceKind.LAPTOP))
            val store = Store(BlockEngine(), persist, clock, CoroutineScope(Dispatchers.Unconfined))
            fun see(event: BlockEvent) = runBlocking { store.dispatchAndGet(event) }

            /** Ten minutes of ticks, from one of [fronts] to the next every seven seconds: how often the file was written. */
            fun writes(vararg fronts: Pair<String, String?>): Int {
                var writes = 0
                repeat(600) {
                    clock.mono += 1_000
                    see(BlockEvent.Tick)
                    if (it % 7 == 0) fronts[it / 7 % fronts.size].let { (app, site) -> see(BlockEvent.ForegroundChanged(app, site)) }
                    if (file.delete()) writes++
                }
                return writes
            }
            see(BlockEvent.BootOrColdStart)
            repeat(2) { see(BlockEvent.ForegroundChanged("code")) }
            file.delete()
            assertEquals(0, writes("code" to null, "zen" to "news.example", "foot" to null))
            persist.flush() // the daemon stops
            assertFalse(file.exists())
            assertTrue("use is, as before", writes("zen" to "youtube.com") in 19..22)
            clock.mono += 1_000
            see(BlockEvent.Tick)
            persist.flush() // the daemon stops: the last second is in it too
            val used = FilePersist(file, clock).loadWorld().progress.getValue("b").limitUsed(limit)
            assertTrue("$used", used in 590_000..601_000)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aLimitRunsOutWithADataFolderThatCantBeWritten() {
        // A full disk, or `chmod a-w` on the folder: every event failed at its save, so the world
        // stood still, and a site's limit kept what it had left for as long as the folder stayed so.
        val dir = Files.createTempDirectory("xrnrule-full").toFile()
        try {
            val clock = Hands()
            val limit = Block(
                "b", "B", targetSites = setOf("youtube.com"), trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
                mode = BlockMode.ALLOWANCE, dailyAllowanceMs = 10 * 60_000,
            )
            val lockdown = Block(
                "l", "L", targetSites = setOf("example.com"), trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
                mode = BlockMode.LOCKDOWN, lockdownMs = 60_000,
            )
            val persist = FilePersist(File(dir, "world.json"), clock)
            persist.save(World(blocks = listOf(limit, lockdown), deviceId = "laptop-1", deviceKind = DeviceKind.LAPTOP))
            val store = Store(BlockEngine(), persist, clock, CoroutineScope(Dispatchers.Unconfined))
            runBlocking { store.dispatchAndGet(BlockEvent.BootOrColdStart) }
            dir.setWritable(false)
            fun see(event: BlockEvent) = runCatching { runBlocking { store.dispatchAndGet(event) } }
            see(BlockEvent.ForegroundChanged("zen", "youtube.com"))
            repeat(11 * 60) {
                clock.mono += 1_000
                see(BlockEvent.Tick)
            }
            assertTrue("used up", store.world.value.appliedShield.siteBlocked("youtube.com"))
            // What somebody asks for is refused, not done and forgotten at the next start.
            assertTrue(see(BlockEvent.StartLockdown("l")).exceptionOrNull() is WriteFailed)
            // Room again: the next tick saves it all.
            dir.setWritable(true)
            clock.mono += 1_000
            see(BlockEvent.Tick)
            assertTrue(FilePersist(File(dir, "world.json"), clock).loadWorld().appliedShield.siteBlocked("youtube.com"))
        } finally {
            dir.setWritable(true)
            dir.deleteRecursively()
        }
    }
}
