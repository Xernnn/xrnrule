package com.xern.xrnrule.app.block

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.Devices
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Quick Settings tile's lockdowns (I21). */
class LockdownTileTest {
    private fun lockdown(id: String, enabled: Boolean = true, devices: Devices = Devices.BOTH) = Block(
        id = id,
        name = id,
        targetPackages = setOf("com.example.game"),
        trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
        mode = BlockMode.LOCKDOWN,
        lockdownMs = 60 * 60_000L,
        enabled = enabled,
        devices = devices,
    )

    @Test
    fun theTileStartsOnlyThisPhonesLockdownsThatAreTurnedOn() {
        // A block turned off blocks nothing: its lockdown, started from the tile, showed an hour
        // left on the tile while every app it names stayed open.
        val world = World(
            deviceKind = DeviceKind.PHONE,
            blocks = listOf(lockdown("on"), lockdown("off", enabled = false), lockdown("laptop", devices = Devices.LAPTOP)),
        )
        assertEquals(listOf("on"), tileLockdowns(world).map { it.id })
    }
}
