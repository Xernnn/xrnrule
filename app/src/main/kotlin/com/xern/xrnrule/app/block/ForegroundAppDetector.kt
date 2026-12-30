package com.xern.xrnrule.app.block

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.SystemClock
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.BlockState
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.appTargets
import com.xern.xrnrule.domain.appliesHere
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Strategy behind the foreground-app signal. Phase A ships [UsageStatsDetector] only (Option C
 * in the early design): it survives Android 17 Advanced Protection Mode and carries no Play
 * policy risk. An `AccessibilityDetector` accelerator can be slotted in later without touching
 * callers.
 */
interface ForegroundAppDetector {
    /** Emits the current foreground package, or null before the first event is ever seen. */
    val foregroundPackage: Flow<String?>
}

/**
 * Tracks the foreground app by consuming `UsageEvents` incrementally from a moving cursor and
 * updating a single retained `current` value from every RESUMED / MOVE_TO_FOREGROUND and PAUSED
 * (see [ForegroundTracker] for why the pauses matter).
 *
 * The retained value is the whole point: an earlier version re-queried a fixed 10 s window each
 * tick and returned `null` whenever that window happened to contain no resume events — which is
 * exactly what happens once you've sat in an app for ten seconds. The overlay treated that
 * `null` as "nothing is blocked" and dismissed itself. Here `current` only ever moves to
 * another package (the launcher's own RESUMED when you press Home, the next app you open); it is
 * never cleared, so the block never evaporates on its own.
 *
 * The cursor and `current` live on the detector, not in one collection of the flow: the service
 * stops collecting while the screen is off (polling then is pure battery drain) and the next
 * collection carries on from where the last one stopped, catching up on everything in between.
 *
 * [follow] says how closely it looks and [LookPace] how long until the next look: never more than
 * [LookPace.STEADY_MS] while an app coming to the front could be met by a block here (N7).
 */
class UsageStatsDetector(
    context: Context,
    private val follow: StateFlow<Follow> = MutableStateFlow(Follow.CLOSE),
) : ForegroundAppDetector {

    private val usm = context.getSystemService(UsageStatsManager::class.java)
    private val tracker = ForegroundTracker(::moves)
    private val pace = LookPace(SystemClock::elapsedRealtime)

    override val foregroundPackage: Flow<String?> = flow {
        pace.begin()
        while (true) {
            val pkg = tracker.poll()
            emit(pkg)
            pollPause(follow, pace.after(pkg, follow.value))
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    /**
     * The app in front is a browser showing a Custom Tab: some other app's login or payment page.
     * It has no address bar, so it's no way around a block, and it mustn't be taken for one (I49).
     */
    val customTab: Boolean get() = tracker.customTab

    /** Apps shown on the screen besides the one in front: picture-in-picture, a floating window (see [ForegroundTracker.shownBesides]). */
    fun shownBesides(): Set<String> = tracker.shownBesides()

    private fun moves(from: Long, to: Long): List<ForegroundTracker.Move> {
        val events = usm.queryEvents(from, to)
        val event = UsageEvents.Event()
        val out = mutableListOf<ForegroundTracker.Move>()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            ForegroundTracker.moveOf(event.packageName, event.className, event.eventType, event.timeStamp)?.let(out::add)
        }
        return out
    }
}

/** N7: how closely the app in front has to be followed ([follow]). */
enum class Follow {
    /** Nothing that comes to the front could meet a block here. */
    LOOSE,

    /** Something could, but no block here has anything to do with what is in front now. */
    STEADY,

    /** A block covers or counts what is in front: when it goes counts as much as when it came. */
    CLOSE,
}

/**
 * How long until the next look at the app in front. Every [CLOSE_MS] while a covered app could just
 * have come up or is there: for [MOVED_MS] after the looks begin (the screen came on) or another
 * app came to the front, as an app is mostly opened from the home screen a moment after that
 * came up; and for as long as a block covers what's in front, so leaving it is seen as soon as ever.
 * Every [STEADY_MS] while the same app that no block covers stays in front, which is most of the
 * time a screen is on. An app a block covers may still come up from there, by a notification or a
 * link: [STEADY_MS], the look itself and drawing the block screen come to half a second at most.
 *
 * Time isn't counted by looks but by the clock, between one app and the next: fewer looks while
 * nothing changes count the same.
 */
class LookPace(private val now: () -> Long) {
    private var front: String? = null
    private var movedAt = 0L

    /** The looks begin, or begin again: the screen came on. */
    fun begin() {
        movedAt = now()
    }

    /** The wait after a look that found [pkg] in front. */
    fun after(pkg: String?, follow: Follow): Long {
        val at = now()
        if (pkg != front) {
            front = pkg
            movedAt = at
        }
        return when {
            follow == Follow.LOOSE -> LOOSE_MS
            follow == Follow.CLOSE || at - movedAt < MOVED_MS -> CLOSE_MS
            else -> STEADY_MS
        }
    }

    companion object {
        const val CLOSE_MS = 300L
        const val STEADY_MS = 450L
        const val LOOSE_MS = 2_000L

        /** How long after another app came to the front the looks stay close. */
        const val MOVED_MS = 10_000L
    }
}

/**
 * The wait of [ms] between two looks at the foreground. A loose one ends the moment something could
 * meet a block (a block enabled, a lockdown started, one arriving from the laptop), also when that
 * came between [ms] being worked out and the wait: the wait itself says whether it's a loose one.
 */
suspend fun pollPause(follow: StateFlow<Follow>, ms: Long) {
    if (ms < LookPace.LOOSE_MS) delay(ms) else withTimeoutOrNull(ms) { follow.first { it != Follow.LOOSE } }
}

/** N7: how closely what's in front has to be followed, as [foregroundMatters] and what is in front say. */
fun World.follow(nowWall: Long = 0): Follow = when {
    !foregroundMatters(nowWall) -> Follow.LOOSE
    blocks.any(::meetsFront) -> Follow.CLOSE
    else -> Follow.STEADY
}

/** Whether [block] covers or counts the app or the site in front, here. */
private fun World.meetsFront(block: Block): Boolean {
    if (!block.enabled) return false
    val pkg = foregroundPkg
    if (pkg != null && pkg in block.trigger.habitPackages) return true
    if (!appliesHere(block)) return false
    return pkg != null && pkg in appTargets(block) || foregroundSite?.let(block::coversSite) == true
}

/**
 * N7: whether an app coming to the front could meet a block here, which is when the foreground is
 * looked at closely ([Follow]). A block that holds on this phone (I42) with an app or a site to block or
 * count, unless it's a lockdown that isn't running (only a change to the world starts one); a
 * habit timer counting in other apps, which counts on any device (I16, I42); or a hardcore block,
 * which guards the phone's Settings whether it's on or off, as one locked at [nowWall] does
 * ([SettingsGate]). One that only watches counts and says what it would have blocked (I63), so it
 * is looked at as closely. With none of these, a look every 2 s changes nothing that anything here
 * does: the site-time log is all that listens.
 */
fun World.foregroundMatters(nowWall: Long = 0): Boolean = blocks.any { b ->
    val here = appliesHere(b)
    (here && (b.enforcementTier == EnforcementTier.HARDCORE && b.state != BlockState.UNLOCKED || BlockEdits.locked(b, nowWall))) ||
        (b.enabled && b.mode == BlockMode.HABIT && b.trigger.habitPackages.isNotEmpty()) ||
        (
            here && b.enabled && (b.mode != BlockMode.LOCKDOWN || b.id in lockdowns) &&
                (appTargets(b).isNotEmpty() || b.hasSites)
            )
}

/**
 * [UsageStatsDetector]'s reading of the events, pure so it can be tested without a phone:
 * [moves] gives the activities brought to the front ([Move.front]) or paused or stopped in a span
 * of wall time, oldest first.
 *
 * The app in front is the one most lately resumed that hasn't paused since. A resume alone isn't
 * enough: on HyperOS a swipe to the home screen and straight back (2026-11-24) brought the
 * launcher up for a second without pausing the browser under it, so the browser never resumed
 * again. Taking the last resume, the launcher stayed "in front" for the next 36 minutes of
 * YouTube in Quetta: nothing counted, and the corner clock went back to 15:00 at every answer.
 * With the pauses, the launcher's pause hands the front back to the browser.
 *
 * The first look finds the app in front however long ago it came there. It may well be hours:
 * an OEM battery killer stops xrnrule in the middle of a video, and when it starts again the
 * video app's resume is long past. Looking back a minute only, nothing was in front then, so
 * there was no block screen and no minutes counted until the next switch. The spans grow, so a
 * usual start still reads a minute of events. After that, each look reads what came since the last.
 */
class ForegroundTracker(
    private val moves: (from: Long, to: Long) -> List<Move>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** [pkg]'s activity [className] came to the front ([front]), or paused, or [stopped] (no longer shown), at [atWall]. */
    data class Move(val pkg: String, val className: String?, val front: Boolean = true, val stopped: Boolean = false, val atWall: Long = 0)

    private var cursor: Long? = null
    private var current: String? = null

    /** Activities resumed and not paused since, the latest last. */
    private val resumed = LinkedHashMap<Pair<String, String?>, Unit>()

    /** Activities paused and not stopped since, still shown (picture-in-picture), with when they paused. */
    private val pausedShown = LinkedHashMap<Pair<String, String?>, Long>()

    /** Whether this phone says when an activity stops (API 29 on): without it, every paused one would look shown. */
    private var stopsSeen = false

    @Volatile
    var customTab: Boolean = false
        private set

    @Synchronized
    fun poll(): String? {
        val now = now()
        val since = cursor
        if (since == null) {
            // The shortest span that shows something resumed and still in front; failing that, the
            // last resume any of them shows (an app whose pause came after it in the same span).
            var fallback: Move? = null
            for (span in FIRST_LOOK_MS) {
                resumed.clear()
                pausedShown.clear()
                val seen = moves((now - span).coerceAtLeast(0L), now)
                seen.forEach(::apply)
                if (resumed.isNotEmpty()) break
                fallback = fallback ?: seen.lastOrNull { it.front }
            }
            if (resumed.isEmpty()) fallback?.let { take(it.pkg, it.className) }
        } else {
            // Overlap the previous window slightly so an event landing between polls is not lost.
            // Applying an event twice changes nothing: each activity's state is its last event's.
            moves((since - 1_000L).coerceAtLeast(0L), now).forEach(::apply)
        }
        cursor = now
        return current
    }

    private fun apply(move: Move) {
        val key = move.pkg to move.className
        resumed.remove(key)
        pausedShown.remove(key)
        when {
            move.front -> resumed[key] = Unit
            move.stopped -> stopsSeen = true
            else -> pausedShown[key] = move.atWall
        }
        // With nothing resumed (between one app's pause and the next one's resume) the last app
        // stays in front: `current` only ever moves to another app, it is never cleared.
        resumed.keys.lastOrNull()?.let { (pkg, className) -> take(pkg, className) }
    }

    /**
     * The apps shown besides the one in front, as of the last [poll]: another activity still
     * resumed (a floating window, split screen), or one paused at least [SHOWN_SETTLE_MS] ago and
     * not stopped (picture-in-picture: an activity that leaves the front stops within a moment).
     * Empty on a phone that never says an activity stopped.
     */
    @Synchronized
    fun shownBesides(): Set<String> {
        if (!stopsSeen) return emptySet()
        val at = cursor ?: return emptySet()
        val shown = resumed.keys.map { it.first } + pausedShown.filterValues { at - it >= SHOWN_SETTLE_MS }.keys.map { it.first }
        return shown.toSet() - setOfNotNull(current)
    }

    private fun take(pkg: String, className: String?) {
        current = pkg
        customTab = className?.contains("customtabs", ignoreCase = true) == true
    }

    companion object {
        /** How long a paused activity has to stay unstopped to count as shown (switching apps stops it within a second). */
        const val SHOWN_SETTLE_MS = 3_000L

        /** A minute, then ten, an hour, six, a day, a week. */
        private val FIRST_LOOK_MS = listOf(60_000L, 600_000L, 3_600_000L, 21_600_000L, 86_400_000L, 604_800_000L)

        /** UsageEvents.Event.ACTIVITY_RESUMED (API 29), the value MOVE_TO_FOREGROUND had before it. */
        const val ACTIVITY_RESUMED = 1

        /** UsageEvents.Event.ACTIVITY_PAUSED (API 29), the value MOVE_TO_BACKGROUND had before it. */
        const val ACTIVITY_PAUSED = 2

        /** UsageEvents.Event.ACTIVITY_STOPPED, API 29; earlier phones never send it. */
        const val ACTIVITY_STOPPED = 23

        /** UsageEvents.Event.ACTIVITY_DESTROYED (API 29, hidden): sent for an app killed or crashed in front. */
        const val ACTIVITY_DESTROYED = 24

        /**
         * One UsageStats event as a move, or null for the kinds that say nothing about the front. An
         * activity destroyed in front may never send a pause: taken as nothing, it stayed "resumed",
         * and any look between one app's pause and the next one's resume found it in front again.
         */
        fun moveOf(pkg: String, className: String?, eventType: Int, atWall: Long = 0): Move? = when (eventType) {
            ACTIVITY_RESUMED -> Move(pkg, className, front = true, atWall = atWall)
            ACTIVITY_PAUSED -> Move(pkg, className, front = false, atWall = atWall)
            ACTIVITY_STOPPED, ACTIVITY_DESTROYED -> Move(pkg, className, front = false, stopped = true, atWall = atWall)
            else -> null
        }
    }
}
