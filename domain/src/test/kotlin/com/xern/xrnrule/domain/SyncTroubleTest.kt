package com.xern.xrnrule.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncTroubleTest {
    private val minute = 60_000L
    private val trouble = SyncTrouble()

    /** Looks every 30 s for [minutes] from [from], the last one's answer. */
    private fun awake(from: Long, minutes: Long, failingSince: Long?): Boolean =
        (0..minutes * 2).map { trouble.look(failingSince, from + it * 30_000, from + it * 30_000) }.last()

    @Test
    fun aRoundThatFailedAtBedtimeIsNotSaidInTheMorning() {
        val night = 1_000 * minute
        assertFalse(awake(night, 1, failingSince = night))
        val morning = night + 9 * 60 * minute
        assertFalse("the first round of the day isn't back yet", awake(morning, 1, failingSince = night))
        assertFalse("and then it works", awake(morning + 2 * minute, 60, failingSince = null))
    }

    @Test
    fun aServerOutOfReachForAnHourIsSaid() {
        val start = 1_000 * minute
        assertFalse(awake(start, 59, failingSince = start))
        assertTrue(awake(start + 59 * minute, 1, failingSince = start))
    }

    @Test
    fun aPhonePickedUpForAMinuteAtATimeHearsOfItToo() {
        val start = 1_000 * minute
        val said = (0 until 12).map { awake(start + it * 20 * minute, 1, failingSince = start) }
        assertFalse(said[2])
        assertTrue(said.last())
    }

    @Test
    fun anotherSpellCountsFromItsOwnStart() {
        val start = 1_000 * minute
        assertTrue(awake(start, 61, failingSince = start))
        val again = start + 62 * minute
        assertFalse(awake(again, 59, failingSince = again))
    }
}
