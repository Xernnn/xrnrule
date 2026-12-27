package com.xern.xrnrule.domain

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

/**
 * A block in words, the same on the phone's card and the laptop's page: how it stands right now,
 * and when its hours are. Pure, so it's tested here rather than on a screen.
 */
object BlockTexts {
    enum class Tone { BLOCKED, READY, OPEN, OFF }

    data class Headline(val text: String, val tone: Tone)

    private val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    /** "Every day", "Weekdays", "Mon–Thu", "Mon, Wed, Sat". */
    fun days(days: Set<Int>): String = when (days) {
        (1..7).toSet() -> "Every day"
        (1..5).toSet() -> "Weekdays"
        setOf(6, 7) -> "Weekends"
        else -> runs(days.sorted()).joinToString(", ") { run ->
            // Two days in a row read better as two names; three or more as a range.
            if (run.size >= 3) "${DAY_NAMES[run.first() - 1]}–${DAY_NAMES[run.last() - 1]}"
            else run.joinToString(", ") { DAY_NAMES[it - 1] }
        }
    }

    /** I58: what turning a block off offers ([BlockEdits.OFF_DAYS]). */
    fun offFor(days: Int): String = when (days) {
        0 -> "Until I turn it on"
        1 -> "Today"
        7 -> "A week"
        else -> "$days days"
    }

    /** I59: a line of the history: what was done to a block's rules. */
    fun ruleChange(what: String, ms: Long): String = when (what) {
        RuleChange.ADD -> "Added"
        RuleChange.DELETE -> "Deleted"
        RuleChange.OFF -> if (ms > 0) "Off for ${span(ms)}" else "Turned off"
        RuleChange.ON -> "Turned on"
        RuleChange.WATCH -> "Watching only"
        RuleChange.LOCK -> "Locked for ${span(ms)}"
        RuleChange.UNLOCK -> "Unlocked early"
        RuleChange.EASE -> "Made easier"
        else -> "Changed"
    }

    /** "3 days", "14 h", "20 min": a length of more than a day by the day. */
    private fun span(ms: Long): String {
        val hours = (ms + 30 * 60_000) / 3_600_000
        return if (hours >= 36) "${(hours + 12) / 24} days" else duration(if (hours >= 2) hours * 3_600_000 else ms)
    }

    /** I65: the weekdays with a limit of their own: "Sat–Sun 1 h", "Fri 45 min · Sun 1 h 30 min"; null without any. */
    fun byDay(limits: Map<Int, Long>): String? = limits.entries.groupBy({ it.value }, { it.key }).entries
        .sortedBy { (_, days) -> days.min() }
        .joinToString(" · ") { (ms, on) -> "${days(on.toSet())} ${duration(ms)}" }
        .ifEmpty { null }

    /** I65: "5 min less each week, to 15 min". */
    fun stepDown(step: StepDown): String = "${duration(step.stepMs)} less each week, to ${duration(step.toMs)}"

    private val MONTH_NAMES = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    private fun runs(sorted: List<Int>): List<List<Int>> = sorted.fold(mutableListOf<MutableList<Int>>()) { all, day ->
        if (all.lastOrNull()?.last() == day - 1) all.last() += day else all += mutableListOf(day)
        all
    }

    private fun time(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)

    /**
     * "Every day 21:00–22:30", "Weekdays 09:00–17:00 · Sat 10:00–12:00", "All the time". Times on
     * the same days share their days, and days with the same times join up, so a block set up one
     * day at a time doesn't read like a list of seven.
     */
    fun schedule(s: Schedule): String {
        val windows = listOf(s.activeDays to s.activeWindow) + s.moreWindows.map { it.days to it.window }
        if (windows.all { it.second == null } && windows.flatMap { it.first }.toSet().size == 7) return "All the time"
        val byTimes = windows.groupBy({ it.second }, { it.first }).map { (window, days) -> days.flatten().toSet() to window }
        val byDays = byTimes.groupBy({ it.first }, { it.second })
        return byDays.entries.joinToString(" · ") { (days, times) ->
            val hours = times.filterNotNull().sortedBy { it.startMinuteOfDay }
                .joinToString(", ") { "${time(it.startMinuteOfDay)}–${time(it.endMinuteOfDay)}" }
            if (hours.isEmpty()) days(days) else "${days(days)} $hours"
        }
    }

    /** "45 min", "3 h 12 min", "< 1 min". */
    fun duration(ms: Long): String {
        val minutes = (ms + 59_999) / 60_000
        return when {
            ms < 60_000 -> "< 1 min"
            minutes < 60 -> "$minutes min"
            minutes % 60 == 0L -> "${minutes / 60} h"
            else -> "${minutes / 60} h ${minutes % 60} min"
        }
    }

    /** "22:00" later today, "Mon 09:00" on another day. */
    fun clockTime(wallMs: Long, clock: Clock): String {
        val zone = clock.zone()
        val at = Instant.ofEpochMilli(wallMs).atZone(zone)
        val today = Instant.ofEpochMilli(clock.nowWallMs()).atZone(zone).toLocalDate()
        val text = "%02d:%02d".format(at.hour, at.minute)
        return if (at.toLocalDate() == today) text else "${DAY_NAMES[at.dayOfWeek.value - 1]} $text"
    }

    /** [clockTime], with a midnight as the day it begins: "tomorrow", "Mon", "Mon 4 Jan" a week or more away. */
    fun dayTime(wallMs: Long, clock: Clock): String {
        val at = Instant.ofEpochMilli(wallMs).atZone(clock.zone())
        val today = clock.localDate()
        val date = at.toLocalDate()
        val day = when {
            date == today.plusDays(1) -> "tomorrow"
            date.isBefore(today.plusDays(7)) -> DAY_NAMES[date.dayOfWeek.value - 1]
            else -> "${DAY_NAMES[date.dayOfWeek.value - 1]} ${date.dayOfMonth} ${MONTH_NAMES[date.monthValue - 1]}"
        }
        val time = "%02d:%02d".format(at.hour, at.minute)
        return when {
            date == today -> time
            at.hour == 0 && at.minute == 0 -> day
            else -> "$day $time"
        }
    }

    /**
     * For a block held by time alone: when the last of what holds it lets go. Null if a habit could,
     * or it isn't held. [target]: the app or site asked about, which may have minutes of its own (I64).
     */
    fun freeAtWall(engine: BlockEngine, world: World, block: Block, clock: Clock, target: Target? = null): Long? {
        val zone = clock.zone()
        val now = Instant.ofEpochMilli(clock.nowWallMs()).atZone(zone)
        when (engine.blockReason(world, block, clock, target)) {
            null, BlockReason.HABIT -> return null
            BlockReason.WAIT -> return clock.nowWallMs() + engine.openWaitRemainingMs(world, block.id, clock)
            else -> Unit
        }
        val locked = engine.lockdownRemainingMs(world, block.id, clock)
        val breakEnd = clock.nowWallMs() + engine.rowBreakRemainingMs(world, block, clock)
        val limitEnd = now.toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            .takeIf { engine.limitSpentToday(world, block, clock, target) && engine.overrideRemainingMs(world, block.id, clock) == 0L } ?: 0
        // What holds may follow one another: a limit over at midnight frees nothing if hours start
        // then, and hours over at noon free nothing with the limit gone. The limit and the break
        // hold only while its schedule is on (I20); hours are its own and those it follows (I76).
        var at = clock.nowWallMs() + locked
        for (i in 0 until 16) {
            val then = FixedClock(at, zone)
            val spentUntil = maxOf(breakEnd, limitEnd)
            at = when {
                engine.inBlockedHours(block, then) -> hoursOverAt(engine, block, at, zone) ?: return at.takeIf { it > clock.nowWallMs() }
                block.hasLimit && spentUntil > at && engine.scheduleActive(block, then) ->
                    minOf(spentUntil, overAt(block.schedule, at, zone) { engine.scheduleActive(block, it) } ?: spentUntil)
                else -> engine.outsideOverAt(world, block, at) ?: break
            }
        }
        return at.takeIf { it > clock.nowWallMs() }
    }

    /**
     * When blocked hours that hold at [after] are over: the first whole minute after it, up to a
     * week on, outside them. Windows may follow one another (I30). Only a window's start or end
     * (at either of a doubled hour's times), a midnight or a clock change can end them, so those
     * are all it tries; it used to try every minute of the week, up to 10,080 of them, on every
     * redraw of a block screen.
     */
    private fun hoursOverAt(engine: BlockEngine, block: Block, after: Long, zone: java.time.ZoneId): Long? {
        val hours = block.blockedHours ?: block.schedule.takeIf { block.mode == BlockMode.SCHEDULE } ?: return null
        return overAt(hours, after, zone) { engine.inBlockedHours(block, it) }
    }

    /** The first whole minute after [after], up to a week on, that [holds] no more, by the edges of [hours]. */
    private fun overAt(hours: Schedule, after: Long, zone: java.time.ZoneId, holds: (Clock) -> Boolean): Long? {
        val start = Instant.ofEpochMilli(after).atZone(zone).withSecond(0).withNano(0)
        val from = start.toInstant().toEpochMilli()
        val to = start.plusMinutes(7L * 24 * 60).toInstant().toEpochMilli()
        val windows = listOf(hours.activeWindow) + hours.moreWindows.map { it.window }
        val minutes = (windows.flatMap { listOfNotNull(it?.startMinuteOfDay, it?.endMinuteOfDay) } + 0).toSortedSet()
        val edges = sortedSetOf<Long>()
        var date = start.toLocalDate().minusDays(1)
        val lastDate = Instant.ofEpochMilli(to).atZone(zone).toLocalDate().plusDays(1)
        while (!date.isAfter(lastDate)) {
            val midnight = date.atStartOfDay()
            for (m in minutes) {
                val local = midnight.plusMinutes(m.toLong()).atZone(zone)
                edges += local.withEarlierOffsetAtOverlap().toInstant().toEpochMilli()
                edges += local.withLaterOffsetAtOverlap().toInstant().toEpochMilli()
            }
            date = date.plusDays(1)
        }
        var change = zone.rules.nextTransition(start.toInstant())
        while (change != null && change.instant.toEpochMilli() <= to) {
            edges += change.instant.toEpochMilli()
            change = zone.rules.nextTransition(change.instant)
        }
        return edges.subSet(from + 1, to + 1).firstOrNull { !holds(FixedClock(it, zone)) }
    }

    /** What a block screen leads with for a block held by time: when it's back, and why it isn't now. */
    data class Back(val at: String, val why: String)

    /** Null while a habit could open [block] or nothing holds it: the screen shows the habits then. */
    fun back(engine: BlockEngine, world: World, block: Block, clock: Clock, target: Target? = null): Back? {
        val reason = engine.blockReason(world, block, clock, target)
        // The one that ends last says why: a spent limit holds on after the break.
        val why = when (if (reason == BlockReason.BREAK && engine.limitHolds(world, block, clock, target)) BlockReason.LIMIT else reason) {
            null, BlockReason.HABIT -> return null
            BlockReason.LOCKDOWN -> "Locked down"
            // A block with no hours of its own isn't in any: it's the same words it was set with.
            BlockReason.HOURS -> when {
                engine.inBlockedHours(block, clock) ->
                    if ((block.blockedHours ?: block.schedule) == Schedule.ALWAYS) schedule(Schedule.ALWAYS) else "Blocked hours"
                engine.outsideOn(world, block, clock)?.kind == OutsideHours.BED -> "Bedtime" // I76
                else -> "Focus time"
            }
            BlockReason.BREAK -> "A break after ${duration(block.sessionMs)} in a row"
            BlockReason.LIMIT -> when {
                engine.dailyLimitReached(world, block, clock) -> "Today's ${duration(engine.limitTodayMs(world, block, clock))} is used up"
                engine.opensReached(world, block, clock) ->
                    if (block.opensPerDay == 1) "Today's open is used up" else "Today's ${block.opensPerDay} opens are used up"
                else -> engine.capReached(world, block, target, clock)?.let { "Today's ${duration(it.ms)} here is used up" } ?: "Today's limit is used up"
            }
            BlockReason.WAIT -> return Back(
                "Opens in ${waitSeconds(engine, world, block, clock)} s",
                limitLeft(engine, world, block, clock) ?: "A moment to change your mind",
            )
        }
        val freeAt = freeAtWall(engine, world, block, clock, target) ?: return Back("Blocked for now", why)
        val then = if (asksAfter(engine, world, block, freeAt, clock)) ", then do the habit" else ""
        return Back(backAt(freeAt, clock), "$why · ${duration(freeAt - clock.nowWallMs())} to go$then")
    }

    /** Whether a block held by time until [freeAt] still wants its habit done then. */
    private fun asksAfter(engine: BlockEngine, world: World, block: Block, freeAt: Long, clock: Clock): Boolean =
        block.state == BlockState.ARMED && engine.asksForHabit(world, block, FixedClock(freeAt, clock.zone()))

    /**
     * What keeps an open [block] shut all the same: every target it has here is blocked by others.
     * Null when any of them is open. From the shield as last worked out, so a card's redraw asks no more.
     */
    private fun shutByOthers(engine: BlockEngine, world: World, block: Block, clock: Clock): String? {
        if (block.everything || !world.appliesHere(block)) return null
        val apps = world.appTargets(block)
        val shield = world.appliedShield
        if (apps.isEmpty() && block.targetSites.isEmpty()) return null
        if (!shield.blockedPackages.containsAll(apps) || !shield.blockedSites.containsAll(block.targetSites)) return null
        val others = (apps.flatMap { engine.blockersOf(world, it, null, clock) } + block.targetSites.flatMap { engine.blockersOf(world, null, it, clock) })
            .distinctBy { it.id }.filter { it.id != block.id }
        return when (others.size) {
            0 -> null
            1 -> "Blocked by ${others.single().name}"
            else -> "Blocked by ${others.size} other blocks"
        }
    }

    private fun waitSeconds(engine: BlockEngine, world: World, block: Block, clock: Clock) =
        ((engine.openWaitRemainingMs(world, block.id, clock) + 999) / 1000).coerceAtLeast(1)

    /**
     * I9: what opening [blockId]'s earned unlock spends of today's unlock time, shown beside the
     * button before it's taken; null when it can't be opened now ([BlockEngine.redeemRejection]).
     */
    fun unlockCost(engine: BlockEngine, world: World, blockId: String, clock: Clock): String? {
        if (engine.redeemRejection(world, blockId, clock) != null) return null
        val amount = world.credits[blockId]?.amountMs ?: return null
        return unlockCost(amount, engine.unlockCommittedMs(world, clock), world.settings.dailyCapMs)
    }

    /**
     * "Today 15 → 30 / 60 min": today's unlock time so far ([committedMs], open unlocks at their
     * full length, as I9 counts them), then with this unlock of [amountMs], of the daily limit.
     */
    fun unlockCost(amountMs: Long, committedMs: Long, capMs: Long): String {
        fun minutes(ms: Long) = (ms.coerceAtLeast(0) + 30_000) / 60_000
        return "Today ${minutes(committedMs)} → ${minutes(committedMs + amountMs)} / ${minutes(capMs)} min"
    }

    /** What's left of [block]'s limit today, or null if it counts neither minutes nor opens. */
    fun limitLeft(engine: BlockEngine, world: World, block: Block, clock: Clock): String? = listOfNotNull(
        engine.limitTodayMs(world, block, clock).takeIf { it > 0 }?.let {
            "${duration((it - engine.allowanceUsedMs(world, block, clock)).coerceAtLeast(0))} left today"
        },
        block.opensPerDay.takeIf { it > 0 }?.let {
            "${(it - engine.opensUsed(world, block, clock)).coerceAtLeast(0)} of $it opens left"
        },
    ).joinToString(" · ").ifEmpty { null }

    /** The line under a block screen's headline: why it's held, or what a habit block asks for. */
    fun why(engine: BlockEngine, world: World, back: Back?, lead: Block?, clock: Clock): String? = back?.why ?: lead?.let {
        when {
            engine.usedToday(world, it, clock) -> "Its habits are done, and used up for today."
            engine.noUnlockTimeLeft(world, it, clock) -> "Not enough unlock time left ${untilThen(engine, world, it, clock)}."
            it.state != BlockState.EARNED -> "Do its habits to open it."
            engine.redeemRejection(world, it.id, clock) == RejectReason.CAP_REACHED ->
                "Its habits are done, but there isn't enough unlock time left ${untilThen(engine, world, it, clock)}."
            else -> "Its habits are done: it's ready to open."
        }
    }

    /** I9: how long no unlock fits: "today", or in the small hours, when it's last evening's that fill it, "until 04:00". */
    private fun untilThen(engine: BlockEngine, world: World, block: Block, clock: Clock): String =
        if (engine.waitsForMorning(world, world.credits[block.id]?.amountMs ?: block.reward.unlockDurationMs, clock)) "until $EVENING_ENDS" else "today"

    /** [Defaults.EVENING_ENDS_HOUR] as the texts say it. */
    const val EVENING_ENDS = "04:00"

    /** "Back at 14:00", "Back at midnight", "Back Fri 14:00". */
    private fun backAt(wallMs: Long, clock: Clock): String {
        val at = Instant.ofEpochMilli(wallMs).atZone(clock.zone())
        val today = Instant.ofEpochMilli(clock.nowWallMs()).atZone(clock.zone()).toLocalDate()
        return when {
            at.toLocalDate() == today -> "Back at ${clockTime(wallMs, clock)}"
            at.toLocalDate() == today.plusDays(1) && at.hour == 0 && at.minute == 0 -> "Back at midnight"
            else -> "Back ${clockTime(wallMs, clock)}"
        }
    }

    /** Which of [blockers] a block screen speaks for: what no habit lifts (I22, I44), the longest first. */
    fun leading(engine: BlockEngine, world: World, blockers: List<Block>, clock: Clock, target: Target? = null): Block? =
        blockers.filter { engine.blockReason(world, it, clock, target).let { why -> why != null && why != BlockReason.HABIT } }
            .maxByOrNull { freeAtWall(engine, world, it, clock, target) ?: Long.MAX_VALUE }
            ?: blockers.filter { it.mode == BlockMode.HABIT && it.state != BlockState.UNLOCKED }.let { shut ->
                // One that can open now, and with it every other (I6), before one still asking for its habit.
                shut.firstOrNull { b -> engine.redeemRejection(world, b.id, clock) == null && shut.all { it.id == b.id || opensAlso(world, b, it, target) } }
                    ?: shut.firstOrNull { it.state == BlockState.ARMED }
                    ?: shut.firstOrNull()
            }

    /** I6: whether [b]'s unlock opens [other]'s hold on [target] too. */
    private fun opensAlso(world: World, b: Block, other: Block, target: Target?): Boolean =
        target != null && world.opensFor(other, b, target)

    /** Why an unlock was refused, for whoever pressed it. */
    fun refusal(reason: RejectReason): String = when (reason) {
        RejectReason.CAP_REACHED -> "There isn't enough unlock time left today."
        RejectReason.OPEN -> "It's open already."
        RejectReason.HELD -> "It's still blocked by its hours or its limit."
        RejectReason.NOT_EARNED -> "That unlock is gone: do its habits again."
    }

    /** When a block's hours next begin, from the windows themselves: this runs on every redraw of a card. */
    fun nextHoursAtWall(block: Block, clock: Clock): Long? =
        nextStartAtWall(block.blockedHours ?: block.schedule.takeIf { block.mode == BlockMode.SCHEDULE } ?: return null, clock)

    /** When a window of [hours] next begins. */
    private fun nextStartAtWall(hours: Schedule, clock: Clock): Long? {
        val zone = clock.zone()
        val nowMs = clock.nowWallMs()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val windows = listOf(hours.activeDays to hours.activeWindow) + hours.moreWindows.map { it.days to it.window }
        return (0L..7L).flatMap { ahead ->
            val date = today.plusDays(ahead)
            windows.filter { (days, _) -> date.dayOfWeek.value in days }.map { (_, window) ->
                date.atTime(LocalTime.ofSecondOfDay((window?.startMinuteOfDay ?: 0) * 60L)).atZone(zone).toInstant().toEpochMilli()
            }
        }.filter { it > nowMs }.minOrNull()
    }

    /** What [s] blocks on [date], by the day its windows start on (I20): "09:00–12:00, 20:00–22:00", "all day"; null for nothing. */
    private fun hoursOn(s: Schedule, date: LocalDate): String? {
        val day = date.dayOfWeek.value
        val windows = (listOf(DaysAndWindow(s.activeDays, s.activeWindow)) + s.moreWindows.map { DaysAndWindow(it.days, it.window) })
            .filter { day in it.days }.map { it.window }.distinct()
        if (windows.any { it == null }) return "all day"
        return windows.filterNotNull().sortedBy { it.startMinuteOfDay }
            .joinToString(", ") { "${time(it.startMinuteOfDay)}–${time(it.endMinuteOfDay)}" }.ifEmpty { null }
    }

    private data class DaysAndWindow(val days: Set<Int>, val window: TimeWindow?)

    /**
     * What tomorrow is that today isn't: its minutes (I65) and its hours, "Tomorrow 45 min ·
     * 09:00–12:00", or the next day that has hours where tomorrow has none, "Mon 09:00–17:00". Null
     * when it's a day like today, and for a block that holds nothing or is a lockdown. As the block
     * is set: minutes carried over, focus events and nights aren't known the day before.
     */
    fun tomorrow(block: Block, clock: Clock): String? {
        if (!block.inForce || block.mode == BlockMode.LOCKDOWN) return null
        val today = clock.localDate()
        val next = today.plusDays(1)
        // A limit counts only on the days its schedule has.
        fun limit(date: LocalDate) = if (hoursOn(block.schedule, date) == null) 0 else block.limitOn(date.toEpochDay())
        val minutes = limit(next).takeIf { block.hasLimit && it != limit(today) }?.let { if (it > 0) duration(it) else "no limit" }
        val hours = block.blockedHours ?: block.schedule.takeIf { block.mode == BlockMode.SCHEDULE }
        val coming = hours?.takeIf { hoursOn(it, next) != hoursOn(it, today) }?.let { s ->
            (1L..7L).firstNotNullOfOrNull { ahead -> today.plusDays(ahead).let { date -> hoursOn(s, date)?.let { date to it } } }
        }
        val parts = listOfNotNull(
            minutes?.let { "Tomorrow $it" },
            coming?.let { (date, times) ->
                when {
                    date != next -> "${DAY_NAMES[date.dayOfWeek.value - 1]} $times"
                    minutes != null -> times
                    else -> "Tomorrow $times"
                }
            },
        )
        return parts.joinToString(" · ").ifEmpty { null }
    }

    /** How [block] stands right now, the first thing its card says. */
    fun headline(engine: BlockEngine, world: World, block: Block, clock: Clock): Headline {
        if (!block.enabled) return Headline(block.offUntilWall.takeIf { it > 0 }?.let { "Off until ${dayTime(it, clock)}" } ?: "Off", Tone.OFF)
        if (block.watchSinceWall > 0) return Headline("Watching", Tone.OFF) // I63
        val blocked = { text: String -> Headline(text, Tone.BLOCKED) }
        val open = { text: String -> Headline(text, Tone.OPEN) }
        return when (engine.blockReason(world, block, clock)) {
            BlockReason.LOCKDOWN -> blocked("Locked for ${duration(engine.lockdownRemainingMs(world, block.id, clock))}")
            BlockReason.HOURS -> {
                val freeAt = freeAtWall(engine, world, block, clock)
                val then = if (freeAt != null && asksAfter(engine, world, block, freeAt, clock)) ", then do the habit" else ""
                blocked(freeAt?.let { "Blocked until ${clockTime(it, clock)}$then" } ?: "Blocked")
            }
            BlockReason.BREAK, BlockReason.LIMIT -> {
                val freeAt = freeAtWall(engine, world, block, clock)
                val then = if (freeAt != null && asksAfter(engine, world, block, freeAt, clock)) ", then do the habit" else ""
                val rest = engine.rowBreakRemainingMs(world, block, clock)
                blocked(
                    when {
                        engine.limitHolds(world, block, clock) -> "Limit reached · back ${freeAt?.let { dayTime(it, clock) } ?: "tomorrow"}$then"
                        freeAt == null || freeAt <= clock.nowWallMs() + rest -> "Resting · open in ${duration(freeAt?.let { it - clock.nowWallMs() } ?: rest)}$then"
                        else -> "Resting · back ${dayTime(freeAt, clock)}$then"
                    },
                )
            }
            BlockReason.WAIT -> open("Opening in ${waitSeconds(engine, world, block, clock)} s")
            BlockReason.HABIT -> when {
                block.state == BlockState.EARNED && engine.redeemRejection(world, block.id, clock) == RejectReason.CAP_REACHED ->
                    blocked("Done · not enough unlock time left ${untilThen(engine, world, block, clock)}")
                block.state == BlockState.EARNED -> Headline("Ready to open", Tone.READY)
                engine.usedToday(world, block, clock) -> blocked("Done for today")
                engine.noUnlockTimeLeft(world, block, clock) -> blocked("Not enough unlock time left ${untilThen(engine, world, block, clock)}")
                block.hasLimit && block.limitComesFirst && engine.dailyLimitReached(world, block, clock) ->
                    blocked("Time's up · do the habit to open it")
                block.hasLimit && block.limitComesFirst -> blocked("Opens used up · do the habit to open it")
                else -> blocked("Blocked until you do the habit")
            }
            null -> shutByOthers(engine, world, block, clock)?.let(blocked) ?: openHeadline(engine, world, block, clock, open)
        }
    }

    private fun openHeadline(engine: BlockEngine, world: World, block: Block, clock: Clock, open: (String) -> Headline): Headline {
        val bought = engine.overrideRemainingMs(world, block.id, clock)
        val session = world.sessions[block.id]
        // A block the break doesn't lift is open for its own reason, not because of the break.
        val pause = if (engine.pausable(block, clock)) engine.pauseRemainingMs(world, clock) else 0
        // Blocked hours coming before the unlock, the limit or the row runs out are what closes it.
        val hoursIn = listOfNotNull(engine.hoursBeginInMs(world, block, clock), engine.outsideBeginInMs(world, block, clock)).minOrNull()
        val finish = engine.finishLeftMs(world, block, clock) // I72
        // On a day its schedule leaves out, its limit and its habit hold nothing (I20).
        val counts = engine.scheduleActive(block, clock)
        val runsOutIn = listOfNotNull(
            session?.leftMs(clock),
            engine.limitTodayMs(world, block, clock).takeIf { counts && block.hasLimit && it > 0 }?.let { (it - engine.allowanceUsedMs(world, block, clock)).coerceAtLeast(0) },
            block.sessionMs.takeIf { counts && block.hasRowRule }?.let { (it - engine.rowUsedMs(world, block, clock)).coerceAtLeast(0) },
        ).minOrNull()
        return when {
            block.mode == BlockMode.LOCKDOWN -> Headline("Lockdown over", Tone.OFF)
            pause > 0 -> open("Open · break ends in ${duration(pause)}")
            bought > 0 -> open("Open · ${duration(bought)} bought")
            engine.windDownLeftMs(world, block, clock) > 0 -> open("Open · ${duration(engine.windDownLeftMs(world, block, clock))} to wind down")
            finish > 0 -> open("Open · ${duration(finish)} to finish")
            hoursIn != null && (runsOutIn == null || hoursIn <= runsOutIn) -> open("Open · blocks at ${clockTime(clock.nowWallMs() + hoursIn, clock)}")
            session != null && session.selfPaced -> open("Open · ${duration(session.leftMs(clock))} of use left")
            session != null -> open("Open · ${duration(session.leftMs(clock))} left")
            !counts && block.mode != BlockMode.SCHEDULE ->
                open(nextStartAtWall(block.schedule, clock)?.let { "Open · its rules start ${dayTime(it, clock)}" } ?: "Open")
            block.hasLimit && limitLeft(engine, world, block, clock) != null -> open("Open · ${limitLeft(engine, world, block, clock)}")
            block.hasRowRule -> open("Open · ${duration((block.sessionMs - engine.rowUsedMs(world, block, clock)).coerceAtLeast(0))} left in a row")
            else -> nextHoursAtWall(block, clock)?.let { open("Open · blocks at ${clockTime(it, clock)}") } ?: open("Open")
        }
    }

    /** "5 blocked · 1 ready · 2 open", across the blocks that hold here; null with none. */
    fun summary(engine: BlockEngine, world: World, clock: Clock): String? {
        val tones = world.blocks.filter { it.inForce && world.appliesHere(it) }.map { headline(engine, world, it, clock).tone }
        val parts = listOf(Tone.BLOCKED to "blocked", Tone.READY to "ready", Tone.OPEN to "open").mapNotNull { (tone, word) ->
            tones.count { it == tone }.takeIf { it > 0 }?.let { "$it $word" }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}
