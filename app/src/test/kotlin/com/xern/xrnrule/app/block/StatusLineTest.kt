package com.xern.xrnrule.app.block

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.BlockState
import com.xern.xrnrule.domain.BlockTexts
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.Devices
import com.xern.xrnrule.domain.EarnedCredit
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.TimeWindow
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

/** The ongoing notification's line ([Notifications.statusOf]), made up blocks only. */
class StatusLineTest {
    private val engine = BlockEngine()
    private val minute = 60_000L

    private class At(private val wall: Long) : Clock {
        override fun nowMonotonicMs() = 0L
        override fun nowWallMs() = wall
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private fun at(hour: Int, minuteOfHour: Int) = At(Instant.parse("2026-01-15T00:00:00Z").toEpochMilli() + (hour * 60L + minuteOfHour) * minute)

    private val videos = Block(
        id = "v",
        name = "Videos",
        targetPackages = setOf("com.example.videos"),
        trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
        mode = BlockMode.ALLOWANCE,
        dailyAllowanceMs = 30 * minute,
        blockedHours = Schedule((1..7).toSet(), TimeWindow(18 * 60, 22 * 60)),
    )

    private fun line(clock: Clock, front: String?) =
        Notifications.statusOf(World(blocks = listOf(videos)), engine, clock, "xrnrule", front) { BlockTexts.clockTime(clock.nowWallMs() + it, clock) }

    @Test
    fun theAppInFrontCountsDownToItsBlockedHours() {
        // At 17:50 it said "Nothing is blocked right now", and at 18:00 the block screen came mid-video.
        val status = line(at(17, 50), front = "com.example.videos")
        assertEquals(Notifications.Status("Videos", "Blocks at 18:00", endsInMs = 10 * minute), status)
    }

    @Test
    fun theAppInFrontShowsItsLimitWhenThatRunsOutFirst() {
        val status = line(at(12, 0), front = "com.example.videos")
        assertEquals(Notifications.Status("Videos", "30 min left today", endsInMs = 30 * minute), status)
    }

    @Test
    fun withNothingInFrontItSaysWhatHolds() {
        assertEquals("Nothing is blocked right now", line(at(17, 50), front = null).text)
        assertEquals("1 block active", line(at(19, 0), front = null).text)
    }

    @Test
    fun aHabitDoneSendsYouToItsBlockScreen() {
        // It said "Open it from the block screen or the app", and tapped it opened the app, where
        // nothing opens a block any more.
        val puzzles = videos.copy(id = "g", name = "Puzzles", targetPackages = setOf("com.example.puzzles"), mode = BlockMode.HABIT, state = BlockState.EARNED, dailyAllowanceMs = 0, blockedHours = null)
        val status = Notifications.statusOf(
            World(blocks = listOf(puzzles), credits = mapOf("g" to EarnedCredit("g", 0, at(12, 0).nowWallMs(), at(13, 0).nowWallMs(), 15 * minute))), engine, at(12, 0), "xrnrule",
        )
        assertEquals(Notifications.Status("Puzzles: habit done", "Open it from its block screen", launch = listOf("com.example.puzzles")), status)
    }

    // "habit done, open it from its block screen", and the block screen refused, or there was none.
    @Test
    fun onlyAnUnlockThatCanOpenIsOffered() {
        val clock = at(12, 0)
        fun ready(id: String) = Block(
            id = id, name = id, targetPackages = setOf("com.example.$id"), trigger = Trigger(TriggerType.CHECKLIST, -1, TriggerUnit.ITEMS), state = BlockState.EARNED,
        )
        fun title(vararg blocks: Block, spent: Long = 0) = Notifications.statusOf(
            World(
                blocks = blocks.toList(),
                credits = blocks.associate { it.id to EarnedCredit(it.id, 0, clock.nowWallMs(), clock.nowWallMs() + 60 * minute, 15 * minute) },
                unlockLog = mapOf("x@1" to spent),
                dailyUsageEpochDay = clock.nowWallMs() / (24 * 60 * minute),
                deviceKind = DeviceKind.PHONE,
            ),
            engine, clock, "xrnrule",
        ).title
        assertEquals("a: habit done", title(ready("a")))
        assertEquals("the day's unlock time is spent", "xrnrule", title(ready("a"), spent = 60 * minute))
        val held = ready("held").copy(blockedHours = Schedule((1..7).toSet(), TimeWindow(9 * 60, 17 * 60)))
        for (cant in listOf(held, ready("off").copy(enabled = false), ready("watching").copy(watchSinceWall = 1), ready("laptop").copy(devices = Devices.LAPTOP))) {
            assertEquals(cant.name, "xrnrule", title(cant))
            assertEquals("a: habit done", title(cant, ready("a")))
        }
    }
}
