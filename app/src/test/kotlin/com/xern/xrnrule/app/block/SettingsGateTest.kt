package com.xern.xrnrule.app.block

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockLock
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.Devices
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings behind a wait while a block is locked (I39, I50): Force stop and Usage access are in there. */
class SettingsGateTest {
    private val now = 1_800_000_000_000L
    private val month = 30 * 24 * 60 * 60_000L

    private fun block(id: String, lockedFor: Long?, enabled: Boolean = true, devices: Devices = Devices.BOTH) = Block(
        id = id,
        name = id,
        targetPackages = setOf("com.example.game"),
        trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
        mode = BlockMode.SCHEDULE,
        enabled = enabled,
        devices = devices,
        lock = lockedFor?.let { BlockLock(untilWall = now + it, setAtWall = now - 60_000) },
    )

    @Test
    fun settingsWaitWhileABlockHeldHereIsLocked() {
        // A force-stop, or Usage access switched off, stopped every block, a month-long lock too.
        val world = World(
            deviceKind = DeviceKind.PHONE,
            blocks = listOf(
                block("locked", month), block("free", null), block("ran out", -1),
                block("off", month, enabled = false), block("laptop", month, devices = Devices.LAPTOP),
            ),
        )
        // Off counts while it's locked: it can come back on by itself (I58), and it can't be deleted.
        assertEquals(listOf("locked", "off"), SettingsGate.lockedBy("com.android.settings", world, now).map { it.id })
        assertEquals(listOf("locked", "off"), SettingsGate.lockedBy("com.miui.securitycenter", world, now).map { it.id })
        assertTrue("any other app opens as ever", SettingsGate.lockedBy("com.example.notes", world, now).isEmpty())
        assertTrue("and Settings once the lock has run out", SettingsGate.lockedBy("com.android.settings", world, now + month).isEmpty())
    }

    @Test
    fun theWaitIsSixtySecondsThenSettingsIsOpenForAWhile() {
        val wait = SettingsWait(waitMs = 60_000, graceMs = 5 * 60_000)
        var t = 1_000L
        assertTrue(wait.shows(guarded = true, t))
        assertEquals(60_000L, wait.leftMs(t))
        t += 59_000
        assertTrue(wait.shows(guarded = true, t))
        assertFalse("not before the wait is over", wait.goAhead(t))
        // Leaving Settings starts it over.
        assertFalse(wait.shows(guarded = false, t))
        t += 2_000
        assertTrue(wait.shows(guarded = true, t))
        assertEquals(60_000L, wait.leftMs(t))
        t += 60_000
        assertTrue(wait.goAhead(t))
        assertFalse("open for five minutes", wait.shows(guarded = true, t + 4 * 60_000))
        assertTrue("then the wait again", wait.shows(guarded = true, t + 5 * 60_000))
        // Never locked out: however long the lock, the wait ends.
        assertTrue(wait.goAhead(t + 6 * 60_000))
    }
}
