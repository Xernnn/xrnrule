package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Clock
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageLogTest {

    private class TestClock(private val start: ZonedDateTime) : Clock {
        var mono = 5_000_000L
        private val offset = start.toInstant().toEpochMilli() - mono
        override fun nowMonotonicMs() = mono
        override fun nowWallMs() = mono + offset
        override fun zone(): ZoneId = start.zone
    }

    private val zone = ZoneId.of("Australia/Sydney")
    private val day = LocalDate.of(2026, 11, 20)
    private val noon = day.atTime(12, 0).atZone(zone)

    private fun dir(): File = Files.createTempDirectory("usage").toFile()

    /** Moves the clock on [minutes], ticking every second as the daemon does. */
    private fun TestClock.pass(log: UsageLog, minutes: Double) {
        val until = mono + (minutes * 60_000).toLong()
        while (mono < until) {
            mono = minOf(until, mono + 1_000)
            log.tick()
        }
    }

    private fun Map<Long, UsageLog.Day>.on(date: LocalDate) = this[date.toEpochDay()] ?: UsageLog.Day()

    private fun min(m: Double) = (m * 60_000).toLong()

    @Test
    fun theAppInFrontAndTheSiteInItCount() {
        val clock = TestClock(noon)
        val log = UsageLog(File(dir(), "usage.json"), clock)
        log.show("zen", "www.youtube.com/watch")
        clock.pass(log, 10.0)
        log.show("steam", null)
        clock.pass(log, 5.0)
        log.show(null, null) // nothing in front
        clock.pass(log, 30.0)
        val today = log.snapshot().on(day)
        assertEquals(mapOf("zen" to min(10.0), "steam" to min(5.0)), today.apps)
        // The site is the browser's time, without "www." or its path.
        assertEquals(mapOf("youtube.com" to min(10.0)), today.sites)
        assertEquals(min(15.0), today.totalMs)
    }

    @Test
    fun theMinutesBeforeAnIdleNoticeAreTakenBack() {
        val clock = TestClock(noon)
        val log = UsageLog(File(dir(), "usage.json"), clock)
        log.show("zen", "example.org")
        clock.pass(log, 10.0)
        // The notice comes 3 minutes after the last input.
        log.idle(clock.mono - IdleWatch.IDLE_MS)
        clock.pass(log, 20.0)
        assertEquals(min(7.0), log.snapshot().on(day).apps["zen"])
        // Back at the keyboard: it counts again.
        log.active()
        clock.pass(log, 2.0)
        assertEquals(min(9.0), log.snapshot().on(day).apps["zen"])
        assertEquals(min(9.0), log.snapshot().on(day).sites["example.org"])
    }

    @Test
    fun anIdleNoticeAlsoTakesBackWhatFocusMovedToMeanwhile() {
        val clock = TestClock(noon)
        val log = UsageLog(File(dir(), "usage.json"), clock)
        log.show("zen", null)
        clock.pass(log, 5.0) // last input at 5
        clock.pass(log, 1.0)
        log.show("org.gnome.Calendar", null) // a reminder took focus by itself at 6
        clock.pass(log, 2.0)
        log.idle(clock.mono - IdleWatch.IDLE_MS) // at 8: idle since 5
        clock.pass(log, 10.0)
        val today = log.snapshot().on(day)
        assertEquals(min(5.0), today.apps["zen"])
        assertFalse("org.gnome.Calendar" in today.apps)
    }

    @Test
    fun onlyWhatIsSureIsStored_andAStoredFigureOnlyGrows() {
        val clock = TestClock(noon)
        val file = File(dir(), "usage.json")
        val log = UsageLog(file, clock)
        log.show("zen", null)
        clock.pass(log, 10.0)
        log.flush()
        // The last 3 minutes are shown, not stored: an idle notice may still take them back.
        assertEquals(min(10.0), log.snapshot().on(day).apps["zen"])
        assertEquals(min(7.0), UsageLog(file, clock).snapshot().on(day).apps["zen"])
        assertEquals(min(7.0), log.toSend().on(day).apps["zen"])

        log.idle(clock.mono - min(2.0)) // idle since 8, after what was stored
        log.flush()
        assertEquals(min(8.0), log.snapshot().on(day).apps["zen"])
        clock.pass(log, 5.0)
        log.flush()
        assertEquals(min(8.0), UsageLog(file, clock).snapshot().on(day).apps["zen"])
    }

    @Test
    fun stoppingStoresEverything() {
        val clock = TestClock(noon)
        val file = File(dir(), "usage.json")
        val log = UsageLog(file, clock)
        log.show("zen", "example.org")
        clock.pass(log, 4.0)
        log.stop()
        val again = UsageLog(file, clock).snapshot().on(day)
        assertEquals(min(4.0), again.apps["zen"])
        assertEquals(min(4.0), again.sites["example.org"])
    }

    @Test
    fun aSleepIsNoUse() {
        val clock = TestClock(noon)
        val log = UsageLog(File(dir(), "usage.json"), clock)
        log.show("zen", null)
        clock.pass(log, 5.0)
        clock.mono += min(60.0) // asleep an hour: the boot-time clock ran on
        // A window event comes in before the first tick after waking.
        log.show("steam", null)
        clock.pass(log, 1.0)
        val today = log.snapshot().on(day)
        assertEquals(min(5.0), today.apps["zen"])
        assertEquals(min(1.0), today.apps["steam"])
    }

    @Test
    fun aSleepWithTheSameAppInFrontIsNoUseEither() {
        val clock = TestClock(noon)
        val log = UsageLog(File(dir(), "usage.json"), clock)
        log.show("zen", null)
        clock.pass(log, 5.0)
        clock.mono += min(60.0)
        log.tick() // the first tick awake
        clock.pass(log, 2.0)
        assertEquals(min(7.0), log.snapshot().on(day).apps["zen"])
    }

    @Test
    fun timeGoesToTheDayItFellOn() {
        val clock = TestClock(day.atTime(23, 50).atZone(zone))
        val log = UsageLog(File(dir(), "usage.json"), clock)
        log.show("zen", null)
        clock.pass(log, 20.0)
        val days = log.snapshot()
        assertEquals(min(10.0), days.on(day).apps["zen"])
        assertEquals(min(10.0), days.on(day.plusDays(1)).apps["zen"])
    }

    @Test
    fun theServerGetsTodayYesterdayAndWhatChanged() {
        val clock = TestClock(day.minusDays(5).atTime(12, 0).atZone(zone))
        val log = UsageLog(File(dir(), "usage.json"), clock)
        log.show("zen", null)
        clock.pass(log, 10.0)
        log.show(null, null)
        clock.mono += 5 * 86_400_000L // five days on, the laptop off
        log.tick()
        log.flush()
        val first = log.toSend()
        assertEquals(setOf(day.minusDays(5).toEpochDay()), first.keys)
        log.sentOk(first)
        assertTrue(log.toSend(again = true).isEmpty()) // nothing new, and nothing today or yesterday
        log.show("steam", null)
        clock.pass(log, 10.0)
        log.flush()
        val today = log.toSend()
        assertEquals(setOf(day.toEpochDay()), today.keys)
        log.sentOk(today)
        assertTrue(log.toSend().isEmpty())
        // Every so often today goes again, for a server that lost its last write.
        assertEquals(setOf(day.toEpochDay()), log.toSend(again = true).keys)
    }

    @Test
    fun aBodyForTheServerNamesItsDaysAndApps() {
        val body = UsageLog.body(
            mapOf(day.toEpochDay() to UsageLog.Day(mapOf("zen" to 60_000L, "odd-app" to 1_000L), mapOf("example.org" to 30_000L))),
        ) { id -> if (id == "zen") "Zen Browser" else id }
        assertEquals(
            """{"days":{"2026-11-20":{"apps":{"odd-app":1000,"zen":60000},"sites":{"example.org":30000}}},"names":{"zen":"Zen Browser"}}""",
            body.toString(),
        )
    }

    @Test
    fun daysPastWhatTheServerKeepsGo() {
        val clock = TestClock(noon)
        val file = File(dir(), "usage.json")
        val log = UsageLog(file, clock)
        log.show("zen", null)
        clock.pass(log, 5.0)
        log.stop()
        clock.mono += (UsageLog.KEEP_DAYS + 1) * 86_400_000L
        val later = UsageLog(file, clock)
        later.show("steam", null)
        clock.pass(later, 5.0)
        later.stop()
        assertEquals(setOf(day.plusDays(UsageLog.KEEP_DAYS + 1).toEpochDay()), UsageLog(file, clock).snapshot().keys)
    }

    @Test
    fun anUnreadableFileIsKeptAsideAndCountingStartsAfresh() {
        val d = dir()
        val file = File(d, "usage.json")
        file.writeText("{not json")
        val clock = TestClock(noon)
        val log = UsageLog(file, clock)
        assertTrue(log.snapshot().isEmpty())
        assertTrue(d.listFiles()!!.any { it.name.startsWith("usage.unreadable-") })
        log.show("zen", null)
        clock.pass(log, 4.0)
        log.stop()
        assertEquals(min(4.0), UsageLog(file, clock).snapshot().on(day).apps["zen"])
    }

    @Test
    fun useGoesToTheHoursItFellInAndTheDaysFirstAndLastMomentsAreKept() {
        val start = day.atTime(23, 50).atZone(zone)
        val clock = TestClock(start)
        val log = UsageLog(File(dir(), "usage.json"), clock)
        log.show("zen", null)
        clock.pass(log, 80.0) // to 01:10
        log.show(null, null)
        clock.pass(log, 5 * 60.0) // to 06:10
        log.show("steam", null)
        clock.pass(log, 65.0) // to 07:15
        log.show(null, null)
        clock.pass(log, 10.0)
        val (late, next) = log.snapshot().on(day) to log.snapshot().on(day.plusDays(1))
        assertEquals(mapOf(23 to min(10.0)), late.hours)
        assertEquals(mapOf(0 to min(60.0), 1 to min(10.0), 6 to min(50.0), 7 to min(15.0)), next.hours)
        val midnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals("the day's own last moment, not the next one's first", midnight - 1, late.last)
        assertEquals(start.toInstant().toEpochMilli(), late.first)
        // Up past midnight is the night before: the day began at ten past six.
        assertEquals(midnight + min(6 * 60 + 10.0), next.first)
        assertEquals(midnight + min(7 * 60 + 15.0), next.last)
        assertEquals(
            """{"apps":{"zen":600000},"sites":{},"hours":{"23":600000},"day":{"first":${late.first},"last":${late.last}}}""",
            UsageLog.dayJson(late).toString(),
        )
        assertEquals(late, UsageLog.dayOf(UsageLog.dayJson(late)))
    }

    @Test
    fun theHourTheClocksGoBackHoldsTwice() {
        // Sydney, 4 April 2027: 03:00 is 02:00 again.
        val clock = TestClock(LocalDate.of(2027, 4, 4).atTime(1, 30).atZone(zone))
        val log = UsageLog(File(dir(), "usage.json"), clock)
        log.show("zen", null)
        clock.pass(log, 180.0)
        log.show(null, null)
        clock.pass(log, 10.0)
        assertEquals(mapOf(1 to min(30.0), 2 to min(120.0), 3 to min(30.0)), log.snapshot().on(LocalDate.of(2027, 4, 4)).hours)
    }

    /** A usage.json from before there were hours loads, and goes on. */
    @Test
    fun anOldFileHasNoHours() {
        val file = File(dir(), "usage.json")
        file.writeText("""{"days":{"${day.toEpochDay()}":{"apps":{"zen":60000},"sites":{}}}}""")
        assertEquals(UsageLog.Day(mapOf("zen" to 60_000L)), UsageLog(file, TestClock(noon)).snapshot().on(day))
    }
}
