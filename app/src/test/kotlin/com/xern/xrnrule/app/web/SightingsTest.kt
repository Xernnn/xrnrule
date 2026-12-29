package com.xern.xrnrule.app.web

import com.xern.xrnrule.app.ui.TestStore
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Which site is in front: by the extension's word, and by the served block page's (I56). */
class SightingsTest {
    @Volatile
    private var now = 1_000_000L
    private val sightings = Sightings { now }
    private val front get() = sightings.current.value?.host

    /** The page at [host] in front, as its content script says every 2.5 s. */
    private fun page(host: String?) = sightings.report(host, standIn = false)

    @Test
    fun i56_anUnsignedCallCantTakeTheSiteBeingReadOutOfFront() {
        // Any app could post another site here every second: the limited one stopped being in front,
        // and its minutes stopped counting.
        repeat(20) {
            page("video.example")
            repeat(5) {
                sightings.standIn("blocked.example", blocked = true)
                sightings.standIn("free.example", blocked = false)
                sightings.standIn(null, blocked = false)
                assertEquals("video.example", front)
                assertTrue("its time still counts", sightings.current.value!!.timed)
                now += 500
            }
        }
    }

    @Test
    fun i56_anUnsignedCallOnlyKeepsASiteThatIsBlocked() {
        assertFalse(sightings.standIn("free.example", blocked = false))
        assertNull(front)
        assertFalse(sightings.standIn("blocked.example", blocked = true))
        assertEquals("blocked.example", front)
        assertFalse("a block page's time is nobody's", sightings.current.value!!.timed)
        // Unblocked meanwhile, or a call for no site: neither empties what is in front.
        sightings.standIn(null, blocked = false)
        assertEquals("blocked.example", front)
    }

    @Test
    fun i56_anUnsignedCallNeverSpeaksForTheExtension() {
        now += 100_000
        assertTrue(sightings.silent(now))
        sightings.standIn("blocked.example", blocked = true)
        assertFalse(sightings.everHeard)
        assertFalse(sightings.voice.namedSiteSince(0))
        assertEquals(1_000_000L, sightings.lastHeardElapsed)
    }

    @Test
    fun aSiteBlockedWhileReadKeepsItsBlockPage() {
        // The page itself turns into the block page, on the phone's own host for it or not.
        page("m.video.example/watch")
        now += 500
        sightings.standIn("video.example", blocked = true)
        assertEquals("video.example", front)
    }

    @Test
    fun aLinkFromOneSiteToABlockedOneIsCoveredAtOnce() {
        page("news.example")
        now += 200
        // The extension asks for the rules as the served block page opens.
        sightings.rulesAsked()
        sightings.standIn("video.example", blocked = true)
        assertEquals("video.example", front)
        // An extension that doesn't: as soon as the page before it would have spoken again.
        page("news.example")
        now += 1_000
        sightings.standIn("video.example", blocked = true)
        assertEquals("news.example", front)
        now += 2_000
        sightings.standIn("video.example", blocked = true)
        assertEquals("video.example", front)
        // The extension's own word, always.
        page(null)
        assertNull(front)
    }

    @Test
    fun theSiteYouLeaveStepsBackAndIsNotCovered() {
        page("news.example")
        sightings.leave("video.example")
        now += 800
        assertTrue("told to leave, though a page spoke a moment ago", sightings.standIn("video.example", blocked = true))
        assertNull(front)
        now += 3_500
        assertTrue("a step back onto another one", sightings.standIn("video.example", blocked = true))
        now += 4_000
        assertFalse("still here: covered again", sightings.standIn("video.example", blocked = true))
        assertEquals("video.example", front)
    }

    @Test
    fun i56_anUnsignedCallCantKeepASiteLeftForGood() {
        sightings.leave("video.example")
        val from = now
        while (sightings.standIn("video.example", blocked = true)) {
            now += 1_000
            assertTrue("the block screen stayed away", now - from <= 60_000)
        }
        assertEquals("video.example", front)
        // Nor one whose minutes count again.
        sightings.leave("limited.example")
        assertFalse(sightings.standIn("limited.example", blocked = false))
    }

    @Test
    fun i56_theBlockPageIsToldNothingButWhetherToStay() {
        val block = Block("feeds", "Feeds", targetSites = setOf("video.example"), trigger = Trigger(TriggerType.CHECKLIST, 1, TriggerUnit.ITEMS))
        val test = TestStore(World(blocks = listOf(block)))
        val told = ExtensionServer.standIn(sightings, test.store.engine, test.world, test.clock, "https://video.example/watch?v=1")
        assertEquals("video.example/watch" to true, told.site to told.blocked)
        assertEquals(listOf(null, null, null, null, null, ""), listOf(told.block, told.back, told.why, told.label, told.left, told.rules))
        assertEquals("video.example/watch", front)
        val free = ExtensionServer.standIn(sightings, test.store.engine, test.world, test.clock, "news.example")
        assertFalse(free.blocked || free.leave)
        assertEquals("video.example/watch", front)
        assertFalse(ExtensionServer.standIn(sightings, test.store.engine, test.world, test.clock, null).blocked)
    }

    @Test
    fun nothingIsLookedAtWhileThereIsNothingToForget() {
        // Once a second, all day and night, the screen off too.
        val looks = AtomicInteger()
        val quiet = Sightings { now.also { looks.incrementAndGet() } }
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            scope.launch { quiet.expireInTime() }
            looks.set(0)
            Thread.sleep(1_200)
            assertEquals(0, looks.get())
            quiet.report("video.example", standIn = false)
            now += 7_000
            runBlocking { withTimeout(5_000) { quiet.current.first { it == null } } }
        } finally {
            scope.cancel()
        }
    }
}
