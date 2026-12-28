package com.xern.xrnrule.app.ui

import com.xern.xrnrule.domain.AllowanceUse
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.DayWindow
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.RunUse
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.Target
import com.xern.xrnrule.domain.TargetCap
import com.xern.xrnrule.domain.TimeWindow
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** What the block screen draws of a block held by time. */
class HeldPictureTest {
    private class At(text: String) : Clock {
        private val wall = LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli()
        override fun nowMonotonicMs() = 1_000_000L
        override fun nowWallMs() = wall
        override fun zone(): ZoneId = ZoneOffset.UTC
    }

    private val engine = BlockEngine()
    private val min = 60_000L
    private val work = Schedule((1..5).toSet(), TimeWindow(9 * 60, 12 * 60), listOf(DayWindow((1..5).toSet(), TimeWindow(13 * 60, 17 * 60))))

    private fun block(hours: Schedule? = null, limit: Long = 0, row: Long = 0, own: Boolean = false, caps: List<TargetCap> = emptyList()) = Block(
        "b", "Video", targetSites = setOf("video.example.com", "clips.example.com"), mode = BlockMode.ALLOWANCE, dailyAllowanceMs = limit,
        trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS), sessionMs = row, sessionBreakMs = if (row > 0) 10 * min else 0, perDevice = own, blockedHours = hours, caps = caps,
    )

    private fun picture(b: Block, at: String, world: World = World(), target: Target? = null) =
        HeldPicture.of(engine, world.copy(blocks = listOf(b), deviceKind = DeviceKind.PHONE), b, At(at), target)

    @Test
    fun theDayTheWeekAndTheRowAreWhatTheBlockSays() {
        val p = picture(block(work, row = 20 * min, own = true), "2026-11-11T14:30")!! // a Wednesday
        assertEquals(listOf(9 * 60 to 12 * 60, 13 * 60 to 17 * 60), p.hours)
        assertEquals(14 * 60 + 30, p.nowMinute)
        assertEquals((1..5).toSet(), p.days)
        assertEquals(3, p.today)
        assertEquals(HeldPicture.Meter(0, 20 * min), p.row)
        assertEquals(true, p.perDevice)
        // The next change leads; 13:00 is written after it as 12:00 is too near to write both.
        assertEquals(listOf(17 * 60, 9 * 60, 12 * 60), p.marks)
    }

    @Test
    fun aBreakUnderWayCountsDown() {
        val now = At("2026-11-11T20:00").nowWallMs()
        val world = World(runs = mapOf("b" to RunUse(ms = 20 * min, lastActiveWall = now - 6 * min, breakUntilWall = now + 4 * min)))
        val p = picture(block(row = 20 * min), "2026-11-11T20:00", world)!!
        assertEquals(4 * min, p.breakLeftMs)
        assertEquals(10 * min, p.breakMs)
        assertNull(p.hours)
        assertEquals(false, p.perDevice)
    }

    @Test
    fun aSiteWithMinutesOfItsOwnHasThemUnderTheWholes() {
        val b = block(limit = 60 * min, caps = listOf(TargetCap(15 * min, sites = setOf("clips.example.com"))))
        val at = "2026-11-11T20:00"
        val dayStart = At("2026-11-11T00:00").nowWallMs()
        val world = World(otherAllowance = mapOf("b" to mapOf("laptop-1" to AllowanceUse(ms = 25 * min, dayStartWall = dayStart, targets = mapOf("site:clips.example.com" to 15 * min)))))
        assertEquals(listOf(HeldPicture.Meter(25 * min, 60 * min), HeldPicture.Meter(15 * min, 15 * min)), picture(b, at, world, Target(null, "clips.example.com"))!!.limits)
        assertEquals(1, picture(b, at, world, Target(null, "video.example.com"))!!.limits.size)
    }

    @Test
    fun nothingOfItsOwnIsNothingToDraw() {
        assertNull(picture(block().copy(mode = BlockMode.HABIT), "2026-11-11T20:00"))
    }
}
