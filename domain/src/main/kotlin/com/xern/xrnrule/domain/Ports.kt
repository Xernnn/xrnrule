package com.xern.xrnrule.domain

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Ports the domain defines and `:app` implements. See `docs/domain-contract.md` §4.
 * The engine itself never calls [ShieldPort]; it returns an [Outcome] and the app layer
 * persists first, then applies the shield ([applyOutcome]).
 */

interface Clock {
    /** `SystemClock.elapsedRealtime()` on Android. Not affected by the user setting the clock. */
    fun nowMonotonicMs(): Long

    /** `System.currentTimeMillis()` on Android. User-settable. */
    fun nowWallMs(): Long

    fun zone(): ZoneId
}

/** A clock stopped at [wall], to ask the engine about another moment. */
internal class FixedClock(private val wall: Long, private val zone: ZoneId) : Clock {
    override fun nowMonotonicMs() = 0L
    override fun nowWallMs() = wall
    override fun zone() = zone
}

/**
 * [clock] read once, for all of one event ([BlockEngine.reduce]) or one plan. Every rule of every
 * block asks for the time, the date and the day's start, and each answer worked the date out again.
 * Never kept past the one question: the next reads the clock again.
 */
internal class ClockReading(clock: Clock) : Clock {
    private val mono = clock.nowMonotonicMs()
    private val wall = clock.nowWallMs()
    private val zone = clock.zone()

    val local: ZonedDateTime = Instant.ofEpochMilli(wall).atZone(zone)
    val date: LocalDate = local.toLocalDate()
    val dayStartMs: Long = date.atStartOfDay(zone).toInstant().toEpochMilli()

    override fun nowMonotonicMs() = mono
    override fun nowWallMs() = wall
    override fun zone() = zone

    companion object {
        fun of(clock: Clock): ClockReading = clock as? ClockReading ?: ClockReading(clock)
    }
}

fun Clock.localDateTime(): ZonedDateTime = if (this is ClockReading) local else Instant.ofEpochMilli(nowWallMs()).atZone(zone())

fun Clock.localDate(): LocalDate = if (this is ClockReading) date else localDateTime().toLocalDate()

fun Clock.epochDay(): Long = localDate().toEpochDay()

/**
 * The habit day (contract §1): today's local date, or yesterday's while the clock reads earlier
 * than [startHour], as xrnloop counts it on the phone and on its server. Not the date of [startHour]
 * hours of real time ago: across a change to or from daylight saving that put a tick between 03:00
 * and 04:00 on the day before, or turned the day at the second 02:00.
 */
fun Clock.habitEpochDay(startHour: Int): Long = habitEpochDayAt(nowWallMs(), startHour)

/** The habit day (§1) wall time [wall] falls on, in this clock's zone. */
fun Clock.habitEpochDayAt(wall: Long, startHour: Int): Long {
    val at = Instant.ofEpochMilli(wall).atZone(zone())
    val date = at.toLocalDate()
    return (if (at.hour < startHour.coerceIn(0, 23)) date.minusDays(1) else date).toEpochDay()
}

fun Clock.startOfLocalDayMs(): Long =
    if (this is ClockReading) dayStartMs else localDate().atStartOfDay(zone()).toInstant().toEpochMilli()

interface PersistPort {
    fun loadWorld(): World

    /** Must be atomic and must return before the caller touches the shield (I7). */
    fun save(world: World)
}

interface ShieldPort {
    fun apply(plan: ShieldPlan)
}

interface Telemetry {
    fun onBlockedImpression(pkg: String, atWallMs: Long)
    fun onSiteBlocked(host: String, atWallMs: Long)
    fun onHabitCompleted(blockId: String, atWallMs: Long)
    /** [startedAtWall] names the session (I28): devices sharing it each log it, under one name. */
    fun onUnlockConsumed(blockId: String, ms: Long, atWallMs: Long, startedAtWall: Long)
    fun onMinutesBought(blockIds: Set<String>, ms: Long, atWallMs: Long)
    fun onBreakTaken(ms: Long, atWallMs: Long)
    /** I59: a block's rules changed on this device. */
    fun onRuleChanged(change: RuleChange, atWallMs: Long) = Unit
    /** I63: a block that only watches would have blocked [target], an app or a host. */
    fun onWouldBlock(blockId: String, target: String, atWallMs: Long) = Unit
}

/**
 * The full desired shield state. Applying it is idempotent. [blockedSites] holds target domains;
 * a host is covered when it [Sites.matches] any of them (I18) and none of that domain's
 * [siteExceptions] (I31).
 */
@Serializable
data class ShieldPlan(
    val blockedPackages: Set<String>,
    val blockedSites: Set<String> = emptySet(),
    /** Per blocked domain, the hosts under it that every block blocking it leaves open (I31). */
    val siteExceptions: Map<String, Set<String>> = emptyMap(),
    /** I70: every site is blocked but [allExcept], which every block on everything blocking leaves open. */
    val allSites: Boolean = false,
    val allExcept: Set<String> = emptySet(),
) {
    fun covers(pkg: String?, site: String?): Boolean =
        (pkg != null && pkg in blockedPackages) || (site != null && siteBlocked(site))

    fun siteBlocked(host: String): Boolean =
        (allSites && !Sites.alwaysFree(host) && allExcept.none { Sites.matches(host, it) }) ||
            blockedSites.any { domain -> Sites.matches(host, domain) && siteExceptions[domain].orEmpty().none { Sites.matches(host, it) } }
}

/** Why an earned unlock can't be opened: [HELD] by its hours or its limit, or [OPEN], with nothing shut for it to open (I44). */
enum class RejectReason { NOT_EARNED, CAP_REACHED, HELD, OPEN }

/** Why minutes can't be bought past a block (I34). */
enum class OverrideRejection {
    /** Overrides are turned off (`overridesPerDay == 0`). */
    OFF,
    /** Something blocking the target can't be overridden: a habit, a lockdown, a hardcore block, a forced break. */
    NOT_OVERRIDABLE,
    /** Today's overrides for one of the blocks are used up. */
    NONE_LEFT,
    /** [BlockEvent.ClaimOverride] with no override started. */
    NOT_STARTED,
    /** Claimed before the wait was over. */
    TOO_EARLY,
    /** Claimed too long after the wait: start again. */
    TOO_LATE,
    WRONG_PHRASE,
}

/** What runs out first on an open target, for the browser's corner clock. */
@Serializable
enum class ClockKind {
    /** Today's limit; runs down while you use it. */
    LIMIT,
    /** The "in a row" rule (I32); runs down while you use it. */
    ROW,
    /** A habit unlock; runs down by the clock. */
    UNLOCK,
    /** Bought minutes (I34); run down by the clock. */
    OVERRIDE,
    /** The daily break (I25); runs down by the clock. */
    BREAK,
    /** Blocked hours, or a SCHEDULE block's schedule, beginning; comes by the clock. */
    HOURS,
}

/** [blockId]: the block it runs out on (null for the daily break, which is everyone's). */
data class TimeLeft(val ms: Long, val kind: ClockKind, val blockId: String? = null)

sealed interface Effect {
    data class BlockedImpression(val pkg: String) : Effect
    data class SiteBlocked(val host: String) : Effect
    data class BreakTaken(val ms: Long) : Effect
    data class RuleChanged(val change: RuleChange) : Effect
    data class WouldBlock(val blockId: String, val target: String) : Effect
    data class HabitCompleted(val blockId: String) : Effect
    data class UnlockConsumed(val blockId: String, val ms: Long, val startedAtWall: Long = 0) : Effect
    data class UnlockEndingSoon(val blockId: String, val remainingMs: Long) : Effect
    data class TamperDetected(val blockId: String) : Effect
    data class RedeemRejected(val blockId: String, val reason: RejectReason) : Effect
    data class OverrideGranted(val blockIds: Set<String>, val ms: Long) : Effect
    data class OverrideRejected(val reason: OverrideRejection) : Effect
}

/**
 * Result of [BlockEngine.reduce]. [shieldPlan] is non-null only when the desired blocked
 * set changed (or on cold start) — see contract §4.
 */
data class Outcome(
    val world: World,
    val shieldPlan: ShieldPlan?,
    val effects: List<Effect>,
)

/**
 * Canonical order for applying an [Outcome]: persist, then shield, then side effects.
 * This ordering is invariant I7 and is exercised by `i07_persistHappensBeforeShield`.
 */
fun applyOutcome(
    outcome: Outcome,
    persist: PersistPort,
    shield: ShieldPort,
    telemetry: Telemetry,
    nowWallMs: Long,
) {
    persist.save(outcome.world)
    outcome.shieldPlan?.let(shield::apply)
    outcome.effects.forEach { effect ->
        when (effect) {
            is Effect.BlockedImpression -> telemetry.onBlockedImpression(effect.pkg, nowWallMs)
            is Effect.SiteBlocked -> telemetry.onSiteBlocked(effect.host, nowWallMs)
            is Effect.BreakTaken -> telemetry.onBreakTaken(effect.ms, nowWallMs)
            is Effect.RuleChanged -> telemetry.onRuleChanged(effect.change, nowWallMs)
            is Effect.WouldBlock -> telemetry.onWouldBlock(effect.blockId, effect.target, nowWallMs)
            is Effect.OverrideGranted -> telemetry.onMinutesBought(effect.blockIds, effect.ms, nowWallMs)
            is Effect.HabitCompleted -> telemetry.onHabitCompleted(effect.blockId, nowWallMs)
            is Effect.UnlockConsumed -> telemetry.onUnlockConsumed(effect.blockId, effect.ms, nowWallMs, effect.startedAtWall)
            is Effect.UnlockEndingSoon,
            is Effect.TamperDetected,
            is Effect.RedeemRejected,
            is Effect.OverrideRejected -> Unit // routed to notifications / UI by the caller
        }
    }
}

/**
 * This world with what moves every tick taken out: two that differ only in that are the same to a
 * throttled save, which writes them at most every 30 s (I7 still holds: everything else goes at once).
 */
fun World.withoutBookkeeping(): World = copy(
    progress = progress.mapValues { (_, p) -> p.copy(accumulatedMs = 0, lastUpdated = 0, limitUsedMs = 0, targetMs = emptyMap(), windMs = 0) },
    sessions = sessions.mapValues { (_, s) -> s.copy(usedMs = emptyMap(), markMonotonic = null) }, // I41's use
    foregroundPkg = null,
    foregroundSite = null,
    foregroundChannels = emptySet(), // I71
    video = null, // I72: its end moves as it plays; a video let finish saves at once
    backgroundSites = emptySet(),
    callPkg = null,
    wouldRuns = wouldRuns.mapValues { 0L }, // I63: the last moment of one moves every tick
    openRuns = emptyMap(), // moves every tick; the opens they add up to stay, and save at once
    // I32: a row's use moves every tick too; the break it starts must save at once, so it stays.
    runs = runs.mapValues { (_, r) -> r.copy(ms = 0, lastActiveWall = 0) },
)

/**
 * What of this world a start would miss: all but what it sets anew whatever was saved (I8), which
 * is the marks time is counted from (they move every tick, with nothing in use too) and what plays
 * or rings, and an app or a site in front that no block has anything to do with, the same to the
 * engine as another such. A save of nothing else is no use.
 */
fun World.worthSaving(): World {
    val met = blocks.any { b ->
        foregroundPkg?.let { it in appTargets(b) || it in b.trigger.habitPackages } == true || foregroundSite?.let(b::coversSite) == true
    }
    return copy(
        progress = progress.mapValues { (_, p) -> p.copy(lastUpdated = 0) },
        sessions = sessions.mapValues { (_, s) -> s.copy(markMonotonic = null) },
        foregroundPkg = foregroundPkg.takeIf { met },
        foregroundSite = foregroundSite.takeIf { met },
        foregroundChannels = if (met) foregroundChannels else emptySet(),
        video = null,
        backgroundSites = emptySet(),
        callPkg = null,
    )
}
