package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.BlockState
import com.xern.xrnrule.domain.ChecklistItem
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.CombineMode
import com.xern.xrnrule.domain.DayWindow
import com.xern.xrnrule.domain.Defaults
import com.xern.xrnrule.domain.Devices
import com.xern.xrnrule.domain.LinkedDay
import com.xern.xrnrule.domain.Reward
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.Sites
import com.xern.xrnrule.domain.TimeWindow
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The local page's block form: the same rules as the phone's create screen (`CreateBlockScreen`),
 * so a block made on the laptop is one the phone would have made. The laptop can't list phone
 * apps, so a new block targets laptop apps and websites; phone apps are added on the phone. Every
 * new block is SOFT: hardcore needs the phone's Device Admin and password.
 *
 * An edit keeps the block's kind and how it unlocks (a habit or a limit is added on the phone, which
 * has the pickers); its limit, blocked hours and their order can change (I44). The checklist is
 * edited item by item ([addItem], [linkHabit], [removeItem]).
 */
object BlockForms {

    @Serializable
    data class LinkedHabit(val uuid: String, val name: String, val yesterday: Boolean = false, val goal: Boolean = false)

    /** One more window of a schedule (contract I30). */
    @Serializable
    data class Window(val days: Set<Int> = (1..7).toSet(), val startMin: Int = 18 * 60, val endMin: Int = 22 * 60)

    @Serializable
    data class Form(
        val id: String? = null,
        val name: String = "",
        val mode: BlockMode = BlockMode.HABIT,
        val desktopApps: List<String> = emptyList(),
        val sites: List<String> = emptyList(),
        /** Hosts under [sites] to leave alone, e.g. music.youtube.com (I31). */
        val exceptSites: List<String> = emptyList(),
        val checklist: Boolean = true,
        val timer: Boolean = false,
        val combineOr: Boolean = false,
        val timerMin: Long = 30,
        val unlockMin: Long = Defaults.DEFAULT_UNLOCK_MS / 60_000,
        /** An unlock is [unlockMin] minutes of use over the day rather than a timer (I41). */
        val selfPaced: Boolean = false,
        /** I42: the phone, the laptop, or both. */
        val devices: Devices = Devices.BOTH,
        val items: List<String> = emptyList(),
        val linked: List<LinkedHabit> = emptyList(),
        /** A daily limit: [allowanceMin] a day when on; off leaves only the row rule (I19, I32). */
        val dailyOn: Boolean = true,
        val allowanceMin: Long = 30,
        /** At most this many minutes in a row, then [rowBreakMin] off; 0 is no such rule (I32). */
        val rowMin: Long = 0,
        val rowBreakMin: Long = 15,
        /** At most this many opens a day; 0 is no such rule (I52). */
        val opensPerDay: Int = 0,
        /** Seconds of block screen before each open; 0 is none (I53). */
        val openWaitS: Int = 0,
        /** Each device gets the whole limit (I33); off, phone and laptop share it. */
        val perDevice: Boolean = false,
        val lockdownMin: Long = 60,
        val days: Set<Int> = (1..5).toSet(),
        val startMin: Int = 9 * 60,
        val endMin: Int = 17 * 60,
        val moreWindows: List<Window> = emptyList(),
        /** A HABIT block's limit: the same numbers as a limit block's (I44). */
        val limitOn: Boolean = false,
        /** With a habit and a daily limit, the habit comes first and the limit holds on top. */
        val habitFirst: Boolean = false,
        /** Hours blocked outright, on a block with a habit or a limit (I44). */
        val hoursOn: Boolean = false,
        val hoursAllDay: Boolean = false,
        val hoursDays: Set<Int> = (1..7).toSet(),
        val hoursStartMin: Int = 9 * 60,
        val hoursEndMin: Int = 17 * 60,
        val hoursMore: List<Window> = emptyList(),
    )

    /** Either the changed world or why not, in the phone's words. */
    sealed interface Result {
        data class Ok(val world: World, val block: Block) : Result
        data class Invalid(val reason: String) : Result
    }

    fun create(world: World, form: Form, clock: Clock): Result {
        val id = UUID.randomUUID().toString()
        val apps = form.desktopApps.filter { it.isNotBlank() }.toSet()
        val sites = form.sites.mapNotNull(Sites::normalizeTarget).toSet()
        val except = form.exceptSites.mapNotNull(Sites::normalizeTarget).toSet()
        val items = form.items.map { it.trim() }.filter { it.isNotEmpty() }
        problem(
            form,
            hasTargets = apps.isNotEmpty() || sites.isNotEmpty(),
            capMs = world.settings.dailyCapMs,
            creating = true,
            hasItems = items.isNotEmpty() || form.linked.isNotEmpty(),
            onItsDevices = targetsOn(form.devices, emptySet(), apps, sites),
        )
            ?.let { return Result.Invalid(it) }
        val habit = form.mode == BlockMode.HABIT
        val block = Block(
            id = id,
            name = form.name.trim(),
            targetSites = sites,
            exceptSites = except,
            targetDesktopApps = apps,
            trigger = if (habit) trigger(form.checklist, form.timer, form.timerMin, form.combineOr) else Trigger(TriggerType.CHECKLIST, Defaults.ALL_ITEMS, TriggerUnit.ITEMS),
            reward = Reward(unlockDurationMs = form.unlockMin * 60_000),
            selfPaced = habit && form.selfPaced,
            devices = form.devices,
            schedule = if (form.mode == BlockMode.SCHEDULE) schedule(form) else Schedule.ALWAYS,
            state = BlockState.ARMED,
            mode = form.mode,
            lockdownMs = if (form.mode == BlockMode.LOCKDOWN) form.lockdownMin * 60_000 else 0,
            blockedHours = hours(form),
        ).withLimits(form)
        val plain = if (habit && form.checklist) items.mapIndexed { i, text -> ChecklistItem(id = "$id-i$i", blockId = id, text = text, order = i) } else emptyList()
        val linked = if (habit && form.checklist) {
            form.linked.distinctBy { it.uuid }.mapIndexed { i, h -> linkedItem(id, h, plain.size + i) }
        } else {
            emptyList()
        }
        val all = plain + linked
        val next = world.copy(
            blocks = world.blocks + block,
            checklist = if (all.isEmpty()) world.checklist else world.checklist + (id to all),
        ).withLockdownStarted(id, clock) // "for a while" starts now, as on the phone
        return Result.Ok(next, block)
    }

    /** The edited block, keeping its kind, unlock method, phone apps and state. */
    fun edit(world: World, form: Form): Result {
        val old = world.blocks.firstOrNull { it.id == form.id } ?: return Result.Invalid("That block is gone.")
        val apps = form.desktopApps.filter { it.isNotBlank() }.toSet()
        val sites = form.sites.mapNotNull(Sites::normalizeTarget).toSet()
        val except = form.exceptSites.mapNotNull(Sites::normalizeTarget).toSet()
        val hadTimer = old.trigger.type == TriggerType.TIMER || old.trigger.type == TriggerType.COMBINED
        val kept = form.copy(mode = old.mode, checklist = old.trigger.type != TriggerType.TIMER, timer = hadTimer)
        problem(
            kept,
            hasTargets = old.targetPackages.isNotEmpty() || apps.isNotEmpty() || sites.isNotEmpty(),
            capMs = world.settings.dailyCapMs,
            creating = false,
            hasItems = true,
            onItsDevices = targetsOn(form.devices, old.targetPackages, apps, sites),
        )
            ?.let { return Result.Invalid(it) }
        val block = old.copy(
            name = form.name.trim(),
            targetSites = sites,
            exceptSites = except,
            targetDesktopApps = apps,
            trigger = if (old.mode == BlockMode.HABIT && hadTimer) {
                old.trigger.copy(requiredAmount = form.timerMin * 60_000, combineMode = if (form.combineOr) CombineMode.OR else CombineMode.AND)
            } else {
                old.trigger
            },
            reward = old.reward.copy(unlockDurationMs = form.unlockMin * 60_000),
            selfPaced = if (old.mode == BlockMode.HABIT) form.selfPaced else old.selfPaced,
            devices = form.devices,
            lockdownMs = if (old.mode == BlockMode.LOCKDOWN) form.lockdownMin * 60_000 else old.lockdownMs,
            schedule = if (old.mode == BlockMode.SCHEDULE) schedule(form) else old.schedule,
        ).let { if (takesRules(old.mode)) it.withLimits(form).copy(blockedHours = hours(kept)) else it }
        return Result.Ok(world.copy(blocks = world.blocks.map { if (it.id == old.id) block else it }), block)
    }

    private val blockJson = Json { encodeDefaults = true }

    /**
     * [edited], the form saved over [old], applied to [current], the block as it is by the time it
     * goes through (after the 60 s wait, contract §2.3): only what the form changed. A site or an
     * app is taken off or added as the form did; any other setting is the form's where the form
     * changed it, and stays as it is now where it didn't. So what the phone added or tightened
     * during the wait stays: its site doesn't go without a wait of its own, its lower limit isn't
     * put back up.
     */
    fun onto(old: Block, edited: Block, current: Block): Block {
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

    fun addItem(world: World, blockId: String, text: String): World {
        val existing = world.items(blockId)
        val item = ChecklistItem(id = "$blockId-${UUID.randomUUID()}", blockId = blockId, text = text.trim(), order = existing.size)
        return world.copy(checklist = world.checklist + (blockId to existing + item))
    }

    fun linkHabit(world: World, blockId: String, habit: LinkedHabit): World {
        val existing = world.items(blockId)
        if (existing.any { (it.habitId ?: it.externalHabitId) == habit.uuid }) return world
        return world.copy(checklist = world.checklist + (blockId to existing + linkedItem(blockId, habit, existing.size)))
    }

    /** Out of [blockId]'s checklist and no other's: the wait, the lock and hardcore were checked for that block. */
    fun removeItem(world: World, blockId: String, itemId: String): World {
        val items = world.checklist[blockId]?.takeIf { list -> list.any { it.id == itemId } } ?: return world
        val updated = items.filterNot { it.id == itemId }.mapIndexed { i, item -> item.copy(order = i) }
        return world.copy(checklist = world.checklist + (blockId to updated))
    }

    fun delete(world: World, blockId: String): World = world.copy(
        blocks = world.blocks.filterNot { it.id == blockId },
        progress = world.progress - blockId,
        credits = world.credits - blockId,
        sessions = world.sessions - blockId,
        lockdowns = world.lockdowns - blockId,
        checklist = world.checklist - blockId,
        runs = world.runs - blockId,
        overrides = world.overrides - blockId,
    )

    /** A daily limit's numbers: the limit itself, the row rule, shared or per device, and its order (I44). */
    private fun Block.withLimits(form: Form): Block =
        if (!limited(form.copy(mode = mode))) copy(dailyAllowanceMs = 0, sessionMs = 0, sessionBreakMs = 0, opensPerDay = 0, openWaitS = 0, perDevice = false, habitFirst = false) else copy(
            dailyAllowanceMs = if (form.dailyOn) form.allowanceMin * 60_000 else 0,
            sessionMs = if (form.rowMin > 0) form.rowMin * 60_000 else 0,
            sessionBreakMs = if (form.rowMin > 0) form.rowBreakMin * 60_000 else 0,
            opensPerDay = form.opensPerDay.coerceAtLeast(0),
            openWaitS = form.openWaitS.coerceAtLeast(0),
            perDevice = form.perDevice,
            habitFirst = mode == BlockMode.HABIT && form.habitFirst,
        )

    /** I44: the kinds a limit and blocked hours go on; a schedule's hours are its schedule. */
    private fun takesRules(mode: BlockMode) = mode == BlockMode.HABIT || mode == BlockMode.ALLOWANCE

    private fun limited(form: Form) = form.mode == BlockMode.ALLOWANCE || (form.mode == BlockMode.HABIT && form.limitOn)

    private fun hasHours(form: Form) = takesRules(form.mode) && form.hoursOn

    private fun hours(form: Form): Schedule? = if (!hasHours(form)) null else Schedule(
        form.hoursDays,
        if (form.hoursAllDay) null else TimeWindow(form.hoursStartMin, form.hoursEndMin),
        form.hoursMore.map { DayWindow(it.days, TimeWindow(it.startMin, it.endMin)) },
    )

    private fun schedule(form: Form) = Schedule(
        form.days,
        TimeWindow(form.startMin, form.endMin),
        form.moreWindows.map { DayWindow(it.days, TimeWindow(it.startMin, it.endMin)) },
    )

    private fun trigger(checklist: Boolean, timer: Boolean, timerMin: Long, or: Boolean): Trigger {
        val ms = timerMin * 60_000
        return when {
            checklist && timer -> Trigger(TriggerType.COMBINED, ms, TriggerUnit.MS, if (or) CombineMode.OR else CombineMode.AND)
            timer -> Trigger(TriggerType.TIMER, ms, TriggerUnit.MS)
            else -> Trigger(TriggerType.CHECKLIST, Defaults.ALL_ITEMS, TriggerUnit.ITEMS)
        }
    }

    /** A habit item (contract I23, I36): its habit's entries tick it; the habit's name is its text. */
    private fun linkedItem(blockId: String, habit: LinkedHabit, order: Int) = ChecklistItem(
        id = "$blockId-${UUID.randomUUID()}",
        blockId = blockId,
        text = habit.name,
        order = order,
        habitId = habit.uuid,
        linkedDay = if (habit.yesterday) LinkedDay.YESTERDAY else LinkedDay.TODAY,
        countsGoal = habit.goal,
    )

    /** I42: whether a block on [devices] blocks anything there: phone apps hold on the phone, laptop apps on the laptop, sites on both. */
    private fun targetsOn(devices: Devices, phoneApps: Set<String>, laptopApps: Set<String>, sites: Set<String>): Boolean = when (devices) {
        Devices.BOTH -> phoneApps.isNotEmpty() || laptopApps.isNotEmpty() || sites.isNotEmpty()
        Devices.PHONE -> phoneApps.isNotEmpty() || sites.isNotEmpty()
        Devices.LAPTOP -> laptopApps.isNotEmpty() || sites.isNotEmpty()
    }

    /** The phone's hints (`CreateBlockScreen`), first one that applies. */
    private fun problem(form: Form, hasTargets: Boolean, capMs: Long, creating: Boolean, hasItems: Boolean, onItsDevices: Boolean = true): String? {
        val capMin = capMs / 60_000
        return when {
            // Each becomes milliseconds: past a Long that wraps around, a daily limit to below zero,
            // which is no limit at all and which BlockEdits.loosens doesn't take for a bigger one.
            listOf(form.timerMin, form.unlockMin, form.allowanceMin, form.rowMin, form.rowBreakMin, form.lockdownMin).any { it > MAX_MINUTES } ->
                "That's more minutes than there are in a year"
            !hasTargets -> "Pick a laptop app or add a website to block"
            !onItsDevices -> "Laptop apps aren't blocked on the phone: add a website, or phone apps on the phone"
            form.name.isBlank() -> "Give the block a name"
            limited(form) && !form.dailyOn && form.rowMin <= 0 && form.opensPerDay <= 0 -> "Set minutes a day, minutes in a row, or opens a day"
            limited(form) && form.dailyOn && form.allowanceMin <= 0 -> "Set how many minutes a day"
            limited(form) && form.rowMin > 0 && form.rowBreakMin <= 0 -> "Set how long the break is"
            form.mode == BlockMode.SCHEDULE && form.days.isEmpty() -> "Pick at least one day"
            form.mode == BlockMode.SCHEDULE && badTimes(windows(form)) -> "Those times don't make sense"
            form.mode == BlockMode.SCHEDULE && windows(form).any { (_, start, end) -> start == end } -> "Start and end time can't be the same"
            form.mode == BlockMode.SCHEDULE && form.moreWindows.any { it.days.isEmpty() } -> "Pick at least one day for each time"
            hasHours(form) && form.hoursDays.isEmpty() -> "Pick at least one day for the blocked hours"
            hasHours(form) && badTimes(hoursWindows(form)) -> "Those times don't make sense"
            hasHours(form) && hoursWindows(form).any { (_, start, end) -> start == end } -> "Blocked hours can't start and end at the same time"
            hasHours(form) && form.hoursMore.any { it.days.isEmpty() } -> "Pick at least one day for each of the blocked hours"
            form.mode == BlockMode.LOCKDOWN && form.lockdownMin <= 0 -> "Set how long to block"
            form.mode != BlockMode.HABIT -> null
            !form.checklist && !form.timer -> "Pick at least one way to unlock it"
            form.checklist && creating && !hasItems -> "Add at least one task"
            form.timer && form.timerMin <= 0 -> "Set the timer minutes"
            form.unlockMin <= 0 -> "Set how many minutes an unlock lasts"
            form.unlockMin > capMin -> "An unlock can't be longer than your daily unlock limit ($capMin min)"
            else -> null
        }
    }

    /** The most minutes any field takes: a (leap) year of them. */
    private const val MAX_MINUTES = 366L * 24 * 60

    private fun windows(form: Form): List<Triple<Set<Int>, Int, Int>> =
        listOf(Triple(form.days, form.startMin, form.endMin)) + form.moreWindows.map { Triple(it.days, it.startMin, it.endMin) }

    private fun hoursWindows(form: Form): List<Triple<Set<Int>, Int, Int>> =
        (if (form.hoursAllDay) emptyList() else listOf(Triple(form.hoursDays, form.hoursStartMin, form.hoursEndMin))) +
            form.hoursMore.map { Triple(it.days, it.startMin, it.endMin) }

    private fun badTimes(windows: List<Triple<Set<Int>, Int, Int>>) = windows.any { (days, start, end) ->
        days.any { it !in 1..7 } || start !in 0 until 1440 || end !in 0 until 1440
    }
}
