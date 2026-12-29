package com.xern.xrnrule.app.data

import com.xern.xrnrule.app.ui.limited
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.PersistPort
import com.xern.xrnrule.domain.Telemetry
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId

/** [WorldStore.settled]: what the syncs and the habit app's links follow. */
class SettledWorldTest {
    private var mono = 0L
    private val clock = object : Clock {
        override fun nowMonotonicMs() = mono
        override fun nowWallMs() = 1_800_000_000_000L + mono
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

    @Test
    fun aMinuteOfUseIsNoNewsAndAChangeIs() {
        val phone = World(blocks = listOf(limited("feeds", minutes = 1)), deviceKind = DeviceKind.PHONE)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val store = WorldStore(
            BlockEngine(),
            object : PersistPort {
                override fun loadWorld() = phone
                override fun save(world: World) = Unit
            },
            NoTelemetry, clock, scope,
        )
        runBlocking {
            store.dispatchAndGet(BlockEvent.BootOrColdStart)
            store.dispatchAndGet(BlockEvent.ForegroundChanged("com.example.feeds"))
            var every = 0
            var news = 0
            scope.launch { store.world.collect { every++ } }
            scope.launch { store.settled.collect { news++ } }
            every = 0
            news = 0
            suspend fun seconds(n: Int) = repeat(n) {
                mono += 1_000
                store.dispatchAndGet(BlockEvent.Tick)
            }
            seconds(59)
            assertEquals("a second of use", listOf(59, 0), listOf(every, news))
            seconds(1)
            assertEquals("the limit reached", setOf("com.example.feeds"), store.settled.value.appliedShield.blockedPackages)
            assertEquals(1, news)
            store.edit { w -> w.copy(blocks = w.blocks + limited("news")) }
            assertEquals("a block made", 2, store.settled.value.blocks.size)
            assertEquals(2, news)
        }
        scope.cancel()
    }
}
