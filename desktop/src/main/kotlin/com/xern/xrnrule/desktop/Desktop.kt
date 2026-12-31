package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.Channels
import com.xern.xrnrule.domain.ShieldPlan
import com.xern.xrnrule.domain.ShieldPort
import com.xern.xrnrule.domain.Sites
import com.xern.xrnrule.domain.VideoNow
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.appliesHere
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * One window as KWin (or Hyprland) reports it: the `.desktop` id when it has one, else its WM
 * class. [title]: Hyprland's; the KWin script doesn't send one, so there it is always "".
 */
data class AppWindow(val appId: String, val resourceClass: String, val pid: Long, val title: String = "")

/**
 * What the KWin script (`desktop/kwin`) calls over D-Bus, and [HyprlandWindows] calls directly. Arguments are strings: a JS number
 * reaches D-Bus as a double, which wouldn't match an `i` argument.
 */
@DBusInterfaceName("com.xern.xrnrule.Desktop")
interface DesktopBus : DBusInterface {
    /** A window came to the front. Answers "block" when KWin should close it. */
    fun Activated(appId: String, resourceClass: String, pid: String): String

    /** A window opened (or the script started and is listing what's open). Answers like [Activated]. */
    fun Added(appId: String, resourceClass: String, pid: String): String

    fun Removed(pid: String)

    /**
     * The window in front is called [title], on coming in front and on every change. Only
     * [HyprlandWindows] says; the KWin script sends no caption.
     */
    fun Titled(title: String)
}

/**
 * Which app and site are "in use" right now, for [BlockEvent.ForegroundChanged]. The active
 * window comes from KWin; the site from the browser extension, which reports the focused tab's
 * host a few times a second while that browser window has focus. The daemon's own block page
 * reports the app or site it is standing in for, so a TIMER that counts "waiting on the block
 * screen" (I4) runs while you wait there. A locked screen is "nothing in use", as on the phone.
 *
 * It also tells [usage] what is in front for screen time, which isn't quite what the engine is
 * told: a block page standing in for a site or an app is the browser, on no site, and so is a
 * private page (docs/laptop-screen-time.md).
 */
class Foreground(private val store: Store, private val browsersFile: File? = null, private val usage: UsageLog? = null) {
    /**
     * I49. The browsers known to have the extension are kept twice, in [browsersFile] and in the
     * world ([World.extensionBrowsers]): with one deleted, a browser whose extension was turned off
     * is still known, and closed once it has been silent long enough.
     */
    val browsers = BrowserWatch(
        known = browsersFile?.takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }?.toSet().orEmpty() +
            store.world.value.extensionBrowsers,
        startedAtMs = store.clock.nowMonotonicMs(),
    )

    @Serializable
    /** [standIn]: the extension's own block page, standing in for the site it blocks (as our block page does). */
    data class Heartbeat(
        val host: String? = null,
        val app: String? = null,
        val focused: Boolean = false,
        val fromBlockPage: Boolean = false,
        val standIn: Boolean = false,
        /** The extension's version (versions up to 2.1.1 don't say). */
        val version: String? = null,
        /** I47: playing sound without being in front. */
        val playing: Boolean = false,
        /** Whether the extension may run in incognito windows, if the browser says. */
        val incognito: Boolean? = null,
        /** This page is in a private window (versions up to 2.3.11 don't say): screen time leaves its site out. */
        val inPrivate: Boolean = false,
        /**
         * I71: the channels of the video in the page, as xrntube marks them. Only a focused page's own
         * beat says, with [video]; null (the extension's beat at a tab switch, or a version up to
         * 2.4.0) says nothing about either.
         */
        val channels: JsonElement? = null,
        /** I72: the video playing in the page, or null when none is. */
        val video: JsonElement? = null,
    )

    @Volatile var active: AppWindow? = null
        set(value) {
            field = value
            // Focus went to an app that isn't a browser: whatever tab was in front no longer is.
            if (value != null && !isBrowser(value.appId) && heartbeat?.fromBlockPage != true) heartbeat = null
            watchFront()
        }

    /**
     * A locked screen is nothing in use, and no browser is in front to close (I49): under the lock
     * a browser may not count its window as focused, and the extension would say so. The silence
     * starts again at unlocking, as after a sleep.
     */
    @Volatile var locked = false
        set(value) {
            field = value
            watchFront()
        }

    /** The window in front is called [title] now ([DesktopBus.Titled]). */
    fun titled(title: String) {
        active = active?.copy(title = title)
    }

    /**
     * The browser in front as I49 watches it: none while the screen is locked, nor while one of a
     * browser's own windows the extension can't see is in front ([isOwnWindow]), in a browser the
     * extension has spoken from. A browser without it is watched whichever of its windows is in front.
     */
    private fun browserInFront(): String? =
        active?.takeUnless { locked || (isOwnWindow(it.title) && it.appId in browsers.known) }?.appId?.takeIf(::isBrowser)

    private fun watchFront() {
        val browser = browserInFront()
        browsers.front(browser, browser != null, store.clock.nowMonotonicMs())
    }

    @Volatile private var heartbeat: Heartbeat? = null
    @Volatile private var heartbeatAtMono = 0L
    /** I47: pages playing sound out of sight, by when each last said so. */
    private val playing = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var playingSent: Set<String> = emptySet()

    /** Whether the extension may run in incognito; null until a version that says has spoken. */
    @Volatile var incognitoAllowed: Boolean? = null
        private set

    /** The version the extension last said it is. */
    @Volatile var extensionVersion: String? = null
        private set
    /** The (app, site) last sent to the engine. */
    var sent: Pair<String?, String?>? = null
        private set
    /** The channels last sent with [sent]. */
    var sentChannels: Set<String> = emptySet()
        private set
    /** The video last sent to the engine (I72). */
    var sentVideo: VideoNow? = null
        private set

    /** I71: the channels the focused page last said, for [channelsHost]. */
    @Volatile private var channels: Set<String> = emptySet()
    @Volatile private var channelsHost: String? = null
    /** I72: the video last said to be playing, and when. */
    @Volatile private var video: VideoNow? = null
    @Volatile private var videoAtMono = 0L
    /** I72: what the engine has already heard of the video in front. */
    private val videos = VideoFollow()

    /**
     * Only a focused page speaks for the foreground. A visible but unfocused one (a second browser
     * window) mustn't overwrite it; when the focused one loses focus, it says so and is dropped.
     */
    fun onHeartbeat(beat: Heartbeat) {
        val now = store.clock.nowMonotonicMs()
        // I49: the extension is there for the window in front only when a page of it speaks from
        // that window, focused ([BrowserWatch.spoke] below), or it says a window it can see has focus
        // ([heardExtension]). Its pages in a window behind beat on, unfocused, while a private window
        // it may not run in, or another profile's, is in front. The block page is ours, not the
        // extension's: it opens in any window, the extension on or off, and kept in front it would
        // keep such a browser open.
        // It stands in for an app only while that app is blocked here (I4). Its address is anyone's
        // to type: for a habit app (I16) it would run that app's timer with the app never opened.
        if (beat.fromBlockPage && beat.app != null && beat.app !in store.world.value.appliedShield.blockedPackages) return
        if (!beat.fromBlockPage && beat.focused && browsers.spoke(now)) {
            val known = browsers.known
            runCatching { browsersFile?.let { writeAtomically(it, known.joinToString("\n")) } }
            runBlocking { store.edit { it.copy(extensionBrowsers = it.extensionBrowsers + known) } }
        }
        if (!beat.fromBlockPage && beat.version != null && beat.version.length <= 20) extensionVersion = beat.version
        if (!beat.fromBlockPage && beat.incognito != null) incognitoAllowed = beat.incognito
        if (beat.playing && !beat.focused) beat.host?.let(Sites::normalizeTarget)?.let { playing[it] = now }
        val current = heartbeat
        if (beat.focused) {
            heartbeat = beat
            heartbeatAtMono = now
            // A focused page's own beat: channels and video, or nothing about them (tab switch / old).
            if (beat.channels != null || beat.video != null) {
                val host = beat.host?.let(Sites::normalizeTarget)
                if (beat.channels != null) {
                    channels = PageFacts.channels(beat.channels)
                    channelsHost = host
                }
                if (beat.video != null) {
                    val pageVideo = PageFacts.video(beat.video)
                    if (host != null && pageVideo != null) {
                        video = VideoNow(pageVideo.key, now + pageVideo.leftMs)
                        videoAtMono = now
                    } else {
                        video = null
                    }
                }
            }
        } else if (current != null && current.host == beat.host && current.app == beat.app) {
            heartbeat = null
        }
        update()
    }

    /**
     * The extension asked for its rules (once a minute), saying whether a window it can see has
     * [focused]: alive for the window in front even where no page of it beats (about:, the new tab
     * page, our block page). Not while no window it can see has focus: a private window it may not
     * run in, or another profile's, is in front (I49). Null: a version up to 2.3.5, which doesn't
     * say.
     */
    fun heardExtension(focused: Boolean? = null) {
        if (focused != false) browsers.heard(store.clock.nowMonotonicMs())
    }

    /** The laptop slept since [sleptAtMono]: no silence of the extension's, nor a fresh start of it (I49). */
    fun woke(sleptAtMono: Long) {
        browsers.woke(sleptAtMono, store.clock.nowMonotonicMs())
    }

    @Synchronized
    fun update() {
        val now = store.clock.nowMonotonicMs()
        playing.values.removeIf { now - it > FRESH_MS }
        if (playing.keys != playingSent) {
            playingSent = playing.keys.toSet()
            store.dispatch(BlockEvent.BackgroundChanged(playingSent)) // I47
        }
        if (video != null && now - videoAtMono > FRESH_MS) video = null
        val beat = heartbeat?.takeIf { it.focused && now - heartbeatAtMono <= FRESH_MS }
        val next: Pair<String?, String?> = when {
            locked -> null to null
            beat?.app != null -> beat.app to null
            beat != null -> (active?.appId ?: "browser") to beat.host?.let(Sites::normalizeTarget)
            else -> active?.appId to null
        }
        val site = next.second
        val nextChannels = when {
            locked || site == null || site != channelsHost || !Channels.onVideoSite(site) -> emptySet()
            else -> channels
        }
        if (next != sent || nextChannels != sentChannels) {
            sent = next
            sentChannels = nextChannels
            store.dispatch(BlockEvent.ForegroundChanged(next.first, site, nextChannels))
        }
        // I72: after the front, and only when the key changed, its end moved >5 s, or it went.
        val seen = video?.takeIf { site != null && channelsHost == site && now - videoAtMono <= FRESH_MS }
        videos.next(seen, site, now)?.let { event ->
            sentVideo = event.video
            store.dispatch(event)
        }
        usage?.let { log ->
            val (app, siteInUse) = inUse(beat)
            log.show(app, siteInUse)
        }
    }

    /**
     * What is in use for screen time: the window in front (the browser while a block page stands
     * in for an app), and the site of the focused page, unless that page is a block page or private.
     */
    private fun inUse(beat: Heartbeat?): Pair<String?, String?> {
        if (locked) return null to null
        val app = active?.appId?.takeIf { it.isNotEmpty() } ?: if (beat != null) "browser" else null
        val site = beat?.takeIf { !it.fromBlockPage && !it.standIn && !it.inPrivate && it.app == null }?.host?.let(Sites::normalizeTarget)
        return app to site
    }

    /** How long the extension has been silent in the browser in front, one known to have it; null without one there. */
    fun silentInFront(): Long? =
        browserInFront()?.takeIf { it in browsers.known }?.let { browsers.silentFor(store.clock.nowMonotonicMs()) }

    /** A browser is in front but the extension has gone quiet for it: website blocking isn't working. */
    fun extensionMissing(): Boolean =
        browserInFront() != null && browsers.silentFor(store.clock.nowMonotonicMs()) > EXTENSION_SILENCE_MS

    companion object {
        const val FRESH_MS = 6_000L

        /** The extension asks for its rules once a minute, even on a page where it can't run. */
        const val EXTENSION_SILENCE_MS = 75_000L

        /** Browsers, as a word of their app id. */
        val BROWSERS = setOf(
            "helium", "chrome", "chromium", "brave", "vivaldi", "edge", "opera", "firefox", "firefoxdeveloperedition",
            "zen", "librewolf", "floorp", "thorium",
        )

        /**
         * A word of [appId] (split at `.`, `-`, `_`) is a browser's name: `app.zen_browser.zen`,
         * `org.chromium.Chromium`. Never part of a word, which would take zenity (Steam's prompts)
         * for Zen and close it after 10 s as a browser without the extension (I49). Or its desktop
         * entry, among [apps], says it's a web browser: Epiphany, qutebrowser, Falkon, Waterfox,
         * Mullvad and Tor Browser, any of them a `flatpak install --user` away, have none of those
         * words, and with a fresh profile, no extension, every site block was gone in them.
         */
        fun isBrowser(appId: String, apps: () -> List<DesktopApps.App> = DesktopApps::all): Boolean =
            appId.lowercase().split(NOT_A_WORD).any { it in BROWSERS } ||
                apps().any { it.browser && (it.id == appId || it.wmClass == appId) }

        /**
         * A browser's own window that the extension can't list, by its title: Picture-in-Picture
         * ("Picture-in-Picture" in Firefox and Zen, "Picture in picture" in Chromium) and an
         * undocked DevTools ("Developer Tools — …" in Firefox and Zen, "DevTools - …" in
         * Chromium), in English. No page of the extension is focused there and it sees no focused
         * window of its own, so kept in front (clicked to pause a video) the browser was taken for
         * one with the extension off and closed mid-video (I49). In front, it is no browser in
         * front. That opens nothing new: any other app in front already stops that clock, with the
         * extension on or off, and with it on, its page behind still counts a video playing (I47).
         */
        fun isOwnWindow(title: String): Boolean =
            title == "Picture-in-Picture" || title == "Picture in picture" ||
                title == "Developer Tools" || FIREFOX_DEVTOOLS.matches(title) || CHROMIUM_DEVTOOLS.matches(title)

        /**
         * The whole title of Firefox's and Zen's DevTools: "Developer Tools — [page title — ]address".
         * A page's window has the browser's name last ("… — Zen Browser"), which is no address, so a
         * page titled "Developer Tools — …" is no such window.
         */
        private val FIREFOX_DEVTOOLS = Regex("Developer Tools — (.+ — )?[a-z][a-z0-9+.-]*:\\S*")

        /** Chromium's: "DevTools - address", nothing after it; a page's window has " - Chromium" (its name) after the title. */
        private val CHROMIUM_DEVTOOLS = Regex("DevTools - \\S+")

        private val NOT_A_WORD = Regex("[^a-z0-9]+")
    }
}

/**
 * The laptop's shield: blocked apps are closed through the compositor's [WindowSystem] (and their process stopped if the
 * window doesn't go); blocked sites are the extension's job (it asks for the rule list, `/ext/rules`).
 */
class Enforcer(
    private val store: Store,
    private val notifier: Notifier,
    private val config: Config,
    /** How long a closed window has to go before its process is stopped. */
    private val trayGraceMs: Long = 4_000,
    /** When process [pid] started, or null if there's none: a process id comes round again. */
    private val startOf: (pid: Long) -> Instant? = { pid -> ProcessHandle.of(pid).flatMap { it.info().startInstant() }.orElse(null) },
) : ShieldPort, DesktopBus {
    /**
     * The apps each process has windows of. One process can show several: Chromium and the web
     * apps it opens (Omarchy's YouTube), each with an id of its own.
     */
    private val windows = ConcurrentHashMap<Long, Set<String>>()

    /**
     * When each process in [windows] started. A process whose windows went unseen (the window
     * system away when it closed) leaves its id here, and a process started since may have it:
     * only the one that showed the windows is stopped.
     */
    private val started = ConcurrentHashMap<Long, Instant>()
    lateinit var foreground: Foreground

    /** Who reports windows and closes them: KWin's script, or Hyprland's sockets. */
    var windowSystem: WindowSystem = KWin

    /** When the window system last reported in (the name is from when it could only be KWin). */
    @Volatile var kwinSeenAtMs = 0L
        private set

    /** The window system is there and watching, even with no window open yet. */
    fun reported() {
        kwinSeenAtMs = System.currentTimeMillis()
    }

    private fun plan(): ShieldPlan = store.world.value.appliedShield

    fun isAppBlocked(appId: String): Boolean = appId in plan().blockedPackages

    /** Runs inside the store's lock (I7), so the slow part goes to [worker]. */
    override fun apply(plan: ShieldPlan) {
        // Unlocks ending, lockdowns and schedules starting: close what just became blocked.
        val doomed = windows.filterValues { apps -> apps.any { it in plan.blockedPackages } }
        if (doomed.isEmpty()) return
        val starts = doomed.keys.associateWith { started[it] } // its windows closing forgets them
        worker.execute {
            val ids = doomed.values.flatten().filterTo(mutableSetOf()) { it in plan.blockedPackages }
            val had = windowSystem.closeWindowsOf(ids)
            // A browser outlives the web apps it showed: one closed earlier has nothing to say. An
            // app in the tray has no window either, but its process goes, so that one is said.
            val stopping = toStop(doomed, plan.blockedPackages).flatMapTo(mutableSetOf()) { doomed.getValue(it) }
            ids.filter { had == null || it in had || it in stopping }.forEach { notifier.blocked(it) }
            Thread.sleep(trayGraceMs)
            // Closing a window may only hide it to the tray (Steam, Discord): then stop the process.
            val shown = doomed.mapValues { (pid, apps) -> apps + windows[pid].orEmpty() }
            for (pid in toStop(shown, plan().blockedPackages)) {
                if (startOf(pid).let { it == null || it != starts[pid] }) continue // another process by now
                ProcessHandle.of(pid).ifPresent { if (it.isAlive) it.destroy() }
            }
        }
    }

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "enforcer").apply { isDaemon = true } }

    private fun seen(appId: String, resourceClass: String, pid: String): AppWindow? {
        reported()
        val id = DesktopApps.resolve(appId, resourceClass) ?: return null
        val w = AppWindow(id, resourceClass, pid.toLongOrNull() ?: 0)
        if (w.pid > 0) {
            val start = startOf(w.pid)
            // The id of a process that went unseen, now another one's: what it showed was the other's.
            if (start != null && started.put(w.pid, start).let { it != null && it != start }) windows.remove(w.pid)
            windows.merge(w.pid, setOf(id)) { apps, new -> apps + new }
        }
        return w
    }

    override fun Activated(appId: String, resourceClass: String, pid: String): String {
        val w = seen(appId, resourceClass, pid)
        foreground.active = w
        foreground.update()
        return verdict(w)
    }

    override fun Added(appId: String, resourceClass: String, pid: String): String = verdict(seen(appId, resourceClass, pid))

    override fun Removed(pid: String) {
        pid.toLongOrNull()?.let {
            windows.remove(it)
            started.remove(it)
        }
    }

    override fun Titled(title: String) {
        foreground.titled(title)
        foreground.update()
    }

    private fun verdict(w: AppWindow?): String {
        if (w == null || !isAppBlocked(w.appId)) return "ok"
        notifier.blocked(w.appId)
        return "block"
    }

    override fun getObjectPath(): String = OBJECT_PATH

    companion object {
        const val BUS_NAME = "com.xern.xrnrule"
        const val OBJECT_PATH = "/Desktop"

        /**
         * The processes to stop once their blocked windows were closed, out of the apps each
         * showed: only those showing nothing but blocked apps. One that also shows an app that
         * isn't blocked is that app too: stopping a browser to close its blocked web app would
         * close every other window of it.
         */
        fun toStop(shown: Map<Long, Set<String>>, blocked: Set<String>): Set<Long> =
            shown.filterValues { apps -> apps.isNotEmpty() && apps.all { it in blocked } }.keys
    }
}

/** Talking to KWin: export [DesktopBus] for our script, and run one-off scripts to close windows. */
object KWin : WindowSystem {
    private var connection: DBusConnection? = null

    override val name = "kwin"

    /** Exports [DesktopBus] and restarts our script, so it lists the open windows again. */
    override fun start(bus: DesktopBus, connected: () -> Unit): Boolean = export(bus).also { if (it) reloadScript() }

    fun export(bus: DesktopBus): Boolean = try {
        val conn = DBusConnectionBuilder.forSessionBus().build()
        conn.requestBusName(Enforcer.BUS_NAME)
        conn.exportObject(Enforcer.OBJECT_PATH, bus)
        connection = conn
        true
    } catch (e: Exception) {
        System.err.println("D-Bus unavailable, desktop apps won't be blocked: $e")
        false
    }

    /** Restarts our KWin script so it lists the open windows again (we may be newer than it). */
    fun reloadScript() {
        qdbus("org.kde.KWin", "/Scripting", "org.kde.kwin.Scripting.unloadScript", "xrnrule")
        qdbus("org.kde.KWin", "/KWin", "org.kde.KWin.reconfigure")
    }

    override fun closeWindowsOf(appIds: Set<String>): Set<String>? {
        if (appIds.isEmpty()) return emptySet()
        // As JSON strings, which are JS strings: quotes, backslashes and control characters all escaped.
        val list = appIds.joinToString(",") { json.encodeToString(String.serializer(), it) }
        val script = File.createTempFile("xrnrule-close", ".js")
        script.writeText(
            """
            const ids = [$list];
            for (const w of workspace.windowList()) {
                const id = (w.desktopFileName || "").replace(/\.desktop${'$'}/, "");
                const cls = (w.resourceClass || "").toString().toLowerCase();
                if (ids.includes(id) || ids.some(x => x.toLowerCase() === cls)) w.closeWindow();
            }
            """.trimIndent(),
        )
        val name = "xrnrule-close-${System.nanoTime()}"
        val id = qdbus("org.kde.KWin", "/Scripting", "org.kde.kwin.Scripting.loadScript", script.path, name)?.trim()
        if (id != null && id.toIntOrNull() != null && id.toInt() >= 0) {
            qdbus("org.kde.KWin", "/Scripting/Script$id", "org.kde.kwin.Script.run")
            Thread.sleep(300)
        }
        qdbus("org.kde.KWin", "/Scripting", "org.kde.kwin.Scripting.unloadScript", name)
        script.delete()
        return null // KWin's script can't answer
    }

    private fun qdbus(vararg args: String): String? = try {
        val p = ProcessBuilder(listOf("qdbus6") + args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0) out else null
    } catch (_: Exception) {
        null
    }

    /** Whether the screen locker is up (KDE's, through the freedesktop ScreenSaver interface). */
    override fun screenLocked(): Boolean =
        qdbus("org.freedesktop.ScreenSaver", "/ScreenSaver", "org.freedesktop.ScreenSaver.GetActive")?.trim() == "true"
}

/** Installed desktop apps, from `.desktop` files, for the local page and to name windows. */
object DesktopApps {
    /** [icon]: its entry's `Icon=`, a name in the icon themes or a file ([LaptopAppIcons]); not for the page. */
    @Serializable
    data class App(
        val id: String,
        val name: String,
        val wmClass: String? = null,
        @Transient val icon: String? = null,
        /** Its entry's `Categories=` has `WebBrowser`: a browser, whatever it's called (I49). */
        @Transient val browser: Boolean = false,
        /** They name one of [TOOLS]: work's own, whose hours say nothing about a limit. */
        @Transient val tool: Boolean = false,
    )

    /** The kinds of app (`Categories=`) no limit is suggested on: a terminal, an editor, an office suite, the system's own. */
    private val TOOLS = setOf("TerminalEmulator", "Development", "IDE", "TextEditor", "Office", "Settings", "System")

    private val home = System.getProperty("user.home")
    private val dirs = listOf(
        "/usr/share/applications",
        "/usr/local/share/applications",
        "/var/lib/flatpak/exports/share/applications",
        "$home/.local/share/flatpak/exports/share/applications",
        "$home/.local/share/applications",
    ).map(::File)

    @Volatile private var cache: Pair<Long, List<App>>? = null

    fun all(): List<App> {
        cache?.let { (at, apps) -> if (System.currentTimeMillis() - at < 60_000) return apps }
        val apps = scan(dirs)
        cache = System.currentTimeMillis() to apps
        return apps
    }

    /** The apps whose `.desktop` files are in [dirs], by name; a later dir's file wins over an earlier one's. */
    fun scan(dirs: List<File>): List<App> {
        val found = LinkedHashMap<String, App>()
        for (dir in dirs) {
            dir.listFiles { f -> f.name.endsWith(".desktop") }?.forEach { f ->
                parse(f)?.let { found[it.id] = it } // later dirs (the user's own) win
            }
        }
        return found.values.sortedBy { it.name.lowercase() }
    }

    private fun parse(f: File): App? {
        // A link left behind by an uninstalled app, a directory, a file we may not read: no app,
        // and not the end of the list, which names every window the daemon is told about.
        if (!f.isFile) return null
        val lines = try {
            f.readLines()
        } catch (_: IOException) {
            return null
        }
        var inEntry = false
        var name: String? = null
        var wmClass: String? = null
        var icon: String? = null
        var hidden = false
        var browser = false
        var tool = false
        var type: String? = null
        for (line in lines) {
            if (line.startsWith("[")) {
                inEntry = line.trim() == "[Desktop Entry]"
                continue
            }
            if (!inEntry) continue
            val key = line.substringBefore('=').trim()
            val value = line.substringAfter('=', "").trim()
            when (key) {
                "Name" -> name = value
                "StartupWMClass" -> wmClass = value
                "Icon" -> icon = value.takeIf { it.isNotEmpty() }
                "NoDisplay", "Hidden" -> if (value == "true") hidden = true
                "Type" -> type = value
                "Categories" -> value.split(';').map { it.trim() }.let { kinds ->
                    browser = "WebBrowser" in kinds
                    tool = kinds.any { it in TOOLS } && "Game" !in kinds
                }
            }
        }
        if (hidden || type != "Application" || name == null) return null
        return App(f.name.removeSuffix(".desktop"), name, wmClass, icon, browser, tool)
    }

    /** The id we block by: the window's `.desktop` id, else the app whose WM class it has, else the class. */
    fun resolve(desktopFileName: String, resourceClass: String): String? {
        val id = desktopFileName.removeSuffix(".desktop")
        if (id.isNotEmpty()) return id
        if (resourceClass.isEmpty()) return null
        return all().firstOrNull { it.wmClass.equals(resourceClass, ignoreCase = true) }?.id ?: resourceClass.lowercase()
    }

    fun name(id: String): String = all().firstOrNull { it.id == id }?.name ?: id

    /** Whether [id] is a tool ([App.tool]), or one of Omarchy's own windows, terminals under names of their own with no entry. */
    fun isTool(id: String): Boolean = id.startsWith("org.omarchy.") || all().any { it.id == id && it.tool }

    /** The icon [id]'s entry names, or null when it has no entry or names none. */
    fun iconOf(id: String): String? = all().firstOrNull { it.id == id }?.icon
}

/** Whether [block] has anything to lock on this laptop: the end of a phone game's unlock isn't news here. */
fun World.locksOnLaptop(block: Block): Boolean =
    appliesHere(block) && (block.hasSites || block.targetDesktopApps.isNotEmpty())

/**
 * What a focused page's heartbeat says besides its site: the channels it belongs to (I71) and the
 * video playing in it (I72). An extension from before them sends neither. Read leniently: a field
 * that makes no sense is left out, never the heartbeat.
 */
object PageFacts {
    const val MAX_CHANNELS = 8
    const val MAX_CHANNEL_CHARS = 64
    const val MAX_KEY_CHARS = 300
    const val MAX_LEFT_MS = 12L * 60 * 60 * 1000

    fun channels(raw: JsonElement?): Set<String> {
        val list = raw as? JsonArray ?: return emptySet()
        if (list.size > MAX_CHANNELS) return emptySet()
        return list.mapNotNullTo(LinkedHashSet()) { e ->
            (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length <= MAX_CHANNEL_CHARS }?.let(Channels::key)
        }
    }

    fun video(raw: JsonElement?): PageVideo? {
        val o = raw as? JsonObject ?: return null
        val key = (o["key"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() && it.length <= MAX_KEY_CHARS } ?: return null
        val left = (o["leftMs"] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull ?: return null
        if (!left.isFinite() || left < 0 || left > MAX_LEFT_MS) return null
        return PageVideo(key, left.toLong())
    }
}

/** I72: the video a page in front says is playing. */
data class PageVideo(val key: String, val leftMs: Long)

/**
 * I72: what the engine hears of the video in front, after [BlockEvent.ForegroundChanged] for the
 * same front: again only when it's another video, its end moved more than [MOVE_MS], or it went.
 */
class VideoFollow {
    private var told: VideoNow? = null
    private var toldSite: String? = null

    fun next(seen: VideoNow?, site: String?, nowMono: Long): BlockEvent.VideoChanged? {
        if (site != toldSite) {
            toldSite = site
            told = null
        }
        val now = seen?.takeIf { site != null }
        val last = told
        if (now == null) {
            if (last == null) return null
            told = null
            return BlockEvent.VideoChanged(null)
        }
        if (last != null && last.key == now.key && abs(last.endsAtMonotonic - now.endsAtMonotonic) <= MOVE_MS) return null
        told = now
        return BlockEvent.VideoChanged(now)
    }

    companion object {
        const val MOVE_MS = 5_000L
    }
}

/**
 * The phone can't say it has stopped, so the laptop watches for it: the server notes every device
 * that reaches it, and the phone's service checks in whenever the phone is used.
 */
object PhoneWatch {
    /** Longer than a night with the phone asleep. */
    const val QUIET_MS = 12 * 60 * 60_000L
    const val CHECK_MS = 10 * 60_000L

    /** The phone's last check-in out of a `GET /devices` answer, or null if there's none. */
    fun seen(body: String): Long? = runCatching {
        (Json.parseToJsonElement(body) as? JsonObject)?.get("phone")?.jsonPrimitive?.longOrNull
    }.getOrNull()

    /**
     * How long the phone has been quiet, or null while it's fine. An old answer says nothing: a
     * laptop that just woke up mustn't blame the phone for what it missed while asleep.
     */
    fun quietMs(seenWall: Long?, askedWall: Long, nowWall: Long): Long? {
        if (seenWall == null || nowWall - askedWall > 2 * CHECK_MS) return null
        return (nowWall - seenWall).takeIf { it >= QUIET_MS }
    }

    fun text(quietMs: Long): String =
        "It hasn't reached your home server for ${quietMs / 3_600_000} hours, so xrnrule may have stopped there. Open it on the phone."
}

/**
 * At most one popup of a kind in [everyMs]. The engine's warnings fire on every tick, so anything
 * reaching the desktop without this would stack up a popup a second.
 */
class PopupLimit(private val everyMs: Long = 10 * 60_000L) {
    private val last = ConcurrentHashMap<String, Long>()

    fun allows(kind: String, now: Long): Boolean {
        var allowed = false
        last.compute(kind) { _, shown ->
            if (shown != null && now - shown < everyMs) shown else now.also { allowed = true }
        }
        return allowed
    }
}

/** Desktop notifications (`notify-send`), and the block page in the browser. */
open class Notifier(private val config: Config, private val limit: PopupLimit = PopupLimit()) {
    private val lastShown = ConcurrentHashMap<String, Long>()

    /** The popup on screen: the next one takes its place rather than stacking on it. */
    @Volatile private var onScreen: String? = null

    /**
     * Gone by itself after 10 s, at normal urgency because Plasma keeps a critical one up until it's
     * dismissed. [urgent] only leaves it in the notification history, for what shouldn't be missed.
     */
    open fun notify(title: String, body: String, urgent: Boolean = false) {
        if (!limit.allows(title, System.currentTimeMillis())) return
        val command = mutableListOf("notify-send", "-a", "xrnrule", "-i", "changes-prevent", "-t", "$POPUP_MS", "-p")
        if (!urgent) command += "-e"
        onScreen?.let { command += listOf("-r", it) }
        try {
            val process = ProcessBuilder(command + listOf("--", title, body)).redirectErrorStream(true).start()
            thread(isDaemon = true) {
                val id = process.inputStream.bufferedReader().use { it.readText() }.trim()
                if (id.toIntOrNull() != null) onScreen = id
            }
        } catch (_: Exception) {
            // no notification daemon: the block still holds
        }
    }

    /** Opens [url] in the default browser: the pairing page (I56), whose key goes there and nowhere else. */
    open fun openInBrowser(url: String) {
        ProcessBuilder("xdg-open", url).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    }

    /** A blocked app was closed: the block page says why (at most once a minute per app), else a popup does. */
    open fun blocked(appId: String) {
        val now = System.currentTimeMillis()
        val last = lastShown.put(appId, now)
        if (last != null && now - last < 60_000) return
        if (config.openBlockPage) {
            run("xdg-open", "${config.localUrl}/block?app=" + URLEncoder.encode(appId, Charsets.UTF_8))
        } else {
            notify("${DesktopApps.name(appId)} is blocked", "Open the block page to see what unlocks it.")
        }
    }

    private fun run(vararg cmd: String) {
        try {
            ProcessBuilder(*cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        } catch (_: Exception) {
            // no browser: the block still holds
        }
    }

    private companion object {
        const val POPUP_MS = 10_000
    }
}
