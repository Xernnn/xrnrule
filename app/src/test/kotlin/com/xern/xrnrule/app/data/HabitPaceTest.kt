package com.xern.xrnrule.app.data

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.ChecklistItem
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.Devices
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** How often the habit server is asked with the screen on, and that a tick made elsewhere still opens its block as soon. */
class HabitPaceTest {

    private val home = "com.example.launcher"
    private val reader = "com.example.reader"
    private val videos = "com.example.videos"

    private val block = Block(
        id = "b",
        name = "Videos",
        targetPackages = setOf(videos),
        targetSites = setOf("videos.example"),
        trigger = Trigger(TriggerType.CHECKLIST, 1, TriggerUnit.ITEMS),
        mode = BlockMode.HABIT,
    )
    private val item = ChecklistItem(id = "i", blockId = "b", text = "Read", order = 0, habitId = "h")
    private val phone = World(blocks = listOf(block), checklist = mapOf("b" to listOf(item)), deviceKind = DeviceKind.PHONE)
    private val engine = BlockEngine()

    /** The phone's rounds, looked at each second and at each of [moves] (when, which app), and when the last began at each move. */
    private inner class Run(private val world: World, private val moves: List<Pair<Long, String>>, forMs: Long, private val failing: Boolean = false) {
        val pace = HabitPace()
        val asked = mutableListOf<Long>()
        val ageAt = mutableListOf<Long>()
        private var front: String? = null

        init {
            pace.asked(0) // the screen came on
            asked += 0L
            var next = 0
            for (second in 0..forMs / 1000) {
                while (next < moves.size && moves[next].first <= second * 1000) {
                    front = moves[next].second
                    look(moves[next].first)
                    ageAt += moves[next].first - asked.last()
                    next++
                }
                look(second * 1000)
            }
        }

        private fun look(now: Long) {
            val due = pace.due(now, front, failing, waits = world::habitWaits, near = { world.habitNear(engine, front, null) })
            if (!due) return
            pace.asked(now)
            asked += now
        }
    }

    private val hour = 60 * 60_000L

    @Test
    fun anHourInOneAppIsThirtyRoundsNotSixty() {
        assertEquals("a minute after the app came up, then every two", 30, Run(phone, listOf(1_000L to reader), hour).asked.size - 1)
        val switching = (0 until 12).flatMap { listOf(it * 300_000L to home, it * 300_000L + 4_000 to reader) }
        val rounds = Run(phone, switching, hour).asked.size
        assertTrue("another app every five minutes: $rounds", rounds in 31..45)
        val nothingWaits = phone.copy(checklist = emptyMap())
        assertEquals("with no block waiting on a habit, switching asks for nothing more", 31, Run(nothingWaits, switching, hour).asked.size)
        assertEquals("a round that failed is tried again in a minute", 61, Run(phone, listOf(1_000L to reader), hour, failing = true).asked.size)
    }

    @Test
    fun whereABlockWaitsOnAHabitItIsAskedEveryMinuteAsBefore() {
        // Its screen is up, or it is open by an unlock, free minutes or its hours, which end while it's in front.
        assertEquals(60, Run(phone, listOf(1_000L to videos), hour).asked.size - 1)
        assertTrue(phone.habitNear(engine, "com.example.browser", "m.videos.example"))
        assertFalse(phone.habitNear(engine, "com.example.browser", "news.example"))
        assertFalse(phone.habitNear(engine, reader, null))
    }

    @Test
    fun onlyABlockThatWaitsOnAHabitHereCounts() {
        assertTrue(phone.habitWaits())
        fun waits(b: Block, vararg items: ChecklistItem) = phone.copy(blocks = listOf(b), checklist = mapOf("b" to items.toList())).habitWaits()
        assertFalse("off", waits(block.copy(enabled = false), item))
        assertFalse("only watching", waits(block.copy(watchSinceWall = 1), item))
        assertFalse("the laptop's", waits(block.copy(devices = Devices.LAPTOP), item))
        assertFalse("a task, not a habit", waits(block, item.copy(habitId = null)))
        assertFalse("a limit", waits(block.copy(mode = BlockMode.ALLOWANCE, dailyAllowanceMs = 60_000), item))
    }

    @Test
    fun whenABlockedAppOpensATickMadeElsewhereIsKnownAsSoonAsBefore() {
        // Before, what the phone knew was at most a minute old. It still is when the app is opened,
        // however the phone got there, or a round starts at that very moment.
        val random = Random(3)
        val moves = mutableListOf(1_000L to reader)
        repeat(2_000) {
            val wait = if (random.nextBoolean()) random.nextLong(500, 50_000) else random.nextLong(50_000, 900_000)
            moves += moves.last().first + wait to listOf(home, reader, videos).filter { it != moves.last().second }.random(random)
        }
        val run = Run(phone, moves, moves.last().first + 1_000)
        assertEquals(moves.size, run.ageAt.size)
        for ((i, move) in moves.withIndex()) {
            assertTrue("${move.second} opened with habits ${run.ageAt[i]} ms old", run.ageAt[i] < HabitPace.FRESH_MS + 1_000)
        }
        // And while it's in front they never get older than that.
        for (i in 1 until moves.size) {
            if (moves[i - 1].second != videos) continue
            val (from, to) = moves[i - 1].first to moves[i].first
            var last = run.asked.last { it <= from }
            for (at in run.asked.filter { it in from..to } + to) {
                assertTrue("${at - last} ms without a look", at - last <= HabitPace.FRESH_MS + 1_000)
                last = at
            }
        }
    }
}
