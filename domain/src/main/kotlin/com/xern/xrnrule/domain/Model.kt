package com.xern.xrnrule.domain

import kotlinx.serialization.Serializable
import java.time.LocalDate

/**
 * Pure domain model for xrnrule. No Android imports here — everything in `:domain`
 * must be unit-testable on a plain JVM. See `docs/domain-contract.md`.
 *
 * Every persisted type is [Serializable] so `:app` can store the whole [World] as one atomic
 * JSON document (see `FilePersistPort`). Days of week are ISO-8601 ints (1 = Monday .. 7 =
 * Sunday) to keep the model free of `java.time` in its serialized shape.
 */

enum class BlockState { ARMED, EARNED, UNLOCKED }

enum class TriggerType { TIMER, CHECKLIST, COMBINED }

enum class TriggerUnit { MS, ITEMS }

enum class EnforcementTier { SOFT, HARDCORE }

/** How a [TriggerType.COMBINED] trigger's two conditions resolve to `triggerMet` (I15). */
enum class CombineMode { AND, OR }

/**
 * What a block is, from the rules it has (contract §2.2, I44): a habit makes it [HABIT], else a
 * limit [ALLOWANCE], else its hours alone [SCHEDULE]. Only [HABIT] runs the ARMED → EARNED →
 * UNLOCKED machine; the others have no unlock path and stay ARMED.
 */
enum class BlockMode { HABIT, ALLOWANCE, SCHEDULE, LOCKDOWN }

/** Why a block is blocking right now, the firmest first (I44). */
enum class BlockReason { LOCKDOWN, HOURS, BREAK, LIMIT, WAIT, HABIT }

/** What a device running the engine is (I42). */
enum class DeviceKind { PHONE, LAPTOP }

/** The devices a block holds on (I42). */
enum class Devices {
    BOTH, PHONE, LAPTOP;

    /** Whether a block with these devices holds on a [kind] device; any when the kind is unknown. */
    fun include(kind: DeviceKind?): Boolean = when (this) {
        BOTH -> true
        PHONE -> kind == null || kind == DeviceKind.PHONE
        LAPTOP -> kind == null || kind == DeviceKind.LAPTOP
    }

    /** Whether these devices hold on every device [other] does: going from [other] to these doesn't loosen. */
    fun covers(other: Devices): Boolean = this == BOTH || this == other
}

/** NFC tags (I43): what a tag item stores of a tag. */
object Tags {
    /**
     * A tag's id from its UID: hashed, so the shared state and the home server never hold the
     * UID itself. Some cards (bank cards, passports) show a new random UID on every read; the
     * phone reads a tag twice before it saves one, and such a card never matches itself.
     */
    fun id(uid: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("xrnrule-tag:".toByteArray() + uid)
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }
}

/** I16: whether the app in front is one whose time counts toward a block's habit now, which only the clock moves on. */
fun World.countsHabitTime(): Boolean = blocks.any {
    it.enabled && it.mode == BlockMode.HABIT && it.state == BlockState.ARMED && it.trigger.type != TriggerType.CHECKLIST &&
        foregroundPkg != null && foregroundPkg in it.trigger.habitPackages
}

/** I42: whether [block] holds on this device. */
fun World.appliesHere(block: Block): Boolean = block.devices.include(deviceKind)

/**
 * I29: the apps [block] blocks on this device: its phone packages on the phone, its laptop apps
 * on the laptop, both where the device isn't known (old data). Kept apart, as an id can be both:
 * `org.mozilla.firefox` is Firefox for Android's package and Flatpak Firefox's desktop id, and
 * blocking one closed the other.
 */
fun World.appTargets(block: Block): Set<String> = when (deviceKind) {
    DeviceKind.PHONE -> block.targetPackages + categoryPackages(block) + everyApp(block)
    DeviceKind.LAPTOP -> block.targetDesktopApps
    null -> block.targetApps + categoryPackages(block) + everyApp(block)
}

/** I67: this phone's apps of the kinds [block] blocks. */
private fun World.categoryPackages(block: Block): Set<String> =
    if (block.targetCategories.isEmpty()) emptySet() else block.targetCategories.flatMapTo(mutableSetOf()) { categoryApps[it].orEmpty() }

/** I70: what a block on everything covers of this phone's apps: every one it can open, but those it leaves free. */
private fun World.everyApp(block: Block): Set<String> =
    if (!block.everything) emptySet() else categoryApps[Defaults.ALL_APPS].orEmpty() - block.exceptApps

/**
 * I6: whether HABIT block [by], unlocked, opens [target] for HABIT block [block], both blocking it:
 * only where both name it alike. An app both name, or of a kind both name; a site both name; or,
 * both on everything (I70), what both cover. A block on a kind of app (I67), or on everything,
 * opens nothing another names as an app or a site, nor the other way round: which apps are of a
 * kind changes with what is installed, and only the phone knows it, so no form or merge could
 * tell that one is a way past the other.
 */
internal fun World.opensFor(block: Block, by: Block, target: Target): Boolean {
    if (by.id == block.id) return true
    fun named(b: Block) = if (deviceKind == DeviceKind.PHONE) b.targetPackages else if (deviceKind == DeviceKind.LAPTOP) b.targetDesktopApps else b.targetApps
    val every = block.everything && by.everything
    val app = target.pkg != null && (target.pkg in named(block) && target.pkg in named(by) ||
        (block.targetCategories intersect by.targetCategories).any { target.pkg in categoryApps[it].orEmpty() } ||
        every && target.pkg in everyApp(block) && target.pkg in everyApp(by))
    val site = target.site != null && (block.namesSite(target.site) && by.namesSite(target.site) ||
        every && block.coversSite(target.site) && by.coversSite(target.site))
    return app || site
}

/**
 * Which habit day a habit item counts (I23). [YESTERDAY] is for habits ticked at the end of the
 * day: last night's tick pays for today's unlock.
 */
enum class LinkedDay { TODAY, YESTERDAY }

/** What a [Habit] measures: Loop's yes/no and numerical habits, plus timed ones (contract §1). */
enum class HabitKind {
    /** Done or not (Loop: yes/no). */
    CHECK,

    /** An amount with a unit, e.g. 20 push-ups (Loop: numerical). */
    COUNT,

    /** Minutes, counted by the focus timer (I37); Loop sees a numerical habit in minutes. */
    TIMER,
}

/** For an amount habit: at least its goal (do this much), or at most (keep under it). */
enum class TargetType { AT_LEAST, AT_MOST }

/** Contract defaults (§3). Settings can override per install; these are the fallback. */
object Defaults {
    const val CREDIT_TTL_MS = 2L * 60 * 60 * 1000        // I1
    const val LAPSE_NOTICE_MS = 10L * 60 * 1000          // I1: how long before an earned unlock is lost it's said
    const val DAILY_CAP_MS = 60L * 60 * 1000             // I9
    /** I9: the hour until which the day before's unlocks still count toward the daily limit. */
    const val EVENING_ENDS_HOUR = 4
    const val SKEW_TOLERANCE_MS = 5_000L                 // I3
    const val CLOCK_LEAD_MS = 60_000L                    // I27: how far ahead another device's clock may be
    const val UNLOCK_WARNING_MS = 30_000L                // G3
    const val DEFAULT_UNLOCK_MS = 5L * 60 * 1000
    const val PAUSE_MS = 15L * 60 * 1000                 // I25
    const val BLOCKED_AGAIN_MS = 30_000L                 // I51
    const val OPEN_GRACE_MS = 60_000L                    // I52
    const val EMERGENCY_UNLOCKS = 5                      // I40: in all, never given back
    const val ALL_ITEMS = -1L                            // trigger.requiredAmount sentinel (I11)
    const val OVERRIDE_PHRASE = "I choose to keep scrolling" // I34
    const val OVERRIDE_WAIT_MS = 45_000L                 // I34
    const val OVERRIDE_GRANT_MS = 10L * 60 * 1000        // I34
    const val OVERRIDES_PER_DAY = 2                      // I34, per block
    /** I34: a started override must be claimed within this long after its wait. */
    const val OVERRIDE_CLAIM_WINDOW_MS = 10L * 60 * 1000
    /** I37: the focus timer's "Break" button. */
    const val FOCUS_BREAK_MS = 5L * 60 * 1000
    /** §2.4: a device whose use reports are this far behind the newest is gone, and they're dropped. */
    const val GONE_DEVICE_MS = 30L * 24 * 60 * 60 * 1000
    /** §2.4, I39: a stamp further ahead of the merging device's clock than this is read as this far ahead. */
    const val FUTURE_STAMP_MS = 2L * 60 * 1000
    /** I55: a held unlock ends this long after its time, by which its own device has surely ended it. */
    const val HELD_GRACE_MS = 60_000L
    /** §2.3: how long a loosening waits, on the device it's made on and on any other that hears of it (I57). */
    const val LOOSEN_WAIT_MS = 60_000L
    /** I62: how long loosening a block waits: the first time, the second, the third, and from then on. */
    val LOOSEN_WAITS_MS = listOf(1L, 2L, 5L, 10L).map { it * 60_000 }
    /** I62: how long one loosening makes the next wait longer. */
    const val LOOSEN_LOG_MS = 7L * 24 * 60 * 60 * 1000
    /** I61: the hour of the next day a loosening put off takes effect. */
    const val LOOSEN_HOUR = 6
    /** I69: the furthest ahead a block can be held until. */
    const val HOLD_MAX_MS = 24L * 60 * 60 * 1000
    /** I66: how long after blocked hours begin their free minutes last. */
    const val WIND_DOWN_SPAN_MS = 60L * 60 * 1000
    /** I70: the kind [AppCategories] names every app this phone can open under, but those always free. */
    const val ALL_APPS = "*"
    /** I72: how long past a video's end finishing it lasts, for its last seconds and a late report. */
    const val FINISH_SLACK_MS = 10_000L
    /** I74: the most a block can save for one weekend. */
    const val BANK_MAX_MS = 60L * 60 * 1000
    /** I74: how long a saving or what was opened of it is kept, on every device. */
    const val BANK_KEEP_MS = 16L * 24 * 60 * 60 * 1000
    /** I76: the longest one focus event or night can be. */
    const val OUTSIDE_MAX_MS = 24L * 60 * 60 * 1000
    /** I76: the furthest ahead one can begin. */
    const val OUTSIDE_AHEAD_MS = 48L * 60 * 60 * 1000
    /** I76: how long one is kept after its end. */
    const val OUTSIDE_KEEP_MS = 24L * 60 * 60 * 1000
}

/** What is in front, for the rules that treat a block's targets apart (I64): an app, a site in a browser, or both. */
data class Target(val pkg: String? = null, val site: String? = null)

/** When a habit reminds: [days] packs Monday..Sunday into bits 0..6, as Loop does (127 = every day). */
@Serializable
data class Reminder(val hour: Int, val minute: Int, val days: Int = 127)

/**
 * One habit of the one habit list, shared through the habit server (contract §1, §2.5); any block
 * can ask for it through a habit item (I36). The fields are Loop's, plus [icon] and timers.
 * Amounts ([goal], entry values) are thousandths of [unit] (minutes for a timer).
 */
@Serializable
data class Habit(
    val id: String,
    val name: String,
    val kind: HabitKind = HabitKind.CHECK,
    /** Amount habits: the goal per [freqDen] days, in thousandths. Unused for a check. */
    val goal: Long = 0,
    val targetType: TargetType = TargetType.AT_LEAST,
    /** A check: [freqNum] times in [freqDen] days. An amount habit: [goal] per [freqDen] days. */
    val freqNum: Int = 1,
    val freqDen: Int = 1,
    /** What a count counts, e.g. "push-ups"; a timer's is always minutes. */
    val unit: String = "",
    /** Loop's palette index, 0..19. */
    val paletteColor: Int = 8,
    /** An icon name the apps know ("book", "run", ...); unknown names fall back to a default. */
    val icon: String = "",
    val question: String = "",
    val description: String = "",
    val archived: Boolean = false,
    val position: Int = 0,
    val reminder: Reminder? = null,
    /** Wall-clock ms of the last edit here or the server's mtime; the later one wins (I38). */
    val editedAtWall: Long = 0,
    /** The habit server's version this one is based on, 0 before it has one (I38). */
    val seq: Long = 0,
    /** Changed here since the server last took it (I38). */
    val dirty: Boolean = false,
) {
    val numerical: Boolean get() = kind != HabitKind.CHECK

    /** How often a check is due, as a fraction of days (1 = daily). */
    val frequency: Double get() = freqNum.toDouble() / freqDen.coerceAtLeast(1)

    /**
     * I36: how much of it opens a block once: a check, or the goal's share of one day; null for
     * an "at most" habit, which never opens anything.
     */
    val unlockUnit: Long?
        get() = when {
            !numerical -> 1
            targetType == TargetType.AT_MOST -> null
            else -> ((goal + freqDen - 1) / freqDen.coerceAtLeast(1)).coerceAtLeast(1)
        }
}

/**
 * A habit's value on one habit day (I35). [value] is Loop's: for a check [UNKNOWN] .. [SKIP], for
 * an amount habit the amount in thousandths. [seq], [dirty] and [baseValue] keep it in step with
 * the habit server (I38).
 */
/** A habit deleted here: the server version it was deleted from, and when (I38). */
@Serializable
data class HabitTombstone(val seq: Long, val atWall: Long)

@Serializable
data class HabitEntry(
    val value: Long,
    val notes: String = "",
    /** Wall-clock ms of the last write, here or on the server. */
    val mtime: Long = 0,
    val seq: Long = 0,
    val dirty: Boolean = false,
    /** While [dirty]: the value the server last had, which this device's change started from. */
    val baseValue: Long? = null,
    /** I75: what wrote it by itself on the habit server ("steps", "cards", ...); empty when written by hand. */
    val auto: String = "",
) {
    companion object {
        const val UNKNOWN = -1L
        const val NO = 0L
        const val YES_AUTO = 1L
        const val YES_MANUAL = 2L
        const val SKIP = 3L

        /** Keys of [World.habitEntries]: `habitId@epochDay`, the habit day (§1). */
        fun key(habitId: String, epochDay: Long): String = "$habitId@$epochDay"

        fun habitId(key: String): String = key.substringBeforeLast('@')

        fun day(key: String): Long? = key.substringAfterLast('@').toLongOrNull()
    }
}

/**
 * The focus timer for one [HabitKind.TIMER] habit, on this device only (I37). While [running],
 * the time since [startedAtMonotonic] counts for habit day [epochDay] and goes into its entry
 * when folded.
 */
@Serializable
data class FocusRun(
    val habitId: String,
    val epochDay: Long,
    val startedAtMonotonic: Long,
    val startedAtWall: Long,
    val running: Boolean = true,
    /** A break ends here (wall ms) and the run goes on by itself; null when it isn't on a break. */
    val resumeAtWall: Long? = null,
)

@Serializable
data class Trigger(
    val type: TriggerType,
    /**
     * For CHECKLIST: number of items to complete, or [Defaults.ALL_ITEMS] for "all". For TIMER
     * and COMBINED: milliseconds required. COMBINED's checklist half always requires *all*
     * items (see I15) — there is no separate partial-checklist threshold for it.
     */
    val requiredAmount: Long,
    val unit: TriggerUnit,
    /** Only meaningful when [type] is COMBINED (I15). */
    val combineMode: CombineMode = CombineMode.AND,
    /**
     * Packages whose foreground time counts toward the timer half of a TIMER or COMBINED
     * trigger. Empty (the default) means "count time in the blocked [Block.targetPackages]
     * instead" — the original behavior. Non-empty lets the habit be done in a *different* app
     * than the one being blocked (I16).
     */
    val habitPackages: Set<String> = emptySet(),
)

@Serializable
data class Reward(
    val unlockDurationMs: Long = Defaults.DEFAULT_UNLOCK_MS,
    val creditTtlMs: Long = Defaults.CREDIT_TTL_MS,
)

@Serializable
data class TimeWindow(val startMinuteOfDay: Int, val endMinuteOfDay: Int)

/** One more window of a [Schedule], with days of its own (I30). */
@Serializable
data class DayWindow(
    /** ISO-8601 day numbers, 1 = Monday .. 7 = Sunday. */
    val days: Set<Int>,
    val window: TimeWindow,
)

@Serializable
data class Schedule(
    /** ISO-8601 day numbers, 1 = Monday .. 7 = Sunday. */
    val activeDays: Set<Int>,
    val activeWindow: TimeWindow? = null,
    /** More windows, each with its own days; the schedule is active while any window is (I30). */
    val moreWindows: List<DayWindow> = emptyList(),
) {
    companion object {
        val ALWAYS = Schedule((1..7).toSet(), null)
    }
}

/**
 * I64: at most [ms] a day of this group of a block's targets, inside the block's own limit:
 * phone [apps], laptop [desktopApps] (apart, I29) and [sites], each one of the block's targets.
 */
@Serializable
data class TargetCap(
    val ms: Long,
    val apps: Set<String> = emptySet(),
    val desktopApps: Set<String> = emptySet(),
    val sites: Set<String> = emptySet(),
) {
    /** Its targets as [HabitProgress.targetMs] names them. */
    val keys: Set<String>
        get() = apps.mapTo(linkedSetOf()) { "app:$it" } + desktopApps.map { "desk:$it" } + sites.map { "site:$it" }

    /** The [keys] that [target] is, on a [kind] device (any when unknown, as [World.appTargets]). */
    fun keysOf(target: Target, kind: DeviceKind?): Set<String> {
        val out = linkedSetOf<String>()
        target.pkg?.let { pkg ->
            if (kind != DeviceKind.LAPTOP && pkg in apps) out += "app:$pkg"
            if (kind != DeviceKind.PHONE && pkg in desktopApps) out += "desk:$pkg"
        }
        target.site?.let { host -> sites.filter { Sites.matches(host, it) }.forEach { out += "site:$it" } }
        return out
    }

    fun covers(target: Target, kind: DeviceKind?): Boolean = keysOf(target, kind).isNotEmpty()
}

/** I65: a daily limit going down by [stepMs] every seven days from local epoch day [fromDay], to [toMs]. */
@Serializable
data class StepDown(val toMs: Long, val stepMs: Long, val fromDay: Long)

@Serializable
data class Block(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val targetPackages: Set<String> = emptySet(),
    /** I67: kinds of phone app it blocks, as the phone names them ("game", "social", ...), new ones included. */
    val targetCategories: Set<String> = emptySet(),
    /** Normalized domains (see [Sites.normalize]); each also covers its subdomains (I18). */
    val targetSites: Set<String> = emptySet(),
    /** Hosts under [targetSites] this block leaves alone, e.g. `music.youtube.com` (I31). */
    val exceptSites: Set<String> = emptySet(),
    /**
     * Laptop apps, by the `.desktop` id KWin reports (e.g. `steam`). Targets like
     * [targetPackages] (I29); the phone never sees them in the foreground.
     */
    val targetDesktopApps: Set<String> = emptySet(),
    val trigger: Trigger,
    val reward: Reward = Reward(),
    val schedule: Schedule = Schedule.ALWAYS,
    val enforcementTier: EnforcementTier = EnforcementTier.SOFT,
    val state: BlockState = BlockState.ARMED,
    val mode: BlockMode = BlockMode.HABIT,
    /**
     * [BlockMode.ALLOWANCE]: free foreground time per local day before the block engages (I19);
     * 0 means no daily limit, only the "in a row" rule ([sessionMs]).
     */
    val dailyAllowanceMs: Long = 0,
    /** [BlockMode.ALLOWANCE]: at most this much use in a row, then a forced break; 0 = no such rule (I32). */
    val sessionMs: Long = 0,
    /** [BlockMode.ALLOWANCE]: the forced break after [sessionMs] in a row; resting this long also starts a fresh row (I32). */
    val sessionBreakMs: Long = 0,
    /** [BlockMode.ALLOWANCE]: each device gets the whole limit to itself instead of sharing one (I33). */
    val perDevice: Boolean = false,
    /** [BlockMode.LOCKDOWN]: length of one lockdown, reused when it is started again (I21). */
    val lockdownMs: Long = 0,
    /**
     * [BlockMode.HABIT]: an unlock is so much *use* rather than so much time: it runs only while a
     * target is in front and lasts until it is used up or the day ends (I41).
     */
    val selfPaced: Boolean = false,
    /** I42: the phone, the laptop, or both; elsewhere the block blocks nothing and counts no time. */
    val devices: Devices = Devices.BOTH,
    /**
     * I44: hours this block blocks outright, on top of its other rules and whatever their state;
     * null = none. A SCHEDULE block has none: its [schedule] is its hours.
     */
    val blockedHours: Schedule? = null,
    /**
     * I44: a HABIT block with a daily limit. False: the free minutes come first, and once they're
     * used up the habit opens it again. True: blocked until the habit is done, and the limit holds on top.
     */
    val habitFirst: Boolean = false,
    /** Wall-clock ms of the last edit; the later edit wins when two devices change a block at once (§2.4). */
    val editedAtWall: Long = 0,
    /**
     * Wall-clock ms of the last change to this block's checklist: an item added, removed or set
     * up differently, never a tick. Items have no time of their own, and a removed one leaves
     * nothing behind, so the merge goes by this to tell a change made while a lock it hadn't
     * heard of held (§2.4, I39).
     */
    val checklistEditedAtWall: Long = 0,
    /** I39: nothing that loosens this block goes through before [BlockLock.untilWall]; never set back to null. */
    val lock: BlockLock? = null,
    /** I52: at most this many opens a day, one of the limit's rules; 0 = no such rule. */
    val opensPerDay: Int = 0,
    /** I53: on a block with a limit, seconds of block screen before each open; 0 = none. */
    val openWaitS: Int = 0,
    /** I58: while it's off, when it comes back on by itself (wall ms); 0 = only by hand. */
    val offUntilWall: Long = 0,
    /** I58: when it was turned off (wall ms); 0 while it's on, or turned off before this was kept. */
    val offAtWall: Long = 0,
    /** I63: since when (wall ms) it only watches: it counts, blocks nothing and logs what it would have; 0 = it blocks. */
    val watchSinceWall: Long = 0,
    /** I60: hours it locks itself for (I39), each time they come round; null = none. */
    val lockHours: Schedule? = null,
    /** I64: groups of its targets with minutes of their own, inside the block's limit. */
    val caps: List<TargetCap> = emptyList(),
    /** I65: minutes of the daily limit on a weekday (ISO, 1 = Monday), where not [dailyAllowanceMs]. */
    val limitByDay: Map<Int, Long> = emptyMap(),
    /** I65: the daily limit going down week by week; null = it stays. */
    val stepDown: StepDown? = null,
    /** I65: half of what a day leaves of the limit is added to the next; never with [perDevice]. */
    val carryHalf: Boolean = false,
    /** I66: minutes still free in the first hour of its blocked hours; 0 = none. */
    val windDownMs: Long = 0,
    /** I70: every app the phone can open and every site, but [exceptApps] and [exceptSites]; on the laptop, sites only. */
    val everything: Boolean = false,
    /** I70: the phone apps a block on [everything] leaves free; its own [targetPackages] stay blocked. */
    val exceptApps: Set<String> = emptySet(),
    /** I71: video channels, as xrntube keys them, whose watching doesn't count toward this block. */
    val freeChannels: Set<String> = emptySet(),
    /** I72: once a day, a video playing as the limit runs out may finish if it has this long left; 0 = never. */
    val finishVideoMs: Long = 0,
    /** I74: an earned unlock can be saved for the weekend. */
    val bank: Boolean = false,
    /** I76: blocks during focus events, as during its blocked hours. */
    val followFocus: Boolean = false,
    /** I76: blocks from bedtime to the wake alarm, as during its blocked hours. */
    val followBed: Boolean = false,
) {
    /** Whether its rules hold at all: on, and not only watching (I58, I63). */
    val inForce: Boolean get() = enabled && watchSinceWall == 0L

    /**
     * I65: the daily limit of local day [epochDay], before anything carried over: the weekday's
     * minutes or the everyday ones, less a step for each whole week since it began going down.
     * 0 = no daily limit. `blocks.js` and xrnhub's `daybook.py` work it out again; the three run
     * the same cases (`docs/limit-cases.json`).
     */
    fun limitOn(epochDay: Long): Long {
        if (dailyAllowanceMs <= 0) return 0
        val base = limitByDay[LocalDate.ofEpochDay(epochDay).dayOfWeek.value]?.takeIf { it > 0 } ?: dailyAllowanceMs
        val step = stepDown?.takeIf { it.stepMs > 0 } ?: return base
        val weeks = ((epochDay - step.fromDay) / 7).coerceAtLeast(0)
        // So many weeks that the product would overflow are more than enough to have arrived.
        val down = if (weeks > base / step.stepMs) base else weeks * step.stepMs
        // Never to nothing: a limit of 0 is no limit at all.
        return (base - down).coerceAtLeast(minOf(base, step.toMs.coerceAtLeast(60_000)))
    }

    /** I65: whether what a day leaves is carried into the next: each device having its own limit leaves nothing to share. */
    val carriesOver: Boolean get() = carryHalf && !perDevice && hasLimit && dailyAllowanceMs > 0

    /** Whether its use is counted: a limit's minutes (I19, I64), or the free ones of its hours (I66). */
    val countsUse: Boolean get() = hasLimit || windDownMs > 0

    /** Everything this block blocks that can be "the foreground app": phone packages and laptop apps. */
    val targetApps: Set<String> get() = targetPackages + targetDesktopApps

    /** One of its target sites covers [host] and none of [exceptSites] does (I18, I31). */
    fun namesSite(host: String): Boolean =
        targetSites.any { Sites.matches(host, it) } && exceptSites.none { Sites.matches(host, it) }

    /** It blocks [host]: a site it names, or on [everything] any but its exceptions and the engine's own pages (I70). */
    fun coversSite(host: String): Boolean =
        namesSite(host) || (everything && !Sites.alwaysFree(host) && exceptSites.none { Sites.matches(host, it) })

    /** Whether it blocks any site (I70). */
    val hasSites: Boolean get() = everything || targetSites.isNotEmpty()

    /** Whether the "in a row" rule applies (I32, I44). */
    val hasRowRule: Boolean
        get() = (mode == BlockMode.ALLOWANCE || mode == BlockMode.HABIT) && sessionMs > 0 && sessionBreakMs > 0

    /** Whether it has a limit: an ALLOWANCE block always, a HABIT block if it was given one (I44). */
    val hasLimit: Boolean
        get() = mode == BlockMode.ALLOWANCE ||
            (mode == BlockMode.HABIT && (dailyAllowanceMs > 0 || hasRowRule || opensPerDay > 0 || caps.isNotEmpty()))

    /** [hasLimit] without its caps (I64): the limits an xrnrule before 0.12 knows ([SharedState]'s copy on the server). */
    val hasOwnLimit: Boolean
        get() = mode == BlockMode.ALLOWANCE ||
            (mode == BlockMode.HABIT && (dailyAllowanceMs > 0 || hasRowRule || opensPerDay > 0))

    /** I44: a HABIT block that only asks for its habit once the day's free minutes or opens are gone. */
    val limitComesFirst: Boolean
        get() = mode == BlockMode.HABIT && (dailyAllowanceMs > 0 || opensPerDay > 0 || caps.isNotEmpty()) && !habitFirst

    /** I52, I53: whether opening a target means anything to this block. */
    val hasOpenRule: Boolean get() = hasLimit && (opensPerDay > 0 || openWaitS > 0)
}

/**
 * I39: a block's settings can't be loosened before [untilWall], by any wait or password; only an
 * emergency unlock (I40) ends it early. [setAtWall] settles two devices' locks (§2.4).
 */
@Serializable
data class BlockLock(val untilWall: Long, val setAtWall: Long)

/**
 * A short break from every SOFT block that isn't a lockdown (I25). Counted down on the monotonic
 * clock, like [Lockdown].
 */
@Serializable
data class Pause(
    val startedAtMonotonic: Long,
    val startedAtWall: Long,
    val durationMs: Long,
)

/** A running [BlockMode.LOCKDOWN], or any block held until a time (I69). Counted down on the monotonic clock, like [UnlockSession] (I21). */
@Serializable
data class Lockdown(
    val blockId: String,
    val startedAtMonotonic: Long,
    val startedAtWall: Long,
    val durationMs: Long,
)

@Serializable
data class ChecklistItem(
    val id: String,
    val blockId: String,
    val text: String,
    val order: Int,
    val done: Boolean = false,
    val doneAtMonotonic: Long? = null,
    /**
     * A *linked item* from before the habit list moved into xrnrule: Loop's habit `uuid`, which
     * is now that habit's [Habit.id]. The sweep turns it into a habit item (I23).
     */
    val externalHabitId: String? = null,
    /** Habit items: whether today's or yesterday's habit day counts (I23). */
    val linkedDay: LinkedDay = LinkedDay.TODAY,
    /**
     * Habit items on a check that isn't daily ("3 times a week"): count the days Loop fills in
     * because the goal is met, not only the ticked ones (I23).
     */
    val countsGoal: Boolean = false,
    /** Habit items: the habit day of the last unlock this item paid for; kept across resets (I24). */
    val spentEpochDay: Long? = null,
    /**
     * Set on a *habit item*: the [Habit] it asks for. Done while that habit has an unlock's worth
     * on the item's day that this block hasn't spent yet; never ticked by hand (I23, I36).
     */
    val habitId: String? = null,
    /** Habit items: how much of the habit this block spent on [spentEpochDay] (I24). */
    val spentAmount: Long = 0,
    /**
     * A *tag item* (I43): the NFC tag ([Tags.id]) the phone must read to tick it. Tapping it
     * never ticks it; a read of the tag does, in every block waiting for it.
     */
    val tag: String? = null,
    /** I73: habit items on an "at least" amount: how much of it one unlock needs and spends, in thousandths; 0 = the habit's. */
    val unitAmount: Long = 0,
) {
    /** Ticked from outside the block rather than by hand: a habit item (I23), or a linked one still to convert. */
    val derived: Boolean get() = externalHabitId != null || habitId != null

    /** Habit items: how much of the habit this block has already spent on habit day [epochDay] (I24). */
    fun spentOn(epochDay: Long): Long = if (spentEpochDay == epochDay) spentAmount else 0
}

@Serializable
data class HabitProgress(
    val blockId: String,
    val accumulatedMs: Long = 0,
    /** Wall-clock ms of local start-of-day this progress window belongs to (I13). */
    val windowStart: Long,
    /** Monotonic ms marker of the last timer accrual (I4). */
    val lastUpdated: Long,
    val timerRunning: Boolean = false,
    /** I44: a HABIT block's use of its limit; its [accumulatedMs] is the habit's timer. */
    val limitUsedMs: Long = 0,
    /** I52: opens on this device in this window. */
    val opens: Int = 0,
    /** I64: this window's use of each target in one of the block's caps, by [TargetCap.keys]. */
    val targetMs: Map<String, Long> = emptyMap(),
    /** I66: the blocked hours [windMs] of free minutes were used in, by when they began. Not the day's: kept across it. */
    val windStartWall: Long = 0,
    val windMs: Long = 0,
    /** I72: when a video was last let finish past the limit here; once a day. */
    val finishedAtWall: Long = 0,
) {
    /** I19, I44: this window's use of [block]'s limit. */
    fun limitUsed(block: Block): Long = if (block.mode == BlockMode.HABIT) limitUsedMs else accumulatedMs

    fun withLimitUsed(block: Block, ms: Long): HabitProgress =
        if (block.mode == BlockMode.HABIT) copy(limitUsedMs = ms) else copy(accumulatedMs = ms)

    /** This progress once its block goes from [old] to [new]: only a HABIT block has a timer (I44). */
    fun forMode(old: BlockMode, new: BlockMode): HabitProgress = when {
        old == new -> this
        new == BlockMode.HABIT -> copy(accumulatedMs = 0, limitUsedMs = accumulatedMs)
        old == BlockMode.HABIT -> copy(accumulatedMs = limitUsedMs, limitUsedMs = 0, timerRunning = false)
        else -> this
    }
}

/**
 * TTL is enforced on the wall clock ([expiresAtWall]) so it survives reboot; the monotonic
 * stamp is a live cross-check against the user winding the clock backward (I1/I3).
 */
@Serializable
data class EarnedCredit(
    val blockId: String,
    val earnedAtMonotonic: Long,
    val earnedAtWall: Long,
    val expiresAtWall: Long,
    val amountMs: Long,
)

@Serializable
data class UnlockSession(
    val blockId: String,
    val startedAtMonotonic: Long,
    val startedAtWall: Long,
    val durationMs: Long,
    /** I41: [durationMs] is use, counted in [usedMs], not time since [startedAtMonotonic]. */
    val selfPaced: Boolean = false,
    /** I41: each device's use of this session (device id → ms); the devices' use adds up. */
    val usedMs: Map<String, Long> = emptyMap(),
    /** I41: this device's monotonic mark for counting use; null = not marking yet. Never shared. */
    val markMonotonic: Long? = null,
    /**
     * I55: the habit units this unlock spent, by habit item id: what the phone checks against its
     * own entries before an unlock redeemed elsewhere opens a locked block there.
     */
    val paid: Map<String, PaidUnit> = emptyMap(),
) {
    /** Names this session on every device, for the [World.unlockLog] (I28). */
    val key: String get() = "$blockId@$startedAtWall"

    /** I41: use so far on every device. */
    val totalUsedMs: Long get() = usedMs.values.sum()

    /** What is left: its time (I2), or for a self-paced one its use (I41). */
    fun leftMs(clock: Clock): Long =
        if (selfPaced) (durationMs - totalUsedMs).coerceAtLeast(0)
        else (durationMs - (clock.nowMonotonicMs() - startedAtMonotonic)).coerceAtLeast(0)
}

/**
 * I24, I55: one unlock's spending of a habit item: on habit day [epochDay], the item's spent amount
 * came to [upTo] with it.
 */
@Serializable
data class PaidUnit(val epochDay: Long, val upTo: Long)

/**
 * I55: an unlock from another device that this phone can't back with its own evidence yet: kept and
 * shared on as it came, opening nothing here. [fresh]: the habit items whose spending it claimed
 * ([UnlockSession.paid]) was more than this phone had seen spent when it first heard of it.
 */
@Serializable
data class HeldSession(val session: UnlockSession, val fresh: Set<String> = emptySet())

/**
 * One device's run of use "in a row" of an ALLOWANCE block with a row rule (I32): [ms] of use,
 * the last of it at [lastActiveWall]; resting [Block.sessionBreakMs] starts a fresh run. A run
 * that reached [Block.sessionMs] set [breakUntilWall].
 */
@Serializable
data class RunUse(val ms: Long = 0, val lastActiveWall: Long = 0, val breakUntilWall: Long = 0)

/**
 * One device's ALLOWANCE use of a block on the local day starting at [dayStartWall] (I19, §2.4),
 * with its current run (I32). [atWall]: when that device last counted any of it.
 */
@Serializable
data class AllowanceUse(
    val dayStartWall: Long,
    val ms: Long,
    val run: RunUse? = null,
    val atWall: Long = 0,
    val opens: Int = 0,
    /** I64: use of each target in one of the block's caps, as [HabitProgress.targetMs]. */
    val targets: Map<String, Long> = emptyMap(),
    /** I66, as in [HabitProgress]. */
    val windStartWall: Long = 0,
    val windMs: Long = 0,
    /** I72, as in [HabitProgress]. */
    val finishedAtWall: Long = 0,
)

/**
 * I72: the video playing in the page in front here, and when it ends at the speed it plays
 * ([endsAtMonotonic]). [key] tells one video from another ("youtube.com/watch?v=…").
 */
@Serializable
data class VideoNow(val key: String, val endsAtMonotonic: Long)

/** I72: a block whose limit ran out during video [videoKey], which may finish until [untilMonotonic]. */
@Serializable
data class Finishing(val videoKey: String, val untilMonotonic: Long)

/**
 * I76: hours a block following them blocks, as its blocked hours: a focus event ([FOCUS]) or a
 * night, bedtime to the wake alarm ([BED]). Kept by "kind:id" in [World.outside].
 */
@Serializable
data class OutsideHours(val kind: String, val startWall: Long, val endWall: Long) {
    fun on(nowWall: Long): Boolean = nowWall in startWall until endWall

    /** Both together: the earlier start and the later end. */
    fun widest(other: OutsideHours): OutsideHours =
        copy(startWall = minOf(startWall, other.startWall), endWall = maxOf(endWall, other.endWall))

    companion object {
        const val FOCUS = "focus"
        const val BED = "bed"
    }
}

/** I65: [ms] left over from the day before, added to a block's limit on local day [day]. */
@Serializable
data class CarryOver(val day: Long, val ms: Long)

/**
 * I61: a loosening made here, waiting for [dueWall]: the block and its checklist as they were
 * ([before], null for a new block) and as they will be ([after], null: deleted).
 */
@Serializable
data class PendingEdit(
    val before: Block? = null,
    val after: Block? = null,
    val itemsBefore: List<ChecklistItem> = emptyList(),
    val itemsAfter: List<ChecklistItem> = emptyList(),
    val madeAtWall: Long,
    val dueWall: Long,
)

/** I61: a loosening of the settings waiting for [dueWall]. */
@Serializable
data class PendingSettings(val before: Settings, val after: Settings, val dueWall: Long)

/** Minutes bought past a block (I34). Counted down on the monotonic clock, like [Lockdown]. */
@Serializable
data class OverrideGrant(
    val blockId: String,
    val startedAtMonotonic: Long,
    val startedAtWall: Long,
    val durationMs: Long,
    /** The device that bought it; a [Block.perDevice] block opens there only (I33). */
    val deviceId: String = "",
) {
    /** Names this grant on every device, for the [World.overrideLog] (I34). */
    val key: String get() = "$blockId@$startedAtWall"

    fun leftMs(clock: Clock): Long = (durationMs - (clock.nowMonotonicMs() - startedAtMonotonic)).coerceAtLeast(0)

    companion object {
        /** Where [World.deviceOverrides] keeps what [deviceId] bought past [blockId]. */
        fun ownKey(blockId: String, deviceId: String): String = "$blockId@$deviceId"
    }
}

/** An override waiting out its delay on this device (I34); never shared. */
@Serializable
data class PendingOverride(val blockIds: Set<String>, val sinceMonotonic: Long, val sinceWall: Long)

@Serializable
data class Settings(
    val dailyCapMs: Long = Defaults.DAILY_CAP_MS,
    val skewToleranceMs: Long = Defaults.SKEW_TOLERANCE_MS,
    val unlockWarningMs: Long = Defaults.UNLOCK_WARNING_MS,
    /** I34: what has to be typed to buy minutes past a block. */
    val overridePhrase: String = Defaults.OVERRIDE_PHRASE,
    val overrideWaitMs: Long = Defaults.OVERRIDE_WAIT_MS,
    val overrideGrantMs: Long = Defaults.OVERRIDE_GRANT_MS,
    /** I34: per block per day, across devices; 0 turns overrides off. */
    val overridesPerDay: Int = Defaults.OVERRIDES_PER_DAY,
    /** The browser extension's corner clock on limited sites. */
    val showClock: Boolean = true,
    /** I49: browsers without the extension are blocked while any block has websites. */
    val blockOtherBrowsers: Boolean = true,
    /** I61: what makes a block easier takes effect the next morning, not after a wait. */
    val loosenNextDay: Boolean = false,
)

/**
 * I52, I53: a block's targets being open on this device. [lastInFrontWall]: when one last was, which
 * tells a quick switch from a new open. [waitUntilMonotonic]: set while the wait before it opens runs.
 */
@Serializable
data class OpenRun(val lastInFrontWall: Long, val waitUntilMonotonic: Long? = null)

/** I51: which app or site the shield last met here, and when. */
@Serializable
data class LastBlocked(val target: String, val atWall: Long)

/**
 * I54: the time zone a device set itself (the phone, from the network or its location), as an
 * IANA id, and when it took it. Shared, so the laptop, which has no zone set automatically,
 * goes by the phone's.
 */
@Serializable
data class DeviceZone(val zone: String, val atWall: Long)

/**
 * The whole persisted world. `:app` loads it on boot and saves it back after every [Outcome]
 * (save must complete before the shield is touched — I7).
 */
@Serializable
data class World(
    val blocks: List<Block> = emptyList(),
    val progress: Map<String, HabitProgress> = emptyMap(),
    val credits: Map<String, EarnedCredit> = emptyMap(),
    val sessions: Map<String, UnlockSession> = emptyMap(),
    val checklist: Map<String, List<ChecklistItem>> = emptyMap(),
    /** Unlock time used today before [unlockLog] existed; only old data has it (I9, I28). */
    val dailyUnlockUsedMs: Long = 0,
    /** Epoch-day number [dailyUnlockUsedMs] and [unlockLog] apply to. */
    val dailyUsageEpochDay: Long = 0,
    /** Consumed unlock time per ended session today, keyed by [UnlockSession.key] (I28). */
    val unlockLog: Map<String, Long> = emptyMap(),
    /** I9: yesterday's [unlockLog], for the small hours, when an evening's unlocks still count. */
    val eveningLog: Map<String, Long> = emptyMap(),
    val foregroundPkg: String? = null,
    /** Host shown in [foregroundPkg] when that is a browser and its address bar could be read (I18). */
    val foregroundSite: String? = null,
    /** I47: pages playing sound here without being in front. Never shared. */
    val backgroundSites: Set<String> = emptySet(),
    val lockdowns: Map<String, Lockdown> = emptyMap(),
    /** The running break, if any (I25). */
    val pause: Pause? = null,
    /** Local epoch day the last break was taken; one a day (I25). */
    val lastPauseEpochDay: Long? = null,
    /** The settings as they hold here; a loosening from elsewhere may still be waiting in [seenSettings] (I57). */
    val settings: Settings = Settings(),
    /**
     * I57: while a loosening from another device waits here: the shared settings as this device saw
     * them change, oldest first, the last being what it shares ([sharedSettings]). Empty otherwise. Never shared.
     */
    val seenSettings: List<SeenSettings> = emptyList(),
    /** This install's id in the shared state (§2.4); empty until the app assigns one. */
    val deviceId: String = "",
    /** I42: whether this install is the phone or the laptop; null (old data) means every block holds here. Never shared. */
    val deviceKind: DeviceKind? = null,
    /**
     * I49, on the laptop: the browsers the extension has spoken from, so one that goes silent is
     * known to have had it. Also in browsers.txt beside the world: deleting one of the two
     * forgets nothing. Never shared.
     */
    val extensionBrowsers: Set<String> = emptySet(),
    /** Other devices' ALLOWANCE use, block id -> device id -> use (I19, §2.4). */
    val otherAllowance: Map<String, Map<String, AllowanceUse>> = emptyMap(),
    /** I54: the time zone this device set itself, shared under [deviceId]; only the phone has one. */
    val ownZone: DeviceZone? = null,
    /** I54: the zones other devices set themselves, by device id (§2.4). */
    val otherZones: Map<String, DeviceZone> = emptyMap(),
    /** This device's run of use in a row, by block (I32). */
    val runs: Map<String, RunUse> = emptyMap(),
    /** Minutes bought past blocks, by block (I34). */
    val overrides: Map<String, OverrideGrant> = emptyMap(),
    /** I33: minutes bought past [Block.perDevice] blocks, each device's its own, by [OverrideGrant.ownKey]. */
    val deviceOverrides: Map<String, OverrideGrant> = emptyMap(),
    /** Overrides bought on [overrideEpochDay], keyed by [OverrideGrant.key] (I34). */
    val overrideLog: Map<String, Long> = emptyMap(),
    val overrideEpochDay: Long = 0,
    /** I40: every emergency unlock ever, "blockId@wall" -> wall; shared, only ever added to. */
    val emergencyLog: Map<String, Long> = emptyMap(),
    /** I51: the last target the shield met here, so a flicker is logged once. Device-local. */
    val lastBlocked: LastBlocked? = null,
    /**
     * I51: by block, the unspent habit entries its last logged habit came from, so earning again
     * from the same ones (a credit run out, midnight, a cancel) isn't logged again. Device-local.
     */
    val habitsReported: Map<String, String> = emptyMap(),
    /** I52, I53: what's open here, by block. Device-local. */
    val openRuns: Map<String, OpenRun> = emptyMap(),
    /** An override waiting out its delay here (I34). */
    val pendingOverride: PendingOverride? = null,
    /**
     * The last plan handed to the shield. A new plan is emitted when the projection differs
     * from this, not from the previous world's projection: schedules and lockdowns change the
     * projection by time alone, so "before" and "after" evaluated now would always agree.
     */
    val appliedShield: ShieldPlan = ShieldPlan(emptySet()),
    /** The habit list (§2.5), archived ones included; [Habit.position] orders it. */
    val habits: List<Habit> = emptyList(),
    /** Every habit's entries by [HabitEntry.key], the whole history (I35). */
    val habitEntries: Map<String, HabitEntry> = emptyMap(),
    /** Habits deleted here and not yet deleted on the habit server, by id (I38). */
    val habitTombstones: Map<String, HabitTombstone> = emptyMap(),
    /** The habit server's seq up to which this device has read (§2.5). */
    val habitSyncSeq: Long = 0,
    /** The habit server's epoch that [habitSyncSeq] belongs to; another one means it went back (§2.5). */
    val habitServerEpoch: Long? = null,
    /** The hour a habit day starts, 0..23 (§1; from the habit server). */
    val habitDayStartHour: Int = 0,
    /** The focus timer, if one is running or paused here (I37). */
    val focus: FocusRun? = null,
    /** I55: credits from elsewhere this phone can't back yet, by block: shared on as they came, opening nothing here. */
    val heldCredits: Map<String, EarnedCredit> = emptyMap(),
    /** I55: unlocks from elsewhere this phone can't back yet, by block: shared on as they came, opening nothing here. */
    val heldSessions: Map<String, HeldSession> = emptyMap(),
    /** I62: when blocks were made easier lately, "blockId@wall" -> wall; the next time waits longer. */
    val loosenLog: Map<String, Long> = emptyMap(),
    /** I65: what's left over from yesterday, by block. */
    val carry: Map<String, CarryOver> = emptyMap(),
    /** I61: loosenings made here that wait for the morning, by block. Never shared. */
    val pendingEdits: Map<String, PendingEdit> = emptyMap(),
    val pendingSettings: PendingSettings? = null,
    /** I67: this phone's apps by kind. Never shared. */
    val categoryApps: Map<String, Set<String>> = emptyMap(),
    /** I68: the app ringing or in a call here; the shield stands aside for it. Never shared. */
    val callPkg: String? = null,
    /** I63: when a block that only watches last would have blocked what's in front here. Never shared. */
    val wouldRuns: Map<String, Long> = emptyMap(),
    /** I71: the channels the page in front belongs to, as xrntube keys them. Never shared. */
    val foregroundChannels: Set<String> = emptySet(),
    /** I72: the video playing in the page in front. Never shared. */
    val video: VideoNow? = null,
    /** I72: videos let finish past a limit, by block. Never shared: the day's one time is, in the use reports. */
    val finishing: Map<String, Finishing> = emptyMap(),
    /** I74: minutes saved for a weekend, "blockId@wall" -> ms. */
    val bank: Map<String, Long> = emptyMap(),
    /** I74: what weekend unlocks took of them, by [UnlockSession.key] -> ms. */
    val bankUsed: Map<String, Long> = emptyMap(),
    /** I76: focus events and nights, by "kind:id". */
    val outside: Map<String, OutsideHours> = emptyMap(),
) {
    fun block(id: String): Block? = blocks.firstOrNull { it.id == id }
    fun habit(id: String): Habit? = habits.firstOrNull { it.id == id }

    /** The entry of [habitId] on habit day [epochDay], if any (I35). */
    fun entry(habitId: String, epochDay: Long): HabitEntry? = habitEntries[HabitEntry.key(habitId, epochDay)]

    /** The habit day it is now (§1): today, or yesterday while the clock reads earlier than [habitDayStartHour]. */
    fun habitDay(clock: Clock): Long = clock.habitEpochDay(habitDayStartHour)

    /** Blocks with a habit item asking for [habitId]. */
    fun blocksUsing(habitId: String): List<Block> =
        blocks.filter { b -> items(b.id).any { it.habitId == habitId } }
    fun items(blockId: String): List<ChecklistItem> = checklist[blockId].orEmpty()

    /**
     * Starts (or restarts, once ended) a [BlockMode.LOCKDOWN] block's lockdown (I21). With
     * [untilWall], any block in force is held until then (I69): only ever for longer than it is, and
     * [Defaults.HOLD_MAX_MS] at most, so a caller's mistake can't shut something for a year.
     */
    fun withLockdownStarted(blockId: String, clock: Clock, untilWall: Long? = null): World {
        val block = block(blockId) ?: return this
        if (untilWall != null) {
            val length = untilWall - clock.nowWallMs()
            val left = lockdowns[blockId]?.let { it.durationMs - (clock.nowMonotonicMs() - it.startedAtMonotonic) } ?: 0
            if (!block.inForce || length <= left || length !in 1..Defaults.HOLD_MAX_MS) return this
            return copy(lockdowns = lockdowns + (blockId to Lockdown(blockId, clock.nowMonotonicMs(), clock.nowWallMs(), length)))
        }
        if (block.mode != BlockMode.LOCKDOWN || block.lockdownMs <= 0) return this
        val running = lockdowns[blockId]?.let { clock.nowMonotonicMs() - it.startedAtMonotonic < it.durationMs } == true
        if (running) return this
        val lockdown = Lockdown(blockId, clock.nowMonotonicMs(), clock.nowWallMs(), block.lockdownMs)
        return copy(lockdowns = lockdowns + (blockId to lockdown))
    }
}
