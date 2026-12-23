package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.ExtensionPairing
import java.nio.file.Files
import java.time.ZoneId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** I56: a laptop no browser has paired with says so before the grace ends, once a day. */
class PairNoticeTest {
    private class At(var wall: Long) : Clock {
        override fun nowMonotonicMs() = wall
        override fun nowWallMs() = wall
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private val day = 86_400_000L

    private fun gate(clock: At) =
        ExtensionGate(Files.createTempDirectory("xrnrule-gate").toFile().apply { deleteOnExit() }.resolve(ExtensionGate.FILE), clock, rawWall = clock::nowWallMs)

    @Test
    fun i56_itIsSaidOnceADayInTheLastWeek() {
        val clock = At(ExtensionPairing.GRACE_END_WALL - ExtensionPairing.NOTICE_MS - 1)
        val gate = gate(clock)
        assertFalse("not yet", gate.sayPairSoon(here = true, sites = true))
        clock.wall += 1
        assertFalse("nobody there", gate.sayPairSoon(here = false, sites = true))
        assertFalse("nothing to close", gate.sayPairSoon(here = true, sites = false))
        assertTrue(gate.sayPairSoon(here = true, sites = true))
        clock.wall += day - 1
        assertFalse("said today", gate.sayPairSoon(here = true, sites = true))
        clock.wall += 1
        assertTrue("and again the next day", gate.sayPairSoon(here = true, sites = true))
    }

    @Test
    fun i56_aPairedBrowserEndsIt() {
        val clock = At(ExtensionPairing.GRACE_END_WALL - day)
        val gate = gate(clock)
        val key = gate.issue()
        gate.check(ExtensionPairing.sign(key, clock.wall, "GET", "/ext/pair", ""), "GET", "/ext/pair", "")
        assertFalse(gate.sayPairSoon(here = true, sites = true))
    }
}
