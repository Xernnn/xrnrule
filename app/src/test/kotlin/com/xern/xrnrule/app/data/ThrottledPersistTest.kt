package com.xern.xrnrule.app.data

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.BlockState
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.HabitProgress
import com.xern.xrnrule.domain.PersistPort
import com.xern.xrnrule.domain.RunUse
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.UnlockSession
import com.xern.xrnrule.domain.VideoNow
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.startOfLocalDayMs
import com.xern.xrnrule.domain.worthSaving
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

/** What [ThrottledPersist] holds back: what moves every tick, and nothing else. */
class ThrottledPersistTest {

    private class Ticking : Clock {
        var mono = 0L
        override fun nowMonotonicMs() = mono
        override fun nowWallMs() = 1_800_000_000_000L + mono
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private class Counting(private val first: World) : PersistPort {
        val saved = mutableListOf<World>()
        override fun loadWorld() = first
        override fun save(world: World) {
            saved += world
        }
    }

    private val row = Block(
        id = "videos",
        name = "Videos",
        targetPackages = setOf("com.example.videos"),
        trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
        mode = BlockMode.ALLOWANCE,
        sessionMs = 15 * 60_000L,
        sessionBreakMs = 15 * 60_000L,
    )

    @Test
    fun aRowMovingOnIsNotWrittenEverySecond() {
        // The row's ms and last use moved every tick, and each one rewrote world.json with an fsync.
        val clock = Ticking()
        val start = World(blocks = listOf(row), runs = mapOf("videos" to RunUse(ms = 0, lastActiveWall = clock.nowWallMs())))
        val inner = Counting(start)
        val persist = ThrottledPersist(inner, clock)
        persist.loadWorld()
        for (second in 1..29) {
            clock.mono = second * 1_000L
            persist.save(start.copy(runs = mapOf("videos" to RunUse(ms = second * 1_000L, lastActiveWall = clock.nowWallMs()))))
        }
        assertEquals("nothing written for 30 s", 0, inner.saved.size)

        clock.mono = 30_000
        val last = start.copy(runs = mapOf("videos" to RunUse(ms = 30_000, lastActiveWall = clock.nowWallMs())))
        persist.save(last)
        assertEquals("then the held-back use goes", listOf(last), inner.saved)
    }

    @Test
    fun aBreakStartingIsWrittenAtOnce() {
        val clock = Ticking()
        val start = World(blocks = listOf(row), runs = mapOf("videos" to RunUse(ms = 14 * 60_000L, lastActiveWall = clock.nowWallMs())))
        val inner = Counting(start)
        val persist = ThrottledPersist(inner, clock)
        persist.loadWorld()
        clock.mono = 1_000
        val resting = start.copy(runs = mapOf("videos" to RunUse(15 * 60_000L, clock.nowWallMs(), breakUntilWall = clock.nowWallMs() + 15 * 60_000L)))
        persist.save(resting)
        assertEquals(listOf(resting), inner.saved)
    }

    /** Ten minutes of ticks on [world] through the engine, going from one of [apps] to the next every seven seconds; what was written. */
    private fun writesInTenMinutes(world: World, clock: Ticking, vararg apps: String): List<World> {
        val inner = Counting(world)
        val persist = ThrottledPersist(inner, clock)
        val engine = BlockEngine()
        var now = engine.reduce(persist.loadWorld(), BlockEvent.BootOrColdStart, clock).world
        repeat(2) { now = engine.reduce(now, BlockEvent.ForegroundChanged(apps[0]), clock).world } // there, and then in use
        persist.save(now)
        inner.saved.clear()
        repeat(600) {
            clock.mono += 1_000
            now = engine.reduce(now, BlockEvent.Tick, clock).world
            if (it % 7 == 0) now = engine.reduce(now, BlockEvent.ForegroundChanged(apps[it / 7 % apps.size]), clock).world
            persist.save(now)
        }
        persist.flush() // the screen goes off
        return inner.saved
    }

    @Test
    fun nothingIsWrittenWhileNothingCountedIsInUse() {
        // Only the marks time is counted from moved, and which app was in front, and world.json was
        // written over with them every 30 s, synced to the phone's storage, for as long as the screen was on.
        val clock = Ticking()
        val phone = World(blocks = listOf(row), deviceKind = DeviceKind.PHONE)
        assertEquals(0, writesInTenMinutes(phone, clock, "com.example.reader", "com.example.chess", "com.example.home").size)
        val counted = writesInTenMinutes(phone, clock, "com.example.videos")
        assertEquals("use is, as before", 20, counted.size)
        assertEquals(600_000L, counted.last().runs.getValue("videos").ms)
    }

    @Test
    fun aHeldBackUseIsWrittenAfterAQuietSpell() {
        val clock = Ticking()
        val start = World(blocks = listOf(row), progress = mapOf("videos" to HabitProgress("videos", windowStart = 0, lastUpdated = 0)))
        fun at(used: Long) = start.copy(progress = mapOf("videos" to HabitProgress("videos", windowStart = 0, lastUpdated = clock.mono, limitUsedMs = used)))
        val inner = Counting(start)
        val persist = ThrottledPersist(inner, clock)
        persist.loadWorld()
        clock.mono = 40_000
        persist.save(at(0))
        clock.mono = 50_000
        persist.save(at(5_000))
        clock.mono = 69_000
        persist.save(at(24_000))
        assertEquals(0, inner.saved.size)
        clock.mono = 70_000
        persist.save(at(25_000))
        assertEquals("within 30 s all the same", listOf(at(25_000)), inner.saved)
    }

    @Test
    fun i08_aStartMissesNothingOfWhatIsNotSaved() {
        val clock = Ticking().apply { mono = 5 * 3_600_000L }
        val session = UnlockSession("videos", startedAtMonotonic = 1, startedAtWall = clock.nowWallMs() - 60_000, durationMs = 15 * 60_000, selfPaced = true, markMonotonic = 123_456)
        val saved = World(
            blocks = listOf(row.copy(mode = BlockMode.HABIT, state = BlockState.UNLOCKED, targetSites = setOf("videos.example"))), sessions = mapOf("videos" to session),
            progress = mapOf("videos" to HabitProgress("videos", windowStart = clock.startOfLocalDayMs(), lastUpdated = 123_456, accumulatedMs = 7)),
            foregroundChannels = setOf("a"), video = VideoNow("v", 999_999), backgroundSites = setOf("radio.example"), callPkg = "com.example.videos",
        )
        val engine = BlockEngine()
        fun started(from: World) = engine.reduce(engine.reduce(from, BlockEvent.BootOrColdStart, clock).world, BlockEvent.ForegroundChanged("com.example.reader"), clock).world
        for (inFront in listOf(null, "com.example.videos", "com.example.chess")) {
            for (site in listOf(null, "videos.example", "news.example")) {
                val world = saved.copy(foregroundPkg = inFront, foregroundSite = site)
                assertEquals("$inFront $site", started(world), started(world.worthSaving()))
            }
        }
    }
}
