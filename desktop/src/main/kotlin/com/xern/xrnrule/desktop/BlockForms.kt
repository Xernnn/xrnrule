package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockDraft
import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.BlockState
import com.xern.xrnrule.domain.Channels
import com.xern.xrnrule.domain.ChecklistItem
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.CombineMode
import com.xern.xrnrule.domain.DayLimitForm
import com.xern.xrnrule.domain.DayWindow
import com.xern.xrnrule.domain.Defaults
import com.xern.xrnrule.domain.Devices
import com.xern.xrnrule.domain.Hours
import com.xern.xrnrule.domain.LinkedDay
import com.xern.xrnrule.domain.Reward
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.Sites
import com.xern.xrnrule.domain.TargetCap
import com.xern.xrnrule.domain.TimeWindow
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.deleteBlock
import com.xern.xrnrule.domain.epochDay
import com.xern.xrnrule.domain.withCombined
import java.util.UUID
import kotlinx.serialization.Serializable

/**
 * The local page's block form: the same rules as the phone's create screen (`CreateBlockScreen`),
 * so a block made on the laptop is one the phone would have made. Phone apps are picked from those
 * the phone has told its screen time of. Every new block is SOFT: hardcore needs the phone's Device
 * Admin and password, and an NFC tag has to be read there.
 *
 * An edit can change what the phone's can: what is blocked, the ways to unlock it and with them its
 * kind ([Form.shape]), its limit, its hours and their order (I44). A checklist it has is edited item
 * by item ([addItem], [linkHabit], [removeItem]); one it gets comes with the form.
 *
 * Several blocks made into one (I64, [combine]) is a form like an edit's, of the block
 * [BlockDraft.combining] makes of them: what the form can't show (phone apps, kinds of app) comes
 * from that one. So is a copy of a block ([copy]).
 */
object BlockForms {

    @Serializable
    data class LinkedHabit(
        val uuid: String,
        val name: String,
        val yesterday: Boolean = false,
        val goal: Boolean = false,
        /** I73: thousandths of the habit's unit per unlock; 0 = the habit's own. */
        val unitAmount: Long = 0,
    )

    /** One more window of a schedule (contract I30). */
    @Serializable
    data class Window(val days: Set<Int> = (1..7).toSet(), val startMin: Int = 18 * 60, val endMin: Int = 22 * 60)

    /** I64: minutes of their own for some of what's blocked, named as [TargetCap.keys] names it. */
    @Serializable
    data class Cap(val min: Long, val targets: List<String> = emptyList())

    @Serializable
    data class Form(
        val id: String? = null,
        val name: String = "",
        val mode: BlockMode = BlockMode.HABIT,
        val desktopApps: List<String> = emptyList(),
        val sites: List<String> = emptyList(),
        /** Hosts under [sites] to leave alone, e.g. music.youtube.com (I31). */
        val exceptSites: List<String> = emptyList(),
        /** I70: every site (on the laptop) except [exceptSites]; phone apps stay the phone's. */
        val everything: Boolean = false,
        /** I71: channel keys whose watch time doesn't count on this block. */
        val freeChannels: List<String> = emptyList(),
        /** I72: minutes of a playing video to finish when the limit just ran out; 0 = off. */
        val finishVideoMin: Long = 0,
        /** I76: hold as blocked hours during Focus calendar events. */
        val followFocus: Boolean = false,
        /** I76: hold as blocked hours during bedtime (the phone reads nights). */
        val followBed: Boolean = false,
        /** I74: HABIT only; earned unlocks can be saved for the weekend. */
        val bank: Boolean = false,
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
        /** A schedule of whole days, the phone's "always" among them. */
        val allDay: Boolean = false,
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
        /** On an edit: [mode], [checklist] and [timer] are what the block is to be, not only what it was. */
        val shape: Boolean = false,
        // Null in each of these: as the block has it (nothing, for a new one).
        /** Phone apps by package, and kinds of phone app (I67). */
        val phoneApps: List<String>? = null,
        val kinds: List<String>? = null,
        /** I16: the phone's apps whose time the timer counts; none is a wait on the block page. */
        val timerApps: List<String>? = null,
        /** With a habit or a limit: its rules count only in [days] and their times (I20); false is always. */
        val rulesOn: Boolean? = null,
        /** I65: minutes by ISO weekday, on the days that have their own. */
        val byDay: Map<Int, Long>? = null,
        /** I65: the minutes go down by [stepBy] a week until [stepTo]; 0 is staying as they are. */
        val stepTo: Long? = null,
        val stepBy: Long? = null,
        /** I65: half of what a day leaves goes to the next. */
        val carryHalf: Boolean? = null,
        val caps: List<Cap>? = null,
        /** I66: minutes of use in the first hour of its hours. */
        val windDownMin: Long? = null,
        /** I63: it only counts what it would have blocked. */
        val watch: Boolean? = null,
        /** I60: hours it is locked in, every week. */
        val lockOn: Boolean? = null,
        val lockAllDay: Boolean = false,
        val lockDays: Set<Int> = (1..7).toSet(),
        val lockStartMin: Int = 21 * 60,
        val lockEndMin: Int = 7 * 60,
        val lockMore: List<Window> = emptyList(),
        /** I64: the blocks this new one takes the place of ([combine]). */
        val replaces: Set<String> = emptySet(),
        /** The block this new one is a copy of ([copy]). */
        val copies: String? = null,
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
        val free = form.freeChannels.mapNotNull(Channels::key).toSet()
        val phone = given(form.phoneApps).orEmpty()
        val kinds = given(form.kinds).orEmpty()
        val items = if (form.mode == BlockMode.HABIT && form.checklist) newItems(id, form) else emptyList()
        problem(
            form,
            hasTargets = form.everything || phone.isNotEmpty() || kinds.isNotEmpty() || apps.isNotEmpty() || sites.isNotEmpty(),
            capMs = world.settings.dailyCapMs,
            hasItems = items.isNotEmpty(),
            onItsDevices = targetsOn(form.devices, phone + kinds, apps, sites, form.everything),
        )
            ?.let { return Result.Invalid(it) }
        val habit = form.mode == BlockMode.HABIT
        val limited = form.mode == BlockMode.ALLOWANCE || (habit && form.limitOn)
        val block = Block(
            id = id,
            name = form.name.trim(),
            targetPackages = phone,
            targetCategories = kinds,
            targetSites = sites,
            exceptSites = except,
            everything = form.everything,
            freeChannels = free,
            finishVideoMs = if (limited) form.finishVideoMin.coerceAtLeast(0) * 60_000 else 0,
            bank = habit && form.bank,
            followFocus = form.mode != BlockMode.LOCKDOWN && form.followFocus,
            followBed = form.mode != BlockMode.LOCKDOWN && form.followBed,
            targetDesktopApps = apps,
            trigger = if (habit) trigger(form) else Trigger(TriggerType.CHECKLIST, Defaults.ALL_ITEMS, TriggerUnit.ITEMS),
            reward = Reward(unlockDurationMs = form.unlockMin * 60_000),
            selfPaced = habit && form.selfPaced,
            devices = form.devices,
            schedule = if (usesDays(form)) schedule(form) else Schedule.ALWAYS,
            state = BlockState.ARMED,
            mode = form.mode,
            lockdownMs = if (form.mode == BlockMode.LOCKDOWN) form.lockdownMin * 60_000 else 0,
            blockedHours = hours(form),
        ).withLimits(form, null, clock).withRest(form, clock)
        val next = world.copy(
            blocks = world.blocks + block,
            checklist = if (items.isEmpty()) world.checklist else world.checklist + (id to items),
        ).withLockdownStarted(id, clock) // "for a while" starts now, as on the phone
        return Result.Ok(next, block)
    }

    /** The tasks and habits the form comes with, after the [after] items there are. */
    private fun newItems(id: String, form: Form, after: Int = 0): List<ChecklistItem> {
        val plain = form.items.map { it.trim() }.filter { it.isNotEmpty() }
            .mapIndexed { i, text -> ChecklistItem(id = "$id-${UUID.randomUUID()}", blockId = id, text = text, order = after + i) }
        return plain + form.linked.distinctBy { it.uuid }.mapIndexed { i, h -> linkedItem(id, h, after + plain.size + i) }
    }

    private fun given(ids: List<String>?): Set<String>? = ids?.filter { it.isNotBlank() }?.toSet()

    /** Whether the form gives the block its kind: a lockdown stays one, and nothing becomes one. */
    private fun reshapes(old: Block, form: Form) = form.shape && old.mode != BlockMode.LOCKDOWN && form.mode != BlockMode.LOCKDOWN

    private fun hadTasks(old: Block) = old.mode == BlockMode.HABIT && old.trigger.type != TriggerType.TIMER

    /** [old] with the phone's targets, the kind and the ways to unlock it the form gives it; the rest is [edited]'s. */
    private fun shaped(old: Block, form: Form): Block {
        val block = old.copy(targetPackages = given(form.phoneApps) ?: old.targetPackages, targetCategories = given(form.kinds) ?: old.targetCategories)
        if (!reshapes(old, form)) return block
        // Another kind's schedule meant something else: hours it blocked, or when its rules counted.
        val schedule = if (old.mode == BlockMode.SCHEDULE && form.mode != BlockMode.SCHEDULE) Schedule.ALWAYS else old.schedule
        if (form.mode != BlockMode.HABIT) return block.copy(mode = form.mode, schedule = schedule)
        val made = trigger(form.copy(timerApps = form.timerApps ?: old.trigger.habitPackages.toList()))
        // An old "any N of them" block keeps its N while it stays a checklist, as on the phone.
        val trigger = if (old.mode == BlockMode.HABIT && old.trigger.type == made.type) old.trigger.copy(habitPackages = made.habitPackages) else made
        return block.copy(mode = form.mode, trigger = trigger, schedule = schedule)
    }

    /** The checklist after an edit: as it was, gone with the last task way, or the form's first ones. */
    private fun checklist(world: World, old: Block, form: Form): List<ChecklistItem> {
        val items = world.items(old.id)
        return when {
            !reshapes(old, form) -> items
            form.mode != BlockMode.HABIT || !form.checklist -> if (old.mode == BlockMode.HABIT) emptyList() else items
            hadTasks(old) -> items
            else -> items + newItems(old.id, form, items.size)
        }
    }

    /** The edited block, keeping its state, and what the form leaves unsaid. */
    fun edit(world: World, form: Form, clock: Clock): Result {
        val old = world.blocks.firstOrNull { it.id == form.id } ?: return Result.Invalid("That block is gone.")
        val items = checklist(world, old, form)
        val gotTasks = reshapes(old, form) && form.checklist && !hadTasks(old)
        problemWith(old, form, world, hasItems = !gotTasks || items.isNotEmpty())?.let { return Result.Invalid(it) }
        val block = edited(old, form, clock)
        return Result.Ok(world.copy(blocks = world.blocks.map { if (it.id == old.id) block else it }).withItems(old.id, items), block)
    }

    /** What [BlockDraft.combining] makes of the blocks [ids], for the form to start from; null when they can't be one. */
    fun combined(world: World, ids: Set<String>, clock: Clock): Block? {
        val blocks = world.blocks.filter { it.id in ids }
        if (blocks.size < 2 || blocks.size != ids.size || !blocks.all(BlockDraft::combinable)) return null
        return BlockDraft.combining(blocks, world.habits, clock.epochDay()).toBlock(id = "", autoName = "")
    }

    /** One block in place of [Form.replaces] (I64), starting from what those had used today ([withCombined]). */
    fun combine(engine: BlockEngine, world: World, form: Form, clock: Clock): Result {
        val start = combined(world, form.replaces, clock) ?: return Result.Invalid("Those blocks changed. Start again.")
        problemWith(start, form, world)?.let { return Result.Invalid(it) }
        val block = edited(start.copy(id = UUID.randomUUID().toString()), form, clock)
        return Result.Ok(world.withCombined(engine, block, form.replaces, clock), block)
    }

    /**
     * What [BlockDraft.copying] makes of block [id] and its checklist, for the form to start from,
     * with its locked hours, which the form here shows (I60); null when it's gone.
     */
    fun copied(world: World, id: String, clock: Clock, newId: String = ""): Pair<Block, List<ChecklistItem>>? {
        val from = world.block(id) ?: return null
        val draft = BlockDraft.copying(from, world.items(id), world.habits, world.blocks.map { it.name }, clock.epochDay(), clock.nowWallMs())
        return draft.toBlock(newId, from.name).copy(lockHours = from.lockHours) to draft.toItems(newId, emptyList())
    }

    /** A new block from [Form.copies]: what the form can't show (phone apps, how it unlocks, its tasks) comes from that one. */
    fun copy(world: World, form: Form, clock: Clock): Result {
        val id = UUID.randomUUID().toString()
        val (start, items) = form.copies?.let { copied(world, it, clock, id) } ?: return Result.Invalid("That block is gone.")
        problemWith(start, form, world)?.let { return Result.Invalid(it) }
        val block = edited(start, form, clock)
        val next = world.copy(
            blocks = world.blocks + block,
            checklist = if (items.isEmpty()) world.checklist else world.checklist + (id to items),
        ).withLockdownStarted(id, clock)
        return Result.Ok(next, block)
    }

    /** Why [form] can't be saved over [old], or null. */
    private fun problemWith(was: Block, form: Form, world: World, hasItems: Boolean = true): String? {
        val old = shaped(was, form)
        val apps = form.desktopApps.filter { it.isNotBlank() }.toSet()
        val sites = form.sites.mapNotNull(Sites::normalizeTarget).toSet()
        val phone = old.targetPackages + old.targetCategories // kinds of app are the phone's too (I67)
        return problem(
            form.keeping(old),
            hasTargets = form.everything || phone.isNotEmpty() || apps.isNotEmpty() || sites.isNotEmpty(),
            capMs = world.settings.dailyCapMs,
            hasItems = hasItems,
            onItsDevices = targetsOn(form.devices, phone, apps, sites, form.everything),
        )
    }

    private fun hadTimer(old: Block) = old.trigger.type == TriggerType.TIMER || old.trigger.type == TriggerType.COMBINED

    /** This form with [old]'s kind and ways to unlock, which an edit here keeps. */
    private fun Form.keeping(old: Block) = copy(mode = old.mode, checklist = old.trigger.type != TriggerType.TIMER, timer = hadTimer(old))

    private fun edited(was: Block, form: Form, clock: Clock): Block {
        val old = shaped(was, form)
        val kept = form.keeping(old)
        val limited = old.mode == BlockMode.ALLOWANCE || (old.mode == BlockMode.HABIT && form.limitOn)
        // exceptApps stays the phone's: a laptop edit never drops or rewrites it.
        return old.copy(
            name = form.name.trim(),
            targetSites = form.sites.mapNotNull(Sites::normalizeTarget).toSet(),
            exceptSites = form.exceptSites.mapNotNull(Sites::normalizeTarget).toSet(),
            everything = form.everything,
            freeChannels = form.freeChannels.mapNotNull(Channels::key).toSet(),
            finishVideoMs = if (limited) form.finishVideoMin.coerceAtLeast(0) * 60_000 else 0,
            bank = if (old.mode == BlockMode.HABIT) form.bank else old.bank,
            followFocus = old.mode != BlockMode.LOCKDOWN && form.followFocus,
            followBed = old.mode != BlockMode.LOCKDOWN && form.followBed,
            targetDesktopApps = form.desktopApps.filter { it.isNotBlank() }.toSet(),
            trigger = if (old.mode == BlockMode.HABIT && hadTimer(old)) {
                old.trigger.copy(requiredAmount = form.timerMin * 60_000, combineMode = if (form.combineOr) CombineMode.OR else CombineMode.AND)
            } else {
                old.trigger
            },
            reward = old.reward.copy(unlockDurationMs = form.unlockMin * 60_000),
            selfPaced = if (old.mode == BlockMode.HABIT) form.selfPaced else old.selfPaced,
            devices = form.devices,
            lockdownMs = if (old.mode == BlockMode.LOCKDOWN) form.lockdownMin * 60_000 else old.lockdownMs,
            schedule = when {
                usesDays(kept) -> schedule(form)
                takesRules(old.mode) && form.rulesOn == false -> Schedule.ALWAYS
                else -> old.schedule
            },
        ).let { if (takesRules(old.mode)) it.withLimits(form, was, clock).copy(blockedHours = hours(kept)) else if (was.mode != old.mode) it.withoutRules() else it }.withRest(form, clock)
    }

    /**
     * [edited], the form saved over [old], applied to [current], the block as it is by the time it
     * goes through (after the 60 s wait, contract §2.3): only what the form changed
     * ([BlockEdits.rebased]), so what the phone added or tightened during the wait stays.
     */
    fun onto(old: Block, edited: Block, current: Block): Block = BlockEdits.rebased(old, edited, current)

    /** I44: a block of hours alone has no limit and no hours beside them. */
    private fun Block.withoutRules() = if (mode != BlockMode.SCHEDULE) this else copy(
        dailyAllowanceMs = 0, limitByDay = emptyMap(), stepDown = null, carryHalf = false, caps = emptyList(), sessionMs = 0, sessionBreakMs = 0,
        opensPerDay = 0, openWaitS = 0, perDevice = false, habitFirst = false, blockedHours = null, selfPaced = false, bank = false,
    )

    /** [blockId]'s checklist as [items]; none is no entry. */
    fun World.withItems(blockId: String, items: List<ChecklistItem>): World =
        if (items == items(blockId)) this else copy(checklist = if (items.isEmpty()) checklist - blockId else checklist + (blockId to items))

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

    fun delete(world: World, blockId: String): World = world.deleteBlock(blockId)

    /**
     * A daily limit's numbers: the limit itself with its days and where it goes (I65), the row rule,
     * minutes of some targets' own (I64), shared or per device, and its order (I44). [existing] is
     * the block as it was: a limit on its way down goes on from there unless the form changed it.
     */
    private fun Block.withLimits(form: Form, existing: Block?, clock: Clock): Block {
        val plain = copy(dailyAllowanceMs = 0, limitByDay = emptyMap(), stepDown = null)
        if (!limited(form.copy(mode = mode))) {
            return plain.copy(
                carryHalf = false, caps = emptyList(), sessionMs = 0, sessionBreakMs = 0, opensPerDay = 0, openWaitS = 0, perDevice = false, habitFirst = false,
            )
        }
        val limited = plain.copy(
            sessionMs = if (form.rowMin > 0) form.rowMin * 60_000 else 0,
            sessionBreakMs = if (form.rowMin > 0) form.rowBreakMin * 60_000 else 0,
            opensPerDay = form.opensPerDay.coerceAtLeast(0),
            openWaitS = form.openWaitS.coerceAtLeast(0),
            perDevice = form.perDevice,
            habitFirst = mode == BlockMode.HABIT && form.habitFirst,
            carryHalf = form.dailyOn && !form.perDevice && form.carryHalf ?: carryHalf,
            caps = form.caps?.let { built(it, this) } ?: kept(caps, this),
        )
        if (!form.dailyOn) return limited
        val today = clock.epochDay()
        val was = existing?.takeIf { it.dailyAllowanceMs > 0 }?.let { DayLimitForm.of(it, today) }
        return DayLimitForm(
            minutes = form.allowanceMin,
            byDay = form.byDay?.filter { (day, min) -> day in 1..7 && min > 0 } ?: was?.byDay.orEmpty(),
            stepTo = if (form.stepTo == null) was?.stepTo else form.stepTo.takeIf { it > 0 && (form.stepBy ?: 0) > 0 },
            stepBy = if (form.stepTo == null) was?.stepBy else form.stepBy?.takeIf { it > 0 && form.stepTo > 0 },
        ).onto(limited, existing, today)
    }

    /** What every kind of block can have: easing into its hours (I66), only watching (I63), hours it is locked in (I60). */
    private fun Block.withRest(form: Form, clock: Clock): Block {
        val windDown = form.windDownMin?.let { it.coerceAtLeast(0) * 60_000 } ?: windDownMs
        return copy(
            windDownMs = if (blockedHours != null || mode == BlockMode.SCHEDULE) windDown else 0,
            watchSinceWall = when (form.watch) {
                null -> watchSinceWall
                true -> watchSinceWall.takeIf { it > 0 } ?: clock.nowWallMs()
                false -> 0
            },
            lockHours = when (form.lockOn) {
                null -> lockHours
                true -> lockSchedule(form)
                false -> null
            },
        )
    }

    /** The form's groups, each with what [block] still blocks of it: one taken off goes from its group too (I64). */
    private fun built(caps: List<Cap>, block: Block): List<TargetCap> = kept(
        caps.map { cap ->
            fun of(kind: String) = cap.targets.filter { it.startsWith(kind) }.map { it.removePrefix(kind) }
            TargetCap(cap.min * 60_000, of("app:").toSet(), of("desk:").toSet(), of("site:").mapNotNull(Sites::normalizeTarget).toSet())
        },
        block,
    )

    private fun kept(caps: List<TargetCap>, block: Block): List<TargetCap> = caps.map {
        it.copy(apps = it.apps intersect block.targetPackages, desktopApps = it.desktopApps intersect block.targetDesktopApps, sites = it.sites intersect block.targetSites)
    }.filter { it.ms > 0 && it.keys.isNotEmpty() }

    /** The first website typed that isn't one. */
    private fun unreadable(form: Form): String? = (form.sites + form.exceptSites).firstOrNull { it.isNotBlank() && Sites.normalizeTarget(it) == null }

    /** I44: the kinds a limit and blocked hours go on; a schedule's hours are its schedule. */
    private fun takesRules(mode: BlockMode) = mode == BlockMode.HABIT || mode == BlockMode.ALLOWANCE

    /** Whether [Form.days] and their times are the block's: a schedule's hours, or when its rules count. */
    private fun usesDays(form: Form) = form.mode == BlockMode.SCHEDULE || (takesRules(form.mode) && form.rulesOn == true)

    private fun limited(form: Form) = form.mode == BlockMode.ALLOWANCE || (form.mode == BlockMode.HABIT && form.limitOn)

    private fun hasHours(form: Form) = takesRules(form.mode) && form.hoursOn

    private fun hours(form: Form): Schedule? = if (!hasHours(form)) null else Schedule(
        form.hoursDays,
        if (form.hoursAllDay) null else TimeWindow(form.hoursStartMin, form.hoursEndMin),
        form.hoursMore.map { DayWindow(it.days, TimeWindow(it.startMin, it.endMin)) },
    )

    private fun schedule(form: Form) = Schedule(
        form.days,
        if (form.allDay) null else TimeWindow(form.startMin, form.endMin),
        form.moreWindows.map { DayWindow(it.days, TimeWindow(it.startMin, it.endMin)) },
    )

    private fun trigger(form: Form): Trigger {
        val ms = form.timerMin * 60_000
        val apps = given(form.timerApps).orEmpty()
        return when {
            form.checklist && form.timer -> Trigger(TriggerType.COMBINED, ms, TriggerUnit.MS, if (form.combineOr) CombineMode.OR else CombineMode.AND, apps)
            form.timer -> Trigger(TriggerType.TIMER, ms, TriggerUnit.MS, habitPackages = apps)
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
        unitAmount = habit.unitAmount.coerceAtLeast(0), // I73
    )

    /** I42: whether a block on [devices] blocks anything there: phone apps hold on the phone, laptop apps on the laptop, sites on both. */
    private fun targetsOn(devices: Devices, phoneApps: Set<String>, laptopApps: Set<String>, sites: Set<String>, everything: Boolean = false): Boolean = when (devices) {
        Devices.BOTH -> everything || phoneApps.isNotEmpty() || laptopApps.isNotEmpty() || sites.isNotEmpty()
        Devices.PHONE -> everything || phoneApps.isNotEmpty() || sites.isNotEmpty()
        Devices.LAPTOP -> everything || laptopApps.isNotEmpty() || sites.isNotEmpty()
    }

    /** The phone's hints (`CreateBlockScreen`), first one that applies. */
    private fun problem(form: Form, hasTargets: Boolean, capMs: Long, hasItems: Boolean, onItsDevices: Boolean = true): String? {
        val capMin = capMs / 60_000
        val capped = form.caps?.any { it.min > 0 && it.targets.isNotEmpty() } == true
        return when {
            // Each becomes milliseconds: past a Long that wraps around, a daily limit to below zero,
            // which is no limit at all and which BlockEdits.loosens doesn't take for a bigger one.
            minutes(form).any { it > MAX_MINUTES } ->
                "That's more minutes than there are in a year"
            // Said, not dropped: the site would stay open, or leave a block it was in, without a word.
            unreadable(form) != null -> "\"${unreadable(form)}\" isn't a website"
            !hasTargets -> "Pick an app, add a website, or block everything"
            !onItsDevices -> "Nothing here is blocked on that device: add a website, or one of its apps"
            form.name.isBlank() -> "Give the block a name"
            limited(form) && !form.dailyOn && form.rowMin <= 0 && form.opensPerDay <= 0 && !capped -> "Set minutes a day, minutes in a row, or opens a day"
            limited(form) && form.dailyOn && form.allowanceMin <= 0 -> "Set how many minutes a day"
            limited(form) && form.rowMin > 0 && form.rowBreakMin <= 0 -> "Set how long the break is"
            limited(form) && form.caps.orEmpty().any { it.min <= 0 && it.targets.isNotEmpty() } -> "Set how many minutes each of those gets"
            limited(form) && form.caps.orEmpty().any { it.min > 0 && it.targets.isEmpty() } -> "Pick what those minutes are for"
            usesDays(form) && form.days.isEmpty() -> "Pick at least one day"
            usesDays(form) && badTimes(windows(form)) -> "Those times don't make sense"
            usesDays(form) && windows(form).any { (_, start, end) -> start == end } -> "Start and end time can't be the same"
            usesDays(form) && form.moreWindows.any { it.days.isEmpty() } -> "Pick at least one day for each time"
            hasHours(form) && form.hoursDays.isEmpty() -> "Pick at least one day for the blocked hours"
            hasHours(form) && badTimes(hoursWindows(form)) -> "Those times don't make sense"
            hasHours(form) && hoursWindows(form).any { (_, start, end) -> start == end } -> "Blocked hours can't start and end at the same time"
            hasHours(form) && form.hoursMore.any { it.days.isEmpty() } -> "Pick at least one day for each of the blocked hours"
            form.mode == BlockMode.LOCKDOWN && form.lockdownMin <= 0 -> "Set how long to block"
            form.lockOn == true && (form.lockDays.isEmpty() || form.lockMore.any { it.days.isEmpty() }) -> "Pick at least one day for each of the locked hours"
            form.lockOn == true && badTimes(lockWindows(form)) -> "Those times don't make sense"
            form.lockOn == true && lockWindows(form).any { (_, start, end) -> start == end } -> "Locked hours can't start and end at the same time"
            // A lock with no end but an emergency unlock isn't one to set here, nor on the phone.
            form.lockOn == true && Hours.week(lockSchedule(form)).size >= WEEK_MINUTES -> "Leave some time unlocked"
            form.mode != BlockMode.HABIT -> null
            !form.checklist && !form.timer -> "Pick at least one way to unlock it"
            form.checklist && !hasItems -> "Add at least one task"
            form.timer && form.timerMin <= 0 -> "Set the timer minutes"
            form.unlockMin <= 0 -> "Set how many minutes an unlock lasts"
            form.unlockMin > capMin -> "An unlock can't be longer than your daily unlock limit ($capMin min)"
            else -> null
        }
    }

    /** The most minutes any field takes: a (leap) year of them. */
    private const val MAX_MINUTES = 366L * 24 * 60
    private const val WEEK_MINUTES = 7 * 24 * 60

    private fun windows(form: Form): List<Triple<Set<Int>, Int, Int>> =
        (if (form.allDay) emptyList() else listOf(Triple(form.days, form.startMin, form.endMin))) + form.moreWindows.map { Triple(it.days, it.startMin, it.endMin) }

    private fun hoursWindows(form: Form): List<Triple<Set<Int>, Int, Int>> =
        (if (form.hoursAllDay) emptyList() else listOf(Triple(form.hoursDays, form.hoursStartMin, form.hoursEndMin))) +
            form.hoursMore.map { Triple(it.days, it.startMin, it.endMin) }

    private fun lockSchedule(form: Form) = Schedule(
        form.lockDays,
        if (form.lockAllDay) null else TimeWindow(form.lockStartMin, form.lockEndMin),
        form.lockMore.map { DayWindow(it.days, TimeWindow(it.startMin, it.endMin)) },
    )

    private fun lockWindows(form: Form): List<Triple<Set<Int>, Int, Int>> =
        listOfNotNull(Triple(form.lockDays, form.lockStartMin, form.lockEndMin).takeIf { !form.lockAllDay }) +
            form.lockMore.map { Triple(it.days, it.startMin, it.endMin) }

    private fun minutes(form: Form): List<Long> =
        listOf(form.timerMin, form.unlockMin, form.allowanceMin, form.rowMin, form.rowBreakMin, form.lockdownMin, form.finishVideoMin) +
            listOfNotNull(form.stepTo, form.stepBy, form.windDownMin) + form.byDay.orEmpty().values + form.caps.orEmpty().map { it.min }

    private fun badTimes(windows: List<Triple<Set<Int>, Int, Int>>) = windows.any { (days, start, end) ->
        days.any { it !in 1..7 } || start !in 0 until 1440 || end !in 0 until 1440
    }
}
