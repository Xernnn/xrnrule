package com.xern.xrnrule.domain

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * The state machine from `docs/domain-contract.md` §2. Pure and deterministic: [reduce] takes
 * the current [World], one [BlockEvent] and a [Clock], and returns an [Outcome]. It performs
 * no I/O and never mutates its inputs.
 *
 * Every invariant in the contract has a matching test: `domain/src/test/.../InvariantTests.kt`
 * (`i01_*` .. `i54_*`) and `RulesThatStayTest.kt` (`i58_*` on).
 */
class BlockEngine {

    companion object {
        /** How far ahead [timeLeft] counts down to blocked hours: a clock of days says nothing. */
        const val HOURS_AHEAD_MS = 24L * 60 * 60 * 1000

        /** How many days a habit row shows as squares ([habitDays]). */
        const val HABIT_DAYS = 14

        /** Far more sites than anyone's blocks name: past it [widerOf] starts over. */
        private const val MAX_WIDER = 2_000
    }

    fun reduce(world: World, event: BlockEvent, clock: Clock): Outcome = reduceAt(world, event, ClockReading.of(clock))

    private fun reduceAt(world: World, event: BlockEvent, clock: ClockReading): Outcome {
        val effects = mutableListOf<Effect>()

        var w = when (event) {
            // I47: a page that played before this start says so again if it still does.
            is BlockEvent.BootOrColdStart -> rebuild(world, clock, effects).copy(backgroundSites = emptySet())
            is BlockEvent.ForegroundChanged -> onForegroundChanged(world, event, clock, effects)
            is BlockEvent.BackgroundChanged -> accrueAndCheckTimers(world, clock, effects).copy(backgroundSites = event.sites) // I47
            is BlockEvent.Tick -> accrueAndCheckTimers(world, clock, effects)
            // What was in front until now counts as it was: the apps that counted, a call that didn't.
            is BlockEvent.AppCategories -> accrueAndCheckTimers(world, clock, effects).copy(categoryApps = event.byCategory) // I67
            is BlockEvent.CallChanged -> accrueAndCheckTimers(world, clock, effects).copy(callPkg = event.pkg) // I68
            is BlockEvent.ToggleChecklistItem -> onToggleItem(world, event, clock, effects)
            is BlockEvent.TagScanned -> onTagScanned(world, event.tag, clock, effects)
            is BlockEvent.Redeem -> onRedeem(world, event.blockId, clock, effects)
            is BlockEvent.UserResetEarned -> onUserReset(world, event.blockId, clock)
            is BlockEvent.TimerControl -> onTimerControl(world, event, clock)
            is BlockEvent.StartLockdown -> world.withLockdownStarted(event.blockId, clock, event.untilWall) // I21, I69
            is BlockEvent.StartPause -> onStartPause(world, event, clock, effects)
            is BlockEvent.EndPause -> world.copy(pause = null)
            is BlockEvent.SharedStateMerged ->
                adoptShared(world, SharedState.merge(event.base, SharedState.of(world), event.remote, clock.nowWallMs(), world.deviceKind), clock) // I26
            is BlockEvent.SettingsHeldTo -> world.heldTo(event.agreed, event.seen, clock.nowMonotonicMs()) // I57
            is BlockEvent.BeginOverride -> onBeginOverride(world, event, clock)
            is BlockEvent.CancelOverride -> world.copy(pendingOverride = null)
            is BlockEvent.ClaimOverride -> onClaimOverride(world, event, clock, effects)
            is BlockEvent.LogHabit -> onLogHabit(world, event, clock)
            is BlockEvent.SetHabitEntry -> onSetHabitEntry(world, event, clock)
            is BlockEvent.HabitServerPulled -> world.mergeHabitRecords(event.habits, event.entries, event.full).copy( // I38
                habitSyncSeq = if (event.full) event.seq else maxOf(world.habitSyncSeq, event.seq),
                habitServerEpoch = event.epoch ?: world.habitServerEpoch,
                habitDayStartHour = event.dayStartHour?.coerceIn(0, 23) ?: world.habitDayStartHour,
            )
            is BlockEvent.HabitServerPushed ->
                world.afterHabitPush(event.sent, event.accepted, event.rejectedHabits, event.rejectedEntries) // I38
            is BlockEvent.StartFocus -> onStartFocus(world, event.habitId, clock)
            is BlockEvent.PauseFocus -> onPauseFocus(world, event.breakMs, clock)
            is BlockEvent.EndFocus -> if (world.focus == null) world else fold(world, clock).copy(focus = null)
            is BlockEvent.VideoChanged -> accrueAndCheckTimers(world, clock, effects).copy(video = event.video) // I72
            is BlockEvent.SaveCredit -> onSaveCredit(world, event.blockId, clock) // I74
            is BlockEvent.OpenBank -> onOpenBank(world, event.blockId, clock) // I74
            is BlockEvent.OutsideRead -> onOutsideRead(world, event, clock) // I76
        }

        // Housekeeping sweep after every event: day rollover, credit expiry (I1), tamper (I3),
        // unlock time-up + 30s warning (G3), lockdown end (I21), break end (I25). Keeping this out of the
        // per-event handlers means a plain Tick and a Redeem both re-evaluate expiry the same way.
        w = sweep(w, clock, effects)
        w = letFinish(world, w, clock) // I72: after the sweep, which may have counted the last minute
        if (event is BlockEvent.ForegroundChanged || event is BlockEvent.Tick) {
            w = trackOpens(w, clock) // I52, I53
            w = noteWould(w, clock, effects) // I63
        }
        // I36: habit items follow the entries, whatever moved them (a log here, the focus timer,
        // the habit server); after the sweep, so a block it just re-armed can earn again.
        w = refreshHabitItems(w, clock, effects)
        // I55: on the phone, what came from elsewhere unbacked may be backed now (its entry arrived).
        w = recheckHeld(w, clock)

        val desired = shieldPlan(w, clock)
        val plan = if (desired != world.appliedShield || event is BlockEvent.BootOrColdStart) desired else null
        return Outcome(w.copy(appliedShield = desired), plan, effects)
    }

    // ---- shield projection -------------------------------------------------------------

    /**
     * Sites are evaluated per configured domain, like packages (I18), each of every block covering
     * it: one naming it, or the site it's a page or a subdomain of (I46). A domain's exceptions are
     * what every block blocking it leaves open ([Sites.common], I31), and what an unlock opens under it (I6): a
     * block's unlock opens its own page for the block on the whole site too, and nothing else of it.
     * Blocks on everything (I70) are asked about every site at once ([Sites.ALL]), and about each
     * named domain they cover too, and each site one of their limits has minutes of its own for (I64).
     */
    fun shieldPlan(world: World, clock: Clock): ShieldPlan = planAt(world, ClockReading.of(clock))

    private fun planAt(world: World, clock: ClockReading): ShieldPlan {
        val every = world.blocks.filter { it.everything }
        val opened = openedParts(world)
        val domains = world.blocks.flatMapTo(mutableSetOf()) { it.targetSites } + every.flatMap { b -> b.caps.flatMap { it.sites } } + opened
        val asked = Asked(world, clock)
        val sites = domains
            .associateWith { site ->
                val wider = widerOf(site)
                val covering = world.blocks.filter { b ->
                    wider.any { it in b.targetSites } && wider.none { it in b.exceptSites } || b.everything && b.coversSite(site)
                }
                asked.blockers(covering, Target(site = site))
            }
            .filterValues { it.isNotEmpty() }
        val free = opened - sites.keys
        val all = if (every.isEmpty()) emptyList() else blockers(world, every, clock, Target(site = Sites.ALL))
        return ShieldPlan(
            blockedPackages = blockedPackages(world, clock),
            blockedSites = sites.keys,
            siteExceptions = sites
                .mapValues { (site, blocks) -> blocks.map { it.exceptSites }.reduce(Sites::common) + free.filter { Sites.matches(it, site) } }
                .filterValues { it.isNotEmpty() },
            allSites = all.isNotEmpty(),
            allExcept = if (all.isEmpty()) emptySet() else all.map { it.exceptSites }.reduce(Sites::common),
        )
    }

    /** [Sites.covering] of the sites the blocks name: the same few every second. */
    private val wider = ConcurrentHashMap<String, List<String>>()

    private fun widerOf(site: String): List<String> {
        if (wider.size > MAX_WIDER) wider.clear()
        return wider.getOrPut(site) { Sites.covering(site) }
    }

    /**
     * The parts of sites an open unlock may free of another block (I6), each asked about by itself:
     * what it names and what it leaves out (which stays blocked by the rest), where they meet what
     * the other blocks name and leave out.
     */
    private fun openedParts(world: World): Set<String> {
        val open = world.blocks.filter { it.state == BlockState.UNLOCKED }.flatMapTo(mutableSetOf()) { it.targetSites + it.exceptSites }
        if (open.isEmpty()) return emptySet()
        val named = world.blocks.flatMapTo(mutableSetOf()) { it.targetSites + it.exceptSites }
        fun Set<String>.met() = flatMapTo(mutableSetOf()) { part -> named.mapNotNull { Sites.overlap(part, it) } }
        return open.met().met() // twice: a third block may cut where two meet
    }

    /**
     * Blocked apps: this device's own, phone packages or laptop apps (I29). An app a block on
     * everything covers (I70), and nothing names, is blocked or not by which blocks cover it alone,
     * so the phone's hundred-odd such apps are asked about once for each set of them ([Asked]).
     */
    fun blockedPackages(world: World, clock: Clock): Set<String> {
        // I53: a laptop app's windows get closed, so a wait on the block's site must not reach it.
        val apps = if (world.deviceKind == DeviceKind.LAPTOP) world.withoutWaits() else world
        val targets = apps.blocks.map { it to apps.appTargets(it) }
        val every = apps.blocks.any { it.everything }
        val named = if (!every) emptySet() else apps.blocks.flatMapTo(HashSet()) { b ->
            apps.appTargets(b.copy(everything = false)) + b.caps.flatMap { it.apps + it.desktopApps }
        }
        val asked = Asked(apps, clock)
        return targets.flatMapTo(mutableSetOf()) { it.second }.filterTo(mutableSetOf()) { pkg ->
            if (pkg == world.callPkg) return@filterTo false // I68
            val covering = targets.mapNotNull { (b, of) -> b.takeIf { pkg in of } }
            asked.blockers(covering, Target(pkg = pkg), alike = every && pkg !in named).isNotEmpty()
        }
    }

    /**
     * [blockers] of many targets at one moment. What a block holds, it mostly holds from all its
     * targets alike, and most of them are covered by the same blocks: each such set is asked about
     * once, not once for every app and site in it, each second and at every answer to a page. A
     * target is asked about by itself where it matters which it is: under a cap, for its own
     * minutes (I64), and under an open unlock, which opens what both blocks name (I6); unless it's
     * [alike], said by the caller to be named by none of them.
     */
    private inner class Asked(private val world: World, private val clock: Clock) {
        private val held = HashMap<List<String>, List<Block>>()

        fun blockers(covering: List<Block>, target: Target, alike: Boolean = false): List<Block> =
            if (!alike && covering.any { it.caps.isNotEmpty() || it.state == BlockState.UNLOCKED }) blockers(world, covering, clock, target)
            else held.getOrPut(covering.map { it.id }) { blockers(world, covering, clock, target) }
    }

    /** I18: target domains currently blocked, evaluated per configured domain like packages. */
    fun blockedSites(world: World, clock: Clock): Set<String> = shieldPlan(world, clock).blockedSites

    /**
     * I22: the blocks keeping a target blocked, out of [all] that cover it; empty when it is
     * free. What [holds] blocks outright; blocks asking for a habit block unless one that is
     * UNLOCKED opens it for them (I6, I44). During a break (I25) the blocks it covers drop out first.
     * [target]: which one it is (I64, I67).
     */
    fun blockers(world: World, all: List<Block>, clock: Clock, target: Target): List<Block> {
        val here = all.filter { world.appliesHere(it) } // I42
        val covering = here.filterNot { lifted(world, it, clock) }
        val strict = covering.filter { it.inForce && holds(world, it, clock, target) }
        val habit = covering.filter { it.mode == BlockMode.HABIT }
        val open = habit.filter { it.state == BlockState.UNLOCKED }
        val asking = habit.filter { b -> b.inForce && asksForHabit(world, b, clock, target) && open.none { world.opensFor(b, it, target) } }
        return (strict + asking).distinct()
    }

    /** The blocks keeping this app or site blocked right now (I22, I31); empty when it is open. */
    fun blockersOf(world: World, pkg: String?, site: String?, clock: Clock): List<Block> =
        blockers(world, world.blocks.filter { covers(world, it, pkg, site) }, clock, Target(pkg, site))

    fun isAppUnlocked(world: World, pkg: String): Boolean =
        world.blocks.any { pkg in world.appTargets(it) && it.state == BlockState.UNLOCKED }

    /** I5: the shield is on for a block in every state except UNLOCKED. */
    fun shieldOn(world: World, blockId: String, clock: Clock): Boolean {
        val b = world.block(blockId) ?: return false
        return isBlocking(world, b, clock)
    }

    /**
     * Whether this one block, on its own, is blocking its targets right now (contract §2.2): all of
     * them, or [target] when one is asked about (I64).
     */
    fun isBlocking(world: World, block: Block, clock: Clock, target: Target? = null): Boolean {
        if (!block.inForce || !world.appliesHere(block)) return false // I42, I63
        if (lifted(world, block, clock)) return false // I25
        return holds(world, block, clock, target) ||
            (asksForHabit(world, block, clock, target) && block.state != BlockState.UNLOCKED)
    }

    /** Whether it's blocking anything: all its targets, or some of them by their own minutes (I64). */
    fun isBlockingAny(world: World, block: Block, clock: Clock): Boolean =
        isBlocking(world, block, clock) || capTargets(world, block).any { isBlocking(world, block, clock, it) }

    /** I64: one target of each of [block]'s caps that has any here. */
    private fun capTargets(world: World, block: Block): List<Target> = block.caps.mapNotNull { cap ->
        val app = when (world.deviceKind) {
            DeviceKind.PHONE -> cap.apps
            DeviceKind.LAPTOP -> cap.desktopApps
            null -> cap.apps + cap.desktopApps
        }.firstOrNull()
        app?.let { Target(pkg = it) } ?: cap.sites.firstOrNull()?.let { Target(site = it) }
    }

    /** What keeps [block] blocking whatever its habit's state: nothing but time or bought minutes lift these (I22, I44). */
    private fun holds(world: World, block: Block, clock: Clock, target: Target? = null): Boolean {
        if (lockdownRemainingMs(world, block.id, clock) > 0) return true // I21, I69: whatever else it allows
        if (waitingToOpen(world, block.id)) return true // I53
        val bought = overrideRemainingMs(world, block.id, clock) > 0 // I34
        if (inHoursNow(world, block, clock) && !bought) return true // I44, I66, I76
        val onBreak = block.hasLimit && scheduleActive(block, clock) && rowBreakRemainingMs(world, block, clock) > 0
        return when (block.mode) {
            BlockMode.HABIT -> onBreak || limitHolds(world, block, clock, target)
            BlockMode.ALLOWANCE -> onBreak || (limitHolds(world, block, clock, target) && !bought) // I32: a bought minute doesn't lift a forced break
            BlockMode.SCHEDULE, BlockMode.LOCKDOWN -> false // its hours, its lockdown, above
        }
    }

    /** I44: a used-up daily limit that a habit can't get past: all but a HABIT block with its limit first. */
    fun limitHolds(world: World, block: Block, clock: Clock, target: Target? = null): Boolean =
        scheduleActive(block, clock) && limitSpentToday(world, block, clock, target)

    /** [limitHolds] whenever the schedule is on: until the day is over. */
    fun limitSpentToday(world: World, block: Block, clock: Clock, target: Target? = null): Boolean =
        block.hasLimit && !block.limitComesFirst && limitSpent(world, block, clock, target)

    /** I19, I52, I64: the day's minutes or opens are gone, or [target]'s own minutes are; a video let finish lifts minutes (I72). */
    private fun limitSpent(world: World, block: Block, clock: Clock, target: Target?): Boolean =
        (finishLeftMs(world, block, clock) == 0L && minutesSpent(world, block, clock, target)) || opensReached(world, block, clock)

    /** I19, I64: the day's minutes, or [target]'s own, are used up. */
    private fun minutesSpent(world: World, block: Block, clock: Clock, target: Target?): Boolean =
        dailyLimitReached(world, block, clock) || capReached(world, block, target, clock) != null

    /** I72: what's left of the video [block] lets finish, while it's the one in front; 0 otherwise. */
    fun finishLeftMs(world: World, block: Block, clock: Clock): Long {
        val f = world.finishing[block.id] ?: return 0
        val site = world.foregroundSite ?: return 0
        if (world.video?.key != f.videoKey || !block.coversSite(site)) return 0
        return (f.untilMonotonic - clock.nowMonotonicMs()).coerceAtLeast(0)
    }

    /** I72: [block] let a video finish today, here or (unless each device has its own limit) elsewhere. */
    fun finishedToday(world: World, block: Block, clock: Clock): Boolean {
        val today = clock.startOfLocalDayMs()
        if ((world.progress[block.id]?.finishedAtWall ?: 0) >= today) return true
        return !block.perDevice && world.otherAllowance[block.id].orEmpty().values.any { it.finishedAtWall >= today }
    }

    /**
     * I72: [after], the world [before] became, with each block whose minutes ran out in between
     * for the site in front letting the video playing there finish, if it's short enough, the block
     * isn't locked (I50) and hasn't let one finish today.
     */
    private fun letFinish(before: World, after: World, clock: Clock): World {
        val video = after.video ?: return after
        val site = after.foregroundSite ?: return after
        val left = video.endsAtMonotonic - clock.nowMonotonicMs()
        if (left <= 0) return after
        val target = Target(after.foregroundPkg, site)
        var w = after
        for (block in after.blocks) {
            if (block.finishVideoMs <= 0 || left > block.finishVideoMs || block.id in after.finishing) continue
            if (!block.inForce || !after.appliesHere(block) || !block.hasLimit || !block.coversSite(site)) continue
            if (BlockEdits.locked(block, clock.nowWallMs()) || finishedToday(after, block, clock) || !scheduleActive(block, clock)) continue
            val was = before.block(block.id) ?: continue
            if (minutesSpent(before, was, clock, target) || !minutesSpent(after, block, clock, target)) continue
            val p = w.progress[block.id] ?: freshProgress(block.id, clock)
            w = w.copy(
                finishing = w.finishing + (block.id to Finishing(video.key, video.endsAtMonotonic + Defaults.FINISH_SLACK_MS)),
                progress = w.progress + (block.id to p.copy(finishedAtWall = clock.nowWallMs())),
            )
        }
        return w
    }

    /**
     * I44: whether a HABIT block wants its habit done right now: while its schedule is on, and with
     * the limit first only once the day's free minutes or opens are gone.
     */
    fun asksForHabit(world: World, block: Block, clock: Clock, target: Target? = null): Boolean =
        block.mode == BlockMode.HABIT && scheduleActive(block, clock) &&
            (!block.limitComesFirst || limitSpent(world, block, clock, target))

    /** I44: inside the hours [block] blocks outright: its [Block.blockedHours], or a SCHEDULE block's schedule. */
    fun inBlockedHours(block: Block, clock: Clock): Boolean =
        if (block.mode == BlockMode.SCHEDULE) scheduleActive(block, clock)
        else block.blockedHours?.let { active(it, clock) } == true

    /** I44, I66, I76: hours hold [block] now: its own past their free minutes, or a focus event or night it follows. */
    private fun inHoursNow(world: World, block: Block, clock: Clock): Boolean =
        (inBlockedHours(block, clock) && windDownLeftMs(world, block, clock) == 0L) || inOutsideHours(world, block, clock)

    /** I76: the focus events and nights [block] follows. */
    private fun outsideOf(world: World, block: Block): List<OutsideHours> =
        if (!block.followFocus && !block.followBed) emptyList()
        else world.outside.values.filter { it.kind == OutsideHours.FOCUS && block.followFocus || it.kind == OutsideHours.BED && block.followBed }

    /** I76: inside a focus event or a night [block] follows; the first of those on, focus first. */
    fun outsideOn(world: World, block: Block, clock: Clock): OutsideHours? =
        outsideOf(world, block).filter { it.on(clock.nowWallMs()) }.minByOrNull { if (it.kind == OutsideHours.FOCUS) 0 else 1 }

    fun inOutsideHours(world: World, block: Block, clock: Clock): Boolean = outsideOn(world, block, clock) != null

    /** I76: when the focus events and nights [block] follows that hold at [atWall], one after another, are over; null if none does. */
    fun outsideOverAt(world: World, block: Block, atWall: Long): Long? {
        val mine = outsideOf(world, block)
        var t = atWall
        var end: Long? = null
        while (true) {
            val next = mine.filter { it.on(t) }.maxOfOrNull { it.endWall } ?: return end
            end = next
            t = next
        }
    }

    /**
     * I76: how long until a focus event or night [block] follows begins, as [hoursBeginInMs] for
     * its own hours; null inside one, or with none within [HOURS_AHEAD_MS].
     */
    fun outsideBeginInMs(world: World, block: Block, clock: Clock): Long? {
        if (block.mode == BlockMode.LOCKDOWN || inOutsideHours(world, block, clock)) return null
        val now = clock.nowWallMs()
        val at = outsideOf(world, block).map { it.startWall }.filter { it > now }.minOrNull() ?: return null
        if (at - now > HOURS_AHEAD_MS) return null
        val pause = if (pausable(block, clock)) pauseRemainingMs(world, clock) else 0
        return maxOf(at - now, pause, overrideRemainingMs(world, block.id, clock))
    }

    /** Why [block] is blocking right now (all its targets, or [target]), the firmest reason first; null when it isn't (I44). */
    fun blockReason(world: World, block: Block, clock: Clock, target: Target? = null): BlockReason? = when {
        !isBlocking(world, block, clock, target) -> null
        lockdownRemainingMs(world, block.id, clock) > 0 -> BlockReason.LOCKDOWN
        waitingToOpen(world, block.id) -> BlockReason.WAIT
        inHoursNow(world, block, clock) && overrideRemainingMs(world, block.id, clock) == 0L -> BlockReason.HOURS
        block.hasLimit && rowBreakRemainingMs(world, block, clock) > 0 -> BlockReason.BREAK
        limitHolds(world, block, clock, target) -> BlockReason.LIMIT
        else -> BlockReason.HABIT
    }

    /** I19: the daily limit is on and used up (0 means no daily limit, only the row rule). */
    fun dailyLimitReached(world: World, block: Block, clock: Clock): Boolean =
        limitTodayMs(world, block, clock).let { it > 0 && allowanceUsedMs(world, block, clock) >= it }

    /** I65: [block]'s daily limit today, with what yesterday left; 0 when it has none. */
    fun limitTodayMs(world: World, block: Block, clock: Clock): Long {
        val today = clock.epochDay()
        val base = block.limitOn(today)
        if (base <= 0 || !block.carriesOver) return base
        return base + (world.carry[block.id]?.takeIf { it.day == today }?.ms ?: 0)
    }

    /** I64: the cap that keeps [target] blocked: one of [block]'s that covers it, with its minutes gone. */
    fun capReached(world: World, block: Block, target: Target?, clock: Clock): TargetCap? {
        if (target == null || block.caps.isEmpty()) return null
        return block.caps.firstOrNull { it.covers(target, world.deviceKind) && capUsedMs(world, block, it, clock) >= it.ms }
    }

    /** I64: today's use of [cap]'s targets, here plus on the other devices unless each has its own (I33). */
    fun capUsedMs(world: World, block: Block, cap: TargetCap, clock: Clock): Long {
        val keys = cap.keys
        fun used(of: Map<String, Long>) = keys.sumOf { of[it] ?: 0 }
        val p = world.progress[block.id]
        val here = if (p == null || dayRolled(p, clock)) 0 else used(p.targetMs)
        if (block.perDevice) return here
        val today = clock.startOfLocalDayMs()
        return here + world.otherAllowance[block.id].orEmpty().values.sumOf { if (it.dayStartWall == today) used(it.targets) else 0 }
    }

    /**
     * I66: the free minutes left at the start of the blocked hours that are on now; 0 outside them,
     * past their first [Defaults.WIND_DOWN_SPAN_MS], and once they're used.
     */
    fun windDownLeftMs(world: World, block: Block, clock: Clock): Long {
        val began = windDownBegan(block, clock) ?: return 0
        val these = began..clock.nowWallMs() // hours moved to begin earlier still hold what was used since they first began
        val here = world.progress[block.id]?.let { if (it.windStartWall in these) it.windMs else 0 } ?: 0
        val there = if (block.perDevice) 0 else world.otherAllowance[block.id].orEmpty().values.sumOf { if (it.windStartWall in these) it.windMs else 0 }
        return (block.windDownMs - here - there).coerceAtLeast(0)
    }

    /** I66: when the blocked hours on now began, while their first hour runs; null otherwise. */
    private fun windDownBegan(block: Block, clock: Clock): Long? {
        if (block.windDownMs <= 0 || !inBlockedHours(block, clock)) return null
        val hours = if (block.mode == BlockMode.SCHEDULE) block.schedule else block.blockedHours ?: return null
        val began = Hours.around(hours, clock)?.first ?: return null
        return began.takeIf { clock.nowWallMs() - it < Defaults.WIND_DOWN_SPAN_MS }
    }

    /** I52: today's opens of [block], here plus on the other devices unless each has its own (I33). */
    fun opensUsed(world: World, block: Block, clock: Clock): Int {
        val p = world.progress[block.id]
        val here = if (p == null || dayRolled(p, clock)) 0 else p.opens
        if (block.perDevice) return here
        val today = clock.startOfLocalDayMs()
        return here + world.otherAllowance[block.id].orEmpty().values.sumOf { if (it.dayStartWall == today) it.opens else 0 }
    }

    /** I52: the day's opens are gone and the last one is over: it runs until you've left it. */
    fun opensReached(world: World, block: Block, clock: Clock): Boolean =
        block.opensPerDay > 0 && opensUsed(world, block, clock) >= block.opensPerDay && !openRunning(world, block, clock)

    private fun openRunning(world: World, block: Block, clock: Clock): Boolean =
        world.openRuns[block.id]?.let { it.waitUntilMonotonic == null && live(it, clock) } == true

    private fun live(run: OpenRun, clock: Clock): Boolean = clock.nowWallMs() - run.lastInFrontWall < Defaults.OPEN_GRACE_MS

    /** I53: held until [trackOpens] ends the wait, so that not even its last moment counts as use. */
    private fun waitingToOpen(world: World, blockId: String) = world.openRuns[blockId]?.waitUntilMonotonic != null

    /** I53: what's left of the wait before [blockId] opens. */
    fun openWaitRemainingMs(world: World, blockId: String, clock: Clock): Long =
        ((world.openRuns[blockId]?.waitUntilMonotonic ?: return 0) - clock.nowMonotonicMs()).coerceAtLeast(0)

    /**
     * I19: today's used allowance, here plus on the other devices (§2.4) unless each device has
     * its own (I33); a progress window or a report from an earlier day counts as zero.
     */
    fun allowanceUsedMs(world: World, block: Block, clock: Clock): Long {
        val p = world.progress[block.id]
        val here = if (p == null || dayRolled(p, clock)) 0 else p.limitUsed(block)
        if (block.perDevice) return here
        val today = clock.startOfLocalDayMs()
        val elsewhere = world.otherAllowance[block.id].orEmpty().values.sumOf { if (it.dayStartWall == today) it.ms else 0 }
        return here + elsewhere
    }

    /**
     * I32: use in a row so far: this device's run, plus other devices' (unless [Block.perDevice])
     * while they haven't rested [Block.sessionBreakMs] since.
     */
    fun rowUsedMs(world: World, block: Block, clock: Clock): Long {
        if (!block.hasRowRule) return 0
        val now = clock.nowWallMs()
        val here = world.runs[block.id]?.takeIf { live(it, block, now) }?.ms ?: 0
        return here + rowElsewhereMs(world, block, now)
    }

    private fun rowElsewhereMs(world: World, block: Block, now: Long): Long =
        if (block.perDevice) 0
        else world.otherAllowance[block.id].orEmpty().values.sumOf { use -> use.run?.takeIf { live(it, block, now) }?.ms ?: 0 }

    private fun live(run: RunUse, block: Block, now: Long): Boolean =
        run.lastActiveWall > 0 && now - run.lastActiveWall < block.sessionBreakMs

    /** I32: what's left of a forced break: this device's, or any device's on a shared block. */
    fun rowBreakRemainingMs(world: World, block: Block, clock: Clock): Long {
        if (!block.hasRowRule) return 0
        val here = world.runs[block.id]?.breakUntilWall ?: 0
        val elsewhere = if (block.perDevice) 0 else world.otherAllowance[block.id].orEmpty().values.maxOfOrNull { it.run?.breakUntilWall ?: 0 } ?: 0
        return (maxOf(here, elsewhere) - clock.nowWallMs()).coerceAtLeast(0)
    }

    /**
     * I34: what's left of the minutes bought past this block. A per-device block's only count where
     * they were bought (I33), and none count while it's locked (I50), though they keep: an
     * emergency unlock gives back what's left of them.
     */
    fun overrideRemainingMs(world: World, blockId: String, clock: Clock): Long {
        val block = world.block(blockId)
        if (block != null && BlockEdits.locked(block, clock.nowWallMs())) return 0
        // One in [World.overrides] is a per-device block's only if bought before it was one, or by an older xrnrule.
        val shared = world.overrides[blockId]?.takeIf { block?.perDevice != true || it.deviceId == world.deviceId }
        val own = world.deviceOverrides[OverrideGrant.ownKey(blockId, world.deviceId)]
        return listOfNotNull(shared, own).maxOfOrNull { it.leftMs(clock) } ?: 0
    }

    /** I34: overrides of this block still to be had today, across devices. */
    fun overridesLeftToday(world: World, blockId: String, clock: Clock): Int {
        val used = if (world.overrideEpochDay != clock.epochDay()) 0 else world.overrideLog.keys.count { it.substringBeforeLast('@') == blockId }
        return (world.settings.overridesPerDay - used).coerceAtLeast(0)
    }

    /**
     * I34: why minutes can't be bought past [blocks] — the blockers of one target
     * ([blockersOf]) — right now, or null if they can: every one has to be a SOFT daily limit or
     * schedule, not locked (I50), not on a forced break, with overrides left today.
     */
    fun overrideRejection(world: World, blocks: List<Block>, clock: Clock): OverrideRejection? {
        if (world.settings.overridesPerDay <= 0) return OverrideRejection.OFF
        if (blocks.isEmpty() || blocks.any { !overridable(world, it, clock) }) return OverrideRejection.NOT_OVERRIDABLE
        if (blocks.any { overridesLeftToday(world, it.id, clock) <= 0 }) return OverrideRejection.NONE_LEFT
        return null
    }

    private fun overridable(world: World, block: Block, clock: Clock): Boolean =
        block.enforcementTier == EnforcementTier.SOFT && !BlockEdits.locked(block, clock.nowWallMs()) &&
            !waitingToOpen(world, block.id) && lockdownRemainingMs(world, block.id, clock) == 0L && when (block.mode) { // I50, I53, I69
            BlockMode.SCHEDULE -> true
            BlockMode.ALLOWANCE -> rowBreakRemainingMs(world, block, clock) == 0L
            BlockMode.HABIT, BlockMode.LOCKDOWN -> false
        }

    /**
     * What runs out first on an open app or site, for the corner clocks and their warnings: today's
     * limit, the row rule, a habit unlock, bought minutes, the daily break, or the time before
     * blocked hours (a SCHEDULE block's schedule) begin. Null when nothing meters it.
     */
    fun timeLeft(world: World, pkg: String?, site: String?, clock: Clock): TimeLeft? {
        val covering = world.blocks.filter { it.inForce && world.appliesHere(it) && covers(world, it, pkg, site) }
        if (covering.isEmpty()) return null
        val target = Target(pkg, site)
        val left = mutableListOf<TimeLeft>()
        for (b in covering) {
            val bought = overrideRemainingMs(world, b.id, clock)
            // I66: with free minutes at their start, hours beginning close nothing; those minutes, or their hour, running out do.
            if (b.windDownMs <= 0) hoursBeginInMs(world, b, clock)?.let { left += TimeLeft(it, ClockKind.HOURS, b.id) }
            outsideBeginInMs(world, b, clock)?.let { left += TimeLeft(it, ClockKind.HOURS, b.id) } // I76
            val free = windDownLeftMs(world, b, clock)
            if (free > 0 && bought == 0L) {
                left += TimeLeft(free, ClockKind.LIMIT, b.id)
                windDownBegan(b, clock)?.let { left += TimeLeft(it + Defaults.WIND_DOWN_SPAN_MS - clock.nowWallMs(), ClockKind.HOURS, b.id) }
            }
            if (bought > 0 && (inBlockedHours(b, clock) || inOutsideHours(world, b, clock))) left += TimeLeft(bought, ClockKind.OVERRIDE, b.id)
            if (b.hasLimit && scheduleActive(b, clock)) {
                // I65, I64: the block's own minutes, then those of this target.
                val limits = listOfNotNull(limitTodayMs(world, b, clock).takeIf { it > 0 }?.let { it - allowanceUsedMs(world, b, clock) }) +
                    b.caps.filter { it.covers(target, world.deviceKind) }.map { it.ms - capUsedMs(world, b, it, clock) }
                val finish = finishLeftMs(world, b, clock) // I72: the video's end, where the minutes are gone
                if (finish > 0) left += TimeLeft(finish, ClockKind.UNLOCK, b.id)
                for (rest in limits) {
                    when {
                        finish > 0 && rest <= 0 -> Unit
                        bought > 0 && rest <= 0 -> left += TimeLeft(bought, ClockKind.OVERRIDE, b.id)
                        rest > 0 || b.mode != BlockMode.HABIT -> left += TimeLeft(rest.coerceAtLeast(0), ClockKind.LIMIT, b.id)
                    }
                }
                if (b.hasRowRule) left += TimeLeft((b.sessionMs - rowUsedMs(world, b, clock)).coerceAtLeast(0), ClockKind.ROW, b.id)
            }
            if (b.mode == BlockMode.HABIT) {
                world.sessions[b.id]?.takeIf { b.state == BlockState.UNLOCKED }?.let { s ->
                    left += TimeLeft(s.leftMs(clock), ClockKind.UNLOCK, b.id)
                }
            }
        }
        val pause = pauseRemainingMs(world, clock)
        if (pause > 0 && blockers(world.copy(pause = null), covering, clock, target).any { pausable(it, clock) }) left += TimeLeft(pause, ClockKind.BREAK)
        return left.minByOrNull { it.ms }
    }

    /**
     * How long until [block]'s blocked hours (a SCHEDULE block's schedule) begin and close what is
     * open now; null inside them (bought minutes have their own clock there), or when they're more
     * than [HOURS_AHEAD_MS] off. A break the block is under (I25) or minutes bought past it (I34)
     * hold them off until they end, so it counts to whichever is later.
     */
    fun hoursBeginInMs(world: World, block: Block, clock: Clock): Long? {
        if (block.mode == BlockMode.LOCKDOWN || inBlockedHours(block, clock)) return null
        val at = BlockTexts.nextHoursAtWall(block, clock) ?: return null
        val now = clock.nowWallMs()
        // A window that never holds (start and end the same) begins nothing.
        if (at - now > HOURS_AHEAD_MS || !inBlockedHours(block, FixedClock(at, clock.zone()))) return null
        val pause = if (pausable(block, clock)) pauseRemainingMs(world, clock) else 0
        return maxOf(at - now, pause, overrideRemainingMs(world, block.id, clock))
    }

    /** I21: monotonic countdown, so moving the wall clock can't shorten it. */
    fun lockdownRemainingMs(world: World, blockId: String, clock: Clock): Long {
        val l = world.lockdowns[blockId] ?: return 0
        return (l.durationMs - (clock.nowMonotonicMs() - l.startedAtMonotonic)).coerceAtLeast(0)
    }

    /** I25: what's left of the running break, on the monotonic clock like a lockdown. */
    fun pauseRemainingMs(world: World, clock: Clock): Long {
        val p = world.pause ?: return 0
        return (p.durationMs - (clock.nowMonotonicMs() - p.startedAtMonotonic)).coerceAtLeast(0)
    }

    /** I25: a break may be started when none is running and none was taken today. */
    fun canPause(world: World, clock: Clock): Boolean =
        pauseRemainingMs(world, clock) == 0L && world.lastPauseEpochDay != clock.epochDay()

    /** I25: whether the running break lifts [block]: not while it's held until a time (I69). */
    private fun lifted(world: World, block: Block, clock: Clock): Boolean =
        pauseRemainingMs(world, clock) > 0 && pausable(block, clock) && lockdownRemainingMs(world, block.id, clock) == 0L

    /** I25: a break lifts SOFT blocks only, never a lockdown the user started on purpose or a locked block (I50). */
    fun pausable(block: Block, clock: Clock): Boolean =
        block.inForce && block.enforcementTier == EnforcementTier.SOFT && block.mode != BlockMode.LOCKDOWN &&
            !BlockEdits.locked(block, clock.nowWallMs())

    /** I9/I28: unlock time spent today; counters from an earlier day count as zero. */
    fun unlockUsedTodayMs(world: World, clock: Clock): Long =
        if (clock.epochDay() != world.dailyUsageEpochDay) 0 else world.dailyUnlockUsedMs + world.unlockLog.values.sum()

    /**
     * I9: what a new unlock is measured against: today's ended unlocks plus every open one at its
     * full length, so opening several blocks at once can't add up past the daily limit.
     */
    fun unlockCommittedMs(world: World, clock: Clock): Long =
        unlockUsedTodayMs(world, clock) + eveningUsedMs(world, clock) + world.sessions.values.sumOf { it.durationMs } +
            world.heldSessions.values.sumOf { it.session.durationMs } // I55: open elsewhere, so it counts

    /**
     * I9: until [Defaults.EVENING_ENDS_HOUR] the day before's unlocks still count: midnight falls in
     * the middle of an evening, and a full limit used up before it was a full limit again after it.
     */
    fun eveningUsedMs(world: World, clock: Clock): Long =
        if (clock.nowWallMs() >= eveningEndsWall(clock)) 0 else eveningOf(world, clock).values.sum()

    /** Whether today's own unlocks leave room for [ms] more, and only last evening's are in the way. */
    fun waitsForMorning(world: World, ms: Long, clock: Clock): Boolean = eveningUsedMs(world, clock).let { evening ->
        val all = unlockCommittedMs(world, clock) + ms
        evening > 0 && all > world.settings.dailyCapMs && all - evening <= world.settings.dailyCapMs
    }

    private fun eveningEndsWall(clock: Clock): Long =
        clock.localDate().atTime(Defaults.EVENING_ENDS_HOUR, 0).atZone(clock.zone()).toInstant().toEpochMilli()

    /** The unlocks begun yesterday, those of a day not yet rolled over among them. */
    private fun eveningOf(world: World, clock: Clock): Map<String, Long> {
        val today = clock.startOfLocalDayMs()
        val yesterday = clock.localDate().minusDays(1).atStartOfDay(clock.zone()).toInstant().toEpochMilli()
        val ended = if (world.dailyUsageEpochDay == clock.epochDay()) world.eveningLog else world.eveningLog + world.unlockLog
        return ended.filterKeys { key -> key.substringAfterLast('@').toLongOrNull()?.let { it in yesterday until today } == true }
    }

    /**
     * I44: whether [block] asks for its habit anywhere now, so that an unlock would open something:
     * not outside its schedule, during a break, or while its free minutes last. A block that holds
     * on another device only is judged by what is known of it here.
     */
    private fun asksAnywhere(world: World, block: Block, clock: Clock): Boolean = when {
        !block.inForce || lifted(world, block, clock) -> false
        world.appliesHere(block) -> asksForHabit(world, block, clock) || capTargets(world, block).any { asksForHabit(world, block, clock, it) }
        else -> asksForHabit(world, block, clock) || scheduleActive(block, clock) && (block.perDevice || block.caps.isNotEmpty())
    }

    /** Why [BlockEvent.Redeem] would be refused right now, or null if it would go through (I9, I44). */
    fun redeemRejection(world: World, blockId: String, clock: Clock): RejectReason? {
        val block = world.block(blockId)
        val credit = world.credits[blockId]
        if (block?.state != BlockState.EARNED || credit == null) return RejectReason.NOT_EARNED
        if (holds(world, block, clock)) return RejectReason.HELD // it would open nothing and spend the cap
        if (!asksAnywhere(world, block, clock)) return RejectReason.OPEN // likewise: nothing is shut
        if (unlockCommittedMs(world, clock) + credit.amountMs > world.settings.dailyCapMs) return RejectReason.CAP_REACHED
        return null
    }

    /**
     * When the unlock [block] has earned is lost unopened: its [Reward.creditTtlMs] after it was
     * earned, or the end of the day its window began in, whichever is first (I1, §2.1). Null when
     * there is none, and when habit items alone earned it: the same entries earn it again at once,
     * so nothing is lost.
     */
    fun lapseAtWall(world: World, block: Block, clock: Clock): Long? {
        if (block.state != BlockState.EARNED) return null
        val credit = world.credits[block.id] ?: return null
        if (habitsEarnedFrom(world, block, clock) != null) return null
        val dayEnd = world.progress[block.id]?.let {
            clock.localDate().plusDays(1).atStartOfDay(clock.zone()).toInstant().toEpochMilli()
        }
        return minOf(credit.expiresAtWall, dayEnd ?: Long.MAX_VALUE)
    }

    /** I18: in a target app, or on a target site (or a subdomain of one) the block doesn't except (I31). */
    fun covers(world: World, block: Block, pkg: String?, site: String?): Boolean =
        (pkg != null && pkg in world.appTargets(block)) || // I29: a laptop app is a target like a package, on the laptop
            (site != null && block.coversSite(site))

    // ---- habits (I23, I24, I35-I37) ---------------------------------------------------

    /** I23: the habit day a habit item counts: today's, or yesterday's. */
    fun itemDay(world: World, item: ChecklistItem, clock: Clock): Long {
        val today = world.habitDay(clock)
        return if (item.linkedDay == LinkedDay.YESTERDAY) today - 1 else today
    }

    /** I37: the running focus timer's ms not yet in an entry; 0 while paused or when there is none. */
    fun focusLiveMs(world: World, clock: Clock): Long {
        val run = world.focus?.takeIf { it.running } ?: return 0
        return (clock.nowMonotonicMs() - run.startedAtMonotonic).coerceAtLeast(0)
    }

    /**
     * I23, I37: an amount habit's amount on habit day [epochDay], in thousandths: its entry plus
     * the focus timer running here for that day.
     */
    fun habitAmount(world: World, habitId: String, epochDay: Long, clock: Clock): Long {
        val logged = (world.entry(habitId, epochDay)?.value ?: 0).coerceAtLeast(0)
        val live = world.focus?.takeIf { it.habitId == habitId && it.epochDay == epochDay }?.let { focusLiveMs(world, clock) / 60 } ?: 0
        return logged + live
    }

    /**
     * I23: Loop's value for a check on [epochDay], counting the days it fills in itself for a
     * check that isn't daily ([HabitEntry.YES_AUTO]).
     */
    fun checkValue(world: World, habit: Habit, epochDay: Long): Long {
        val own = world.entry(habit.id, epochDay)?.value ?: HabitEntry.UNKNOWN
        if (habit.frequency >= 1.0 || own == HabitEntry.YES_MANUAL || own == HabitEntry.SKIP) return own
        // An interval covering the day starts at most a period before it (LoopRules.buildIntervals).
        val span = habit.freqDen.coerceAtLeast(1) + 31L
        val upTo = epochDay + span
        val original = (epochDay - span..upTo).mapNotNull { d -> world.entry(habit.id, d)?.let { d to it.value } }.toMap()
        return LoopRules.computeEntries(habit, original)[epochDay] ?: own
    }

    /**
     * The last [count] habit days of [habit] up to today (§1), oldest first, as a habit row's
     * squares ([LoopRules.lastDays]): Loop's own days filled in for a check that isn't daily
     * included, and today's running focus timer for an amount.
     */
    fun habitDays(world: World, habit: Habit, clock: Clock, count: Int = HABIT_DAYS): List<LoopRules.DayMark> {
        val today = world.habitDay(clock)
        // An interval covering the oldest day starts at most a period before it (LoopRules.buildIntervals).
        val span = habit.freqDen.coerceAtLeast(1) + 31L
        val original = (today - count - span..today).mapNotNull { d -> world.entry(habit.id, d)?.let { d to it.value } }.toMap()
        val computed = LoopRules.computeEntries(habit, original).toMutableMap()
        if (habit.numerical) computed[today] = habitAmount(world, habit.id, today, clock)
        return LoopRules.lastDays(habit, computed, today, count)
    }

    /**
     * The habits still to do today, as xrnloop counts them at the top of its list ("5/8" leaves 3;
     * held to its own cases, `day-count-cases.json`): a skip is left out, and so is a day the goal
     * covers without it. Null with no habits at all.
     */
    fun habitsLeft(world: World, clock: Clock): Int? {
        val active = world.habits.filterNot { it.archived }.ifEmpty { return null }
        val today = world.habitDay(clock)
        return active.count { habit ->
            if (habit.numerical) {
                val own = world.entry(habit.id, today)?.value ?: HabitEntry.UNKNOWN
                val amount = habitAmount(world, habit.id, today, clock)
                // The day's share of the goal: 70 pages a week is 10 a day.
                val days = amount.toDouble() * habit.freqDen.coerceAtLeast(1)
                val met = if (habit.targetType == TargetType.AT_MOST) days <= habit.goal else days >= habit.goal
                own != HabitEntry.SKIP && !(met && (own != HabitEntry.UNKNOWN || amount > 0))
            } else {
                checkValue(world, habit, today).let { it == HabitEntry.UNKNOWN || it == HabitEntry.NO }
            }
        }
    }

    /** I23: how much of its habit a habit item has on its day; a check counts as 1. */
    fun itemAmount(world: World, item: ChecklistItem, clock: Clock): Long = itemAmountOn(world, item, itemDay(world, item, clock), clock)

    /** I23, I55: how much of its habit a habit item has on habit day [day]. */
    fun itemAmountOn(world: World, item: ChecklistItem, day: Long, clock: Clock): Long {
        val habit = item.habitId?.let(world::habit) ?: return 0
        if (habit.numerical) return habitAmount(world, habit.id, day, clock)
        val value = if (item.countsGoal) checkValue(world, habit, day) else world.entry(habit.id, day)?.value
        return when (value) {
            HabitEntry.YES_MANUAL -> 1
            HabitEntry.YES_AUTO -> if (item.countsGoal) 1 else 0
            else -> 0
        }
    }

    /** I36: how much of its habit a habit item has toward this block's next unlock. */
    fun habitAvailable(world: World, item: ChecklistItem, clock: Clock): Long =
        (itemAmount(world, item, clock) - item.spentOn(itemDay(world, item, clock))).coerceAtLeast(0)

    /**
     * I24: too many habits of HABIT [block] have paid for an unlock on the day they count, and
     * can't pay again that day, for the rest to open it: each is a check, done once a day (a count
     * or a timer can still add up to another unlock). Blocked by its habits, but nothing left to do
     * about it until the next habit day: the block screen and card say so rather than asking for
     * habits that show done. Never while minutes in its own apps can open it instead (I15).
     */
    fun usedToday(world: World, block: Block, clock: Clock): Boolean {
        if (block.mode != BlockMode.HABIT || block.state != BlockState.ARMED) return false
        val items = world.items(block.id)
        val need = when (block.trigger.type) {
            TriggerType.TIMER -> return false
            TriggerType.COMBINED -> if (block.trigger.combineMode == CombineMode.OR) return false else items.size.toLong()
            TriggerType.CHECKLIST -> block.trigger.requiredAmount.takeIf { it != Defaults.ALL_ITEMS } ?: items.size.toLong()
        }
        val spent = items.count { item ->
            val habit = item.habitId?.let(world::habit) ?: return@count false
            habit.kind == HabitKind.CHECK && !itemReady(world, item, clock) && item.spentOn(itemDay(world, item, clock)) > 0
        }
        return spent > 0 && items.size - spent < need
    }

    /** I9: ARMED [block]'s next unlock no longer fits today's unlock time, so doing its habit opens nothing today. */
    fun noUnlockTimeLeft(world: World, block: Block, clock: Clock): Boolean =
        block.state == BlockState.ARMED && unlockCommittedMs(world, clock) + block.reward.unlockDurationMs > world.settings.dailyCapMs

    /** I36: whether a habit item has an unlock's worth of its habit; never for an "at most" habit. */
    fun itemReady(world: World, item: ChecklistItem, clock: Clock): Boolean {
        val unit = unitOf(world, item) ?: return false
        return habitAvailable(world, item, clock) >= unit
    }

    /** I36, I73: how much of its habit one unlock of habit item [item] needs and spends; null when it opens nothing. */
    fun unitOf(world: World, item: ChecklistItem): Long? {
        val habit = item.habitId?.let(world::habit) ?: return null
        val unit = habit.unlockUnit ?: return null
        return if (habit.numerical && item.unitAmount > 0) item.unitAmount else unit
    }

    // ---- trigger evaluation ----------------------------------------------------------

    /** I11 / I14 / I15. */
    fun triggerMet(world: World, block: Block): Boolean {
        val p = world.progress[block.id]
        return when (block.trigger.type) {
            TriggerType.TIMER -> timerMet(p, block)
            TriggerType.CHECKLIST -> checklistThresholdMet(world, block)
            TriggerType.COMBINED -> {
                val timer = timerMet(p, block)
                val checklist = checklistAllDone(world, block)
                when (block.trigger.combineMode) { // I15
                    CombineMode.AND -> timer && checklist
                    CombineMode.OR -> timer || checklist
                }
            }
        }
    }

    private fun timerMet(progress: HabitProgress?, block: Block): Boolean =
        (progress?.accumulatedMs ?: 0) >= block.trigger.requiredAmount

    private fun checklistThresholdMet(world: World, block: Block): Boolean {
        val items = world.items(block.id)
        if (items.isEmpty()) return false // I14
        val need =
            if (block.trigger.requiredAmount == Defaults.ALL_ITEMS) items.size.toLong()
            else block.trigger.requiredAmount
        return items.count { it.done } >= need
    }

    /** COMBINED's checklist half always means "every item" — no partial threshold (I15). */
    private fun checklistAllDone(world: World, block: Block): Boolean {
        val items = world.items(block.id)
        return items.isNotEmpty() && items.all { it.done } // I14-equivalent: empty never satisfies
    }

    // ---- event handlers ------------------------------------------------------------

    private fun onForegroundChanged(
        world: World,
        event: BlockEvent.ForegroundChanged,
        clock: Clock,
        effects: MutableList<Effect>,
    ): World {
        // Accrue time for the *previous* foreground app/site up to now, then switch.
        var w = accrueTimers(world, clock)
        val pkg = event.pkg
        val site = event.site
        val blocked = w.withoutWaits() // I53: a wait before opening isn't being blocked
        val met = when {
            pkg != null && pkg in blockedPackages(blocked, clock) -> pkg
            site != null && shieldPlan(blocked, clock).siteBlocked(site) -> Sites.normalize(site)
            else -> null
        }
        if (met != null) {
            val last = w.lastBlocked
            val now = clock.nowWallMs()
            if (last?.target != met || now - last.atWall >= Defaults.BLOCKED_AGAIN_MS) { // I51
                effects += if (met == pkg) Effect.BlockedImpression(met) else Effect.SiteBlocked(met)
                w = w.copy(lastBlocked = LastBlocked(met, now))
            }
        }
        w = w.copy(
            foregroundPkg = pkg,
            foregroundSite = site,
            foregroundChannels = if (site == null || !Channels.onVideoSite(site)) emptySet() else event.channels.mapNotNullTo(HashSet(), Channels::key), // I71
            video = if (site == world.foregroundSite) w.video else null, // I72: another page says its own
        )
        return checkTimerTriggers(w, clock, effects)
    }

    /** I53: this world with nothing waiting to open, for what only cares what really blocks. */
    private fun World.withoutWaits(): World =
        if (openRuns.values.none { it.waitUntilMonotonic != null }) this
        else copy(openRuns = openRuns.mapValues { it.value.copy(waitUntilMonotonic = null) })

    /**
     * I52, I53: who is opening what. An open is a target coming to the front after being out of
     * sight for [Defaults.OPEN_GRACE_MS] with nothing else in its way, and it counts only once any
     * wait before it is over. Blocks with a wait go first: a block without one on the same target
     * counts once the wait is over, so that leaving during it costs nothing anywhere.
     */
    private fun trackOpens(world: World, clock: Clock): World {
        val tracked = world.blocks.filter { it.hasOpenRule }
        if (tracked.isEmpty() && world.openRuns.isEmpty()) return world
        val now = clock.nowWallMs()
        val nowMono = clock.nowMonotonicMs()
        val fgPkg = world.foregroundPkg
        val fgSite = world.foregroundSite
        val free by lazy { blockersOf(world.withoutWaits(), fgPkg, fgSite, clock).isEmpty() }
        val runs = world.openRuns.filterKeys { id -> tracked.any { it.id == id } }.toMutableMap()
        var progress = world.progress
        fun count(block: Block) {
            val p = progress[block.id] ?: freshProgress(block.id, clock)
            progress = progress + (block.id to p.copy(opens = p.opens + 1))
            runs[block.id] = OpenRun(now)
        }
        for (block in tracked.sortedBy { if (waitsHere(world, it, fgSite)) 0 else 1 }) {
            val run = runs[block.id]
            if (!world.appliesHere(block) || !block.enabled || fgPkg != null && fgPkg == world.callPkg || !covers(world, block, fgPkg, fgSite) ||
                onFreeChannel(world, block) // I71
            ) {
                // Left during the wait: nothing spent, and the next time waits again.
                if (run != null && (run.waitUntilMonotonic != null || !live(run, clock))) runs.remove(block.id)
                continue
            }
            val wait = run?.waitUntilMonotonic
            when {
                wait != null -> if (nowMono >= wait) count(block) else runs[block.id] = run.copy(lastInFrontWall = now)
                run != null && live(run, clock) -> runs[block.id] = run.copy(lastInFrontWall = now)
                !free || !counts(world, block, clock) -> runs.remove(block.id)
                waitsHere(world, block, fgSite) -> runs[block.id] = OpenRun(now, nowMono + block.openWaitS * 1_000L)
                runs.values.any { it.waitUntilMonotonic != null } -> runs.remove(block.id)
                else -> count(block)
            }
        }
        return world.copy(openRuns = runs, progress = progress)
    }

    /** I71: the page in front belongs to a channel whose watching [block] doesn't count. */
    private fun onFreeChannel(world: World, block: Block): Boolean =
        block.freeChannels.isNotEmpty() && world.foregroundChannels.any { it in block.freeChannels }

    /** I53: a laptop app can't wait: a blocked one has its windows closed. Nor does a block that only watches hold anything (I63). */
    private fun waitsHere(world: World, block: Block, site: String?): Boolean =
        block.inForce && block.openWaitS > 0 && (site != null || world.deviceKind != DeviceKind.LAPTOP)

    /** I52: an open while the limit is on and isn't lifted: a break, bought minutes or a habit's unlock make it free. */
    private fun counts(world: World, block: Block, clock: Clock): Boolean =
        scheduleActive(block, clock) &&
            !(pausable(block, clock) && pauseRemainingMs(world, clock) > 0) &&
            overrideRemainingMs(world, block.id, clock) == 0L &&
            !(block.limitComesFirst && block.state == BlockState.UNLOCKED)

    /**
     * I63: a block that only watches would have blocked what's in front now, and nothing else does:
     * said once, and again only after [Defaults.BLOCKED_AGAIN_MS] without it, as a block screen met
     * is (I51).
     */
    private fun noteWould(world: World, clock: Clock, effects: MutableList<Effect>): World {
        val now = clock.nowWallMs()
        val watching = world.blocks.filter { it.enabled && it.watchSinceWall > 0 && world.appliesHere(it) }
        val runs = world.wouldRuns.filter { (id, at) -> now - at < Defaults.BLOCKED_AGAIN_MS && watching.any { it.id == id } }.toMutableMap()
        val pkg = world.foregroundPkg
        val site = world.foregroundSite
        val met = watching.filter { covers(world, it, pkg, site) }
        if (met.isNotEmpty() && (pkg == null || pkg != world.callPkg) && blockersOf(world, pkg, site, clock).isEmpty()) {
            for (block in met) {
                // An open past the day's last counts, as nothing stops it here; a block in force wouldn't have let it.
                val opensOver = block.opensPerDay > 0 && scheduleActive(block, clock) && opensUsed(world, block, clock) > block.opensPerDay
                if (!opensOver && !isBlocking(world, block.copy(watchSinceWall = 0), clock, Target(pkg, site))) continue
                if (block.id !in runs) {
                    val target = if (pkg != null && pkg in world.appTargets(block)) pkg else site?.let { Sites.normalize(it) }
                    if (target != null) effects += Effect.WouldBlock(block.id, target)
                }
                runs[block.id] = now
            }
        }
        return if (runs == world.wouldRuns) world else world.copy(wouldRuns = runs)
    }

    private fun accrueAndCheckTimers(world: World, clock: Clock, effects: MutableList<Effect>): World {
        val w = accrueTimers(world, clock)
        return checkTimerTriggers(w, clock, effects)
    }

    /**
     * Advances every live progress marker to now, crediting the time since the last marker to
     * whatever was foreground over that span.
     *
     * HABIT timers (I4): only while the counted app/site is foreground, and running, unless they
     * count time in other apps (I16): being in one is the start. "Counted" is
     * [Trigger.habitPackages] when set, else the block's own targets (I16, I18) — a set test,
     * so any of several targets counts (I17).
     *
     * ALLOWANCE (I19): while a target is foreground *and not shielded* — time spent looking at
     * the block screen isn't use — capped at the allowance; the same time runs the row rule (I32),
     * the minutes of that target (I64) and the free ones of blocked hours that just began (I66).
     * An app in a call isn't in use (I68).
     */
    private fun accrueTimers(before: World, clock: Clock): World {
        val world = accrueUnlockUse(before, clock)
        val nowMono = clock.nowMonotonicMs()
        val nowWall = clock.nowWallMs()
        val fgPkg = world.foregroundPkg
        val fgSite = world.foregroundSite

        var progress = world.progress
        for (b in world.blocks) {
            if (b.countsUse && b.id !in progress) {
                progress = progress + (b.id to freshProgress(b.id, clock))
            }
        }
        if (progress.isEmpty()) return world

        val plan = shieldPlan(world, clock)
        val fgShielded = plan.covers(fgPkg, fgSite)
        val inCall = fgPkg != null && fgPkg == world.callPkg // I68
        val playing = world.backgroundSites.filterNot(plan::siteBlocked) // I47
        val runs = world.runs.toMutableMap()
        progress = progress.mapValues { (blockId, p) ->
            val block = world.block(blockId) ?: return@mapValues p
            val delta = (nowMono - p.lastUpdated).coerceAtLeast(0)
            var next = p.copy(lastUpdated = nowMono)
            val inFront = !fgShielded && !inCall && covers(world, block, fgPkg, fgSite) && !onFreeChannel(world, block) // I71
            val heard = playing.filter(block::coversSite) // I47
            val inUse = inFront || heard.isNotEmpty()
            if (block.hasLimit && world.appliesHere(block) && inUse) { // I42
                if (block.hasRowRule) runs[blockId] = advanceRun(world, block, runs[blockId], delta, nowWall)
                val before = p.limitUsed(block)
                val used = before + delta
                val limit = if (block.watchSinceWall > 0) 0 else limitTodayMs(world, block, clock) // I63: how far past it goes is the point
                // Never less than was counted: a limit brought down below it (an edit, I65) would lower
                // it here, and the server's copy put it back, round after round.
                next = next.withLimitUsed(block, if (limit > 0) maxOf(before, minOf(used, limit)) else used)
                if (block.caps.isNotEmpty()) { // I64
                    val targets = heard.map { Target(site = it) } + if (inFront) listOf(Target(fgPkg, fgSite?.takeIf(block::coversSite))) else emptyList()
                    val keys = block.caps.flatMapTo(linkedSetOf()) { cap -> targets.flatMap { cap.keysOf(it, world.deviceKind) } }
                    next = next.copy(targetMs = next.targetMs + keys.associateWith { (next.targetMs[it] ?: 0) + delta })
                }
            }
            if (inUse && world.appliesHere(block)) { // I66
                windDownBegan(block, clock)?.let { began ->
                    val same = p.windStartWall in began..nowWall // never goes back to an earlier one: the later start wins a merge
                    next = next.copy(windStartWall = if (same) p.windStartWall else began, windMs = (if (same) p.windMs else 0) + minOf(delta, nowWall - began))
                }
            }
            if (block.mode == BlockMode.HABIT) {
                val hasTimer = block.trigger.type == TriggerType.TIMER || block.trigger.type == TriggerType.COMBINED
                val counted = if (block.trigger.habitPackages.isNotEmpty()) {
                    fgPkg != null && fgPkg in block.trigger.habitPackages // I16, on any device (I42)
                } else {
                    // I44: using the free minutes of a limit isn't waiting on the block screen (I4).
                    world.appliesHere(block) && covers(world, block, fgPkg, fgSite) && (!block.hasLimit || fgShielded)
                }
                if (hasTimer && (p.timerRunning || block.trigger.habitPackages.isNotEmpty()) && block.state == BlockState.ARMED && counted) {
                    next = next.copy(accumulatedMs = next.accumulatedMs + delta)
                }
            }
            next
        }
        return world.copy(progress = progress, runs = runs)
    }

    /**
     * I41: a self-paced unlock's use on this device: the time since its mark, while one of the
     * block's targets is in front and no other block shields it. A session without a mark only
     * gets one (after a reboot, or one adopted from another device).
     */
    private fun accrueUnlockUse(world: World, clock: Clock): World {
        if (world.sessions.values.none { it.selfPaced }) return world
        val nowMono = clock.nowMonotonicMs()
        val fgPkg = world.foregroundPkg
        val fgSite = world.foregroundSite
        val plan by lazy { shieldPlan(world, clock) }
        val sessions = world.sessions.mapValues { (blockId, s) ->
            val block = world.block(blockId)
            if (!s.selfPaced || block?.state != BlockState.UNLOCKED) return@mapValues s
            val delta = s.markMonotonic?.let { (nowMono - it).coerceAtLeast(0) } ?: 0
            val inCall = fgPkg != null && fgPkg == world.callPkg // I68
            val inFront = !inCall && covers(world, block, fgPkg, fgSite) && !plan.covers(fgPkg, fgSite) && !onFreeChannel(world, block) // I71
            val playing = world.backgroundSites.any { block.coversSite(it) && !plan.siteBlocked(it) } // I47
            val inUse = delta > 0 && world.appliesHere(block) && (inFront || playing) // I42
            val used = if (inUse) s.usedMs + (world.deviceId to (s.usedMs[world.deviceId] ?: 0) + delta) else s.usedMs
            s.copy(usedMs = used, markMonotonic = nowMono)
        }
        return world.copy(sessions = sessions)
    }

    /**
     * I32: [delta] more use in a row. Resting [Block.sessionBreakMs] since the last use starts a
     * fresh run; reaching [Block.sessionMs], counting other devices' live runs, starts the break.
     */
    private fun advanceRun(world: World, block: Block, run: RunUse?, delta: Long, nowWall: Long): RunUse {
        val r = run ?: RunUse()
        val rested = nowWall - r.lastActiveWall >= block.sessionBreakMs
        val ms = (if (rested) 0 else r.ms) + delta
        val reached = ms + rowElsewhereMs(world, block, nowWall) >= block.sessionMs
        val breakUntil = if (reached && r.breakUntilWall <= nowWall) nowWall + block.sessionBreakMs else r.breakUntilWall
        return RunUse(ms = ms, lastActiveWall = nowWall, breakUntilWall = breakUntil)
    }

    private fun checkTimerTriggers(world: World, clock: Clock, effects: MutableList<Effect>): World {
        var w = world
        w.blocks
            .filter {
                it.mode == BlockMode.HABIT && it.state == BlockState.ARMED &&
                    (it.trigger.type == TriggerType.TIMER || it.trigger.type == TriggerType.COMBINED)
            }
            .forEach { b -> if (triggerMet(w, b)) w = armedToEarned(w, b, clock, effects) }
        return w
    }

    private fun onToggleItem(
        world: World,
        event: BlockEvent.ToggleChecklistItem,
        clock: Clock,
        effects: MutableList<Effect>,
    ): World {
        val owner = world.checklist.entries.firstOrNull { (_, items) ->
            items.any { it.id == event.itemId }
        }?.key ?: return world
        val block = world.block(owner) ?: return world
        if (block.mode != BlockMode.HABIT || block.state != BlockState.ARMED) return world // I12, §2.2
        if (world.items(owner).any { it.id == event.itemId && it.derived }) return world // I23, I36
        if (event.done && world.items(owner).any { it.id == event.itemId && it.tag != null }) return world // I43: only its tag

        val updated = world.items(owner).map { item ->
            if (item.id != event.itemId) item
            else item.copy(
                done = event.done,
                doneAtMonotonic = if (event.done) clock.nowMonotonicMs() else null,
            )
        }
        var w = world.copy(checklist = world.checklist + (owner to updated))
        if (hasChecklist(block) && triggerMet(w, block)) {
            w = armedToEarned(w, block, clock, effects)
        }
        return w
    }

    /** I43: a read of [tag] ticks its items in every ARMED HABIT block, which may then be earned. */
    private fun onTagScanned(world: World, tag: String, clock: Clock, effects: MutableList<Effect>): World {
        var w = world
        for (block in world.blocks) {
            if (block.mode != BlockMode.HABIT || block.state != BlockState.ARMED) continue
            val items = w.items(block.id)
            if (items.none { it.tag == tag && !it.done }) continue
            val updated = items.map { if (it.tag == tag && !it.done) it.copy(done = true, doneAtMonotonic = clock.nowMonotonicMs()) else it }
            w = w.copy(checklist = w.checklist + (block.id to updated))
            val now = w.block(block.id) ?: continue
            if (hasChecklist(now) && triggerMet(w, now)) w = armedToEarned(w, now, clock, effects)
        }
        return w
    }

    private fun hasChecklist(block: Block): Boolean =
        block.trigger.type == TriggerType.CHECKLIST || block.trigger.type == TriggerType.COMBINED

    private fun onRedeem(
        world: World,
        blockId: String,
        clock: Clock,
        effects: MutableList<Effect>,
    ): World {
        val block = world.block(blockId) ?: return world
        redeemRejection(world, blockId, clock)?.let { reason -> // I9
            effects += Effect.RedeemRejected(blockId, reason)
            return world
        }
        val credit = world.credits.getValue(blockId)
        val epochDay = clock.epochDay()
        val sameDay = world.dailyUsageEpochDay == epochDay
        val session = UnlockSession(
            blockId = blockId,
            startedAtMonotonic = clock.nowMonotonicMs(),
            startedAtWall = clock.nowWallMs(),
            durationMs = credit.amountMs,
            selfPaced = block.selfPaced, // I41
            markMonotonic = if (block.selfPaced) clock.nowMonotonicMs() else null,
        )
        // I24: one unlock's worth of each habit item's habit pays for this unlock. Stamped here
        // rather than on earn, so a credit that expires unused (I1) spends nothing.
        val items = world.items(blockId)
        val spent = items.map { spendHabit(world, it, clock) }
        val checklist = if (spent == items) world.checklist else world.checklist + (blockId to spent)
        // I55: what it spent goes with it, so the phone can check it against its own entries.
        val paid = (items zip spent).filter { (was, now) -> was != now }
            .associate { (_, now) -> now.id to PaidUnit(now.spentEpochDay!!, now.spentAmount) }
        return world.copy(
            blocks = world.blocks.replace(blockId) { it.copy(state = BlockState.UNLOCKED) },
            credits = world.credits - blockId,
            sessions = world.sessions + (blockId to session.copy(paid = paid)),
            heldCredits = world.heldCredits - blockId,
            heldSessions = world.heldSessions - blockId,
            checklist = checklist,
            dailyUnlockUsedMs = if (sameDay) world.dailyUnlockUsedMs else 0,
            unlockLog = if (sameDay) world.unlockLog else emptyMap(),
            eveningLog = eveningOf(world, clock),
            dailyUsageEpochDay = epochDay,
        )
    }

    // ---- saved for the weekend (I74) ----------------------------------------------------

    /** I74: the Saturday (epoch day) of the week, Monday to Sunday, that [wall] is in: the weekend a saving there is for. */
    private fun weekendOf(wall: Long, zone: java.time.ZoneId): Long =
        Instant.ofEpochMilli(wall).atZone(zone).toLocalDate().with(java.time.temporal.ChronoField.DAY_OF_WEEK, 6).toEpochDay()

    /**
     * I74: what of [entries] ("blockId@deviceId@wall" -> ms, or "blockId@wall" for what was opened)
     * is [block]'s for the weekend of [weekend]; with [onlyBy], only what that device saved.
     */
    private fun bankFor(entries: Map<String, Long>, block: Block, weekend: Long, clock: Clock, onlyBy: String? = null): Long =
        entries.entries.sumOf { (key, ms) ->
            val wall = key.substringAfterLast('@').toLongOrNull()
            val mine = key.substringBefore('@') == block.id && (onlyBy == null || bankDevice(key) == onlyBy)
            if (wall != null && mine && weekendOf(wall, clock.zone()) == weekend) ms.coerceAtLeast(0) else 0
        }

    /** I74: the device a saving's key names. */
    private fun bankDevice(key: String): String = key.substringBeforeLast('@').substringAfter('@', "")

    /** I74: is it Saturday or Sunday. */
    fun isWeekend(clock: Clock): Boolean = clock.localDate().dayOfWeek.value >= 6

    /**
     * I74: saved for this week's weekend and not yet opened. On the phone a guarded block counts
     * only what the phone saved itself: what was earned elsewhere it can't check (I55).
     */
    fun bankLeftMs(world: World, block: Block, clock: Clock): Long {
        if (!block.bank) return 0
        val weekend = weekendOf(clock.nowWallMs(), clock.zone())
        val checks = world.deviceKind == DeviceKind.PHONE && BlockEdits.guarded(world.blocks, block, clock.nowWallMs())
        if (checks && world.deviceId.isEmpty()) return 0
        val saved = minOf(Defaults.BANK_MAX_MS, bankFor(world.bank, block, weekend, clock, world.deviceId.takeIf { checks }))
        return (saved - bankFor(world.bankUsed, block, weekend, clock)).coerceAtLeast(0)
    }

    /** I74: how much of [blockId]'s earned unlock [BlockEvent.SaveCredit] would save now; 0 when it can't. */
    fun bankSaveMs(world: World, blockId: String, clock: Clock): Long {
        val block = world.block(blockId) ?: return 0
        val credit = world.credits[blockId] ?: return 0
        if (!block.bank || block.mode != BlockMode.HABIT || block.state != BlockState.EARNED) return 0
        val room = Defaults.BANK_MAX_MS - bankFor(world.bank, block, weekendOf(clock.nowWallMs(), clock.zone()), clock)
        return minOf(credit.amountMs, room).coerceAtLeast(0)
    }

    /** I74: how long [BlockEvent.OpenBank] would open [blockId] for now; 0 when it can't. */
    fun bankOpenMs(world: World, blockId: String, clock: Clock): Long {
        val block = world.block(blockId) ?: return 0
        if (!block.bank || block.mode != BlockMode.HABIT || block.state != BlockState.ARMED || !isWeekend(clock)) return 0
        if (holds(world, block, clock) || !asksAnywhere(world, block, clock)) return 0
        val room = world.settings.dailyCapMs - unlockCommittedMs(world, clock) // I9
        return minOf(bankLeftMs(world, block, clock), room).coerceAtLeast(0)
    }

    /** I74: the earned unlock saved for the weekend: its habits spent as an unlock would, and back to ARMED. */
    private fun onSaveCredit(world: World, blockId: String, clock: Clock): World {
        val ms = bankSaveMs(world, blockId, clock)
        if (ms <= 0) return world
        val items = world.items(blockId)
        val spent = items.map { spendHabit(world, it, clock) } // I24
        val key = "$blockId@${world.deviceId}@${clock.nowWallMs()}"
        val w = world.copy(
            checklist = if (spent == items) world.checklist else world.checklist + (blockId to spent),
            bank = world.bank + (key to (world.bank[key] ?: 0) + ms),
        )
        return returnToArmed(w, w.block(blockId)!!, clock)
    }

    /** I74: an unlock out of what was saved for this weekend, as a redeem's, within today's unlock time (I9). */
    private fun onOpenBank(world: World, blockId: String, clock: Clock): World {
        val block = world.block(blockId) ?: return world
        val ms = bankOpenMs(world, blockId, clock)
        if (ms <= 0) return world
        val epochDay = clock.epochDay()
        val sameDay = world.dailyUsageEpochDay == epochDay
        val session = UnlockSession(
            blockId = blockId,
            startedAtMonotonic = clock.nowMonotonicMs(),
            startedAtWall = clock.nowWallMs(),
            durationMs = ms,
            selfPaced = block.selfPaced, // I41
            markMonotonic = if (block.selfPaced) clock.nowMonotonicMs() else null,
        )
        return world.copy(
            blocks = world.blocks.replace(blockId) { it.copy(state = BlockState.UNLOCKED) },
            credits = world.credits - blockId,
            sessions = world.sessions + (blockId to session),
            heldCredits = world.heldCredits - blockId,
            heldSessions = world.heldSessions - blockId,
            dailyUnlockUsedMs = if (sameDay) world.dailyUnlockUsedMs else 0,
            unlockLog = if (sameDay) world.unlockLog else emptyMap(),
            eveningLog = eveningOf(world, clock),
            dailyUsageEpochDay = epochDay,
            bankUsed = world.bankUsed + (session.key to ms),
        )
    }

    // ---- focus events and nights (I76) ------------------------------------------------

    /**
     * I76: the hours of one kind as just read: those not begun yet are replaced by what was read;
     * one begun stays, and only lasts longer if what was read does. What can't be right (no
     * length, too long, over, too far ahead, of another kind) is left out.
     */
    private fun onOutsideRead(world: World, event: BlockEvent.OutsideRead, clock: Clock): World {
        val now = clock.nowWallMs()
        val read = event.hours.filter { (key, h) ->
            key.startsWith("${event.kind}:") && h.kind == event.kind && h.endWall > h.startWall &&
                h.endWall - h.startWall <= Defaults.OUTSIDE_MAX_MS && h.endWall > now && h.startWall <= now + Defaults.OUTSIDE_AHEAD_MS
        }
        val begun = world.outside.filter { (_, h) -> h.kind == event.kind && h.startWall <= now }
        val kept = begun.mapValues { (key, was) ->
            read[key]?.let { was.copy(endWall = maxOf(was.endWall, minOf(it.endWall, was.startWall + Defaults.OUTSIDE_MAX_MS))) } ?: was
        }
        val others = world.outside.filterValues { it.kind != event.kind }
        return world.copy(outside = others + kept + read.filterKeys { it !in begun })
    }

    /** I34: the wait starts, unless one for the same blocks is already running. */
    private fun onBeginOverride(world: World, event: BlockEvent.BeginOverride, clock: Clock): World {
        val blocks = event.blockIds.mapNotNull(world::block)
        if (blocks.isEmpty() || blocks.size != event.blockIds.size) return world
        if (overrideRejection(world, blocks, clock) != null || blocks.none { isBlockingAny(world, it, clock) }) return world
        if (world.pendingOverride?.blockIds == event.blockIds) return world
        return world.copy(pendingOverride = PendingOverride(event.blockIds, clock.nowMonotonicMs(), clock.nowWallMs()))
    }

    /** I34: after the wait, with the phrase, and still allowed: the minutes, for every block at once. */
    private fun onClaimOverride(world: World, event: BlockEvent.ClaimOverride, clock: Clock, effects: MutableList<Effect>): World {
        fun reject(reason: OverrideRejection, keepWaiting: Boolean): World {
            effects += Effect.OverrideRejected(reason)
            return if (keepWaiting) world else world.copy(pendingOverride = null)
        }
        val pending = world.pendingOverride ?: return reject(OverrideRejection.NOT_STARTED, keepWaiting = true)
        val settings = world.settings
        val waited = clock.nowMonotonicMs() - pending.sinceMonotonic
        if (waited < settings.overrideWaitMs) return reject(OverrideRejection.TOO_EARLY, keepWaiting = true)
        if (waited > settings.overrideWaitMs + Defaults.OVERRIDE_CLAIM_WINDOW_MS) return reject(OverrideRejection.TOO_LATE, keepWaiting = false)
        if (Sites.normalizePhrase(event.phrase) != Sites.normalizePhrase(settings.overridePhrase)) {
            return reject(OverrideRejection.WRONG_PHRASE, keepWaiting = true)
        }
        val blocks = pending.blockIds.mapNotNull(world::block)
        overrideRejection(world, blocks, clock)?.let { return reject(it, keepWaiting = false) }
        val grants = blocks.associate { b ->
            b.id to OverrideGrant(b.id, clock.nowMonotonicMs(), clock.nowWallMs(), settings.overrideGrantMs, world.deviceId)
        }
        val today = clock.epochDay()
        val log = (if (world.overrideEpochDay == today) world.overrideLog else emptyMap()) + grants.values.associate { it.key to it.durationMs }
        effects += Effect.OverrideGranted(grants.keys, settings.overrideGrantMs)
        // I33: a per-device block's minutes are kept by device, or the last to buy would take the other's away.
        val (own, common) = grants.values.partition { world.block(it.blockId)?.perDevice == true }
        return world.copy(
            overrides = world.overrides + common.associateBy { it.blockId },
            deviceOverrides = world.deviceOverrides + own.associateBy { OverrideGrant.ownKey(it.blockId, it.deviceId) },
            overrideLog = log,
            overrideEpochDay = today,
            pendingOverride = null,
        )
    }

    /** I35: more (or less) of a habit today; a check ticks or unticks. */
    private fun onLogHabit(world: World, event: BlockEvent.LogHabit, clock: Clock): World {
        val habit = world.habit(event.habitId) ?: return world
        val day = world.habitDay(clock)
        val old = world.entry(habit.id, day)
        val value = when {
            habit.numerical -> ((old?.value ?: 0).coerceAtLeast(0) + event.amount).coerceAtLeast(0)
            event.amount > 0 -> HabitEntry.YES_MANUAL
            event.amount < 0 -> HabitEntry.NO
            else -> return world
        }
        return world.writeEntry(habit.id, day, value, old?.notes ?: "", clock)
    }

    /** I35: a day's entry set outright, today or before. */
    private fun onSetHabitEntry(world: World, event: BlockEvent.SetHabitEntry, clock: Clock): World {
        val habit = world.habit(event.habitId) ?: return world
        if (event.epochDay > world.habitDay(clock)) return world
        val valid = if (habit.numerical) event.value >= 0 else event.value in setOf(HabitEntry.UNKNOWN, HabitEntry.NO, HabitEntry.YES_MANUAL, HabitEntry.SKIP)
        if (!valid) return world
        val notes = event.notes ?: world.entry(habit.id, event.epochDay)?.notes ?: ""
        return world.writeEntry(habit.id, event.epochDay, event.value, notes, clock)
    }

    /** I37: starts the focus timer, or resumes it; another habit's run is logged and ended first. */
    private fun onStartFocus(world: World, habitId: String, clock: Clock): World {
        world.habit(habitId)?.takeIf { it.kind == HabitKind.TIMER } ?: return world
        val run = world.focus
        if (run?.habitId == habitId && run.running) return world
        val w = if (run != null && run.habitId != habitId) fold(world, clock) else world
        return w.copy(focus = FocusRun(habitId, world.habitDay(clock), clock.nowMonotonicMs(), clock.nowWallMs()))
    }

    /** I37: logs the focus timer's time and holds it; a break makes it go on by itself later. */
    private fun onPauseFocus(world: World, breakMs: Long, clock: Clock): World {
        world.focus ?: return world
        val w = fold(world, clock)
        val run = w.focus ?: return w
        return w.copy(focus = run.copy(running = false, resumeAtWall = if (breakMs > 0) clock.nowWallMs() + breakMs else null))
    }

    /**
     * I37: moves a running focus timer's time into the entry of the run's own day, in whole
     * thousandths of a minute, and carries on (on today) with what is left over. A paused run is
     * left as it is.
     */
    private fun fold(world: World, clock: Clock): World {
        val run = world.focus?.takeIf { it.running } ?: return world
        val ms = focusLiveMs(world, clock)
        val amount = ms / 60
        val rest = ms - amount * 60
        var w = world
        if (amount > 0 && world.habit(run.habitId) != null) {
            val old = world.entry(run.habitId, run.epochDay)
            w = world.writeEntry(run.habitId, run.epochDay, (old?.value ?: 0).coerceAtLeast(0) + amount, old?.notes ?: "", clock)
        }
        return w.copy(
            focus = run.copy(
                epochDay = world.habitDay(clock),
                startedAtMonotonic = clock.nowMonotonicMs() - rest,
                startedAtWall = clock.nowWallMs() - rest,
            ),
        )
    }

    /**
     * I36: every ARMED HABIT block's habit items are done while their habit has an unlock's worth
     * on the item's day that the block hasn't spent; a block whose trigger that meets earns.
     */
    private fun refreshHabitItems(world: World, clock: Clock, effects: MutableList<Effect>): World {
        if (world.checklist.values.none { items -> items.any { it.habitId != null } }) return world
        var w = world
        for (block in world.blocks) {
            if (block.mode != BlockMode.HABIT || (block.state != BlockState.ARMED && block.state != BlockState.EARNED)) continue
            if (w.items(block.id).none { it.habitId != null }) continue
            val undone = updateHabitItems(w, block.id, clock).let { (next, undone) -> w = next; undone }
            when {
                block.state == BlockState.ARMED ->
                    if (hasChecklist(block) && triggerMet(w, block)) w = armedToEarned(w, block, clock, effects)
                // I36: a habit done here was taken back before the unlock was used, so is the earn.
                undone && !triggerMet(w, block) -> w = updateHabitItems(returnToArmed(w, block, clock), block.id, clock).first
            }
        }
        return w
    }

    /** I36: a block's habit items worked out from the entries; true if one done here is no longer. */
    private fun updateHabitItems(world: World, blockId: String, clock: Clock): Pair<World, Boolean> {
        val items = world.items(blockId)
        var undone = false
        val updated = items.map { item ->
            if (item.habitId == null) return@map item
            val done = itemReady(world, item, clock)
            if (item.done && !done) undone = true
            if (done == item.done) item else item.copy(done = done, doneAtMonotonic = if (done) clock.nowMonotonicMs() else null)
        }
        return (if (updated == items) world else world.copy(checklist = world.checklist + (blockId to updated))) to undone
    }

    private fun onStartPause(world: World, event: BlockEvent.StartPause, clock: Clock, effects: MutableList<Effect>): World {
        if (!canPause(world, clock) || event.durationMs <= 0) return world // I25: one a day
        effects += Effect.BreakTaken(event.durationMs)
        val pause = Pause(clock.nowMonotonicMs(), clock.nowWallMs(), event.durationMs)
        return world.copy(pause = pause, lastPauseEpochDay = clock.epochDay())
    }

    private fun onUserReset(world: World, blockId: String, clock: Clock): World {
        val block = world.block(blockId) ?: return world
        if (block.state != BlockState.EARNED) return world
        return returnToArmed(world, block, clock)
    }

    private fun onTimerControl(world: World, event: BlockEvent.TimerControl, clock: Clock): World {
        if (world.block(event.blockId)?.let { it.mode != BlockMode.HABIT } == true) return world
        val existing = world.progress[event.blockId]
            ?: freshProgress(event.blockId, clock)
        return world.copy(
            progress = world.progress + (event.blockId to existing.copy(
                timerRunning = event.running,
                lastUpdated = clock.nowMonotonicMs(),
            )),
        )
    }

    // ---- transitions ------------------------------------------------------------------

    private fun armedToEarned(
        world: World,
        block: Block,
        clock: Clock,
        effects: MutableList<Effect>,
    ): World {
        val nowMono = clock.nowMonotonicMs()
        val nowWall = clock.nowWallMs()
        val credit = EarnedCredit(
            blockId = block.id,
            earnedAtMonotonic = nowMono,
            earnedAtWall = nowWall,
            expiresAtWall = nowWall + block.reward.creditTtlMs, // I1 (wall clock, survives reboot)
            amountMs = block.reward.unlockDurationMs,
        )
        // I51: a habit is logged once per tick, not again each time the same unspent entries earn.
        val from = habitsEarnedFrom(world, block, clock)
        if (from == null || world.habitsReported[block.id] != from) effects += Effect.HabitCompleted(block.id)
        return world.copy(
            blocks = world.blocks.replace(block.id) { it.copy(state = BlockState.EARNED) },
            credits = world.credits + (block.id to credit),
            habitsReported = if (from == null) world.habitsReported else world.habitsReported + (block.id to from),
        )
    }

    /**
     * I51: what earned [block], when it was its habit items alone: each done one with its day and
     * what of that day it had spent. The same again is a re-earn from entries already logged; a new
     * tick, a new day or a spent unlock make it differ. Null when a timer or an item ticked here
     * earned it: those reset on the way back to ARMED (I10), so each earn is new work.
     */
    private fun habitsEarnedFrom(world: World, block: Block, clock: Clock): String? {
        val type = block.trigger.type
        if (type == TriggerType.TIMER || (type == TriggerType.COMBINED && timerMet(world.progress[block.id], block))) return null
        val done = world.items(block.id).filter { it.done }
        if (done.isEmpty() || done.any { it.habitId == null }) return null
        return done.map { item -> itemDay(world, item, clock).let { day -> "${item.id}@$day+${item.spentOn(day)}" } }.sorted().joinToString(",")
    }

    /** Every path back to ARMED resets the habit window and the checklist (I10). */
    private fun returnToArmed(world: World, block: Block, clock: Clock): World =
        world.copy(
            blocks = world.blocks.replace(block.id) { it.copy(state = BlockState.ARMED) },
            credits = world.credits - block.id,
            sessions = world.sessions - block.id,
            progress = world.progress + (block.id to freshProgressKeepingUse(world.progress[block.id], block.id, clock)),
            checklist = world.checklist + (block.id to resetItems(world.items(block.id))),
            carry = carryFrom(world, block, clock),
        )

    /**
     * I10 resets the habit's window, but what's used of a limit stays until the day ends (I44), and
     * the free minutes of blocked hours belong to those hours, not to a day (I66).
     */
    private fun freshProgressKeepingUse(old: HabitProgress?, blockId: String, clock: Clock): HabitProgress {
        if (old == null) return freshProgress(blockId, clock)
        val fresh = freshProgress(blockId, clock).copy(windStartWall = old.windStartWall, windMs = old.windMs)
        if (dayRolled(old, clock)) return fresh
        return fresh.copy(limitUsedMs = old.limitUsedMs, opens = old.opens, targetMs = old.targetMs, finishedAtWall = old.finishedAtWall)
    }

    /**
     * I65: as [block]'s day turns here, half of what yesterday left of its limit, by what this device
     * knows every device used; what another worked out stands if it's less (it knew of more use).
     * A limit's own minutes only: what was carried into yesterday isn't carried on.
     */
    private fun carryFrom(world: World, block: Block, clock: Clock): Map<String, CarryOver> {
        val old = world.progress[block.id]
        if (!block.carriesOver || old == null || !dayRolled(old, clock)) return world.carry
        val today = clock.epochDay()
        val yesterday = clock.localDate().minusDays(1).atStartOfDay(clock.zone()).toInstant().toEpochMilli()
        val here = if (old.windowStart == yesterday) old.limitUsed(block) else 0
        val there = world.otherAllowance[block.id].orEmpty().values.sumOf { if (it.dayStartWall == yesterday) it.ms else 0 }
        val half = (block.limitOn(today - 1) - here - there).coerceAtLeast(0) / 2
        val known = world.carry[block.id]?.takeIf { it.day == today }?.ms ?: half
        return world.carry + (block.id to CarryOver(today, minOf(half, known)))
    }

    // ---- housekeeping sweep --------------------------------------------------------

    private fun sweep(world: World, clock: Clock, effects: MutableList<Effect>): World {
        var w = world.settingsDue(clock.nowMonotonicMs()) // I57
        w = lockedByHours(w, clock) // I60: first, as hours that began unseen (asleep, off) hold a change back too
        w = pendingDue(w, clock, effects) // I61
        w = onAgain(w, clock) // I58
        w = lockedByHours(w, clock) // the hours a change just made
        val lately = w.loosenLog.filterValues { BlockEdits.lately(it, clock.nowWallMs()) } // I62
        if (lately.size != w.loosenLog.size) w = w.copy(loosenLog = lately)
        val today = clock.epochDay()
        val evening = eveningOf(w, clock)
        if (today != w.dailyUsageEpochDay) {
            w = w.copy(dailyUnlockUsedMs = 0, unlockLog = emptyMap(), dailyUsageEpochDay = today)
        }
        if (evening != w.eveningLog) w = w.copy(eveningLog = evening)
        // I13: every block has its window, or its day never ends. A block made here or adopted
        // from another device had none until a timer or an unlock gave it one: its ticks carried
        // on past midnight, and finished the next day what was begun the day before.
        val windowless = w.blocks.filter { it.id !in w.progress }
        if (windowless.isNotEmpty()) w = w.copy(progress = w.progress + windowless.associate { it.id to freshProgress(it.id, clock) })

        // I21, I69: drop lockdowns that have run out, or whose block is gone or turned off.
        val liveLockdowns = w.lockdowns.filter { (id, _) ->
            w.block(id)?.let { it.mode == BlockMode.LOCKDOWN || it.inForce } == true && lockdownRemainingMs(w, id, clock) > 0
        }
        if (liveLockdowns.size != w.lockdowns.size) w = w.copy(lockdowns = liveLockdowns)
        if (w.pause != null && pauseRemainingMs(w, clock) == 0L) w = w.copy(pause = null) // I25

        // I34: bought minutes that ran out (or whose block is gone), yesterday's log, a wait left too long.
        fun live(g: OverrideGrant) = w.block(g.blockId) != null && g.leftMs(clock) > 0
        if (!w.overrides.values.all(::live)) w = w.copy(overrides = w.overrides.filterValues(::live))
        if (!w.deviceOverrides.values.all(::live)) w = w.copy(deviceOverrides = w.deviceOverrides.filterValues(::live))
        if (w.overrideEpochDay != today && w.overrideLog.isNotEmpty()) w = w.copy(overrideLog = emptyMap(), overrideEpochDay = today)
        w.pendingOverride?.let { p ->
            val waited = clock.nowMonotonicMs() - p.sinceMonotonic
            if (waited > w.settings.overrideWaitMs + Defaults.OVERRIDE_CLAIM_WINDOW_MS || p.blockIds.any { w.block(it) == null }) {
                w = w.copy(pendingOverride = null)
            }
        }
        val liveRuns = w.runs.filterKeys { w.block(it)?.hasRowRule == true }
        if (liveRuns.size != w.runs.size) w = w.copy(runs = liveRuns)
        // I72: a video let finish whose time is up, or whose block is gone.
        val finishing = w.finishing.filter { (id, f) -> w.block(id) != null && clock.nowMonotonicMs() < f.untilMonotonic }
        if (finishing.size != w.finishing.size) w = w.copy(finishing = finishing)
        // I74, I76: what's old enough to matter to no weekend or block any more, on every device alike.
        val nowWall = clock.nowWallMs()
        fun recent(key: String) = key.substringAfterLast('@').toLongOrNull()?.let { nowWall - it < Defaults.BANK_KEEP_MS } == true
        if (w.bank.keys.any { !recent(it) }) w = w.copy(bank = w.bank.filterKeys(::recent))
        if (w.bankUsed.keys.any { !recent(it) }) w = w.copy(bankUsed = w.bankUsed.filterKeys(::recent))
        if (w.outside.values.any { nowWall - it.endWall >= Defaults.OUTSIDE_KEEP_MS }) {
            w = w.copy(outside = w.outside.filterValues { nowWall - it.endWall < Defaults.OUTSIDE_KEEP_MS })
        }
        val reported = w.habitsReported.filterKeys { w.block(it) != null }
        if (reported.size != w.habitsReported.size) w = w.copy(habitsReported = reported)

        // I23: linked items from before the habit list moved here are habit items now.
        if (w.checklist.values.any { items -> items.any { it.externalHabitId != null } }) {
            w = w.copy(checklist = w.checklist.mapValues { (_, items) -> items.map(::migrateLinked) })
        }
        // I37: a run whose habit is gone (or no longer a timer) goes; a break that is over goes on;
        // a run that crossed into a new habit day logs into its own day and carries on into today's.
        val habitDay = w.habitDay(clock)
        w.focus?.let { run ->
            when {
                w.habit(run.habitId)?.kind != HabitKind.TIMER -> w = w.copy(focus = null)
                !run.running && run.resumeAtWall != null && clock.nowWallMs() >= run.resumeAtWall ->
                    w = w.copy(focus = run.copy(running = true, resumeAtWall = null, epochDay = habitDay, startedAtMonotonic = clock.nowMonotonicMs(), startedAtWall = clock.nowWallMs()))
                run.running && run.epochDay != habitDay -> w = fold(w, clock)
            }
        }

        for (block in w.blocks) {
            w = when (block.state) {
                BlockState.ARMED -> {
                    if (dayRolled(w.progress[block.id], clock)) returnToArmed(w, block, clock) else w
                }

                BlockState.EARNED -> {
                    val credit = w.credits[block.id]
                    val expiredByWall = credit != null && clock.nowWallMs() >= credit.expiresAtWall
                    val clockWoundBack = credit != null && run {
                        val monoElapsed = clock.nowMonotonicMs() - credit.earnedAtMonotonic
                        val wallElapsed = clock.nowWallMs() - credit.earnedAtWall
                        wallElapsed < monoElapsed - w.settings.skewToleranceMs
                    }
                    if (expiredByWall || clockWoundBack || dayRolled(w.progress[block.id], clock)) {
                        returnToArmed(w, block, clock)
                    } else {
                        w
                    }
                }

                BlockState.UNLOCKED -> {
                    // I13: the unlock goes on past midnight, but what's used from there on is the new day's.
                    if (dayRolled(w.progress[block.id], clock)) {
                        w = w.copy(
                            progress = w.progress + (block.id to freshProgressKeepingUse(w.progress[block.id], block.id, clock)),
                            carry = carryFrom(w, block, clock),
                        )
                    }
                    val s = w.sessions[block.id]
                    if (s == null) {
                        returnToArmed(w, block, clock)
                    } else if (s.selfPaced) {
                        // I41: used up, or the day it was for is over (no tamper check: wall time doesn't count here).
                        val used = s.totalUsedMs
                        val dayOver = s.startedAtWall < clock.startOfLocalDayMs()
                        if (used >= s.durationMs || dayOver) {
                            val consumed = used.coerceIn(0, s.durationMs)
                            effects += Effect.UnlockConsumed(block.id, consumed, s.startedAtWall)
                            val reset = returnToArmed(w, block, clock)
                            // I28; yesterday's unlock is on yesterday's log, which counts until the small hours are over (I9).
                            if (dayOver) reset.copy(eveningLog = reset.eveningLog + (s.key to consumed)) else reset.copy(unlockLog = reset.unlockLog + (s.key to consumed), dailyUsageEpochDay = today)
                        } else {
                            val remaining = s.durationMs - used
                            if (remaining in 1..w.settings.unlockWarningMs) effects += Effect.UnlockEndingSoon(block.id, remaining)
                            w
                        }
                    } else {
                        val monoElapsed = clock.nowMonotonicMs() - s.startedAtMonotonic
                        val wallElapsed = clock.nowWallMs() - s.startedAtWall
                        val tamper = wallElapsed < monoElapsed - w.settings.skewToleranceMs // I2/I3
                        val timeUp = monoElapsed >= s.durationMs
                        if (tamper || timeUp) {
                            val consumed = monoElapsed.coerceIn(0, s.durationMs)
                            effects += Effect.UnlockConsumed(block.id, consumed, s.startedAtWall)
                            if (tamper) effects += Effect.TamperDetected(block.id)
                            val reset = returnToArmed(w, block, clock)
                            // I28: keyed by session, so another device ending the same one counts it once.
                            reset.copy(unlockLog = reset.unlockLog + (s.key to consumed), dailyUsageEpochDay = today)
                        } else {
                            val remaining = s.durationMs - monoElapsed
                            if (remaining in 1..w.settings.unlockWarningMs) {
                                effects += Effect.UnlockEndingSoon(block.id, remaining)
                            }
                            w
                        }
                    }
                }
            }
        }
        return w
    }

    /**
     * I58: what was turned off for a while is on again. Not stamped as an edit: every device comes to
     * the same block by itself, and a real edit made meanwhile (off for longer) is later and stands.
     */
    private fun onAgain(world: World, clock: Clock): World {
        val now = clock.nowWallMs()
        fun due(b: Block) = !b.enabled && b.offUntilWall in 1..now
        if (world.blocks.none(::due)) return world
        return world.copy(blocks = world.blocks.map { if (due(it)) it.copy(enabled = true, offUntilWall = 0, offAtWall = 0) else it })
    }

    /**
     * I60: inside a block's lock hours it has an ordinary lock to their end (I39), set when they began,
     * so every device makes the same one. Ended by an emergency unlock (I40), they lock no more until
     * they come round again.
     */
    private fun lockedByHours(world: World, clock: Clock): World {
        if (world.blocks.none { it.lockHours != null }) return world
        return world.copy(blocks = world.blocks.map { block ->
            val (began, ends) = block.lockHours?.let { Hours.around(it, clock) } ?: return@map block
            val lock = block.lock
            val ended = lock != null && lock.untilWall == lock.setAtWall && lock.setAtWall >= began && "${block.id}@${lock.setAtWall}" in world.emergencyLog
            if (ended || (lock != null && lock.untilWall >= ends)) block
            else block.copy(lock = BlockLock(ends, maxOf(began, lock?.setAtWall ?: 0)))
        })
    }

    /**
     * I61: the loosenings put off until now, each made to its block as it is by now; one whose block
     * is locked or gone, or that would open a locked one (I6), goes without being made.
     */
    private fun pendingDue(world: World, clock: Clock, effects: MutableList<Effect>): World {
        if (world.pendingEdits.isEmpty() && world.pendingSettings == null) return world
        val now = clock.nowWallMs()
        var w = world
        for ((id, p) in world.pendingEdits) {
            val current = w.block(id)
            val made = p.after?.let { after -> if (p.before != null && current != null) BlockEdits.rebased(p.before, after, current) else after }
            val items = if (made != null && current != null) BlockEdits.rebasedItems(p.itemsBefore, p.itemsAfter, w.items(id)) else p.itemsAfter
            val loosened = made != null && current != null && (BlockEdits.loosens(current, made) || itemsLoosen(w.items(id), items))
            val refused = (p.before != null && current == null) || (p.before == null && current != null) ||
                (current != null && BlockEdits.locked(current, now)) ||
                (made != null && BlockEdits.opens(w, current, made, loosened).any { BlockEdits.locked(it, now) })
            if (!refused && now < p.dueWall) continue
            w = w.copy(pendingEdits = w.pendingEdits - id)
            if (refused) continue
            val before = w
            val after = when {
                made == null -> w.deleteBlock(id)
                else -> w.withBlock(made, items)
            }
            w = BlockEdits.stamped(before, after, now)
            BlockEdits.ruleChanges(before, w, now).forEach { effects += Effect.RuleChanged(it) }
        }
        w.pendingSettings?.takeIf { now >= it.dueWall }?.let { p ->
            w = BlockEdits.stamped(w, w.copy(settings = BlockEdits.settingsRebased(p.before, p.after, w.settings), pendingSettings = null), now)
        }
        return w
    }

    // ---- shared state (§2.4) -------------------------------------------------------

    /**
     * I27: how long ago [wall] was, for a monotonic stamp. A little below zero when another device
     * set it by a clock slightly ahead of this one: taken as "now", its next tick would read as
     * this clock wound back (I3) and end the unlock on both. Further ahead counts as now.
     */
    private fun sinceWall(wall: Long, nowWall: Long): Long = (nowWall - wall).let { if (it < -Defaults.CLOCK_LEAD_MS) 0 else it }

    /**
     * I27: takes [shared] (already merged, I26) into this device's world. Entities this device
     * already has keep their monotonic stamps; new ones are anchored from wall time, as
     * [rebuild] does (I8). Block states follow from sessions and credits; leaving EARNED or
     * UNLOCKED this way resets like I10; entering UNLOCKED keeps what the redeeming device spent
     * and spends here only what it didn't (I24).
     */
    private fun adoptShared(world: World, shared: SharedState, clock: Clock): World {
        val nowMono = clock.nowMonotonicMs()
        val nowWall = clock.nowWallMs()
        fun anchor(wall: Long) = nowMono - sinceWall(wall, nowWall)
        val blockIds = shared.blocks.keys
        // I55: the phone holds the lock's promise, so it checks what was earned elsewhere.
        val checks = world.deviceKind == DeviceKind.PHONE
        val habitDay = world.habitDay(clock)

        val mine = world.checklist.values.flatten().associateBy { it.id }
        val checklist = shared.items.values
            .filter { it.blockId in blockIds }
            .groupBy { it.blockId }
            .mapValues { (_, items) ->
                items.sortedBy { it.order }.map { item ->
                    val local = mine[item.id]
                    when {
                        // A habit item's tick is worked out here from this device's entries (I36).
                        item.derived -> item.copy(done = local?.done == true, doneAtMonotonic = local?.doneAtMonotonic).let {
                            // I55: a spent day still to come would make what was spent today count again.
                            if (checks && (it.spentEpochDay ?: Long.MIN_VALUE) > habitDay) {
                                it.copy(spentEpochDay = local?.spentEpochDay, spentAmount = local?.spentAmount ?: 0)
                            } else {
                                it
                            }
                        }
                        // I43, I55: only a phone reads a tag, and this one ticks a tag item itself; a tick
                        // from elsewhere can clear it, never set it.
                        checks && item.tag != null -> {
                            val done = item.done && local?.done == true
                            item.copy(done = done, doneAtMonotonic = if (done) local?.doneAtMonotonic else null)
                        }
                        local != null && local.done == item.done -> item.copy(doneAtMonotonic = local.doneAtMonotonic)
                        else -> item.copy(doneAtMonotonic = if (item.done) nowMono else null)
                    }
                }
            }
            .toMutableMap()

        // I55: what this phone's own evidence says, with the blocks and items as they now are.
        val agreed = shared.blocks.values.toList()
        val evidence = world.copy(blocks = agreed, checklist = checklist.filterValues { it.isNotEmpty() })
        fun guarded(block: Block) = BlockEdits.guarded(agreed, block, nowWall) ||
            world.block(block.id)?.let { BlockEdits.guarded(world.blocks, it, nowWall) } == true

        val heldSessions = LinkedHashMap<String, HeldSession>()
        val sessions = LinkedHashMap<String, UnlockSession>()
        for ((id, s) in shared.sessions) {
            if (id !in blockIds) continue
            val own = world.sessions[id]
            val same = own?.takeIf { it.key == s.key }
            if (same != null) {
                sessions[id] = when {
                    same.copy(startedAtMonotonic = 0, markMonotonic = null) == s -> same
                    // I55: an unlock this phone runs keeps its length, kind and what paid for it; use only adds up.
                    checks -> same.copy(usedMs = (same.usedMs.keys + s.usedMs.keys).associateWith { maxOf(same.usedMs[it] ?: 0, s.usedMs[it] ?: 0) })
                    // I41: the same unlock with others' use merged in; this device keeps its marks.
                    else -> s.copy(startedAtMonotonic = same.startedAtMonotonic, markMonotonic = same.markMonotonic)
                }
                continue
            }
            val block = shared.blocks.getValue(id)
            if (checks && guarded(block)) {
                // A claim is fresh if it spent more than this phone had seen spent: not a unit paid already.
                val fresh = world.heldSessions[id]?.takeIf { it.session.key == s.key }?.fresh
                    ?: s.paid.filter { (itemId, p) -> p.upTo > (mine[itemId]?.spentOn(p.epochDay) ?: 0) }.keys
                if (!backsSession(evidence, block, s, fresh, clock)) {
                    // Its own unlock still running stands; else it waits here, shared on as it came.
                    if (own != null) sessions[id] = own else heldSessions[id] = HeldSession(s, fresh)
                    continue
                }
            }
            sessions[id] = s.copy(startedAtMonotonic = anchor(s.startedAtWall), markMonotonic = if (s.selfPaced) nowMono else null)
        }
        // An open block holds no credit: redeeming spent it (§2.1).
        val heldCredits = LinkedHashMap<String, EarnedCredit>()
        val credits = LinkedHashMap<String, EarnedCredit>()
        for ((id, c) in shared.credits) {
            if (id !in blockIds || id in sessions) continue
            val own = world.credits[id]
            when {
                own != null && own.copy(earnedAtMonotonic = 0) == c -> credits[id] = own
                // I55: the same credit changed elsewhere (longer, later to expire): this phone's stands.
                checks && own != null && own.earnedAtWall == c.earnedAtWall -> credits[id] = own
                checks && guarded(shared.blocks.getValue(id)) && !backsCredit(evidence, shared.blocks.getValue(id), c, clock) ->
                    if (own != null) credits[id] = own else heldCredits[id] = c
                else -> credits[id] = c.copy(earnedAtMonotonic = anchor(c.earnedAtWall))
            }
        }
        val lockdowns = shared.lockdowns.filterKeys { it in blockIds }.mapValues { (id, l) ->
            world.lockdowns[id]?.takeIf { it.copy(startedAtMonotonic = 0) == l } ?: l.copy(startedAtMonotonic = anchor(l.startedAtWall))
        }
        val pause = shared.pause?.let { p ->
            world.pause?.takeIf { it.copy(startedAtMonotonic = 0) == p } ?: p.copy(startedAtMonotonic = anchor(p.startedAtWall))
        }
        fun Map<String, OverrideGrant>.anchored(mine: Map<String, OverrideGrant>) = filterValues { it.blockId in blockIds }.mapValues { (key, g) ->
            mine[key]?.takeIf { it.copy(startedAtMonotonic = 0) == g } ?: g.copy(startedAtMonotonic = anchor(g.startedAtWall))
        }

        val progress = world.progress.filterKeys { it in blockIds }
            .mapValues { (id, p) -> world.block(id)?.let { p.forMode(it.mode, shared.blocks.getValue(id).mode) } ?: p } // I44
            .toMutableMap()
        // §2.4: more of this device's own use on the server than it remembers here (its state was
        // lost or restored) comes back, so what it projects next agrees and the rounds settle.
        val runs = world.runs.toMutableMap()
        if (world.deviceId.isNotEmpty()) {
            for ((blockId, byDevice) in shared.allowance) {
                val block = shared.blocks[blockId]?.takeIf { it.countsUse } ?: continue
                val theirs = byDevice[world.deviceId] ?: continue
                // A day that hasn't begun here is this clock having run ahead, not use it forgot.
                if (theirs.dayStartWall > clock.nowWallMs()) continue
                val p = progress[blockId]
                if (p != null && SharedState.newerUse(clock.nowWallMs()).compare(theirs, SharedState.ownUse(world, block, p)) <= 0) continue
                val own = p?.takeIf { it.windowStart == theirs.dayStartWall }
                val wind = maxOf(p?.windStartWall ?: 0, theirs.windStartWall)
                progress[blockId] = (p ?: freshProgress(blockId, clock)).withLimitUsed(block, theirs.ms).copy(
                    opens = maxOf(own?.opens ?: 0, theirs.opens),
                    targetMs = ((own?.targetMs.orEmpty()).keys + theirs.targets.keys).associateWith { maxOf(own?.targetMs?.get(it) ?: 0, theirs.targets[it] ?: 0) },
                    windStartWall = wind,
                    windMs = maxOf(p?.windMs?.takeIf { _ -> p.windStartWall == wind } ?: 0, if (theirs.windStartWall == wind) theirs.windMs else 0),
                    finishedAtWall = maxOf(p?.finishedAtWall ?: 0, theirs.finishedAtWall), // I72
                    windowStart = theirs.dayStartWall,
                )
                if (theirs.run != null) runs[blockId] = theirs.run else runs.remove(blockId)
            }
        }
        val blocks = shared.blocks.values.map { b ->
            val state = when {
                b.mode != BlockMode.HABIT -> BlockState.ARMED
                b.id in sessions -> BlockState.UNLOCKED
                b.id in credits -> BlockState.EARNED
                else -> BlockState.ARMED
            }
            val before = world.block(b.id)?.state ?: BlockState.ARMED
            val items = checklist[b.id].orEmpty()
            if (before != BlockState.ARMED && state == BlockState.ARMED) { // I10, as returnToArmed
                progress[b.id] = freshProgressKeepingUse(progress[b.id], b.id, clock)
                checklist[b.id] = resetItems(items)
            } else if (before != BlockState.UNLOCKED && state == BlockState.UNLOCKED) { // I24, I27
                // What the redeeming device spent stands; an item it didn't spend (its entries may
                // not have had the tick yet) pays here, so one tick never pays for two unlocks.
                checklist[b.id] = items.map { item ->
                    val was = mine[item.id]
                    val untouched = was != null && was.spentEpochDay == item.spentEpochDay && was.spentAmount == item.spentAmount
                    if (item.habitId != null && untouched) spendHabit(world, item, clock) else item
                }
            }
            b.copy(state = state)
        }

        // I28, I34: a day that hasn't begun by this device's clock comes from one that ran ahead (as
        // with the use reports, §2.4). Taking it would forget what today has had.
        val today = clock.epochDay()
        val takeUnlocks = shared.unlockEpochDay in world.dailyUsageEpochDay..today
        val newerDay = takeUnlocks && shared.unlockEpochDay > world.dailyUsageEpochDay
        val takeOverrides = shared.overrideEpochDay in world.overrideEpochDay..today // I34, likewise
        return world.copy(
            blocks = blocks,
            progress = progress,
            credits = credits,
            sessions = sessions,
            heldCredits = heldCredits,
            heldSessions = heldSessions,
            checklist = checklist.filterValues { it.isNotEmpty() },
            lockdowns = lockdowns,
            pause = pause,
            overrides = shared.overrides.anchored(world.overrides),
            deviceOverrides = shared.deviceOverrides.anchored(world.deviceOverrides),
            overrideEpochDay = if (takeOverrides) shared.overrideEpochDay else world.overrideEpochDay,
            overrideLog = if (takeOverrides) shared.overrideLog else world.overrideLog,
            emergencyLog = world.emergencyLog + shared.emergencyLog,
            loosenLog = shared.loosenLog, // I62
            carry = shared.carry, // I65
            lastPauseEpochDay = shared.lastPauseEpochDay,
            dailyUnlockUsedMs = if (newerDay) 0 else world.dailyUnlockUsedMs,
            dailyUsageEpochDay = if (takeUnlocks) shared.unlockEpochDay else world.dailyUsageEpochDay,
            unlockLog = if (takeUnlocks) shared.unlockLog else world.unlockLog,
            eveningLog = shared.eveningLog,
            otherAllowance = shared.allowance
                .mapValues { (_, byDevice) -> byDevice - world.deviceId }
                .filterValues { it.isNotEmpty() },
            runs = runs,
            // I54: this device's own zone is its to set; the server's copy only replaces one it lost.
            ownZone = listOfNotNull(world.ownZone, shared.zones[world.deviceId]).maxByOrNull { it.atWall },
            otherZones = shared.zones - world.deviceId,
            // I74, I55: what the phone saved is what it has itself, whatever another copy says it saved.
            bank = if (!checks) shared.bank
            else shared.bank.filterKeys { bankDevice(it) != world.deviceId } + world.bank.filterKeys { bankDevice(it) == world.deviceId },
            // I55: what was opened stays opened here, whatever another device's copy left out.
            bankUsed = if (!checks) shared.bankUsed
            else (shared.bankUsed.keys + world.bankUsed.keys).associateWith { maxOf(shared.bankUsed[it] ?: 0, world.bankUsed[it] ?: 0) },
            outside = shared.outside, // I76
        ).withSharedSettings(shared.settings, nowMono) // I57: a loosening waits here too
    }

    // ---- earned elsewhere, checked on the phone (I55) ------------------------------------

    /**
     * I55: whether this phone's own evidence backs [s], an unlock of [block] redeemed elsewhere:
     * no longer than the block's unlock, not self-paced unless the block is, and its trigger met
     * with this phone's timer, its own tag reads, the shared hand ticks, and each habit item either
     * paid for by a [fresh] claim this phone's entries cover ([claimHolds]) or with an unspent
     * unit here to pay now (I27).
     */
    private fun backsSession(world: World, block: Block, s: UnlockSession, fresh: Set<String>, clock: Clock): Boolean {
        if (block.mode != BlockMode.HABIT) return false
        if (s.durationMs > block.reward.unlockDurationMs || (s.selfPaced && !block.selfPaced)) return false
        val items = world.items(block.id).map { item ->
            if (item.habitId == null) item else item.copy(done = claimHolds(world, item, s, fresh, clock) || itemReady(world, item, clock))
        }
        return triggerMet(world.copy(checklist = world.checklist + (block.id to items)), block)
    }

    /**
     * I55: [s]'s claim to have spent habit item [item]'s habit holds here: fresh (more than this
     * phone had seen spent when it first heard of [s]), on the item's habit day when [s] began, at
     * least one unlock's worth, and no more than this phone's entries have on that day.
     */
    private fun claimHolds(world: World, item: ChecklistItem, s: UnlockSession, fresh: Set<String>, clock: Clock): Boolean {
        val p = s.paid[item.id]?.takeIf { item.id in fresh } ?: return false
        val unit = unitOf(world, item) ?: return false
        val startDay = clock.habitEpochDayAt(s.startedAtWall, world.habitDayStartHour)
        val day = if (item.linkedDay == LinkedDay.YESTERDAY) startDay - 1 else startDay
        return p.epochDay == day && p.upTo >= unit && itemAmountOn(world, item, day, clock) >= p.upTo
    }

    /** I55: whether this phone's own evidence earns [block] now, and [c] gives no more than that would. */
    private fun backsCredit(world: World, block: Block, c: EarnedCredit, clock: Clock): Boolean {
        if (block.mode != BlockMode.HABIT) return false
        if (c.amountMs > block.reward.unlockDurationMs || c.expiresAtWall - c.earnedAtWall > block.reward.creditTtlMs) return false
        if (c.earnedAtWall > clock.nowWallMs() + Defaults.FUTURE_STAMP_MS) return false
        val items = world.items(block.id).map { item -> if (item.habitId == null) item else item.copy(done = itemReady(world, item, clock)) }
        return triggerMet(world.copy(checklist = world.checklist + (block.id to items)), block)
    }

    /**
     * I55: what this phone holds from elsewhere, after every event: gone once the block is gone or
     * has an unlock or credit of this phone's own; a held unlock whose time is up ends as it would
     * have here (in the day's unlock log, I28); a held credit runs out at its time (I1); either
     * opens the block once this phone backs it or the block is no longer guarded.
     */
    private fun recheckHeld(world: World, clock: Clock): World {
        if (world.heldSessions.isEmpty() && world.heldCredits.isEmpty()) return world
        val nowWall = clock.nowWallMs()
        var w = world
        for ((id, h) in world.heldSessions) {
            val block = w.block(id)
            val s = h.session
            val dayOver = s.startedAtWall < clock.startOfLocalDayMs()
            val over = if (s.selfPaced) s.totalUsedMs >= s.durationMs || dayOver else nowWall >= s.startedAtWall + s.durationMs + Defaults.HELD_GRACE_MS
            w = when {
                block == null || id in w.sessions -> w.copy(heldSessions = w.heldSessions - id)
                over -> {
                    val consumed = if (s.selfPaced) s.totalUsedMs.coerceIn(0, s.durationMs) else s.durationMs
                    val left = w.copy(heldSessions = w.heldSessions - id)
                    if (s.selfPaced && dayOver) left.copy(eveningLog = left.eveningLog + (s.key to consumed)) else left.copy(unlockLog = left.unlockLog + (s.key to consumed), dailyUsageEpochDay = clock.epochDay())
                }
                !BlockEdits.guarded(w.blocks, block, nowWall) || backsSession(w, block, s, h.fresh, clock) -> admit(w, block, h, clock)
                else -> w
            }
        }
        for ((id, c) in world.heldCredits) {
            val block = w.block(id)
            w = when {
                block == null || id in w.credits || id in w.sessions || nowWall >= c.expiresAtWall -> w.copy(heldCredits = w.heldCredits - id)
                block.state == BlockState.ARMED && (!BlockEdits.guarded(w.blocks, block, nowWall) || backsCredit(w, block, c, clock)) ->
                    w.copy(
                        blocks = w.blocks.replace(id) { it.copy(state = BlockState.EARNED) },
                        credits = w.credits + (id to c.copy(earnedAtMonotonic = clock.nowMonotonicMs() - sinceWall(c.earnedAtWall, nowWall))),
                        heldCredits = w.heldCredits - id,
                    )
                else -> w
            }
        }
        return w
    }

    /**
     * I55: a held unlock now backed opens its block here, as adopting it would have (I27): a habit
     * item its claim paid for stays as the redeemer spent it; any other pays here.
     */
    private fun admit(world: World, block: Block, held: HeldSession, clock: Clock): World {
        val s = held.session
        val nowMono = clock.nowMonotonicMs()
        val session = s.copy(
            startedAtMonotonic = nowMono - sinceWall(s.startedAtWall, clock.nowWallMs()),
            markMonotonic = if (s.selfPaced) nowMono else null,
        )
        val items = world.items(block.id).map { item ->
            if (item.habitId != null && !claimHolds(world, item, s, held.fresh, clock)) spendHabit(world, item, clock) else item
        }
        return world.copy(
            blocks = world.blocks.replace(block.id) { it.copy(state = BlockState.UNLOCKED) },
            sessions = world.sessions + (block.id to session),
            credits = world.credits - block.id,
            checklist = if (items.isEmpty()) world.checklist else world.checklist + (block.id to items),
            heldSessions = world.heldSessions - block.id,
        )
    }

    // ---- rebuild (I8) ---------------------------------------------------------------

    private fun rebuild(world: World, clock: Clock, effects: MutableList<Effect>): World {
        // Monotonic time resets across reboot, so rebase live monotonic references from the
        // wall-clock delta before letting the normal sweep logic take over.
        val nowMono = clock.nowMonotonicMs()
        val nowWall = clock.nowWallMs()
        val credits = world.credits.mapValues { (_, c) ->
            val wallElapsed = sinceWall(c.earnedAtWall, nowWall)
            c.copy(earnedAtMonotonic = nowMono - wallElapsed)
        }
        val sessions = world.sessions.mapValues { (_, s) ->
            val wallElapsed = sinceWall(s.startedAtWall, nowWall)
            s.copy(startedAtMonotonic = nowMono - wallElapsed, markMonotonic = null) // I41: a fresh mark
        }
        val lockdowns = world.lockdowns.mapValues { (_, l) ->
            val wallElapsed = (nowWall - l.startedAtWall).coerceAtLeast(0)
            l.copy(startedAtMonotonic = nowMono - wallElapsed)
        }
        val pause = world.pause?.let { p ->
            val wallElapsed = (nowWall - p.startedAtWall).coerceAtLeast(0)
            p.copy(startedAtMonotonic = nowMono - wallElapsed)
        }
        fun Map<String, OverrideGrant>.anchored() = mapValues { (_, g) ->
            g.copy(startedAtMonotonic = nowMono - (nowWall - g.startedAtWall).coerceAtLeast(0))
        }
        val pending = world.pendingOverride?.let { p ->
            p.copy(sinceMonotonic = nowMono - (nowWall - p.sinceWall).coerceAtLeast(0))
        }
        // Timer accrual markers are monotonic and meaningless after a reboot; re-anchor them.
        val progress = world.progress.mapValues { (_, p) -> p.copy(lastUpdated = nowMono) }
        val focus = world.focus?.let { f -> f.copy(startedAtMonotonic = nowMono - (nowWall - f.startedAtWall).coerceAtLeast(0)) } // I37
        return sweep(
            world.copy(
                callPkg = null, // I68: said again if it still rings
                video = null, // I72: monotonic, and said again if it still plays
                finishing = emptyMap(),
                openRuns = world.openRuns.filterValues { it.waitUntilMonotonic == null }, // I53: a wait counts on the monotonic clock
                credits = credits, sessions = sessions, lockdowns = lockdowns, pause = pause, progress = progress,
                overrides = world.overrides.anchored(), deviceOverrides = world.deviceOverrides.anchored(), pendingOverride = pending, focus = focus,
            ),
            clock,
            effects,
        )
    }

    // ---- helpers -----------------------------------------------------------------------

    private fun freshProgress(blockId: String, clock: Clock) = HabitProgress(
        blockId = blockId,
        accumulatedMs = 0,
        windowStart = clock.startOfLocalDayMs(),
        lastUpdated = clock.nowMonotonicMs(),
        timerRunning = false,
    )

    /** I10. A habit item keeps what it spent (I24). */
    private fun resetItems(items: List<ChecklistItem>): List<ChecklistItem> =
        items.map { it.copy(done = false, doneAtMonotonic = null) }

    /**
     * I24: a habit item with an unlock's worth available pays one unlock's worth of its habit;
     * the rest counts toward the next. Judged from the entries, not `done`: a block that came
     * here EARNED from another device never had its items worked out on this one.
     */
    private fun spendHabit(world: World, item: ChecklistItem, clock: Clock): ChecklistItem {
        val unit = unitOf(world, item) ?: return item
        if (habitAvailable(world, item, clock) < unit) return item
        val day = itemDay(world, item, clock)
        return item.copy(spentEpochDay = day, spentAmount = item.spentOn(day) + unit)
    }

    /** I23: a linked item (a Loop habit, before the habit list moved here) as a habit item on the same habit. */
    private fun migrateLinked(item: ChecklistItem): ChecklistItem {
        val id = item.externalHabitId ?: return item
        return item.copy(
            habitId = item.habitId ?: id,
            externalHabitId = null,
            spentAmount = if (item.spentEpochDay != null && item.spentAmount == 0L) 1 else item.spentAmount,
        )
    }

    private fun dayRolled(progress: HabitProgress?, clock: Clock): Boolean {
        progress ?: return false
        val started = Instant.ofEpochMilli(progress.windowStart).atZone(clock.zone()).toLocalDate()
        return started != clock.localDate()
    }

    /** I20, I30: any of the schedule's windows is on. */
    fun scheduleActive(block: Block, clock: Clock): Boolean = active(block.schedule, clock)

    private fun active(s: Schedule, clock: Clock): Boolean {
        val zdt = clock.localDateTime()
        return windowActive(s.activeDays, s.activeWindow, zdt) ||
            s.moreWindows.any { windowActive(it.days, it.window, zdt) }
    }

    /** I20. A window that wraps midnight belongs to the day it starts on; no window means whole days. */
    private fun windowActive(days: Set<Int>, w: TimeWindow?, zdt: java.time.ZonedDateTime): Boolean {
        val today = zdt.dayOfWeek
        w ?: return today.value in days
        val minute = zdt.hour * 60 + zdt.minute
        return when {
            w.startMinuteOfDay <= w.endMinuteOfDay ->
                today.value in days && minute in w.startMinuteOfDay until w.endMinuteOfDay
            minute >= w.startMinuteOfDay -> today.value in days
            minute < w.endMinuteOfDay -> today.minus(1).value in days // last night's window
            else -> false
        }
    }
}

private inline fun List<Block>.replace(id: String, transform: (Block) -> Block): List<Block> =
    map { if (it.id == id) transform(it) else it }

/**
 * I35: a habit's entry on [epochDay] written here: stamped now and dirty until the habit server
 * takes it (I38), remembering the value it started from. Writing what is there already does nothing.
 */
internal fun World.writeEntry(habitId: String, epochDay: Long, value: Long, notes: String, clock: Clock): World {
    val key = HabitEntry.key(habitId, epochDay)
    val old = habitEntries[key]
    if (old != null && old.value == value && old.notes == notes) return this
    if (old == null && value == HabitEntry.UNKNOWN && notes.isEmpty()) return this
    val entry = HabitEntry(
        value = value,
        notes = notes,
        mtime = clock.nowWallMs(),
        seq = old?.seq ?: 0,
        dirty = true,
        baseValue = if (old?.dirty == true) old.baseValue else old?.value,
        auto = "", // I75: by hand
    )
    return copy(habitEntries = habitEntries + (key to entry))
}
