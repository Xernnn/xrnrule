package com.xern.xrnrule.app.web

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import com.xern.xrnrule.domain.ExtensionApi
import com.xern.xrnrule.domain.Sites
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/**
 * When the extension last said a website is in front (`elapsedRealtime`): how the blocker service
 * learns which browser it lives in, the one in front when it speaks (I49). The app's own block
 * page reports too, from whichever browser opened it, the extension's or not, so its reports say
 * nothing about that. Pure, so it can be tested without a phone.
 */
class ExtensionVoice {
    @Volatile
    private var siteAtElapsed: Long? = null

    /** A report of what's in front: [site] if it named a website, [standIn] if the block page sent it. */
    fun report(site: Boolean, standIn: Boolean, atElapsed: Long) {
        if (!standIn) siteAtElapsed = atElapsed.takeIf { site }
    }

    /** Whether the extension's last word was a website, said no earlier than [sinceElapsed]. */
    fun namedSiteSince(sinceElapsed: Long): Boolean = siteAtElapsed?.let { it >= sinceElapsed } == true
}

/**
 * I49: the browsers the extension has spoken from ([ExtensionVoice]), kept in [prefs]: these are
 * never blocked for lacking it. Pure, so it can be tested without a phone.
 */
class ExtensionBrowsers(private val prefs: SharedPreferences) {

    init {
        // Before c445ec4 the block page's own reports named a browser too, so a browser without
        // the extension that had it open a few seconds was learned for good. Nothing saved tells
        // such a one from the real one: the set is forgotten once and learned again from the
        // extension's reports. Until then no browser is blocked for lacking the extension.
        if (prefs.getInt(KEY_LEARNED, 0) < FROM_THE_EXTENSION_ONLY) {
            prefs.edit().remove(KEY_BROWSER).remove(KEY_BROWSERS).putInt(KEY_LEARNED, FROM_THE_EXTENSION_ONLY).apply()
        }
    }

    /** The one it spoke from last. */
    val latest: String? get() = prefs.getString(KEY_BROWSER, null)

    private val all: Set<String> get() = prefs.getStringSet(KEY_BROWSERS, null) ?: setOfNotNull(latest)

    fun learn(browser: String) {
        val all = all
        if (browser != latest || browser !in all) prefs.edit().putString(KEY_BROWSER, browser).putStringSet(KEY_BROWSERS, all + browser).apply()
    }

    /** A browser with no extension, once some browser is known to have one. */
    fun lacksExtension(browser: String): Boolean = all.let { it.isNotEmpty() && browser !in it }

    private companion object {
        const val KEY_BROWSER = "browser"
        const val KEY_BROWSERS = "browsers"

        /** How the saved browsers were learned: 1 (or none saved), from any report; 2, from the extension's own. */
        const val KEY_LEARNED = "browsersLearned"
        const val FROM_THE_EXTENSION_ONLY = 2
    }
}

/**
 * I49 on the phone: how long the extension has been silent with its own browser in front (turned
 * off there, or a private tab it may not run in), added up across returns until it names a site
 * from that browser again. Once [allowanceMs] is used, the browser gets only a few seconds each
 * time it comes in front. Pure, so it can be tested without a phone.
 */
class ExtensionSilence(private val allowanceMs: Long = ALLOWANCE_MS) {
    private var counted = 0L
    private var lastLookAt: Long? = null

    /** A look at [nowElapsed]: whether the extension's browser is in front, a while, with the extension silent. */
    @Synchronized
    fun look(silentInFront: Boolean, nowElapsed: Long) {
        val last = lastLookAt
        // Looks come every few seconds while the screen is on; a longer gap is the screen off.
        if (silentInFront && last != null) counted += (nowElapsed - last).coerceIn(0, MAX_STEP_MS)
        lastLookAt = nowElapsed.takeIf { silentInFront }
    }

    /** The extension named a site from its browser in front: it works there again. */
    @Synchronized
    fun spoke() {
        counted = 0
    }

    /** Whether the silence allowed in front is used up. */
    val spent: Boolean
        @Synchronized get() = counted >= allowanceMs

    companion object {
        const val ALLOWANCE_MS = 2L * 60_000
        const val MAX_STEP_MS = 10_000L
    }
}

/**
 * A site the extension says is in front. [timed]: whether its time is time on that site. Not on
 * the block page standing in for it, nor in a private tab: the engine still hears them (the block
 * page's site runs its wait timer, I4), but time per site leaves them out, as on the laptop
 * (docs/laptop-screen-time.md). [channels]: the video channels the page says it belongs to (I71).
 */
data class Sighting(val host: String, val timed: Boolean = true, val channels: Set<String> = emptySet())

/**
 * The site the xrnrule browser extension (in Quetta) last said is in front, handed from
 * [ExtensionServer] to the blocker service. The extension only speaks from a visible page, every
 * 2.5 s; a page that stops (closed, the browser sent to the background) is forgotten after
 * [FRESH_MS], so a site doesn't linger in front of a different screen.
 */
object SiteSightings : Sightings(SystemClock::elapsedRealtime) {
    const val FRESH_MS = 6_000L
}

/** [SiteSightings], on any clock ([now], as `elapsedRealtime`), so it can be tested without a phone. */
open class Sightings(private val now: () -> Long) {
    private val _current = MutableStateFlow<Sighting?>(null)
    val current: StateFlow<Sighting?> = _current.asStateFlow()

    private val _video = MutableStateFlow<VideoSeen?>(null)

    /** I72: the video the page in front last said is playing, each report anew; gone after [FRESH_MS] without one. */
    val video: StateFlow<VideoSeen?> = _video.asStateFlow()

    private val _playing = MutableStateFlow<Set<String>>(emptySet())

    /** I47: pages playing sound without being in front, screen off included. */
    val playing: StateFlow<Set<String>> = _playing.asStateFlow()
    private val playingAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** A page playing out of sight; it says so again every few seconds while it does. */
    fun reportPlaying(location: String) {
        heard()
        playingAt[location] = lastHeardElapsed
        _playing.value = playingAt.keys.toSet()
    }

    /**
     * `elapsedRealtime` of the extension's last call of any kind. Starts at process start, so a
     * fresh process gives the extension the usual time to check in before calling it silent.
     */
    @Volatile
    var lastHeardElapsed: Long = now()
        private set

    /** Whether the extension has called this process at all. */
    @Volatile
    var everHeard: Boolean = false
        private set

    /** `elapsedRealtime` of the last report of what's in front, and whether it named a website. */
    @Volatile
    var reportedAtElapsed: Long = 0
        private set

    @Volatile
    var lastReportWasSite: Boolean = false
        private set

    /** What the extension itself said last, for telling which browser it lives in. */
    val voice = ExtensionVoice()

    fun heard() {
        lastHeardElapsed = now()
        everHeard = true
    }

    /** The page the extension itself last said is in front, and when: what the served block page can't speak over ([standIn]). */
    @Volatile
    private var signedPage: Pair<String, Long>? = null

    /**
     * The extension asked for the rules. It does so as the served block page opens, which it says
     * nothing of itself: the page it named before may be gone, so that word no longer holds
     * [standIn] back. (It also asks once a minute with the page still there; the page's next
     * report, within 2.5 s, holds it back again.)
     */
    fun rulesAsked() {
        signedPage = null
    }

    /** The site you chose to leave on the block screen, and until when it stays out of front (`elapsedRealtime`). */
    @Volatile
    private var leaving: Leaving? = null

    /** [latest]: however long its tab takes, [site] can be in front again from then. */
    private class Leaving(val site: String, val until: Long, val latest: Long)

    /**
     * The block screen's "Leave this site": the screen goes at once, and the extension's
     * stand-in page for [site] is told to step back, or close its tab, the next time it reports.
     * You stay in the browser, instead of being sent home with the blocked tab still in front.
     */
    fun leave(site: String) {
        val at = now()
        leaving = Leaving(site, at + LEAVE_FIRST_MS, at + LEAVE_WHOLE_MS)
        _current.value = null
        _video.value = null
    }

    /**
     * The extension's report: [host] in front, or null for a page that isn't a website.
     * [standIn]: from its block page, standing in for [host]. [inPrivate]: a page in a private tab
     * (extension 2.3.12 on). [channels] and [video]: what the page in front says it belongs to and
     * plays ([PageFacts]). Returns whether that page should leave (see [leave]).
     */
    fun report(
        host: String?,
        standIn: Boolean,
        inPrivate: Boolean = false,
        channels: Set<String> = emptySet(),
        video: PageVideo? = null,
    ): Boolean {
        heard()
        val at = now()
        voice.report(site = host != null, standIn = standIn, atElapsed = at)
        signedPage = host?.let { it to at }
        return front(host, standIn, timed = !standIn && !inPrivate, channels, video, at)
    }

    /**
     * The block page this app serves, standing in for [site] every second (`/block/beat`). It has no
     * key, so any app on the phone can say the same (I56). It may only keep a site in front that is
     * [blocked] now, and not over the page the extension itself named in the last [SIGNED_MS]:
     * naming another site used to take the one being read out of front, and its minutes stopped
     * counting. Nor does it say the extension is there; only the extension's own signed calls do
     * ([heard]). Returns whether the page should leave (see [leave]).
     */
    fun standIn(site: String?, blocked: Boolean): Boolean {
        if (site == null || !blocked) return false
        val at = now()
        val named = signedPage?.takeIf { (page, since) -> at - since < SIGNED_MS && !sameSite(page, site) }
        if (named != null && !isLeft(site, at)) return false
        return front(site, standIn = true, timed = false, emptySet(), null, at)
    }

    private fun sameSite(a: String, b: String): Boolean =
        Sites.hostOf(a).let { x -> Sites.hostOf(b).let { y -> Sites.matches(x, y) || Sites.matches(y, x) } }

    /** You chose to leave [site] a moment ago ([leave]). */
    private fun isLeft(site: String, at: Long): Boolean =
        leaving?.let { Sites.hostOf(it.site) == Sites.hostOf(site) && at < it.until } == true

    private fun front(host: String?, standIn: Boolean, timed: Boolean, channels: Set<String>, video: PageVideo?, at: Long): Boolean {
        reportedAtElapsed = at
        lastReportWasSite = host != null
        if (host == null || !isLeft(host, at)) {
            _current.value = host?.let { Sighting(it, timed, channels) }
            if (host != null && video != null) {
                _video.value = VideoSeen(host, video.key, at + video.leftMs, at)
            } else if (_video.value?.host != host) {
                _video.value = null
            }
            return false
        }
        // The site doesn't come back in front while its tab steps off it. Each stand-in told to
        // leave starts the wait again, so a step back onto another one for the site leaves too.
        _current.value = null
        _video.value = null
        if (standIn) leaving = leaving?.let { Leaving(it.site, minOf(at + LEAVE_MS, it.latest), it.latest) }
        return standIn
    }

    /**
     * Whether a browser in front means the extension has gone quiet. A website's page reports
     * every 2.5 s, so silence after one is a problem within [SITE_SILENCE_MS]; on any other page
     * the extension only checks in once a minute, so only [EXTENSION_SILENCE_MS] of nothing is.
     */
    fun silent(nowElapsed: Long): Boolean =
        nowElapsed - lastHeardElapsed >= EXTENSION_SILENCE_MS ||
            (lastReportWasSite && nowElapsed - reportedAtElapsed >= SITE_SILENCE_MS)

    /**
     * [expire] every second while there is something to forget, and nothing till then: it used to
     * look all day and night, the screen off too.
     */
    suspend fun expireInTime() {
        while (true) {
            combine(_current, _video, _playing) { page, video, sites -> page != null || video != null || sites.isNotEmpty() }.first { it }
            delay(1_000)
            expire()
        }
    }

    /** Forgets what hasn't been said again for [SiteSightings.FRESH_MS]. */
    fun expire() {
        val at = now()
        if (_current.value != null && at - reportedAtElapsed > SiteSightings.FRESH_MS) _current.value = null
        if (_video.value?.let { at - it.atElapsed > SiteSightings.FRESH_MS } == true) _video.value = null
        if (playingAt.values.removeIf { at - it > SiteSightings.FRESH_MS }) _playing.value = playingAt.keys.toSet()
    }

    private companion object {
        const val SITE_SILENCE_MS = 15_000L

        /** How long the extension's word on the page in front holds against [standIn]: a page says so every 2.5 s. */
        const val SIGNED_MS = 3_000L

        /** How long a site you left stays out of front while its tab steps off it. */
        const val LEAVE_MS = 4_000L

        /** The same from the press: the page may still be greyed out, its block page yet to report. */
        const val LEAVE_FIRST_MS = 9_000L

        /** And at most, however many block pages it steps back onto. */
        const val LEAVE_WHOLE_MS = 30_000L
        const val EXTENSION_SILENCE_MS = 90_000L
    }
}

/**
 * Websites are blocked through the xrnrule extension in the phone's browser, not by reading the
 * screen: nothing here needs Accessibility, which banking apps refuse to run next to, and which
 * Android 17's Advanced Protection takes away. Apps are still blocked through usage access.
 */
interface WebsiteMonitor {
    fun isSupported(): Boolean

    /** Whether the extension has ever called this app. */
    fun isEnabled(context: Context): Boolean

    /** Where to go to set it up: the browser that has (or should have) the extension. */
    fun settingsIntent(): Intent

    /** The extension's version, as it last said. */
    val version: String? get() = null

    /** The version this app was built with, which the home server hands out. */
    val latestVersion: String? get() = null
}

/** Whether the extension is older than the one this app was built with. */
val WebsiteMonitor.outOfDate: Boolean
    get() {
        val have = version ?: return false
        val latest = latestVersion ?: return false
        return ExtensionApi.isOlder(have, latest)
    }

enum class WebsiteTracking { OFF, NOT_RUNNING, ON }

/**
 * [WebsiteTracking.NOT_RUNNING] is the silent failure worth surfacing: the extension has
 * answered before, but a browser was in front lately and it said nothing (turned off, removed,
 * or a browser without it).
 */
fun WebsiteMonitor.tracking(context: Context): WebsiteTracking = when {
    !isEnabled(context) -> WebsiteTracking.OFF
    this is ExtensionWebsiteMonitor && quiet -> WebsiteTracking.NOT_RUNNING
    else -> WebsiteTracking.ON
}

class ExtensionWebsiteMonitor(private val context: Context, wall: () -> Long) : WebsiteMonitor {
    private val prefs = context.getSharedPreferences("extension", Context.MODE_PRIVATE)

    /** I49: how long the extension has been silent in its own browser. */
    val homeSilence = ExtensionSilence()

    /**
     * I56: the keys handed to the extension's browser, in this app's own preferences. Its first
     * call with one is the extension speaking there, as naming a site is: it lands on its own page,
     * which is none, and was covered ten seconds later as a browser without the extension.
     */
    val pairing = PhonePairing(
        context.getSharedPreferences("pairing", Context.MODE_PRIVATE), wall,
        mono = SystemClock::elapsedRealtime, onPaired = homeSilence::spoke,
    )

    /**
     * Pairs the extension (I56): a new key, sent in a link to the extension's browser only (Quetta
     * until it has spoken from another), where the extension takes it.
     */
    fun pairIntent(): Intent {
        val key = pairing.issue()
        return Intent(Intent.ACTION_VIEW, Uri.parse("${ExtensionServer.PAIR_PAGE}#${key.text}"))
            .setPackage(pairingBrowser)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** The browser [pairIntent] goes to. */
    val pairingBrowser: String get() = extensionBrowser ?: QUETTA

    /** Set by the blocker service: a browser has been in front a while and the extension is silent. */
    @Volatile
    var quiet: Boolean = false

    private val browsers = ExtensionBrowsers(prefs)

    /** The browser the extension lives in, learned from which browser is in front when it calls. */
    var extensionBrowser: String?
        get() = browsers.latest
        set(value) {
            if (value != null) browsers.learn(value)
        }

    /** I49: a browser with no extension, once some browser is known to have one. */
    fun lacksExtension(browser: String): Boolean = browsers.lacksExtension(browser)

    /** Whether the extension may run in incognito tabs; null until a version that says has spoken. */
    @Volatile
    var incognitoAllowed: Boolean? = null

    /** Wall time the extension last called, saved at most once a minute. */
    val lastHeardWall: Long get() = prefs.getLong(KEY_HEARD, 0)

    fun onHeard() {
        val now = System.currentTimeMillis()
        if (now - lastHeardWall > 60_000) prefs.edit().putLong(KEY_HEARD, now).apply()
    }

    /** The version the extension last said it is (versions up to 2.1.1 don't say). */
    override val version: String? get() = prefs.getString(KEY_VERSION, null)

    fun onVersion(value: String) {
        if (value.length <= 20 && value != version) prefs.edit().putString(KEY_VERSION, value).apply()
    }

    /** The extension this app was built with: what the home server should be handing out. */
    override val latestVersion: String? by lazy {
        runCatching {
            val text = context.assets.open("web/manifest.json").use { it.readBytes().decodeToString() }
            Regex("\"version\"\\s*:\\s*\"([0-9.]+)\"").find(text)?.groupValues?.get(1)
        }.getOrNull()
    }

    override fun isSupported() = true

    override fun isEnabled(context: Context) = lastHeardWall > 0 || SiteSightings.everHeard

    override fun settingsIntent(): Intent =
        (extensionBrowser ?: QUETTA).let { context.packageManager.getLaunchIntentForPackage(it) }
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Xernnn/xrnrule#the-browser-extension"))

    private companion object {
        const val KEY_HEARD = "heardAt"
        const val KEY_VERSION = "version"
        const val QUETTA = "net.quetta.browser"
    }
}

/** Which apps are web browsers: whatever opens an https link, plus the common ones by name. */
object Browsers {
    private val KNOWN = setOf(
        "com.android.chrome",
        "net.quetta.browser",
        "org.mozilla.firefox",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.sec.android.app.sbrowser",
        "com.opera.browser",
        "com.duckduckgo.mobile.android",
        "com.mi.globalbrowser",
        "com.vivaldi.browser",
    )

    @Volatile
    private var found: Set<String>? = null

    fun isBrowser(context: Context, pkg: String): Boolean = pkg in KNOWN || pkg in all(context)

    @Volatile
    private var full: Pair<Long, Set<String>>? = null

    /**
     * A real browser (I49), for blocking one: [isBrowser] also takes any app that claims every
     * https link, and those can be anything. Looked up again every few minutes, since a browser
     * installed just now is the likeliest one to be tried.
     */
    fun isFullBrowser(context: Context, pkg: String): Boolean {
        if (pkg in KNOWN) return true
        val now = SystemClock.elapsedRealtime()
        val set = full?.takeIf { now - it.first < FULL_TTL_MS }?.second ?: runCatching {
            val intent = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER)
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                .mapTo(mutableSetOf()) { it.activityInfo.packageName }
        }.getOrDefault(emptySet()).also { full = now to it }
        return pkg in set
    }

    private const val FULL_TTL_MS = 5L * 60_000

    private fun all(context: Context): Set<String> = found ?: runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
        context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            .mapTo(mutableSetOf()) { it.activityInfo.packageName }
    }.getOrDefault(emptySet()).also { found = it }
}
