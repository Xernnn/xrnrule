package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.OutsideHours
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
}
