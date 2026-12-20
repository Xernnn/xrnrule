package com.xern.xrnrule.app.data

import android.annotation.SuppressLint
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

data class AppUsage(val packageName: String, val label: String, val foregroundMs: Long)

/** [hourlyMs]: foreground time in each of the day's 24 local hours. */
data class DayUsage(
    val date: LocalDate,
    val totalMs: Long,
    val apps: List<AppUsage>,
    val hourlyMs: List<Long> = emptyList(),
    val marks: DayMarks? = null,
)

/**
 * How often the phone was unlocked in a day, and the moments it was first and last in use (wall
 * ms, 0 = not at all). The first counts from [MORNING]: use past midnight belongs to the night
 * before. The last is the calendar day's.
 */
data class DayMarks(val pickups: Int = 0, val firstMs: Long = 0, val lastMs: Long = 0) {
    companion object {
        const val MORNING = 4

        /** [date]'s, from the spells of use ([spans], from to) and the unlocks around it. */
        fun of(date: LocalDate, zone: ZoneId, spans: List<Pair<Long, Long>>, unlocks: List<Long>): DayMarks {
            val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val morning = date.atTime(MORNING, 0).atZone(zone).toInstant().toEpochMilli()
            return DayMarks(
                pickups = unlocks.count { it in start until end },
                firstMs = spans.filter { (from, to) -> to > morning && from < end }.minOfOrNull { maxOf(it.first, morning) } ?: 0,
                lastMs = spans.filter { (from, to) -> to > start && from < end }.maxOfOrNull { minOf(it.second, end - 1) } ?: 0,
            )
        }
    }
}

/**
 * Per-app foreground time, the same thing Digital Wellbeing reports, rebuilt from raw
 * `UsageEvents` rather than `queryUsageStats`: the aggregated daily buckets are aligned to
 * whatever the OS rolled over at, not local midnight, so their "today" can include last night.
 * Sessions are clipped to local day boundaries here instead.
 */
object ScreenTime {

    /** Look back past the first day so apps already open at its midnight are counted from midnight. */
    private const val LOOKBACK_MS = 3 * 60 * 60_000L

    private val ALWAYS_EXCLUDED = setOf("com.android.systemui")

    /** Oldest first; the last entry is today (so far). Blocking — call off the main thread. */
    @SuppressLint("InlinedApi") // event-type constants are plain ints; newer ones just never occur on older OSes
    fun lastDays(context: Context, days: Int = 7, zone: ZoneId = ZoneId.systemDefault(), shieldSpans: ShieldSpans? = null): List<DayUsage> {
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return emptyList()
        val today = LocalDate.now(zone)
        val dates = (days - 1 downTo 0).map { today.minusDays(it.toLong()) }
        val bounds = dates.map { it.atStartOfDay(zone).toInstant().toEpochMilli() } +
            today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val now = System.currentTimeMillis()
        val queryStart = bounds.first() - LOOKBACK_MS
        val excluded = ALWAYS_EXCLUDED + homePackages(context)

        val spans = ArrayList<Pair<Long, Long>>()
        val unlocks = ArrayList<Long>()
        val wakes = ArrayList<Long>()
        val perDay = List(days) { HashMap<String, Long>() }
        val perHour = List(days) { LongArray(24) }
        fun creditHours(from: Long, to: Long) {
            var t = maxOf(from, bounds.first())
            while (t < to) {
                val at = Instant.ofEpochMilli(t).atZone(zone)
                val next = minOf(to, at.truncatedTo(ChronoUnit.HOURS).plusHours(1).toInstant().toEpochMilli())
                val d = dates.indexOf(at.toLocalDate())
                if (d >= 0) perHour[d][at.hour] += next - t
                t = next
            }
        }
        fun creditTo(pkg: String, from: Long, to: Long) {
            for (d in 0 until days) {
                val overlap = minOf(to, bounds[d + 1]) - maxOf(from, bounds[d])
                if (overlap > 0) perDay[d].merge(pkg, overlap, Long::plus)
            }
            creditHours(from, to)
        }
        // While the block screen covered an app, Android still counts that app in front: that
        // time is the block screen's (this app's), not the blocked app's.
        val shielded = shieldSpans?.read().orEmpty()
        fun credit(pkg: String, from: Long, to: Long) {
            if (pkg in excluded || to <= from) return
            spans += from to to
            val (its, shield) = ShieldSpans.split(from, to, shielded[pkg].orEmpty())
            its.forEach { (a, b) -> creditTo(pkg, a, b) }
            shield.forEach { (a, b) -> creditTo(context.packageName, a, b) }
        }

        // A package is foreground while at least one of its activities is resumed; tracking the
        // class names stops an in-app A→B transition (B resumes before A pauses) from closing it.
        val resumed = HashMap<String, MutableSet<String>>()
        val openSince = HashMap<String, Long>()
        val seen = HashSet<String>()
        var firstScreenOff: Long? = null
        fun closeAll(at: Long) {
            openSince.forEach { (pkg, since) -> credit(pkg, since, at) }
            openSince.clear()
            resumed.clear()
        }

        val events = usm.queryEvents(queryStart, now)
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            when (e.eventType) {
                UsageEvents.Event.KEYGUARD_HIDDEN -> unlocks += e.timeStamp
                UsageEvents.Event.SCREEN_INTERACTIVE -> wakes += e.timeStamp
            }
            val pkg = e.packageName ?: continue
            val cls = e.className.orEmpty()
            val ts = e.timeStamp
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    val set = resumed.getOrPut(pkg) { HashSet() }
                    if (set.isEmpty()) openSince[pkg] = ts
                    set += cls
                    seen += pkg
                }
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> {
                    val set = resumed[pkg]
                    if (set == null) {
                        // First thing we ever see for it is a pause: it was open before the query window.
                        if (pkg !in seen) credit(pkg, queryStart, minOf(ts, firstScreenOff ?: ts))
                    } else if (set.remove(cls) && set.isEmpty()) {
                        resumed -= pkg
                        openSince.remove(pkg)?.let { credit(pkg, it, ts) }
                    }
                    seen += pkg
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.DEVICE_SHUTDOWN -> {
                    if (firstScreenOff == null) firstScreenOff = ts
                    closeAll(ts)
                }
            }
        }
        closeAll(now)
        // A phone with no lock screen never hides one: its screen coming on is the pickup then.
        val pickups = unlocks.ifEmpty { wakes }

        val labels = HashMap<String, String>()
        return dates.mapIndexed { d, date ->
            val apps = perDay[d].entries
                .map { (pkg, ms) -> AppUsage(pkg, labels.getOrPut(pkg) { InstalledApps.labelFor(context, pkg) }, ms) }
                .sortedByDescending { it.foregroundMs }
            DayUsage(date, apps.sumOf { it.foregroundMs }, apps, perHour[d].toList(), DayMarks.of(date, zone, spans, pickups))
        }
    }

    /** Launchers: Digital Wellbeing doesn't count time on the home screen as app usage. */
    internal fun homePackages(context: Context): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        @Suppress("DEPRECATION")
        return context.packageManager.queryIntentActivities(intent, 0)
            .mapNotNull { it.activityInfo?.packageName }
            .toSet()
    }
}
