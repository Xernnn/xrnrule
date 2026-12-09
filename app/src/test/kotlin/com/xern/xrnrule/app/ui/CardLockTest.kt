package com.xern.xrnrule.app.ui

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockLock
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import org.junit.Assert.assertEquals
import org.junit.Test

/** The block card's menu: Lock 1 day, 7 days, 30 days (I39), only what ends later than the lock it has. */
class CardLockTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_800_000_000_000L
    private val block = Block(id = "b", name = "B", trigger = Trigger(TriggerType.CHECKLIST, 1, TriggerUnit.ITEMS))

    @Test
    fun theMenuOffersOnlyLocksThatEndLater() {
        assertEquals(listOf(day, 7 * day, 30 * day), cardLockChoices(block, now))
        assertEquals(listOf("1 day", "7 days", "30 days"), cardLockChoices(block, now).map(::lockDaysLabel))
        val weekLeft = block.copy(lock = BlockLock(untilWall = now + 7 * day, setAtWall = now))
        assertEquals(listOf(30 * day), cardLockChoices(weekLeft, now))
        assertEquals(listOf(7 * day, 30 * day), cardLockChoices(weekLeft, now + 2 * day))
        val over = block.copy(lock = BlockLock(untilWall = now - 1, setAtWall = now - day))
        assertEquals(3, cardLockChoices(over, now).size)
        val year = block.copy(lock = BlockLock(untilWall = now + 365 * day, setAtWall = now))
        assertEquals(emptyList<Long>(), cardLockChoices(year, now))
    }
}
