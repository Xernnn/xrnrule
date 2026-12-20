package com.xern.xrnrule.app.ui

import com.xern.xrnrule.app.data.WorldStore
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.PersistPort
import com.xern.xrnrule.domain.RuleChange
import com.xern.xrnrule.domain.Telemetry
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.time.LocalDateTime
import java.time.ZoneId

/** A [WorldStore] in memory at a set time, for the screens' rules: edits are made at once. */
internal class TestStore(world: World, hour: Int = 10) {
    val now: Long = LocalDateTime.of(2026, 11, 19, hour, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli() // a Thursday
    val clock: Clock = object : Clock {
        override fun nowMonotonicMs() = 100_000_000L
        override fun nowWallMs() = now
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    /** What was logged about the rules, as "what id". */
    val logged = ArrayList<String>()

    private val telemetry = object : Telemetry {
        override fun onBlockedImpression(pkg: String, atWallMs: Long) = Unit
        override fun onSiteBlocked(host: String, atWallMs: Long) = Unit
        override fun onHabitCompleted(blockId: String, atWallMs: Long) = Unit
        override fun onUnlockConsumed(blockId: String, ms: Long, atWallMs: Long, startedAtWall: Long) = Unit
        override fun onMinutesBought(blockIds: Set<String>, ms: Long, atWallMs: Long) = Unit
        override fun onBreakTaken(ms: Long, atWallMs: Long) = Unit
        override fun onRuleChanged(change: RuleChange, atWallMs: Long) {
            logged += "${change.what} ${change.blockId}"
        }
    }

    val store = WorldStore(
        BlockEngine(),
        object : PersistPort {
            override fun loadWorld() = world
            override fun save(world: World) = Unit
        },
        telemetry, clock, CoroutineScope(Dispatchers.Unconfined),
    )
    val world: World get() = store.world.value
}

/** A block with a daily limit of [minutes]. */
internal fun limited(id: String, apps: Set<String> = setOf("com.example.$id"), sites: Set<String> = emptySet(), minutes: Long = 30) = Block(
    id, id, targetPackages = apps, targetSites = sites, trigger = Trigger(TriggerType.CHECKLIST, 1, TriggerUnit.ITEMS),
    mode = BlockMode.ALLOWANCE, dailyAllowanceMs = minutes * 60_000,
)
