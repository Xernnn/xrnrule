package com.xern.xrnrule.desktop

import com.sun.net.httpserver.HttpServer
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.OutsideHours
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Focus hours and cards left from the sync server (I76, block-screen cards). */
class OutsideReadsTest {

    @Test
    fun focusHoursNeedKindAndSaneSpans() {
        val body = """{"kind":"focus","hours":{"a":{"start":100,"end":200},"b":{"start":300,"end":250},"c":{"start":"x","end":400}}}"""
        val hours = OutsideReads.focusHours(body)!!
        assertEquals(OutsideHours(OutsideHours.FOCUS, 100, 200), hours["focus:a"])
        assertNull(hours["focus:b"])
        assertNull(hours["focus:c"])
        assertNull(OutsideReads.focusHours("""{"kind":"bed","hours":{}}"""))
        assertNull(OutsideReads.focusHours("not json"))
    }

    @Test
    fun cardsLeftIsABoundedWholeNumber() {
        assertEquals(3, OutsideReads.cardsLeft("""{"left":3,"due":1}"""))
        assertEquals(0, OutsideReads.cardsLeft("""{"left":0}"""))
        assertNull(OutsideReads.cardsLeft("""{"left":-1}"""))
        assertNull(OutsideReads.cardsLeft("""{"left":"3"}"""))
        assertNull(OutsideReads.cardsLeft("{}"))
    }

    @Test
    fun cardsLeftGoesUnknownAfterItsAge() {
        val cards = CardsLeft()
        assertNull(cards.left(0))
        cards.heard(4, 1_000)
        assertEquals(4, cards.left(1_000))
        assertEquals(4, cards.left(1_000 + CardsLeft.MAX_AGE_MS))
        assertNull(cards.left(1_000 + CardsLeft.MAX_AGE_MS + 1))
        cards.unknown()
        assertNull(cards.left(2_000))
    }

    @Test
    fun theServerIsAskedOnlyForWhatAnythingHereNeeds() {
        // Focus events every five minutes, day and night, with no block going by them, and the
        // cards left behind a locked screen: 24 calls an hour, each of which the sync server
        // passes on to the hub.
        val asked = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            asked += ex.requestURI.toString().substringAfterLast('/')
            val body = (if ("outside" in ex.requestURI.path) """{"kind":"focus","hours":{"a":{"start":100,"end":200}}}""" else """{"left":3}""").toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val config = Config("http://127.0.0.1:${server.address.port}", "alex", "secret", 0, File("."))
            val block = Block("work", "Work", targetSites = setOf("example.com"), trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS))
            var world = World(blocks = listOf(block))
            var now = 0L
            var inUse = true
            val heard = mutableListOf<BlockEvent>()
            val http = Http("alex", "secret")
            val reads = OutsideReads(config, { http }, { heard += it }, { now }, CoroutineScope(Dispatchers.Default), { world }, { inUse })
            fun minutes(n: Int): List<String> {
                asked.clear()
                repeat(n * 12) { reads.look(); now += OutsideReads.LOOK_MS }
                return asked.toList()
            }
            assertEquals("no block goes by focus events", List(12) { "cards" }, minutes(60))
            inUse = false
            assertEquals("nobody there to see the cards", emptyList<String>(), minutes(60))
            world = World(blocks = listOf(block.copy(followFocus = true)))
            assertEquals("at once", listOf("outside?kind=focus"), minutes(1))
            assertEquals(1, heard.size)
            assertEquals("and the screen locked or not", 12, minutes(60).size)
            inUse = true
            assertEquals("the cards, as somebody is back", "cards", minutes(1).single())
            assertEquals(3, reads.cards.left(now))
        } finally {
            server.stop(0)
        }
    }
}
