package com.xern.xrnrule.app.ui

import com.xern.xrnrule.app.data.WorldStore
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Lockdown
import com.xern.xrnrule.domain.PersistPort
import com.xern.xrnrule.domain.Telemetry
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** Deleting a block, confirmed: judged as the block is at the confirm (§2.3). */
class DeleteGuardTest {
    private object TestClock : Clock {
        override fun nowMonotonicMs() = 10_000_000L
        override fun nowWallMs() = 1_800_000_000_000L
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private object NoTelemetry : Telemetry {
        override fun onBlockedImpression(pkg: String, atWallMs: Long) = Unit
        override fun onSiteBlocked(host: String, atWallMs: Long) = Unit
        override fun onHabitCompleted(blockId: String, atWallMs: Long) = Unit
        override fun onUnlockConsumed(blockId: String, ms: Long, atWallMs: Long, startedAtWall: Long) = Unit
        override fun onMinutesBought(blockIds: Set<String>, ms: Long, atWallMs: Long) = Unit
        override fun onBreakTaken(ms: Long, atWallMs: Long) = Unit
    }

    private val lockdown = Block(
        "d", "Deep work", targetPackages = setOf("com.example.game"), trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
        mode = BlockMode.LOCKDOWN, lockdownMs = 60 * 60_000L,
    )

    private fun store(world: World) = WorldStore(
        BlockEngine(),
        object : PersistPort {
            override fun loadWorld() = world
            override fun save(world: World) = Unit
        },
        NoTelemetry, TestClock, CoroutineScope(Dispatchers.Unconfined),
    )

    @Test
    fun anIdleLockdownGoesAtOnce() {
        val store = store(World(blocks = listOf(lockdown)))
        var done = false
        assertNull(deleteNowOrGuard(store, "d", hardcore = false) { done = true })
        assertTrue(done)
        assertTrue(store.world.value.blocks.isEmpty())
    }

    @Test
    fun aLockdownStartedWhileTheDialogWasUpWaitsLikeAnyLoosening() {
        // The dialog came up for an idle lockdown, so no wait; the laptop started it meanwhile,
        // and Delete then took the running lockdown away at once.
        val running = World(
            blocks = listOf(lockdown),
            lockdowns = mapOf("d" to Lockdown("d", TestClock.nowMonotonicMs() - 60_000, TestClock.nowWallMs() - 60_000, lockdown.lockdownMs)),
        )
        val store = store(running)
        val request = deleteNowOrGuard(store, "d", hardcore = false) {}
        assertNotNull(request)
        assertEquals(listOf("d"), request!!.blockIds)
        assertEquals("not deleted before the wait", listOf("d"), store.world.value.blocks.map { it.id })
    }
}
