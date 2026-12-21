package com.xern.xrnrule.app.data

import com.xern.xrnrule.domain.OutsideHours
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
