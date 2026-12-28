package com.xern.xrnrule.domain

import java.time.Instant

/** When a [Schedule]'s hours are, as moments: what "since they began" and "until they end" go by (I60, I66). */
object Hours {
    /** How many days before and after today [around] looks: hours with no end in that go on for at least that long. */
    private const val DAYS = 8L

    /**
     * The stretch of [schedule]'s hours that is on now, from when it began to when it ends (wall ms),
     * or null outside them. Windows that overlap or follow one another are one stretch: 21:00-00:00
     * and then 00:00-09:00 the next day began at 21:00, not at midnight.
     */
    fun around(schedule: Schedule, clock: Clock): Pair<Long, Long>? {
        val now = clock.nowWallMs()
        val zone = clock.zone()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val windows = listOf(schedule.activeDays to schedule.activeWindow) + schedule.moreWindows.map { it.days to it.window }
        val stretches = (-DAYS..DAYS).flatMap { ahead ->
            val date = today.plusDays(ahead)
            fun at(minute: Int) = date.atStartOfDay().plusMinutes(minute.toLong()).atZone(zone).toInstant().toEpochMilli()
            windows.filter { (days, _) -> date.dayOfWeek.value in days }.mapNotNull { (_, w) ->
                val start = w?.startMinuteOfDay ?: 0
                val end = w?.endMinuteOfDay ?: DAY_MIN
                when { // I20: an end before the start is the next day's; one the same never holds.
                    start == end -> null
                    start < end -> at(start) to at(end)
                    else -> at(start) to at(end + DAY_MIN)
                }
            }
        }.sortedBy { it.first }
        var began = 0L
        var ends = Long.MIN_VALUE
        for ((from, to) in stretches) {
            if (from > ends) {
                if (now in began until ends) break
                began = from
                ends = to
            } else if (to > ends) {
                ends = to
            }
        }
        return if (now in began until ends) began to ends else null
    }

    /**
     * The stretches of ISO weekday [day] that [schedule] holds, as minutes of that day from..to,
     * merged and in order (I20, I30): a window past midnight runs into the next day. The pages'
     * `daySpans` (server/web/ui.js) is the same.
     */
    fun day(schedule: Schedule, day: Int): List<Pair<Int, Int>> {
        val before = if (day == 1) 7 else day - 1
        val spans = (listOf(schedule.activeDays to schedule.activeWindow) + schedule.moreWindows.map { it.days to it.window }).flatMap { (days, w) ->
            val start = w?.startMinuteOfDay ?: 0
            val end = w?.endMinuteOfDay ?: DAY_MIN
            listOfNotNull(
                (start to if (start < end) end else DAY_MIN).takeIf { day in days && start != end },
                (0 to end).takeIf { before in days && start > end && end > 0 },
            )
        }.sortedBy { it.first }
        return spans.fold(emptyList()) { merged, (from, to) ->
            val last = merged.lastOrNull()
            if (last != null && from <= last.second) merged.dropLast(1) + (last.first to maxOf(last.second, to)) else merged + (from to to)
        }
    }

    /** The minutes of a week, from Monday's first, that [schedule] holds (I20, I30). */
    fun week(schedule: Schedule): Set<Int> {
        val out = HashSet<Int>()
        fun add(days: Set<Int>, window: TimeWindow?) {
            val start = window?.startMinuteOfDay ?: 0
            val end = window?.endMinuteOfDay ?: DAY_MIN
            if (start == end) return
            for (day in days) {
                val from = (day - 1) * DAY_MIN
                for (minute in start until (if (start < end) end else end + DAY_MIN)) out += (from + minute) % (7 * DAY_MIN)
            }
        }
        add(schedule.activeDays, schedule.activeWindow)
        schedule.moreWindows.forEach { add(it.days, it.window) }
        return out
    }

    /** [a]'s hours and [b]'s together. */
    fun both(a: Schedule, b: Schedule): Schedule {
        if (a == b) return a
        if (a.activeWindow == b.activeWindow) {
            return Schedule(a.activeDays + b.activeDays, a.activeWindow, (a.moreWindows + b.moreWindows).distinct())
        }
        // A whole day can only be the main window.
        val (main, other) = if (b.activeWindow == null) b to a else a to b
        val its = other.activeWindow?.let { listOf(DayWindow(other.activeDays, it)) }.orEmpty()
        return main.copy(moreWindows = (main.moreWindows + its + other.moreWindows).distinct())
    }

    private const val DAY_MIN = 24 * 60
}
