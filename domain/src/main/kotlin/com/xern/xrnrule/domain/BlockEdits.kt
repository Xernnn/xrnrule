package com.xern.xrnrule.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Which edits make a block easier to get past (contract §2.3). The app asks for the guard —
 * a wait, or the hardcore password — before applying one; edits that only make a block
 * stricter go through at once.
 */
object BlockEdits {

    /** Whether replacing [old] with [new] loosens the block in any way. */
    fun loosens(old: Block, new: Block): Boolean {
        return !new.targetPackages.containsAll(old.targetPackages) ||
            !new.targetSites.containsAll(old.targetSites) ||
            !new.targetDesktopApps.containsAll(old.targetDesktopApps) ||
            (old.enabled && !new.enabled) ||
            (old.enforcementTier == EnforcementTier.HARDCORE && new.enforcementTier == EnforcementTier.SOFT) ||
            rulesLoosen(old, new) ||
            allowanceLoosens(old, new) ||
            !old.exceptSites.containsAll(new.exceptSites) || // I31: a new exception opens a host
            (!old.perDevice && new.perDevice) || // I33: each device gets the whole limit
            (!old.selfPaced && new.selfPaced) || // I41: an unlock spread over the day
            !new.devices.covers(old.devices) || // I42: a device it no longer holds on
            new.lockdownMs < old.lockdownMs ||
            (new.lock?.untilWall ?: 0) < (old.lock?.untilWall ?: 0) || // I39: a shorter lock
            hoursLoosen(old, new) ||
            // A SCHEDULE block's schedule is its hours, just compared; elsewhere it's when the rules hold.
            (old.mode != BlockMode.SCHEDULE && new.mode != BlockMode.SCHEDULE && schedulesLoosen(old.schedule, new.schedule))
    }

    /**
     * I44: going from one mix of rules to another. Rules may be added, but a habit is a way past a
     * limit that comes first, a limit put first is free minutes, and a habit block's own unlock
     * settings only count while it stays one.
     */
    private fun rulesLoosen(old: Block, new: Block): Boolean {
        val oldHabit = old.mode == BlockMode.HABIT
        val newHabit = new.mode == BlockMode.HABIT
        if (old.mode == BlockMode.LOCKDOWN || new.mode == BlockMode.LOCKDOWN) return new.mode != old.mode
        if (oldHabit && !newHabit) return true
        if (!oldHabit && newHabit) return old.hasLimit && new.limitComesFirst
        if (!oldHabit) return false
        val oldTimer = old.trigger.type == TriggerType.TIMER || old.trigger.type == TriggerType.COMBINED
        // I11: a checklist's "all of them" asks for more than any number of them.
        fun items(amount: Long) = if (amount == Defaults.ALL_ITEMS) Long.MAX_VALUE else amount
        return new.trigger.type != old.trigger.type ||
            (oldTimer && new.trigger.requiredAmount < old.trigger.requiredAmount) ||
            (!oldTimer && items(new.trigger.requiredAmount) < items(old.trigger.requiredAmount)) ||
            (old.trigger.combineMode == CombineMode.AND && new.trigger.combineMode == CombineMode.OR) ||
            new.trigger.habitPackages != old.trigger.habitPackages ||
            new.reward.unlockDurationMs > old.reward.unlockDurationMs ||
            new.reward.creditTtlMs > old.reward.creditTtlMs ||
            (new.limitComesFirst && !old.limitComesFirst) // free minutes it didn't have
    }

    /** I44: the hours a block blocks outright: its [Block.blockedHours], or a SCHEDULE block's schedule. */
    private fun hours(block: Block): Schedule? =
        if (block.mode == BlockMode.SCHEDULE) block.schedule else block.blockedHours

    private fun hoursLoosen(old: Block, new: Block): Boolean {
        val before = hours(old) ?: return false
        val after = hours(new) ?: return true
        return schedulesLoosen(before, after)
    }

    /**
     * I6, §2.3: the other blocks in [world] that saving [new] over [old] (null: a new block) makes
     * easier to get past. Any HABIT block that is UNLOCKED opens its targets for every HABIT block
     * on them, so one sharing a target with another is a second way past that one: made, given
     * one of its targets or another device, or made easier ([loosened]: its settings, checklist or
     * habit) while sharing one. The save goes through their guard too, and a lock refuses it (I39).
     */
    fun opens(world: World, old: Block?, new: Block, loosened: Boolean = old != null && loosens(old, new)): List<Block> {
        if (new.mode != BlockMode.HABIT) return emptyList()
        val was = old?.takeIf { it.mode == BlockMode.HABIT && !loosened && it.devices.covers(new.devices) }
        return world.blocks.filter { other ->
            if (other.id == new.id || other.mode != BlockMode.HABIT) return@filter false
            val reach = reach(new, other)
            reach.isNotEmpty() && (was == null || !reach(was, other).containsAll(reach))
        }
    }

    /**
     * I6: what of [other]'s targets [block]'s unlock opens: the phone packages and the laptop apps
     * both block (each device's apart, I29), and its sites one of [block]'s is on or under.
     */
    private fun reach(block: Block, other: Block): Set<String> {
        val anywhere = block.devices == Devices.BOTH || other.devices == Devices.BOTH || block.devices == other.devices // I42
        if (!anywhere) return emptySet()
        val sites = other.targetSites.filter { site -> block.targetSites.any { Sites.matches(it, site) || Sites.matches(site, it) } }
        return (block.targetPackages intersect other.targetPackages).mapTo(mutableSetOf()) { "app:$it" } +
            (block.targetDesktopApps intersect other.targetDesktopApps).map { "desk:$it" } + sites.map { "site:$it" }
    }

    /** I39: whether [block]'s settings are locked at [nowWall]. */
    fun locked(block: Block, nowWall: Long): Boolean = block.lock.let { it != null && nowWall < it.untilWall }

    /**
     * I55: whether an unlock of [block] from another device has to be backed on the phone: the block
     * is HARDCORE or locked, or its unlock opens one that is (I6) among [blocks]. Anywhere else a
     * forged unlock is no easier than the plain way past the block, turning it off after the wait.
     */
    fun guarded(blocks: List<Block>, block: Block, nowWall: Long): Boolean {
        fun firm(b: Block) = b.enforcementTier == EnforcementTier.HARDCORE || locked(b, nowWall)
        return firm(block) || opens(World(blocks = blocks), null, block).any(::firm)
    }

    /** I39: the longest lock still running among [blockIds] in [world], or null if none is. */
    fun lockedBy(world: World, blockIds: Collection<String>, nowWall: Long): Block? =
        blockIds.mapNotNull { world.block(it) }.filter { locked(it, nowWall) }.maxByOrNull { it.lock!!.untilWall }

    /**
     * [after], a structural edit of [before] (§2.3), with each block it changed stamped at
     * [nowWall], so the later edit wins on another device (§2.4): [Block.editedAtWall] when its own
     * settings changed, [Block.checklistEditedAtWall] when its checklist did. A tick, or anything
     * else an item records about use, is no change to the checklist. A shared setting it changed
     * holds over a loosening of the same one still waiting here (I57).
     */
    fun stamped(before: World, after: World, nowWall: Long): World {
        val old = before.blocks.associateBy { it.id }
        return after.copy(blocks = after.blocks.map { b ->
            val was = old[b.id]
            val settings = was == null || was.copy(state = b.state, editedAtWall = b.editedAtWall, checklistEditedAtWall = b.checklistEditedAtWall) != b
            val checklist = was == null || checklistConfig(before.items(b.id)) != checklistConfig(after.items(b.id))
            b.copy(
                editedAtWall = if (settings) nowWall else b.editedAtWall,
                checklistEditedAtWall = if (checklist) nowWall else b.checklistEditedAtWall,
            )
        }).withSettingsMadeHere(before)
    }

    private val blockJson = Json { encodeDefaults = true }

    /**
     * [edited], a form saved over [old], applied to [current], the block as it is by the time it
     * goes through (after the 60 s wait, §2.3): only what the form changed. A site or an app is
     * taken off or added as the form did; any other setting is the form's where the form changed
     * it, and stays as it is now where it didn't. So what the other device added or tightened
     * during the wait stays: its site doesn't go without a wait of its own, its lower limit isn't
     * put back up.
     */
    fun rebased(old: Block, edited: Block, current: Block): Block {
        fun tree(b: Block) = blockJson.encodeToJsonElement(Block.serializer(), b)
        fun merge(was: JsonElement?, made: JsonElement?, now: JsonElement?): JsonElement? = when {
            made == was -> now
            was is JsonObject && made is JsonObject && now is JsonObject ->
                JsonObject((was.keys + made.keys + now.keys).associateWith { k -> merge(was[k], made[k], now[k]) }.filterValues { it != null }.mapValues { it.value!! })
            else -> made
        }
        val merged = blockJson.decodeFromJsonElement(Block.serializer(), merge(tree(old), tree(edited), tree(current))!!)
        fun Set<String>.moved(was: Set<String>, made: Set<String>) = this - (was - made) + (made - was)
        return merged.copy(
            targetPackages = current.targetPackages.moved(old.targetPackages, edited.targetPackages),
            targetSites = current.targetSites.moved(old.targetSites, edited.targetSites),
            targetDesktopApps = current.targetDesktopApps.moved(old.targetDesktopApps, edited.targetDesktopApps),
            exceptSites = current.exceptSites.moved(old.exceptSites, edited.exceptSites),
        )
    }

    /**
     * The checklist [made] by a form opened on [was], applied to [now], the checklist as it is by
     * the time it goes through (§2.3), as [rebased] does for the block: an item the form added is
     * added, one it took off goes, one it changed is the form's (ticks and spending as they are
     * now); an item added elsewhere meanwhile stays, and one taken off elsewhere stays gone.
     */
    fun rebasedItems(was: List<ChecklistItem>, made: List<ChecklistItem>, now: List<ChecklistItem>): List<ChecklistItem> {
        val before = was.associateBy { it.id }
        val current = now.associateBy { it.id }
        val madeIds = made.mapTo(mutableSetOf()) { it.id }
        val kept = made.mapNotNull { item ->
            val old = before[item.id] ?: return@mapNotNull item // added by the form
            val there = current[item.id] ?: return@mapNotNull null // taken off elsewhere
            if (checklistConfig(listOf(old)) == checklistConfig(listOf(item))) there
            else item.copy(done = there.done, doneAtMonotonic = there.doneAtMonotonic, spentEpochDay = there.spentEpochDay, spentAmount = there.spentAmount)
        }
        val elsewhere = now.filter { it.id !in before && it.id !in madeIds }
        return (kept + elsewhere).mapIndexed { i, item -> if (item.order == i) item else item.copy(order = i) }
    }

    /** [items] as set up, by id: without the ticks and spending that change with use. */
    fun checklistConfig(items: List<ChecklistItem>): Map<String, ChecklistItem> =
        items.associate { it.id to it.copy(done = false, doneAtMonotonic = null, spentEpochDay = null, spentAmount = 0) }

    /** I39: what a block card's menu offers to lock a block for, in days. */
    val LOCK_DAYS: List<Int> = listOf(1, 7, 30)

    /**
     * I39: [blockId] locked until [nowWall] + [lengthMs], set at [nowWall]. Locking only tightens:
     * null when that would end no later than the lock the block has (a longer one set meanwhile,
     * on this device or another, stays), when the length isn't above 0, or when there is no such
     * block. The phone's lock dialog and both block cards lock through this.
     */
    fun lockFor(world: World, blockId: String, nowWall: Long, lengthMs: Long): World? {
        if (lengthMs <= 0) return null
        val block = world.block(blockId) ?: return null
        val end = nowWall + lengthMs
        if (end <= (block.lock?.untilWall ?: Long.MIN_VALUE)) return null
        return world.copy(blocks = world.blocks.map { if (it.id == blockId) it.copy(lock = BlockLock(end, nowWall)) else it })
    }

    /** I40: emergency unlocks still to use, on every device together. */
    fun emergencyLeft(world: World): Int = (Defaults.EMERGENCY_UNLOCKS - world.emergencyLog.size).coerceAtLeast(0)

    /**
     * I40: ends [blockId]'s lock now and logs it, or null when the block isn't locked or all
     * [Defaults.EMERGENCY_UNLOCKS] are used. The edit it was for still goes through the guard.
     */
    fun emergencyUnlock(world: World, blockId: String, nowWall: Long): World? {
        val block = world.block(blockId)?.takeIf { locked(it, nowWall) } ?: return null
        if (emergencyLeft(world) == 0) return null
        return world.copy(
            blocks = world.blocks.map { if (it.id == block.id) it.copy(lock = BlockLock(nowWall, nowWall)) else it },
            emergencyLog = world.emergencyLog + ("${block.id}@$nowWall" to nowWall),
        )
    }

    /**
     * I19/I32: no limit any more (a mode without one, whatever its numbers still say), a bigger
     * daily limit (0 or less is none at all), a longer row, or a shorter break.
     */
    private fun allowanceLoosens(old: Block, new: Block): Boolean {
        fun bigger(o: Long, n: Long) = o > 0 && (n <= 0L || n > o)
        return (old.hasLimit && !new.hasLimit) ||
            bigger(old.dailyAllowanceMs, new.dailyAllowanceMs) ||
            bigger(old.opensPerDay.toLong(), new.opensPerDay.toLong()) || // I52
            new.openWaitS < old.openWaitS || // I53
            (old.hasRowRule && (!new.hasRowRule || new.sessionMs > old.sessionMs || new.sessionBreakMs < old.sessionBreakMs))
    }

    /**
     * Fewer days, or any change to the main window, can free a moment that used to be blocked;
     * so can dropping or changing one of the other windows (I30). Adding windows only tightens.
     */
    private fun schedulesLoosen(old: Schedule, new: Schedule): Boolean =
        !new.activeDays.containsAll(old.activeDays) || new.activeWindow != old.activeWindow ||
            !new.moreWindows.containsAll(old.moreWindows)

    /**
     * [block] with the numbers below zero no form makes read as what they mean, as [loosens] reads
     * them: no daily limit, no opens rule, and a lockdown, an unlock or a wait timer of no length.
     * They only come in decoded (another device's form, an old build, a copy edited on the server),
     * so they are put right there and in the merge, and the engine never meets one: an unlock of
     * negative length, once redeemed, made the sweep throw on every event.
     */
    fun sane(block: Block): Block {
        val timer = block.trigger.type != TriggerType.CHECKLIST // a checklist's -1 is "all of them"
        return block.copy(
            dailyAllowanceMs = block.dailyAllowanceMs.coerceAtLeast(0),
            opensPerDay = block.opensPerDay.coerceAtLeast(0),
            lockdownMs = block.lockdownMs.coerceAtLeast(0),
            reward = block.reward.copy(unlockDurationMs = block.reward.unlockDurationMs.coerceAtLeast(0)),
            trigger = if (timer) block.trigger.copy(requiredAmount = block.trigger.requiredAmount.coerceAtLeast(0)) else block.trigger,
        )
    }

    /** [sane] for every block of [world], and no credit or unlock of negative length in it. */
    fun sane(world: World): World = world.copy(
        blocks = world.blocks.map(::sane),
        credits = world.credits.mapValues { (_, c) -> c.copy(amountMs = c.amountMs.coerceAtLeast(0)) },
        sessions = world.sessions.mapValues { (_, s) -> s.copy(durationMs = s.durationMs.coerceAtLeast(0)) },
    )

    /**
     * §2.3: a habit some block asks for ([World.blocksUsing]) gets easier: a smaller unlock's worth
     * (I36), another kind, or a check due less often (Loop fills in more days by itself). Deleting
     * one doesn't loosen: its items stay and can't be done any more.
     */
    fun habitLoosens(old: Habit, new: Habit): Boolean {
        if (new.kind != old.kind) return true
        val before = old.unlockUnit
        val after = new.unlockUnit
        if (after != null && (before == null || after < before)) return true
        return !new.numerical && new.frequency < old.frequency
    }

    /** I34: changes to the override settings that make buying minutes easier. */
    fun settingsLoosen(old: Settings, new: Settings): Boolean =
        Sites.normalizePhrase(new.overridePhrase).length < Sites.normalizePhrase(old.overridePhrase).length ||
            new.overrideWaitMs < old.overrideWaitMs ||
            new.overrideGrantMs > old.overrideGrantMs ||
            new.overridesPerDay > old.overridesPerDay ||
            new.dailyCapMs > old.dailyCapMs ||
            (old.blockOtherBrowsers && !new.blockOtherBrowsers) // I49

    /**
     * [new] with every change [settingsLoosen] counts as a loosening against [old] taken back:
     * what a copy written by hand may hold but not skip the wait with (§2.3).
     */
    fun settingsNoLooserThan(old: Settings, new: Settings): Settings = new.copy(
        overridePhrase = if (settingsLoosen(old, old.copy(overridePhrase = new.overridePhrase))) old.overridePhrase else new.overridePhrase,
        overrideWaitMs = maxOf(old.overrideWaitMs, new.overrideWaitMs),
        overrideGrantMs = minOf(old.overrideGrantMs, new.overrideGrantMs),
        overridesPerDay = minOf(old.overridesPerDay, new.overridesPerDay),
        dailyCapMs = minOf(old.dailyCapMs, new.dailyCapMs),
        blockOtherBrowsers = old.blockOtherBrowsers || new.blockOtherBrowsers,
    )

    /**
     * [made], a settings form saved over [was], applied to [now], the settings as they are by the
     * time it goes through (§2.3), as [rebased] does for a block: only what the form changed. The
     * rest stays as it is now, so what another device tightened during the wait isn't put back.
     */
    fun settingsRebased(was: Settings, made: Settings, now: Settings): Settings {
        fun <T> pick(field: (Settings) -> T): T = if (field(made) != field(was)) field(made) else field(now)
        return Settings(
            dailyCapMs = pick(Settings::dailyCapMs),
            skewToleranceMs = pick(Settings::skewToleranceMs),
            unlockWarningMs = pick(Settings::unlockWarningMs),
            overridePhrase = pick(Settings::overridePhrase),
            overrideWaitMs = pick(Settings::overrideWaitMs),
            overrideGrantMs = pick(Settings::overrideGrantMs),
            overridesPerDay = pick(Settings::overridesPerDay),
            showClock = pick(Settings::showClock),
            blockOtherBrowsers = pick(Settings::blockOtherBrowsers),
        )
    }

    /**
     * Whether loosening a block's own settings needs the guard right now. Only a lockdown that
     * isn't running is inert; everything else is either blocking or about to. A locked block
     * (I39) always does: the guard then refuses until the lock ends.
     */
    fun guardNeeded(engine: BlockEngine, world: World, block: Block, clock: Clock): Boolean {
        val current = world.block(block.id) ?: block // a caller may hold a copy from before a lock
        return locked(current, clock.nowWallMs()) ||
            !(current.mode == BlockMode.LOCKDOWN && engine.lockdownRemainingMs(world, current.id, clock) == 0L)
    }
}
