package com.xern.xrnrule.app.block

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.BlockState
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.Devices
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.Lockdown
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import java.time.ZoneId
import kotlin.random.Random
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How often the foreground is looked at (N7): closely whenever a covered app is there or could just have come up. */
class PollPaceTest {

    private fun block(id: String = "b", mode: BlockMode = BlockMode.ALLOWANCE, apps: Set<String> = setOf("com.example.videos")) = Block(
        id = id,
        name = id,
        targetPackages = apps,
        trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
        mode = mode,
        dailyAllowanceMs = if (mode == BlockMode.ALLOWANCE) 30 * 60_000L else 0,
        lockdownMs = if (mode == BlockMode.LOCKDOWN) 60 * 60_000L else 0,
    )

    private fun phone(vararg blocks: Block) = World(blocks = blocks.toList(), deviceKind = DeviceKind.PHONE)

    @Test
    fun anythingThatCanBlockOrCountAnAppHereKeepsItFast() {
        assertTrue(phone(block()).foregroundMatters())
        assertTrue("a site", phone(block(apps = emptySet()).copy(targetSites = setOf("videos.example"))).foregroundMatters())
        val running = block(mode = BlockMode.LOCKDOWN)
        assertTrue("a lockdown running", phone(running).copy(lockdowns = mapOf("b" to Lockdown("b", 0, 0, 60_000))).foregroundMatters())
        val habitApp = block(mode = BlockMode.HABIT).copy(devices = Devices.LAPTOP, trigger = Trigger(TriggerType.TIMER, 60_000, TriggerUnit.MS, habitPackages = setOf("com.example.piano")))
        assertTrue("a timer counting in an app, from a laptop block too", phone(habitApp).foregroundMatters())
        val hardcore = block(apps = emptySet()).copy(enabled = false, enforcementTier = EnforcementTier.HARDCORE)
        assertTrue("a hardcore block guards Settings, on or off", phone(hardcore).foregroundMatters())
    }

    @Test
    fun whatCanMeetNothingHereLetsItSlowDown() {
        assertFalse(phone().foregroundMatters())
        assertFalse("off", phone(block().copy(enabled = false)).foregroundMatters())
        assertFalse("the laptop's", phone(block().copy(devices = Devices.LAPTOP)).foregroundMatters())
        assertFalse("laptop apps only", phone(block(apps = emptySet()).copy(targetDesktopApps = setOf("steam"))).foregroundMatters())
        assertFalse("a lockdown not started", phone(block(mode = BlockMode.LOCKDOWN)).foregroundMatters())
        val unlocked = block(mode = BlockMode.HABIT, apps = emptySet()).copy(enforcementTier = EnforcementTier.HARDCORE, state = BlockState.UNLOCKED)
        assertFalse("an unlocked hardcore block with nothing on the phone", phone(unlocked).foregroundMatters())
    }

    @Test
    fun aSlowWaitEndsTheMomentItMatters() = runBlocking {
        val follow = MutableStateFlow(Follow.LOOSE)
        val began = System.nanoTime()
        val wait = async { pollPause(follow, 10_000) }
        delay(50)
        follow.value = Follow.STEADY // a block enabled, a lockdown started
        wait.await()
        val ms = (System.nanoTime() - began) / 1_000_000
        assertTrue("woke after $ms ms", ms < 2_000)
    }

    /** The wait was worked out as nothing mattered, and a block was enabled before it began. */
    @Test
    fun aSlowWaitThatBeginsAsItMattersEndsAtOnce() = runBlocking {
        val began = System.nanoTime()
        pollPause(MutableStateFlow(Follow.STEADY), LookPace.LOOSE_MS)
        val ms = (System.nanoTime() - began) / 1_000_000
        assertTrue("waited $ms ms", ms < 1_500)
    }

    @Test
    fun whatABlockCoversOrCountsIsFollowedClosely() {
        val videos = phone(block())
        assertEquals("nothing here", Follow.LOOSE, phone().copy(foregroundPkg = "com.example.videos").follow())
        assertEquals("an app no block covers", Follow.STEADY, videos.copy(foregroundPkg = "com.example.reader").follow())
        assertEquals("nothing seen yet", Follow.STEADY, videos.follow())
        assertEquals("the limited app", Follow.CLOSE, videos.copy(foregroundPkg = "com.example.videos").follow())
        val site = phone(block(apps = emptySet()).copy(targetSites = setOf("videos.example")))
        assertEquals("a limited site", Follow.CLOSE, site.copy(foregroundPkg = "com.example.browser", foregroundSite = "m.videos.example").follow())
        assertEquals("another site", Follow.STEADY, site.copy(foregroundPkg = "com.example.browser", foregroundSite = "news.example").follow())
        val piano = block(id = "p", mode = BlockMode.HABIT, apps = emptySet())
            .copy(devices = Devices.LAPTOP, trigger = Trigger(TriggerType.TIMER, 60_000, TriggerUnit.MS, habitPackages = setOf("com.example.piano")))
        assertEquals("an app whose time a laptop's block counts", Follow.CLOSE, phone(piano).copy(foregroundPkg = "com.example.piano").follow())
        val other = block(id = "o", apps = setOf("com.example.game")).copy(enabled = false)
        assertEquals("covered only by a block that's off", Follow.STEADY, phone(block(), other).copy(foregroundPkg = "com.example.game").follow())
    }

    /** The looks at a phone that goes through [moves] (when, which app): how many in all, and how late each move was seen. */
    private fun looks(world: World, moves: List<Pair<Long, String>>, forMs: Long): Pair<Int, List<Long>> {
        var now = 0L
        val pace = LookPace { now }
        pace.begin()
        var looks = 0
        var front: String? = null
        val late = mutableListOf<Long>()
        while (now < forMs) {
            looks++
            while (late.size < moves.size && moves[late.size].first <= now) {
                late += now - moves[late.size].first
                front = moves[late.size - 1].second
            }
            now += pace.after(front, world.copy(foregroundPkg = front).follow())
        }
        return looks to late
    }

    private val hour = 60 * 60_000L
    private val home = "com.example.launcher"
    private val reader = "com.example.reader"
    private val videos = "com.example.videos"

    @Test
    fun readingForAnHourTakesAThirdFewerLooks() {
        // Every 300 ms whatever was in front, 12,000 an hour, was the largest steady cost of the app.
        val world = phone(block())
        val (reading, _) = looks(world, listOf(0L to reader), hour)
        assertTrue("$reading looks", reading in 7_900..8_050)
        // Every two minutes home and on to the next app.
        val rounds = (0 until 30).flatMap { listOf(it * 120_000L to home, it * 120_000L + 4_000 to reader) }
        val (going, _) = looks(world, rounds, hour)
        assertTrue("$going looks", going in 8_050..9_000)
        val (watching, _) = looks(world, listOf(0L to videos), hour)
        assertEquals("what a block covers is followed as before", 12_000, watching)
    }

    @Test
    fun aCoveredAppIsSeenWithinHalfASecondFromAnywhere() {
        val world = phone(block())
        val random = Random(7)
        val moves = mutableListOf(0L to home)
        repeat(3_000) {
            // From a moment to minutes after the last move, to a covered app or another.
            val wait = if (random.nextBoolean()) random.nextLong(200, 9_000) else random.nextLong(9_000, 200_000)
            val from = moves.last().second
            moves += moves.last().first + wait to listOf(home, reader, videos).filter { it != from }.random(random)
        }
        val (_, late) = looks(world, moves, moves.last().first + 1_000)
        assertEquals(moves.size, late.size)
        // Whether the app of move [i] stayed long enough for a look to find it there.
        fun seen(i: Int) = i < 0 || moves[i + 1].first - moves[i].first >= 450
        for (i in 1 until moves.size) {
            val (at, pkg) = moves[i]
            val (before, from) = moves[i - 1]
            assertTrue("$pkg after ${late[i]} ms", late[i] <= 450) // a look and the drawing have the other 50
            val close = at - before < 9_000 || from == videos
            if (close && seen(i - 1) && seen(i - 2)) assertTrue("$from to $pkg, ${late[i]} ms", late[i] <= 300)
        }
        assertTrue("and some do come straight from an app long in front", late.any { it > 300 })
    }

    @Test
    fun timeIsCountedByTheClockNotByTheLooks() {
        // The minutes of a limited app between the look that found it and the one that found it gone,
        // to the millisecond, however many looks and ticks there were in between.
        var now = 0L
        val clock = object : Clock {
            override fun nowMonotonicMs() = now
            override fun nowWallMs() = 1_800_000_000_000L + now
            override fun zone(): ZoneId = ZoneId.of("UTC")
        }
        for (every in listOf(300L, 450L, 7_000L)) {
            val engine = BlockEngine()
            now = 0
            var world = engine.reduce(phone(block()), BlockEvent.BootOrColdStart, clock).world
            now = 1_234
            world = engine.reduce(world, BlockEvent.ForegroundChanged(videos), clock).world
            while (now < 600_000) {
                world = engine.reduce(world, BlockEvent.Tick, clock).world
                now += every
            }
            now = 601_000
            world = engine.reduce(world, BlockEvent.ForegroundChanged(home), clock).world
            now += 60_000
            world = engine.reduce(world, BlockEvent.Tick, clock).world
            assertEquals("a tick every $every ms", 601_000L - 1_234, world.progress["b"]?.accumulatedMs)
        }
    }
}
