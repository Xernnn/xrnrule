package com.xern.xrnrule.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Instant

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
            !new.targetCategories.containsAll(old.targetCategories) || // I67
            idleUntil(new) > idleUntil(old) || // I58, I63
            (old.enforcementTier == EnforcementTier.HARDCORE && new.enforcementTier == EnforcementTier.SOFT) ||
            rulesLoosen(old, new) ||
            allowanceLoosens(old, new) ||
            !old.exceptSites.containsAll(new.exceptSites) || // I31: a new exception opens a host
            (!old.perDevice && new.perDevice) || // I33: each device gets the whole limit
            (!old.selfPaced && new.selfPaced) || // I41: an unlock spread over the day
            !new.devices.covers(old.devices) || // I42: a device it no longer holds on
            new.lockdownMs < old.lockdownMs ||
            (new.lock?.untilWall ?: 0) < (old.lock?.untilWall ?: 0) || // I39: a shorter lock
            old.lockHours?.let { new.lockHours == null || schedulesLoosen(it, new.lockHours) } == true || // I60
            hoursLoosen(old, new) ||
            (old.everything && (!new.everything || !old.exceptApps.containsAll(new.exceptApps))) || // I70
            !old.freeChannels.containsAll(new.freeChannels) || // I71
            new.finishVideoMs > old.finishVideoMs || // I72
            (new.bank && !old.bank) || // I74
            (old.followFocus && !new.followFocus) || (old.followBed && !new.followBed) || // I76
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
        return schedulesLoosen(before, after) || new.windDownMs > old.windDownMs // I66
    }

    /** Until when [block] holds nothing: 0 in force, its return while off for a while, else no end (I58, I63). */
    private fun idleUntil(block: Block): Long = when {
        block.inForce -> 0
        block.watchSinceWall > 0 || block.offUntilWall <= 0 -> Long.MAX_VALUE
        else -> block.offUntilWall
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
     * both name (each device's apart, I29), the kinds both name (I67: a kind never opens what
     * another block names as an app, [World.opensFor]), its sites one of [block]'s is on or under,
     * and, both on everything (I70), all else they cover.
     */
    private fun reach(block: Block, other: Block): Set<String> {
        val anywhere = block.devices == Devices.BOTH || other.devices == Devices.BOTH || block.devices == other.devices // I42
        if (!anywhere) return emptySet()
        val sites = other.targetSites.filter { site -> block.targetSites.any { Sites.matches(it, site) || Sites.matches(site, it) } }
        return (block.targetPackages intersect other.targetPackages).mapTo(mutableSetOf()) { "app:$it" } +
            (block.targetCategories intersect other.targetCategories).map { "kind:$it" } +
            (block.targetDesktopApps intersect other.targetDesktopApps).map { "desk:$it" } + sites.map { "site:$it" } +
            listOfNotNull("all".takeIf { block.everything && other.everything })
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
     * holds over a loosening of the same one still waiting here (I57). A block turned off gets when
     * (I58), and what got easier goes into the log the next wait goes by (I62).
     */
    fun stamped(before: World, after: World, nowWall: Long): World {
        val old = before.blocks.associateBy { it.id }
        val eased = eased(before, after).mapTo(linkedSetOf()) { "$it@$nowWall" }
        if (settingsLoosen(before.settings, after.settings)) eased += "$SETTINGS@$nowWall"
        return after.copy(loosenLog = after.loosenLog + eased.associateWith { nowWall }, blocks = after.blocks.map { made ->
            val was = old[made.id]
            val b = when {
                made.enabled -> if (made.offUntilWall == 0L && made.offAtWall == 0L) made else made.copy(offUntilWall = 0, offAtWall = 0)
                was?.enabled != false -> made.copy(offAtWall = nowWall)
                else -> made
            }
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
     * taken off or added as the form did, and so are hours and limits of their own (I30, I64; a
     * limit by what it's for); any other setting is the form's where the form changed it, and stays
     * as it is now where it didn't. So what the other device added or tightened during the wait
     * stays: its site doesn't go without a wait of its own, its lower limit isn't put back up.
     */
    fun rebased(old: Block, edited: Block, current: Block): Block {
        fun tree(b: Block) = blockJson.encodeToJsonElement(Block.serializer(), b)
        fun merge(was: JsonElement?, made: JsonElement?, now: JsonElement?): JsonElement? = when {
            made == was -> now
            now == was -> made
            was is JsonArray && made is JsonArray && now is JsonArray ->
                JsonArray(now.filter { it in made || it !in was } + made.filter { it !in was && it !in now })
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
            targetCategories = current.targetCategories.moved(old.targetCategories, edited.targetCategories),
            exceptSites = current.exceptSites.moved(old.exceptSites, edited.exceptSites),
            exceptApps = current.exceptApps.moved(old.exceptApps, edited.exceptApps), // I70
            freeChannels = current.freeChannels.moved(old.freeChannels, edited.freeChannels), // I71
            caps = rebasedCaps(old.caps, edited.caps, current.caps),
        )
    }

    /**
     * I64: [now]'s limits with what [made] changed of [was]: each by its targets, so one set
     * meanwhile stays. One whose targets the form changed, but not its minutes, has the minutes it
     * has by now.
     */
    private fun rebasedCaps(was: List<TargetCap>, made: List<TargetCap>, now: List<TargetCap>): List<TargetCap> {
        if (made == was || now == was) return if (made == was) now else made
        fun List<TargetCap>.byTargets() = groupBy { it.keys }.mapValues { (_, same) -> same.minBy { it.ms } }
        val (before, form, current) = listOf(was.byTargets(), made.byTargets(), now.byTargets())
        val kept = current.mapNotNull { (keys, cap) -> if (form[keys] == before[keys]) cap else form[keys] }
        val regrouped = before.filterKeys { it !in form }
        return kept + form.filter { (keys, cap) -> keys !in current && cap != before[keys] }.map { (keys, cap) ->
            val same = regrouped.filter { (was, old) -> old.ms == cap.ms && was.any { it in keys } }.keys.mapNotNull { current[it]?.ms }
            same.minOrNull()?.let { cap.copy(ms = it) } ?: cap
        }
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
            dailyLoosens(old, new) ||
            // I64: a group gone, split, or with more minutes. Its use goes by target, so a new one starts where it was.
            old.caps.any { cap -> new.caps.none { it.ms <= cap.ms && it.keys.containsAll(cap.keys) } } ||
            bigger(old.opensPerDay.toLong(), new.opensPerDay.toLong()) || // I52
            new.openWaitS < old.openWaitS || // I53
            (old.hasRowRule && (!new.hasRowRule || new.sessionMs > old.sessionMs || new.sessionBreakMs < old.sessionBreakMs))
    }

    /**
     * I65: more minutes on any weekday, when the later of the two starts going down or once both
     * have arrived, a slower way down, or yesterday's rest added. Judged by what each allows
     * ([Block.limitOn]) and by days the two blocks name, so no clock is needed and both sides of a
     * merge judge alike.
     */
    private fun dailyLoosens(old: Block, new: Block): Boolean {
        if (old.dailyAllowanceMs <= 0) return false
        if (new.dailyAllowanceMs <= 0) return true
        val from = listOfNotNull(old.stepDown, new.stepDown).maxOfOrNull { it.fromDay } ?: 0
        val far = from + FAR_DAYS
        val week = 0L..6L
        val goingDown = old.stepDown != null && week.any { old.limitOn(from + it) > old.limitOn(far + it) }
        return week.any { new.limitOn(from + it) > old.limitOn(from + it) || new.limitOn(far + it) > old.limitOn(far + it) } ||
            (goingDown && (new.stepDown?.stepMs ?: Long.MAX_VALUE) < old.stepDown!!.stepMs) ||
            (new.carriesOver && !old.carriesOver && !old.perDevice)
    }

    /** I65: far enough ahead for any limit to have gone all the way down, a minute a week from a whole day; whole weeks. */
    private const val FAR_DAYS = 7L * 24 * 60

    /**
     * Whether [new] frees a moment of the week [old] holds (I20, I30). The windows as written say so
     * at once when nothing was taken off; otherwise the minutes they cover do: from 17:00 instead of
     * 18:00 only tightens, and so does one window in place of two that it covers.
     */
    private fun schedulesLoosen(old: Schedule, new: Schedule): Boolean {
        if (new.activeDays.containsAll(old.activeDays) && new.activeWindow == old.activeWindow && new.moreWindows.containsAll(old.moreWindows)) return false
        val covered = Hours.week(new)
        return Hours.week(old).any { minute -> minute !in covered }
    }

    /**
     * §2.4: two edits of one block, made out of touch of each other, taken together: of every rule
     * the stricter of the two, so that neither of them is loosened. Null when there is no such
     * block: other kinds of block, or habits that aren't the same.
     */
    fun strictest(later: Block, earlier: Block): Block? {
        val a = later
        val b = earlier
        if (a.mode != b.mode) return null
        fun least(x: Long, y: Long) = if (x <= 0) y else if (y <= 0) x else minOf(x, y) // 0 is no such rule
        val firm = if (idleUntil(b) < idleUntil(a)) b else a
        val daily = a.dailyAllowanceMs > 0 && b.dailyAllowanceMs > 0
        val allowance = least(a.dailyAllowanceMs, b.dailyAllowanceMs)
        fun on(block: Block, day: Int) = if (block.dailyAllowanceMs <= 0) 0 else block.limitByDay[day] ?: block.dailyAllowanceMs
        val steps = listOfNotNull(a.stepDown, b.stepDown)
        val out = a.copy(
            targetPackages = a.targetPackages + b.targetPackages,
            targetCategories = a.targetCategories + b.targetCategories,
            targetSites = a.targetSites + b.targetSites,
            targetDesktopApps = a.targetDesktopApps + b.targetDesktopApps,
            exceptSites = a.exceptSites intersect b.exceptSites,
            enabled = firm.enabled, offUntilWall = firm.offUntilWall, offAtWall = firm.offAtWall, watchSinceWall = firm.watchSinceWall,
            enforcementTier = maxOf(a.enforcementTier, b.enforcementTier),
            devices = if (a.devices == b.devices) a.devices else Devices.BOTH,
            trigger = a.trigger.copy(
                requiredAmount = when {
                    a.trigger.type != TriggerType.CHECKLIST -> maxOf(a.trigger.requiredAmount, b.trigger.requiredAmount)
                    Defaults.ALL_ITEMS in setOf(a.trigger.requiredAmount, b.trigger.requiredAmount) -> Defaults.ALL_ITEMS
                    else -> maxOf(a.trigger.requiredAmount, b.trigger.requiredAmount)
                },
                combineMode = if (b.trigger.combineMode == CombineMode.AND) CombineMode.AND else a.trigger.combineMode,
            ),
            reward = Reward(minOf(a.reward.unlockDurationMs, b.reward.unlockDurationMs), minOf(a.reward.creditTtlMs, b.reward.creditTtlMs)),
            schedule = Hours.both(a.schedule, b.schedule),
            blockedHours = a.blockedHours?.let { mine -> b.blockedHours?.let { Hours.both(mine, it) } ?: mine } ?: b.blockedHours,
            lockHours = a.lockHours?.let { mine -> b.lockHours?.let { Hours.both(mine, it) } ?: mine } ?: b.lockHours,
            dailyAllowanceMs = allowance,
            limitByDay = (a.limitByDay.keys + b.limitByDay.keys).associateWith { least(on(a, it), on(b, it)) }.filterValues { it != allowance },
            stepDown = if (steps.isEmpty()) null else StepDown(steps.minOf { it.toMs }, steps.maxOf { it.stepMs }, steps.minOf { it.fromDay }),
            carryHalf = a.carryHalf && b.carryHalf || !daily && (if (a.dailyAllowanceMs > 0) a else b).carryHalf,
            sessionMs = least(a.sessionMs, b.sessionMs),
            sessionBreakMs = maxOf(a.sessionBreakMs, b.sessionBreakMs),
            perDevice = a.perDevice && b.perDevice,
            lockdownMs = maxOf(a.lockdownMs, b.lockdownMs),
            selfPaced = a.selfPaced && b.selfPaced,
            // Free minutes first in one, the habit at once in the other: the habit, and those minutes as a limit on it.
            habitFirst = a.habitFirst || b.habitFirst || a.limitComesFirst != b.limitComesFirst,
            opensPerDay = least(a.opensPerDay.toLong(), b.opensPerDay.toLong()).toInt(),
            openWaitS = maxOf(a.openWaitS, b.openWaitS),
            caps = (a.caps + b.caps).groupBy { it.keys }.values.map { same -> same.minBy { it.ms } },
            windDownMs = minOf(a.windDownMs, b.windDownMs),
            // I70: what one on everything leaves free; the other's own apps stay in [Block.targetPackages].
            everything = a.everything || b.everything,
            exceptApps = when {
                a.everything && !b.everything -> a.exceptApps
                b.everything && !a.everything -> b.exceptApps
                else -> a.exceptApps intersect b.exceptApps
            },
            freeChannels = a.freeChannels intersect b.freeChannels, // I71
            finishVideoMs = minOf(a.finishVideoMs, b.finishVideoMs), // I72
            bank = a.bank && b.bank, // I74
            followFocus = a.followFocus || b.followFocus, // I76
            followBed = a.followBed || b.followBed,
        )
        return out.takeIf { !loosens(a.copy(lock = null), it.copy(lock = null)) && !loosens(b.copy(lock = null), it.copy(lock = null)) }
    }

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
            caps = block.caps.filter { it.ms > 0 }, // I64
            limitByDay = block.limitByDay.filter { (day, ms) -> day in 1..7 && ms > 0 }, // I65
            stepDown = block.stepDown?.takeIf { it.stepMs > 0 && it.toMs > 0 },
            windDownMs = block.windDownMs.coerceAtLeast(0),
            finishVideoMs = block.finishVideoMs.coerceAtLeast(0), // I72
            offUntilWall = block.offUntilWall.coerceAtLeast(0),
            watchSinceWall = block.watchSinceWall.coerceAtLeast(0),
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
            (old.blockOtherBrowsers && !new.blockOtherBrowsers) || // I49
            (old.loosenNextDay && !new.loosenNextDay) // I61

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
        loosenNextDay = old.loosenNextDay || new.loosenNextDay,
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
            loosenNextDay = pick(Settings::loosenNextDay),
        )
    }

    /**
     * Whether loosening a block's own settings needs the guard right now. Only a lockdown that
     * isn't running is inert, or a block that only watches (I63); everything else is either blocking
     * or about to. A locked block (I39) always does: the guard then refuses until the lock ends.
     */
    fun guardNeeded(engine: BlockEngine, world: World, block: Block, clock: Clock): Boolean {
        val current = world.block(block.id) ?: block // a caller may hold a copy from before a lock
        return locked(current, clock.nowWallMs()) || !(current.watchSinceWall > 0 ||
            (current.mode == BlockMode.LOCKDOWN && engine.lockdownRemainingMs(world, current.id, clock) == 0L))
    }

    // ---- how long a loosening waits (I61, I62), and what was changed (I59) -------------------

    /** What [World.loosenLog] calls the shared settings. */
    const val SETTINGS = "settings"

    /** I62: whether a loosening at [wall] still makes the next one wait longer at [nowWall]. */
    fun lately(wall: Long, nowWall: Long): Boolean = nowWall - wall < Defaults.LOOSEN_LOG_MS && wall <= nowWall + Defaults.FUTURE_STAMP_MS

    /** I62: how long loosening [blockIds] waits now ([SETTINGS] for the settings): longer for each time one of them was lately. */
    fun loosenWaitMs(world: World, blockIds: Collection<String>, nowWall: Long): Long {
        val ids = blockIds.toSet()
        val times = world.loosenLog.filterValues { lately(it, nowWall) }.keys.map { it.substringBeforeLast('@') }.filter { it in ids }
        val most = times.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
        return Defaults.LOOSEN_WAITS_MS[most.coerceAtMost(Defaults.LOOSEN_WAITS_MS.size - 1)]
    }

    /** Whether [block]'s rules can be loosened without a guard, as [guardNeeded] says where there is an engine to ask. */
    private fun free(world: World, block: Block, nowWall: Long): Boolean = !locked(block, nowWall) &&
        (block.watchSinceWall > 0 || (block.mode == BlockMode.LOCKDOWN && block.id !in world.lockdowns))

    private fun easier(before: World, after: World, was: Block, made: Block?): Boolean =
        made == null || loosens(was, made) || itemsLoosen(before.items(was.id), after.items(was.id))

    /** The blocks the edit from [before] to [after] made easier or took away, and those it opened a way past (I6), by id. */
    private fun eased(before: World, after: World): Set<String> {
        val out = linkedSetOf<String>()
        for (was in before.blocks) if (easier(before, after, was, after.block(was.id)) && !free(before, was, Long.MAX_VALUE)) out += was.id
        for (made in after.blocks) {
            val was = before.block(made.id)
            if (was == made && checklistConfig(before.items(made.id)) == checklistConfig(after.items(made.id))) continue
            opens(before, was, made, was != null && easier(before, after, was, made)).forEach { out += it.id }
        }
        return out
    }

    /** I61: when a loosening put off now takes effect: [Defaults.LOOSEN_HOUR] o'clock the next day, never this one. */
    fun nextMorning(clock: Clock): Long =
        clock.localDate().plusDays(1).atTime(Defaults.LOOSEN_HOUR, 0).atZone(clock.zone()).toInstant().toEpochMilli()

    /**
     * I61: [after], an edit of [before], with what makes a block easier put off until [nextMorning]:
     * such a block, one deleted, and one opening another (I6; a new one too) stay as they were and
     * wait in [World.pendingEdits], a looser setting in [World.pendingSettings]. The rest holds at
     * once. A block already waiting waits for this edit instead.
     */
    fun postponed(before: World, after: World, clock: Clock): World {
        val now = clock.nowWallMs()
        val due = nextMorning(clock)
        var out = after
        for (id in (before.blocks + after.blocks).mapTo(linkedSetOf()) { it.id }) {
            val was = before.block(id)
            val made = after.block(id)
            if (was == made && before.items(id) == after.items(id)) continue
            val loosened = was != null && easier(before, after, was, made)
            val waits = loosened && !free(before, was!!, now) // what holds nothing now is free to change
            if (!waits && (made == null || opens(before, was, made, loosened).all { free(before, it, now) })) continue
            out = out.withBlockOf(before, id).copy(
                pendingEdits = out.pendingEdits + (id to PendingEdit(was, made, before.items(id), after.items(id), now, due)),
            )
        }
        if (settingsLoosen(before.settings, after.settings)) {
            out = out.copy(
                settings = settingsNoLooserThan(before.settings, after.settings),
                pendingSettings = PendingSettings(before.settings, after.settings, due),
            )
        }
        return out
    }

    /** This world with block [id], and everything that hangs off it, as [before] has them: in its old place, or not at all. */
    private fun World.withBlockOf(before: World, id: String): World {
        val was = before.block(id) ?: return deleteBlock(id)
        val at = blocks.indexOfFirst { it.id == id }
        val put = if (at >= 0) blocks.map { if (it.id == id) was else it }
        else blocks.toMutableList().apply { add(before.blocks.indexOf(was).coerceAtMost(size), was) }
        fun <V> Map<String, V>.like(old: Map<String, V>): Map<String, V> = old[id]?.let { this + (id to it) } ?: (this - id)
        return copy(
            blocks = put,
            checklist = checklist.like(before.checklist),
            progress = progress.like(before.progress),
            credits = credits.like(before.credits),
            sessions = sessions.like(before.sessions),
            lockdowns = lockdowns.like(before.lockdowns),
            runs = runs.like(before.runs),
            overrides = overrides.like(before.overrides),
            deviceOverrides = deviceOverrides.filterValues { it.blockId != id } + before.deviceOverrides.filterValues { it.blockId == id },
        )
    }

    /** I61: what waits for the morning on [blockId] dropped; keeping the block as it is never loosens it. */
    fun withoutPending(world: World, blockId: String): World = world.copy(pendingEdits = world.pendingEdits - blockId)

    /**
     * I58: when a block turned off at [fromWall] for [days] days comes back: the midnight that ends
     * the last of them, so "today" is what's left of the day.
     */
    fun offUntil(fromWall: Long, days: Int, clock: Clock): Long =
        Instant.ofEpochMilli(fromWall).atZone(clock.zone()).toLocalDate().plusDays(days.toLong())
            .atStartOfDay(clock.zone()).toInstant().toEpochMilli()

    /** I58: [blockId] off from [fromWall] for [days] days, the first one part of a day; 0 = until it's turned on again. */
    fun turnedOff(world: World, blockId: String, days: Int, fromWall: Long, clock: Clock): World {
        val until = if (days > 0) offUntil(fromWall, days, clock) else 0
        return world.copy(blocks = world.blocks.map { if (it.id == blockId) it.copy(enabled = false, offUntilWall = until) else it })
    }

    /** I58: what turning a block off offers, in days; 0 = until it's turned on again. */
    val OFF_DAYS: List<Int> = listOf(1, 3, 7, 0)

    /**
     * I59: what an edit made on this device changed, a line a block: added, deleted, off, on, only
     * watching, locked, unlocked early, made easier, or edited. Never for a merge or what the sweep
     * does: whoever made the change says so.
     */
    fun ruleChanges(before: World, after: World, nowWall: Long): List<RuleChange> {
        val gone = before.blocks.filter { after.block(it.id) == null }.map { RuleChange(it.id, it.name, RuleChange.DELETE) }
        val rest = after.blocks.mapNotNull { b ->
            val was = before.block(b.id) ?: return@mapNotNull RuleChange(b.id, b.name, RuleChange.ADD)
            val same = was.copy(
                state = b.state, editedAtWall = b.editedAtWall, checklistEditedAtWall = b.checklistEditedAtWall, offAtWall = b.offAtWall,
            ) == b && checklistConfig(before.items(b.id)) == checklistConfig(after.items(b.id))
            if (same) return@mapNotNull null
            val (what, ms) = when {
                was.enabled && !b.enabled -> RuleChange.OFF to (if (b.offUntilWall > 0) b.offUntilWall - nowWall else 0)
                !was.enabled && b.enabled -> RuleChange.ON to 0L
                was.watchSinceWall == 0L && b.watchSinceWall > 0 -> RuleChange.WATCH to 0L
                was.watchSinceWall > 0 && b.watchSinceWall == 0L -> RuleChange.ON to 0L
                (b.lock?.untilWall ?: 0) > (was.lock?.untilWall ?: 0) -> RuleChange.LOCK to (b.lock!!.untilWall - nowWall)
                (b.lock?.untilWall ?: 0) < (was.lock?.untilWall ?: 0) -> RuleChange.UNLOCK to 0L
                easier(before, after, was, b) -> RuleChange.EASE to 0L
                else -> RuleChange.EDIT to 0L
            }
            RuleChange(b.id, b.name, what, ms.coerceAtLeast(0))
        }
        return gone + rest
    }
}

/** I59: block [name]'s rules changed: [what] happened, for [ms] if it has an end. */
data class RuleChange(val blockId: String, val name: String, val what: String, val ms: Long = 0) {
    companion object {
        const val ADD = "add"
        const val DELETE = "delete"
        const val OFF = "off"
        const val ON = "on"
        const val WATCH = "watch"
        const val LOCK = "lock"
        const val UNLOCK = "unlock"
        const val EASE = "ease"
        const val EDIT = "edit"
    }
}
