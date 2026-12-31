package com.xern.xrnrule.app.block

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.xern.xrnrule.app.XrnruleApp
import com.xern.xrnrule.app.data.AppContainer
import com.xern.xrnrule.app.data.AppKinds
import com.xern.xrnrule.app.data.AppLabels
import com.xern.xrnrule.app.data.OemAutostart
import com.xern.xrnrule.app.data.RestartLog
import com.xern.xrnrule.app.data.AppPermission
import com.xern.xrnrule.app.data.isGranted
import android.os.SystemClock
import com.xern.xrnrule.app.web.Browsers
import com.xern.xrnrule.app.web.Sighting
import com.xern.xrnrule.app.web.ExtensionSilence
import com.xern.xrnrule.app.web.SiteSightings
import com.xern.xrnrule.app.web.VideoFollow
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.BlockState
import com.xern.xrnrule.domain.BlockTexts
import com.xern.xrnrule.domain.Effect
import com.xern.xrnrule.domain.ExtensionApi
import com.xern.xrnrule.domain.LapseNotices
import com.xern.xrnrule.domain.OverrideRejection
import com.xern.xrnrule.domain.Sites
import com.xern.xrnrule.domain.SyncTrouble
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.appliesHere
import com.xern.xrnrule.domain.countsHabitTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the Phase A core loop: detect the foreground app -> feed the engine -> (re)render the
 * block overlay. Runs as a `specialUse` foreground service so it can hold the overlay and be
 * restarted after death (survival layer — the watchdog/boot pieces are
 * Phase B). Also keeps the status notification current and raises alerts (see [Notifications]).
 */
class BlockerForegroundService : LifecycleService() {

    /** What the user is looking at: an app, plus the site when that app is a browser, and that page's channels (I71). */
    private data class Foreground(val pkg: String?, val site: String?, val channels: Set<String> = emptySet())

    private data class Render(val world: World, val fg: Foreground, val shown: Foreground, val other: String?)

    private val foreground = MutableStateFlow(Foreground(null, null))

    /**
     * What the block screen goes by: [foreground], except that while the screen is off it stays
     * what was in front when it went off (S5). The block screen stays up behind the lock screen,
     * so unlocking onto a blocked app doesn't show it until the next look finds it again.
     */
    private val shieldFront = MutableStateFlow(Foreground(null, null))
    private val held = HeldWhileAsleep(Foreground(null, null))

    /** I49: the browser in front, if it's one that can't block sites and has to stay closed. */
    private val otherBrowser = MutableStateFlow<String?>(null)

    /** I49: the extension silent in its own browser in front, across returns. */
    private val homeSilence = ExtensionSilence()
    private var usageDetector: UsageStatsDetector? = null
    private val awake = MutableStateFlow(true)

    /** I68: what the phone's sound is doing (`AudioManager.MODE_…`), and whose call it is. */
    private val audioMode = MutableStateFlow(AudioManager.MODE_NORMAL)
    private var modeListener: Any? = null
    private val calls = CallOwner({ CallApps.role(this, it) }) { ms ->
        val now = System.currentTimeMillis()
        runCatching { servingApps(this, now - ms, now) }.getOrDefault(emptySet())
    }
    private lateinit var overlay: OverlayShieldPort
    private lateinit var settingsGuard: SettingsGuardOverlay
    private lateinit var cornerClock: CornerClockOverlay
    private lateinit var notifications: Notifications

    /** The unlock session already warned about, so the 30 s warning fires once per unlock. */
    private var warnedSession: Pair<String, Long>? = null
    private var lastHealth: String? = null

    /** For the "not syncing" alert: blocks, habits, and xrnloop's own. */
    private val blocksTrouble = SyncTrouble()
    private val habitsTrouble = SyncTrouble()
    private val loopTrouble = SyncTrouble()

    /** I1: the earned unlock about to be lost. The tick sleeps with the screen, so an alarm says it then. */
    private lateinit var lapses: LapseNotices
    private var lapseAlarmAt: Long? = null
    private var lapsesOf: Set<String> = emptySet()
    private val lapseAlarm = AlarmManager.OnAlarmListener {
        lapseAlarmAt = null
        if (rebuilt) sayLapses((application as XrnruleApp).container)
    }

    /** The cold-start rebuild is done: what accrues time may reach the engine (see onCreate). */
    @Volatile
    private var rebuilt = false

    /** A browser in front, and since when (`elapsedRealtime`): the extension should be speaking. */
    @Volatile
    private var browserInFront: Pair<String, Long>? = null

    /**
     * Screen off counts as "nothing in use". UsageStats keeps reporting the last app while the
     * phone is locked, which would let timers run and daily limits drain in a pocket overnight.
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val container = (application as XrnruleApp).container
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    awake.value = false
                    container.persist.flush()
                }
                Intent.ACTION_USER_PRESENT -> {
                    awake.value = true
                    // Catch up with the home server before the user can reach a blocked app.
                    container.habits.request()
                    container.shared.request()
                }
                Intent.ACTION_SCREEN_ON -> if (!keyguardLocked()) awake.value = true
                // A hand-set clock change: book it before anything reads the time again (the
                // rebuild reads it too, so nothing is lost by waiting for it, see onCreate).
                Intent.ACTION_TIME_CHANGED -> {
                    container.checkClock()
                    if (rebuilt) container.store.dispatch(BlockEvent.Tick)
                }
                // A zone the phone set itself is taken; one picked by hand isn't (ZoneGuard).
                Intent.ACTION_TIMEZONE_CHANGED -> {
                    container.checkClock()
                    if (rebuilt) container.store.dispatch(BlockEvent.Tick)
                }
            }
        }
    }

    /** An app installed, updated or gone: which apps are of a kind a block names (I67), and which make calls (I68). */
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            intent.data?.schemeSpecificPart?.let(CallApps::forget)
            if (rebuilt) lifecycleScope.launch { sortApps((application as XrnruleApp).container) }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun onCreate() {
        super.onCreate()
        running = true
        RestartLog(this).started()
        val container = (application as XrnruleApp).container
        notifications = Notifications(this).also { it.createChannels() }
        lapses = LapseNotices(container.engine)

        overlay = OverlayShieldPort(
            context = this,
            store = container.store,
            habits = container.habits,
            shared = container.shared,
            websites = container.websites,
            onEvent = container.store::dispatch,
            cardsLeft = { container.outside.cards.left(container.clock.nowMonotonicMs()) },
            habitsApp = container.loop::launchIntent,
        )
        container.store.shield = overlay
        settingsGuard = SettingsGuardOverlay(this, container.hardcoreGuard)
        cornerClock = CornerClockOverlay(this)

        startAsForeground()
        overlay.prepare() // made and composed now, so the first block screen only has to show

        awake.value = getSystemService(PowerManager::class.java).isInteractive && !keyguardLocked()
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            packageReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        watchCalls()

        // Closely while a covered app is in front or could just have come there, never over half a
        // second apart while one could come at all, else every 2 s (N7).
        val follow = container.store.world.map { it.follow(container.clock.nowWallMs()) }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, container.store.world.value.follow(container.clock.nowWallMs()))
        val detector = UsageStatsDetector(this, follow)
        usageDetector = detector

        // 1. cold-start rebuild (I8), done before anything feeds the engine (see WorldStore.coldStart);
        // 2. then what does: the app in front (+ the site the browser extension reports), the sites
        //    playing out of sight (I47), and the tick;
        // 3. then catch up on what the home server got while we were down.
        container.outside.restart()
        lifecycleScope.launch {
            withContext(Dispatchers.Default) {
                container.store.coldStart {
                    rebuilt = true
                    lifecycleScope.launch { followForeground(container, detector) }
                    lifecycleScope.launch {
                        SiteSightings.playing.collect { container.store.dispatch(BlockEvent.BackgroundChanged(it)) }
                    }
                    lifecycleScope.launch { tick(container) }
                    // Earned with the screen off (a tick on the laptop): the tick isn't running to see it.
                    lifecycleScope.launch { container.store.world.map { it.credits }.distinctUntilChanged().collect { sayLapses(container) } }
                    lifecycleScope.launch { followCalls(container) }
                    lifecycleScope.launch { sortApps(container) }
                }
            }
            container.habits.request()
            container.shared.request()
        }
        lifecycleScope.launch(Dispatchers.IO) { container.telemetry.prune(container.clock.nowWallMs()) }
        container.unreadableWorldCopy?.let { copy ->
            notifications.alert(
                Notifications.ALERT_WORLD_UNREADABLE,
                "Couldn't read your blocks",
                "xrnrule started empty. The unreadable file was kept as ${copy.name}.",
            )
        }

        // 4. re-render the overlay (and the hardcore Settings guard) whenever the world or the
        //    foreground changes; keep the status notification in step
        //    The block screen and the status line are worked out off the main thread (N5): this ran
        //    once a second while anything was in use. Only putting them up is left to it.
        lifecycleScope.launch {
            combine(container.store.world, foreground, shieldFront, otherBrowser) { world, fg, shown, other -> Render(world, fg, shown, other) }
                .conflate()
                .map { r ->
                    val screen = overlay.model(r.world, r.shown.pkg, r.shown.site, r.other, awake = awake.value)
                    // The app in front with no block screen over it: what runs out on it leads the line.
                    val front = r.fg.pkg?.takeIf { screen == null }
                    Triple(r, screen, notifications.status(r.world, container.engine, container.clock, front))
                }
                .flowOn(Dispatchers.Default)
                .collect { (r, screen, status) ->
                    overlay.show(screen)
                    // Screen time: the app under the block screen isn't in use (ShieldSpans).
                    container.shieldSpans.shown(r.shown.pkg.takeIf { screen != null })
                    settingsGuard.render(r.fg.pkg, r.world, container.clock.nowWallMs())
                    updateCornerClock()
                    notifications.updateStatus(status)
                }
        }

        // 5. engine effects that deserve the user's attention right now
        lifecycleScope.launch {
            container.store.effects.collect { effect -> onEffect(effect, container.store.world.value) }
        }

        // 6. while a block screen is up, hear about the laptop and the web app within a second or
        //    two: long-polls on the shared state and on the habit server
        lifecycleScope.launch {
            // Not while the screen is off: the block screen held up behind the lock screen isn't being looked at.
            combine(overlay.visible, awake) { up, on -> up && on }.distinctUntilChanged().collectLatest { up ->
                if (!up) return@collectLatest
                // Scoped to this showing: both stop when the shield goes (collectLatest cancels).
                coroutineScope {
                    launch { container.shared.watch() }
                    container.habits.watch { overlay.showsHabitItem }
                }
            }
        }
    }

    /**
     * The app in front, and the site when it's a browser, to the engine and the site-time log
     * ([InFront]: not quite the same site). The detector only polls while the screen is on and
     * unlocked.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun followForeground(container: AppContainer, detector: UsageStatsDetector) {
        val detected = awake.flatMapLatest { isAwake -> if (isAwake) detector.foregroundPackage else flowOf(null) }
        var told: Foreground? = null
        var timed: InFront? = null
        val videos = VideoFollow()
        // Each report of a video comes anew, its time left moved on: VideoFollow says when that's news.
        combine(detected, SiteSightings.current, awake, SiteSightings.video) { pkg, seen, isAwake, video ->
            InFront.of(pkg, seen, isAwake) { Browsers.isBrowser(this@BlockerForegroundService, it) } to video
        }.distinctUntilChanged().collect { (front, video) ->
            if (front != timed) {
                timed = front
                container.siteUsage.onSite(front.timedSite?.let(Sites::hostOf))
            }
            val fg = Foreground(front.pkg, front.site, front.channels)
            // The same front with only the site's time or the video changed: the engine heard all this.
            if (fg != told) {
                told = fg
                foreground.value = fg
                shieldFront.value = held.of(awake.value, fg)
                val browser = fg.pkg?.takeIf { Browsers.isBrowser(this@BlockerForegroundService, it) }
                if (browser == null) browserInFront = null
                else if (browserInFront?.first != browser) browserInFront = browser to SystemClock.elapsedRealtime()
                container.store.dispatch(BlockEvent.ForegroundChanged(fg.pkg, fg.site, fg.channels))
                // A tick made elsewhere is known, where it can be, before the block screen would come up.
                if (awake.value) container.habits.look(fg.pkg, fg.site)
            }
            videos.next(video, fg.site, SystemClock.elapsedRealtime())?.let(container.store::dispatch)
        }
    }

    /** I67: the engine hears which of this phone's apps are of which kind, when that changed. */
    private suspend fun sortApps(container: AppContainer) {
        val kinds = withContext(Dispatchers.IO) { runCatching { AppKinds.onThisPhone(this@BlockerForegroundService) }.getOrNull() } ?: return
        if (kinds != container.store.world.value.categoryApps) container.store.dispatch(BlockEvent.AppCategories(kinds))
    }

    /** Hears of a call starting or ending as it does; before Android 12 the tick looks instead. */
    private fun watchCalls() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        audioMode.value = audio.mode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnModeChangedListener { audioMode.value = it }
            audio.addOnModeChangedListener(ContextCompat.getMainExecutor(this), listener)
            modeListener = listener
        }
    }

    /** I68: the app in front, while it's the one ringing or in a call, gets through its block. */
    private suspend fun followCalls(container: AppContainer) {
        var told: String? = null
        combine(audioMode, foreground) { mode, fg -> mode to fg.pkg }.distinctUntilChanged().collectLatest { (mode, pkg) ->
            // An app may come to the front a moment before the service its call runs in: look again for a while.
            for (wait in CALL_LOOKS_MS) {
                delay(wait)
                val caller = withContext(Dispatchers.Default) { calls.of(mode, pkg, SystemClock.elapsedRealtime()) }
                if (caller != told) {
                    told = caller
                    container.store.dispatch(BlockEvent.CallChanged(caller))
                }
                if (caller != null || mode <= AudioManager.MODE_NORMAL) break
            }
        }
    }

    /**
     * ~1s tick while anything time-based is live and the screen is on (nothing is shown
     * while it's off, and the first event after waking catches up); book website time
     * every 30 s; work habit items out again when a new habit day starts (I23); check every
     * 5 s that blocking still works.
     */
    private suspend fun tick(container: AppContainer) {
        var seconds = 0
        var habitDay = container.store.world.value.habitDay(container.clock)
        while (true) {
            // Asleep unless a page is playing: its time still counts (I47).
            if (!awake.value) combine(awake, SiteSightings.playing) { on, sites -> on || sites.isNotEmpty() }.first { it }
            if (modeListener == null) getSystemService(AudioManager::class.java)?.let { audioMode.value = it.mode }
            if (needsTicking(container.store.world.value)) {
                container.store.dispatch(BlockEvent.Tick)
            }
            if (seconds % 30 == 0) {
                container.siteUsage.flush()
                container.checkClock()
            }
            if (seconds % 5 == 0) checkHealth(container.store.world.value)
            container.outside.look() // I76: focus events and nights, each at most so often
            if (awake.value) foreground.value.let { container.habits.look(it.pkg, it.site) } // ticks made elsewhere, likewise
            sayLapses(container)
            checkShown(container.store.world.value)
            updateCornerClock()
            HomeWidgets.maybeUpdate(this)
            seconds++
            val today = container.store.world.value.habitDay(container.clock)
            if (today != habitDay) {
                habitDay = today
                container.store.dispatch(BlockEvent.Tick)
                container.habits.request()
            }
            delay(1_000)
        }
    }

    /** Says which earned unlocks are about to be lost, and wakes up for the next one (I1). */
    private fun sayLapses(container: AppContainer) {
        val world = container.store.world.value
        val clock = container.clock
        for (lapse in lapses.due(world, clock)) {
            notifications.lapsing(lapse, world.block(lapse.blockId)?.targetPackages.orEmpty().sorted(), clock)
        }
        val earned = world.credits.keys
        if (earned != lapsesOf) {
            lapsesOf = earned
            notifications.lapsesGone(earned)
        }
        // On the monotonic clock, which nobody can set; a listener needs no permission to be exact.
        val next = lapses.nextAtWall(world, clock)
        if (next == lapseAlarmAt) return
        lapseAlarmAt = next
        val alarms = getSystemService(AlarmManager::class.java) ?: return
        alarms.cancel(lapseAlarm)
        if (next == null) return
        val at = SystemClock.elapsedRealtime() + (next - clock.nowWallMs()).coerceAtLeast(0)
        runCatching { alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, "xrnrule:lapse", lapseAlarm, null) }
    }

    private fun onEffect(effect: Effect, world: World) {
        when (effect) {
            is Effect.UnlockEndingSoon -> {
                val session = world.sessions[effect.blockId] ?: return
                val key = effect.blockId to session.startedAtWall
                if (warnedSession == key) return
                warnedSession = key
                val name = world.block(effect.blockId)?.name ?: "Your unlock"
                notifications.alert(Notifications.ALERT_ENDING, "$name locks in ${(effect.remainingMs + 999) / 1000} s", "Finish up.", gone = ALERT_GONE_MS)
            }
            is Effect.TamperDetected -> notifications.alert(
                Notifications.ALERT_TAMPER,
                "Unlock ended early",
                "The phone's clock was turned back, so the unlock was closed.",
            )
            is Effect.RedeemRejected -> Toast.makeText(this, BlockTexts.refusal(effect.reason), Toast.LENGTH_LONG).show()
            is Effect.OverrideRejected -> Toast.makeText(this, overrideText(effect.reason), Toast.LENGTH_LONG).show()
            else -> Unit
        }
    }

    /**
     * Turning off "Usage access" or "Draw over other apps" silently stops all blocking (and MIUI
     * resets the overlay one on every reinstall), so say so while it lasts.
     */
    private fun checkHealth(world: World) {
        val container = (application as XrnruleApp).container
        val missing = if (world.blocks.isEmpty()) {
            emptyList()
        } else {
            listOf(AppPermission.USAGE_ACCESS, AppPermission.OVERLAY).filterNot { it.isGranted(this) }
        }
        // A browser in front for a while and not a word from the extension: sites aren't being blocked there.
        val inFront = browserInFront
        val silentBrowser = inFront?.takeIf { (_, since) ->
            val now = SystemClock.elapsedRealtime()
            now - since >= EXTENSION_GRACE_MS && SiteSightings.silent(now)
        }?.first
        container.websites.quiet = silentBrowser != null
        // The extension speaks from whichever browser is in front when it does: that's the one it
        // lives in. Only a report from well after that browser came in front counts: one from
        // the moment of switching is the last browser's. And only the extension's own: the block
        // page speaks from any browser that opens it.
        inFront?.takeIf { (_, since) -> SiteSightings.voice.namedSiteSince(since + BROWSER_SETTLE_MS) }
            ?.let { (pkg, _) ->
                container.websites.extensionBrowser = pkg
                homeSilence.spoke()
            }
        // I49: a browser that can't block sites, once one that can is known.
        val other = inFront?.takeIf { (pkg, since) ->
            SystemClock.elapsedRealtime() - since >= EXTENSION_GRACE_MS && !inCustomTab() &&
                container.websites.lacksExtension(pkg) && Browsers.isFullBrowser(this, pkg) &&
                ExtensionApi.otherBrowsersMatter(world, container.clock)
        }?.first
        // The extension's own browser too, once the extension has been silent there for two
        // minutes in all (turned off, or a private tab it may not run in): from then on it gets
        // the same few seconds in front each time, which is where the extension gets fixed.
        val home = container.websites.extensionBrowser
        homeSilence.look(silentBrowser != null && silentBrowser == home, SystemClock.elapsedRealtime())
        val homeShielded = inFront?.takeIf { (pkg, since) ->
            pkg == home && homeSilence.spent && SystemClock.elapsedRealtime() - since >= EXTENSION_GRACE_MS &&
                !inCustomTab() && ExtensionApi.otherBrowsersMatter(world, container.clock)
        }?.first
        otherBrowser.value = other ?: homeShielded
        val sitesOff = other == null && silentBrowser != null && world.blocks.any { it.inForce && it.hasSites }
        // Sync failing for an hour: unlocks and ticks from the laptop stop arriving, silently.
        val now = System.currentTimeMillis()
        val mono = SystemClock.elapsedRealtime()
        val blocksStuck = blocksTrouble.look(container.shared.failingSince.value, now, mono)
        val habitsStuck = habitsTrouble.look(container.habits.failingSince.value, now, mono)
        container.loop.check()
        val loopStuck = loopTrouble.look(container.loop.serverFailingSince.value, now, mono)
        val loopUnreachable = loopStuck && container.loop.unreachable.value
        // The phone turns this off at every install, and nothing else shows until a kill goes unrepaired.
        val autostartOff = world.blocks.isNotEmpty() && OemAutostart.enabled(this) == false
        // I56: from 1 January 2027 an extension never paired is refused, and then closes every site with a rule.
        val monitor = container.websites
        val pairSoon = monitor.pairing.pairSoon && monitor.isEnabled(this) &&
            world.blocks.any { it.inForce && it.hasSites && world.appliesHere(it) }
        val notPaired = monitor.pairing.refusedLately()
        val health = "${missing.joinToString()}|$sitesOff|$silentBrowser|$blocksStuck|$habitsStuck|$loopStuck|$loopUnreachable|$autostartOff|$pairSoon|$notPaired"
        if (health == lastHealth) return
        lastHealth = health

        if (blocksStuck || habitsStuck || loopStuck) {
            val what = buildList {
                if (blocksStuck) add("Blocks and unlocks (${container.shared.status.value?.message ?: "failing"}): xrnrule → Settings → Sync with laptop.")
                if (habitsStuck) add("Habits (${container.habits.status.value?.message ?: "failing"}): xrnrule → Settings → Sync with laptop.")
                if (loopUnreachable) {
                    add("xrnloop doesn't answer: turn on its Autostart (phone Settings → Apps → xrnloop).")
                } else if (loopStuck) {
                    add("xrnloop: its Settings → Sync with home server.")
                }
            }
            notifications.alert(
                Notifications.ALERT_SYNC_OFF,
                "Not syncing with your home server",
                "Nothing has synced for over an hour, so the laptop and this phone have drifted apart. " + what.joinToString(" "),
            )
        } else {
            notifications.cancel(Notifications.ALERT_SYNC_OFF)
        }

        if (autostartOff) {
            notifications.autostartOff()
        } else {
            notifications.cancel(Notifications.ALERT_AUTOSTART_OFF)
        }

        if (pairSoon) {
            notifications.notPaired(appLabel(monitor.pairingBrowser), container.clock.zone())
        } else {
            notifications.cancel(Notifications.ALERT_NOT_PAIRED)
        }

        if (missing.isEmpty()) {
            notifications.cancel(Notifications.ALERT_BLOCKING_OFF)
        } else {
            notifications.alert(
                Notifications.ALERT_BLOCKING_OFF,
                "Blocking is off",
                "Turn on ${missing.joinToString(" and ") { "\"${it.label}\"" }} for xrnrule. Tap to fix.",
            )
        }
        if (sitesOff && silentBrowser != null) {
            val name = appLabel(silentBrowser)
            val home = container.websites.extensionBrowser
            notifications.alert(
                Notifications.ALERT_WEBSITES_OFF,
                "Sites aren't blocked in $name",
                if (notPaired && (home == null || home == silentBrowser)) {
                    "The xrnrule extension in $name isn't paired with this phone. Tap to pair it."
                } else if (home == null || home == silentBrowser) {
                    "The xrnrule extension in $name isn't answering. Turn it on in $name's extensions page."
                } else {
                    "Only ${appLabel(home)} has the xrnrule extension. Use it for the sites you block."
                },
                tap = if (notPaired) notifications.openPairing() else notifications.openApp(),
            )
        } else {
            notifications.cancel(Notifications.ALERT_WEBSITES_OFF)
        }
    }

    /** The time left on the app in front, unless the block screen is over it. Sites have the extension's own clock. */
    private fun updateCornerClock() {
        val container = (application as XrnruleApp).container
        val look = CornerClockLook.look.value
        val pkg = foreground.value.pkg?.takeIf { look.on && !overlay.visible.value }
        val left = pkg?.let { container.engine.timeLeft(container.store.world.value, it, null, container.clock) }
        cornerClock.show(left?.ms?.takeIf { it > 0 }, look)
    }

    override fun onDestroy() {
        running = false
        getSystemService(AlarmManager::class.java)?.cancel(lapseAlarm)
        cornerClock.hide()
        overlay.dispose()
        unregisterReceiver(screenReceiver)
        unregisterReceiver(packageReceiver)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (modeListener as? AudioManager.OnModeChangedListener)?.let { getSystemService(AudioManager::class.java)?.removeOnModeChangedListener(it) }
        }
        val container = (application as XrnruleApp).container
        container.siteUsage.onSite(null)
        container.persist.flush()
        super.onDestroy()
    }

    /** A blocked app shown besides the one in front, picture-in-picture or a floating window, and the sound held from it. */
    private var shownBlocked: String? = null
    private var shownFocus: AudioFocusRequest? = null

    @Volatile
    private var shownFocusLost = false

    /**
     * A blocked app still on the screen besides the one in front (picture-in-picture, a floating
     * window, split screen) is no way past its block: its sound is taken (players pause on losing
     * it), again whenever it takes it back, and a notification says it's blocked until it's gone.
     * A call shrunk to a small window goes on (I68).
     */
    private fun checkShown(world: World) {
        val blocked = world.appliedShield.blockedPackages
        val shown = usageDetector?.shownBesides().orEmpty().firstOrNull { it in blocked && it != foreground.value.pkg && !calls.holds(it) }
        if (shown == null) {
            if (shownBlocked != null) {
                shownBlocked = null
                shownFocus?.let { request -> runCatching { getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(request) } }
                shownFocus = null
                notifications.cancel(Notifications.ALERT_SHOWN_BLOCKED)
            }
            return
        }
        if (shown != shownBlocked) {
            shownBlocked = shown
            notifications.alert(Notifications.ALERT_SHOWN_BLOCKED, "${appLabel(shown)} is blocked", "")
        }
        if (shownFocus == null || shownFocusLost) {
            val manager = getSystemService(AudioManager::class.java) ?: return
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setOnAudioFocusChangeListener { change -> if (change < 0) shownFocusLost = true }
                .build()
            shownFocusLost = false
            runCatching { manager.requestAudioFocus(request) }
            shownFocus = request
        }
    }

    private fun appLabel(pkg: String): String = AppLabels.of(this, pkg)

    private fun overrideText(reason: OverrideRejection): String = when (reason) {
        OverrideRejection.WRONG_PHRASE -> "That isn't the sentence. Type it exactly."
        OverrideRejection.TOO_EARLY -> "Not yet: wait for the countdown."
        OverrideRejection.TOO_LATE -> "That took too long. Start again."
        OverrideRejection.NONE_LEFT -> "Today's bought minutes for this are used up."
        OverrideRejection.OFF -> "Buying minutes is turned off."
        OverrideRejection.NOT_OVERRIDABLE -> "This can't be bought off."
        OverrideRejection.NOT_STARTED -> "Start again."
    }

    private fun keyguardLocked(): Boolean =
        getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    /**
     * Some OEMs kill the whole process when the task is swiped from recents despite
     * `START_STICKY`. Ask WorkManager to bring the service back up immediately rather than
     * waiting for [ServiceWatchdogWorker]'s next periodic tick.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val request = OneTimeWorkRequestBuilder<ServiceWatchdogWorker>().build()
        WorkManager.getInstance(applicationContext).enqueue(request)
    }

    private fun inCustomTab() = usageDetector?.customTab == true

    // Lint false positive (sideload variant only): the merged manifest does declare
    // foregroundServiceType="specialUse" on this service.
    @SuppressLint("ForegroundServiceType")
    private fun startAsForeground() {
        val container = (application as XrnruleApp).container
        val notification = notifications.buildStatus(
            notifications.status(container.store.world.value, container.engine, container.clock),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(Notifications.STATUS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifications.STATUS_ID, notification)
        }
    }

    companion object {
        /** A warning about the next 30 s is out of date soon: it doesn't stay around. */
        private const val ALERT_GONE_MS = 10_000L

        /** How long a browser may be in front without a word from the extension. */
        private const val BROWSER_SETTLE_MS = 3_000L
        private const val EXTENSION_GRACE_MS = 10_000L

        /** The waits between looks at whose call it is, once a call or the app in front changed. */
        private val CALL_LOOKS_MS = longArrayOf(0, 500, 1_000, 2_000, 4_000)

        /**
         * Android 12+ refuses foreground-service starts from a process that came up in the
         * background (a watchdog job) by throwing
         * `ForegroundServiceStartNotAllowedException`, an [IllegalStateException]. Called from
         * `Application.onCreate`, that used to kill the process before anything ran. Now the
         * start is simply skipped; the next allowed caller (opening the app, boot) brings the
         * service up.
         */
        fun start(context: Context): Boolean {
            val intent = Intent(context, BlockerForegroundService::class.java)
            return try {
                context.startForegroundService(intent)
                true
            } catch (e: IllegalStateException) {
                // Only a refusal while it's down matters: then nothing blocks until the app is opened (S1).
                if (!running) RestartLog(context).refused(System.currentTimeMillis())
                false
            }
        }

        /** The service is up in this process. */
        @Volatile
        var running = false
            private set
    }
}

/** Whether time alone changes what's blocked: limits, schedules, lockdowns and breaks do, so they always tick. */
internal fun needsTicking(world: World): Boolean =
    world.sessions.isNotEmpty() ||
        world.seenSettings.isNotEmpty() || // I57: a loosening from the laptop, waiting here
        world.pendingEdits.isNotEmpty() || world.pendingSettings != null || // I61: due in the morning
        world.pause != null ||
        world.lockdowns.isNotEmpty() || // I69: any block can be held
        world.backgroundSites.isNotEmpty() ||
        world.finishing.isNotEmpty() || // I72: the video's time runs out
        world.blocks.any {
            it.state == BlockState.EARNED || it.mode != BlockMode.HABIT || it.hasLimit || it.blockedHours != null ||
                it.offUntilWall > 0 || it.lockHours != null || // I58: it comes back; I60: its lock begins
                it.followFocus || it.followBed // I76: a focus event or a night begins
        } ||
        world.progress.values.any { it.timerRunning } || world.countsHabitTime() || // I16
        world.focus?.let { it.running || it.resumeAtWall != null } == true // I37: goals reached mid-run, breaks ending

/**
 * What is in front: the app ([pkg]) and, when it is a browser, the site ([site]), as the engine
 * hears them; and [timedSite], the site whose time it is, for the site-time log. That leaves out
 * the block page standing in for a site and a private tab ([Sighting.timed]), as the laptop does
 * (docs/laptop-screen-time.md): the engine still hears them, so a wait timer runs on the block page (I4).
 * [channels]: the site's page's video channels (I71).
 */
internal data class InFront(val pkg: String?, val site: String?, val timedSite: String?, val channels: Set<String> = emptySet()) {
    companion object {
        /** Nothing while the screen is off or locked ([awake] false); a site only while a browser is in front. */
        fun of(pkg: String?, seen: Sighting?, awake: Boolean, isBrowser: (String) -> Boolean): InFront {
            if (!awake) return InFront(null, null, null)
            val site = seen?.host?.takeIf { pkg != null && isBrowser(pkg) }
            return InFront(pkg, site, seen?.takeIf { site != null && it.timed }?.host, seen?.takeIf { site != null }?.channels.orEmpty())
        }
    }
}
