package com.xern.xrnrule.app.data

import com.sun.net.httpserver.HttpServer
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.OutsideHours
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

/** Focus hours, bedtime nights and the cards left (I76, block-screen cards). */
class OutsideReadsTest {

    @Test
    fun focusHoursNeedKindAndNumberTimes() {
        val hours = OutsideReads.focusHours("""{"kind":"focus","hours":{"a":{"start":100,"end":200},"b":{"start":"x","end":200}}}""")
        assertEquals(mapOf("focus:a" to OutsideHours(OutsideHours.FOCUS, 100, 200)), hours)
        assertNull(OutsideReads.focusHours("""{"kind":"bed","hours":{}}"""))
        assertNull(OutsideReads.focusHours("not json"))
        assertEquals(emptyMap<String, OutsideHours>(), OutsideReads.focusHours("""{"kind":"focus","hours":{}}"""))
    }

    @Test
    fun bedNightsAreAnArrayOfIdAndTimes() {
        val nights = OutsideReads.bedNights("""[{"id":"n1","start":1,"end":2},{"id":"","start":1,"end":2},{"start":1,"end":2}]""")
        assertEquals(mapOf("bed:n1" to OutsideHours(OutsideHours.BED, 1, 2)), nights)
        assertNull(OutsideReads.bedNights("""{"id":"n1"}"""))
        assertEquals(emptyMap<String, OutsideHours>(), OutsideReads.bedNights("[]"))
    }

    @Test
    fun cardsLeftIsAWholeNumberInRange() {
        assertEquals(12, OutsideReads.cardsLeft("""{"left":12,"due":3}"""))
        assertEquals(0, OutsideReads.cardsLeft("""{"left":0}"""))
        assertNull(OutsideReads.cardsLeft("""{"left":-1}"""))
        assertNull(OutsideReads.cardsLeft("""{"left":"12"}"""))
        assertNull(OutsideReads.cardsLeft("{}"))
    }

    @Test
    fun cardsLeftAgesOut() {
        val cards = CardsLeft()
        assertNull(cards.left(0))
        cards.heard(7, atMonotonic = 1_000)
        assertEquals(7, cards.left(1_000))
        assertEquals(7, cards.left(1_000 + CardsLeft.MAX_AGE_MS))
        assertNull(cards.left(1_000 + CardsLeft.MAX_AGE_MS + 1))
        cards.unknown()
        assertNull(cards.left(2_000))
        assertTrue(CardsLeft.MAX_AGE_MS == 30 * 60_000L)
    }

    @Test
    fun hoursAreAskedForOnlyWhileABlockGoesByThem() {
        // Focus events from the server every five minutes and xrntool's nights every fifteen, which
        // starts xrntool if it isn't running, with no block going by either.
        val asked = CopyOnWriteArrayList<String>()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 8)
        http.createContext("/") { ex ->
            asked += ex.requestURI.path.substringAfterLast('/')
            ex.sendResponseHeaders(503, -1)
            ex.close()
        }
        http.start()
        try {
            val clock = object : Clock {
                var now = 0L
                override fun nowMonotonicMs() = now
                override fun nowWallMs() = now
                override fun zone(): ZoneId = ZoneId.of("UTC")
            }
            val block = Block("work", "Work", targetSites = setOf("example.com"), trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS))
            var world = World(blocks = listOf(block))
            val scope = CoroutineScope(SupervisorJob())
            val reads = OutsideReads(
                server = { IconUpload.Server("http://127.0.0.1:${http.address.port}/xrnrule", "alex", "pw") },
                nights = { asked += "nights"; null }, dispatch = {}, clock = clock, scope = scope, world = { world },
            )
            fun minutes(n: Int): Map<String, Int> {
                asked.clear()
                repeat(n * 6) { reads.look(); clock.now += 10_000 }
                runBlocking { scope.coroutineContext.job.children.toList().joinAll() }
                return asked.groupingBy { it }.eachCount()
            }
            assertEquals(mapOf("cards" to 12), minutes(60))
            world = World(blocks = listOf(block.copy(followFocus = true, followBed = true)))
            assertEquals("at once", mapOf("outside" to 1, "cards" to 1, "nights" to 1), minutes(1))
            assertEquals(mapOf("outside" to 12, "cards" to 12, "nights" to 4), minutes(60))
        } finally {
            http.stop(0)
        }
    }
}
