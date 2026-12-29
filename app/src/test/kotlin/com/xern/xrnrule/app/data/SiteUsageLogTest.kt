package com.xern.xrnrule.app.data

import com.xern.xrnrule.domain.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.ZoneId
import java.util.concurrent.Executor

class SiteUsageLogTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class Ticking(var mono: Long = 0) : Clock {
        override fun nowMonotonicMs() = mono
        override fun nowWallMs() = DAY * 20_000 + 10 * 3_600_000 + mono
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private val clock = Ticking()

    /** The writes asked for, held until [run]. */
    private class Later : Executor {
        val asked = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            asked += command
        }

        fun run() = asked.apply { forEach(Runnable::run) }.size.also { asked.clear() }
    }

    private val file by lazy { folder.root.resolve("site_usage.json") }

    @Test
    fun hearingOfASiteWritesNothingItself() {
        // The service hears of the site in front on the main thread, and tells the engine after this:
        // the file written here, synced to the phone's storage, held the block screen up.
        val later = Later()
        val log = SiteUsageLog(file, clock, later)
        var asked = 0
        for (page in 0 until 60) { // ten minutes, a page of another site every ten seconds
            log.onSite("site${page % 7}.example")
            clock.mono += 10_000
            if (page % 3 == 2) log.flush()
            assertFalse(file.exists())
            asked += later.asked.size
            later.asked.clear()
        }
        assertEquals("written every 30 s, not at every page", 20, asked)
    }

    @Test
    fun whatWasReadIsKept() {
        val later = Later()
        val log = SiteUsageLog(file, clock, later)
        log.onSite("www.news.example")
        clock.mono += 30_000
        log.onSite("video.example")
        clock.mono += 5_000
        log.onSite("m.news.example")
        clock.mono += 1_000
        assertTrue("nothing yet: the browser is still in front", later.asked.isEmpty())
        log.onSite(null)
        assertEquals(1, later.run())
        val day = mapOf(20_000L to mapOf("news.example" to 31_000L, "video.example" to 5_000L))
        assertEquals(day, log.days.value)
        assertEquals("read back after a restart", day, SiteUsageLog(file, clock, later).days.value)
        log.onSite(null)
        log.flush()
        assertTrue("nothing new, nothing written", later.asked.isEmpty())
    }

    @Test
    fun timePastMidnightIsTheNextDays() {
        val log = SiteUsageLog(file, clock, Runnable::run)
        clock.mono = 14 * 3_600_000L - 60_000
        log.onSite("news.example")
        clock.mono += 90_000
        log.flush()
        assertEquals(mapOf(20_000L to mapOf("news.example" to 60_000L), 20_001L to mapOf("news.example" to 30_000L)), log.days.value)
        clock.mono += 32 * DAY
        log.onSite("video.example")
        clock.mono += 1_000
        log.onSite(null)
        assertFalse("kept a month", 20_000L in log.days.value)
    }

    private companion object {
        const val DAY = 86_400_000L
    }
}
