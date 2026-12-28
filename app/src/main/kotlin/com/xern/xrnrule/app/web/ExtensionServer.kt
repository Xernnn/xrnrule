package com.xern.xrnrule.app.web

import android.content.res.AssetManager
import android.os.SystemClock
import com.xern.xrnrule.app.data.SiteIconCache
import com.xern.xrnrule.app.data.WorldStore
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.ExtensionApi
import com.xern.xrnrule.domain.ExtensionPairing
import com.xern.xrnrule.domain.Icons
import com.xern.xrnrule.domain.Sites
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The browser extension's door on the phone: Quetta's xrnrule extension calls
 * `http://127.0.0.1:47321` exactly as the laptop's calls the daemon ([ExtensionApi]). It says
 * which site is in front ([SiteSightings], read by the blocker service) and hears back whether
 * it's blocked and what's left. The phone's block screen stays the overlay; a blocked tab only
 * turns into a stand-in page, which the overlay's "Leave" steps off (`leave`). That page is the
 * extension's own (`extension/block.*`, copied into the APK), served here at [BLOCK_PAGE]:
 * Quetta won't open an extension page for a link that came from another app, or for a tab it
 * restores, and shows its own error page instead.
 *
 * Loopback only. A write needs an `X-Xrnrule` header, which a web page can't add without a CORS
 * preflight this never approves, and the Host must be this address (DNS rebinding). Other apps
 * on the phone can still call it, so the extension's door (`/ext/…`) takes only calls signed with
 * the key this app handed to the extension's browser ([PhonePairing], I56): another app is told
 * nothing and counts for nothing there. The served block page reports on a door of its own
 * (`/block/beat`), standing in for its site while that is blocked and never for the extension
 * ([Sightings.standIn]). Nothing anyone sends may
 * crash the app (see [handle]), and the extension only follows a block page on this address, so
 * an app that took the port while xrnrule was down couldn't send blocked sites anywhere else.
 */
class ExtensionServer(
    private val store: WorldStore,
    private val websites: ExtensionWebsiteMonitor,
    private val assets: AssetManager,
    private val scope: CoroutineScope,
    private val siteIcons: SiteIconCache? = null,
) {
    @Serializable
    private data class Heartbeat(
        val host: String? = null,
        val focused: Boolean = false,
        val standIn: Boolean = false,
        val version: String? = null,
        /** I47: playing sound without being in front. */
        val playing: Boolean = false,
        /** Whether the extension is allowed in incognito tabs, if the browser says. */
        val incognito: Boolean? = null,
        /** This page is in a private tab (versions up to 2.3.11 don't say): time per site leaves it out. */
        val inPrivate: Boolean = false,
        /** I71, I72: a focused page's channels and video, as [PageFacts] reads them. */
        val channels: JsonElement? = null,
        val video: JsonElement? = null,
    )

    private class Reply(val code: Int, val type: String, val body: ByteArray) {
        constructor(code: Int, text: String) :
            this(code, if (text.startsWith("{")) "application/json" else "text/plain; charset=utf-8", text.encodeToByteArray())
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    /** Three at a time and a short queue: a flood of connections is turned away, not piled up. */
    private val workers = ThreadPoolExecutor(3, 3, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32)) { r ->
        Thread(r, "extension-http").apply { isDaemon = true }
    }

    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        thread(name = "extension-server", isDaemon = true) { serve() }
        scope.launch {
            while (true) {
                SiteSightings.expire()
                delay(1_000)
            }
        }
    }

    private fun serve() {
        while (true) {
            // Someone else may hold the port for a moment (a reinstall's old process, adb reverse): retry.
            val server = try {
                ServerSocket().apply {
                    reuseAddress = true
                    // IPv4 on purpose: Android's getLoopbackAddress() is ::1, and the extension calls 127.0.0.1.
                    bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), PORT), 16)
                }
            } catch (_: IOException) {
                Thread.sleep(RETRY_MS)
                continue
            }
            server.use {
                while (true) {
                    val client = try {
                        it.accept()
                    } catch (_: IOException) {
                        break
                    }
                    try {
                        workers.execute { handle(client) }
                    } catch (_: RejectedExecutionException) {
                        client.close()
                    }
                }
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 5_000
                // Whoever calls gets one request's worth of time and headers: any app on the phone
                // can connect, and there are only three workers.
                val deadline = SystemClock.elapsedRealtime() + REQUEST_MS
                val input = BufferedInputStream(s.getInputStream())
                val request = readLine(input, deadline)?.split(' ') ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input, deadline) ?: return
                    if (line.isEmpty()) break
                    if (headers.size >= MAX_HEADERS) return
                    headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':', "").trim()
                }
                val length = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY) ?: 0
                val body = ByteArray(length).also { buf ->
                    var read = 0
                    while (read < length) {
                        if (SystemClock.elapsedRealtime() > deadline) return
                        val n = input.read(buf, read, length - read)
                        if (n < 0) break
                        read += n
                    }
                }.decodeToString()
                val reply = route(request.getOrNull(0).orEmpty(), request.getOrNull(1).orEmpty(), headers, body)
                val head = "HTTP/1.1 ${reply.code} ${if (reply.code == 200) "OK" else "Error"}\r\n" +
                    "Content-Type: ${reply.type}\r\nContent-Length: ${reply.body.size}\r\n" +
                    "Cache-Control: no-store\r\n$SECURITY_HEADERS" + "Connection: close\r\n\r\n"
                s.getOutputStream().apply {
                    write(head.encodeToByteArray())
                    write(reply.body)
                    flush()
                }
            } catch (_: IOException) {
                // The page went away mid-request: nothing to answer.
            } catch (_: RuntimeException) {
                // A request we can't make sense of. Nothing may escape this thread: an uncaught
                // exception on any thread takes the whole app, and every block with it, down.
            } catch (_: StackOverflowError) {
                // One nested, or repeated, deeper than reading it has room for: the same.
            }
        }
    }

    private fun route(method: String, target: String, headers: Map<String, String>, body: String): Reply {
        val path = target.substringBefore('?')
        refusal(method, path, headers)?.let { return Reply(403, it) }
        val query = target.substringAfter('?', "").split('&').filter { '=' in it }.associate {
            decode(it.substringBefore('=')) to decode(it.substringAfter('='))
        }
        val caller = caller(method, target, headers, body, websites.pairing)
        if (caller == ExtensionPairing.Caller.NotPaired) return Reply(401, NOT_PAIRED)
        if (caller != null) {
            SiteSightings.heard()
            websites.onHeard()
        }
        return when {
            method == "POST" && path == "/ext/heartbeat" -> {
                val beat = runCatching { json.decodeFromString(Heartbeat.serializer(), body) }.getOrNull()
                    ?: return Reply(400, "bad heartbeat")
                val location = beat.host?.let(Sites::normalizeTarget)
                val leave = if (beat.playing && !beat.focused && location != null) {
                    SiteSightings.reportPlaying(location)
                    false
                } else {
                    val page = beat.focused && !beat.standIn
                    SiteSightings.report(
                        location, beat.standIn, beat.inPrivate,
                        channels = if (page) PageFacts.channels(beat.channels) else emptySet(),
                        video = if (page) PageFacts.video(beat.video) else null,
                    )
                }
                beat.version?.let(websites::onVersion)
                beat.incognito?.let { websites.incognitoAllowed = it }
                val verdict = verdict(beat.host)
                val icon = !verdict.blocked && Icons.siteAt(beat.host, store.world.value.blocks)?.let { siteIcons?.lacks(it) } == true
                Reply(200, encode(verdict.copy(leave = leave, icon = icon)))
            }
            // The logo a tab shows, for a site that gives this app none.
            method == "POST" && path == "/ext/icon" -> {
                val sent = runCatching { json.decodeFromString(ExtensionApi.TabIcon.serializer(), body) }.getOrNull()
                    ?: return Reply(400, "bad icon")
                val host = Icons.siteAt(sent.host, store.world.value.blocks)
                val png = Icons.ofTab(sent.png)
                if (host != null && png != null) siteIcons?.give(host, png)
                Reply(200, "{}")
            }
            // The served block page, standing in for its site: never the extension (no key; I56).
            method == "POST" && path == "/block/beat" -> {
                val beat = runCatching { json.decodeFromString(Heartbeat.serializer(), body) }.getOrNull()
                    ?: return Reply(400, "bad heartbeat")
                Reply(200, encode(standIn(SiteSightings, store.engine, store.world.value, store.clock, beat.host)))
            }
            // The extension trying the key it found in the pairing link: only one this app handed out will do.
            method == "GET" && path == "/ext/pair" ->
                if ((caller as? ExtensionPairing.Caller.Extension)?.keyId == null) Reply(401, NOT_PAIRED) else Reply(200, """{"paired":true}""")
            // Where the pairing link lands; the extension takes the key from the address and moves on.
            method == "GET" && path == "/pair" -> Reply(200, "xrnrule")
            method == "GET" && path == "/ext/check" -> Reply(200, encode(verdict(query["host"])))
            method == "GET" && path == "/ext/rules" -> {
                SiteSightings.rulesAsked()
                Reply(200, json.encodeToString(ExtensionApi.SiteRules.serializer(), ExtensionApi.rules(store.world.value, BLOCK_PAGE)))
            }
            method == "GET" && path in PAGE_FILES -> PAGE_FILES.getValue(path).let { (file, type) -> asset(file, type) }
            else -> Reply(404, "not found")
        }
    }

    private fun asset(file: String, type: String): Reply =
        runCatching { Reply(200, type, assets.open(file).use { it.readBytes() }) }.getOrElse { Reply(404, "not found") }

    private fun verdict(host: String?): ExtensionApi.SiteVerdict =
        ExtensionApi.verdict(store.engine, store.world.value, host, store.clock, page = BLOCK_PAGE)

    private fun encode(verdict: ExtensionApi.SiteVerdict): String =
        json.encodeToString(ExtensionApi.SiteVerdict.serializer(), verdict)

    /** A query parameter as sent; a broken escape ("%" at the end, "%zz") reads as nothing. */
    private fun decode(raw: String): String = try {
        URLDecoder.decode(raw, "UTF-8")
    } catch (_: IllegalArgumentException) {
        ""
    }

    /** One CRLF- (or LF-) terminated header line, or null at the end of the stream. */
    private fun readLine(input: InputStream, deadline: Long): String? {
        val out = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (out.isEmpty()) null else out.toString()
            if (c == '\n'.code) return out.toString().trimEnd('\r')
            if (out.length > 8_192) throw IOException("header line too long")
            if (SystemClock.elapsedRealtime() > deadline) throw IOException("too slow")
            out.append(c.toChar())
        }
    }

    companion object {
        /** The laptop daemon's port too, so the extension needs no setting on either. */
        const val PORT = 47321

        /**
         * Why a request is refused before it is routed, or null. A site that points its own name
         * at 127.0.0.1 (DNS rebinding) sends that name as Host. Every write needs X-Xrnrule, which a
         * page can't send without a preflight we never approve, and so does every call to the
         * extension's door, as on the laptop.
         */
        internal fun refusal(method: String, path: String, headers: Map<String, String>): String? {
            val host = headers["host"]
            return when {
                host != "127.0.0.1:$PORT" && host != "localhost:$PORT" -> "wrong host"
                method == "OPTIONS" -> "no" // never approve a cross-origin preflight
                (method == "POST" || path.startsWith("/ext/")) && headers["x-xrnrule"] == null -> "missing X-Xrnrule"
                else -> null
            }
        }

        /**
         * Who called the extension's door (I56; null for any other path): the extension, signing
         * with the key this app handed it ([ExtensionPairing.HEADER]), or, in the grace, any caller
         * that got past [refusal]; else [ExtensionPairing.Caller.NotPaired], which counts for
         * nothing ([SiteSightings.heard] and the "sites aren't blocked" alert above all: another
         * app calling every minute kept it away with the extension turned off) and is told nothing.
         */
        internal fun caller(method: String, target: String, headers: Map<String, String>, body: String, pairing: PhonePairing): ExtensionPairing.Caller? =
            if (!target.startsWith("/ext/")) null else pairing.check(headers[ExtensionPairing.HEADER.lowercase()], method, target, body)

        /**
         * What the served block page, standing in for [host], is answered. Any app can ask the same
         * (I56), so the answer is only what that page goes by: whether the site is blocked, and
         * whether to leave. Which block, until when and why is on the block screen over the page.
         */
        internal fun standIn(sightings: Sightings, engine: BlockEngine, world: World, clock: Clock, host: String?): ExtensionApi.SiteVerdict {
            val site = host?.let(Sites::normalizeTarget)
            val blocked = site != null && engine.shieldPlan(world, clock).siteBlocked(site)
            return ExtensionApi.SiteVerdict(site, blocked, page = BLOCK_PAGE, leave = sightings.standIn(site, blocked))
        }

        private const val NOT_PAIRED = """{"error":"not paired"}"""

        /** Where the pairing link goes (`#<key>` after it): the extension takes the key there. */
        const val PAIR_PAGE = "http://127.0.0.1:$PORT/pair"

        /** Where a blocked tab goes (`?site=…`, and the page it left as the hash). */
        const val BLOCK_PAGE = "http://127.0.0.1:$PORT/block"

        /** The block page's files, copied from `extension/` at build time (`app/build.gradle.kts`). */
        private val PAGE_FILES = mapOf(
            "/block" to ("web/block.html" to "text/html; charset=utf-8"),
            "/block.js" to ("web/block.js" to "text/javascript; charset=utf-8"),
            "/shared.js" to ("web/shared.js" to "text/javascript; charset=utf-8"),
            "/page.css" to ("web/page.css" to "text/css; charset=utf-8"),
            "/icons/icon-48.png" to ("web/icons/icon-48.png" to "image/png"),
            // The page asked for these and got a 404: a broken image for its tile, and a stand-in font.
            "/icons/icon.svg" to ("web/icons/icon.svg" to "image/svg+xml"),
            "/fonts/MiSansLatinVF.woff2" to ("web/fonts/MiSansLatinVF.woff2" to "font/woff2"),
        )

        /** On every answer: the block page runs only its own files and can't be framed. */
        private const val SECURITY_HEADERS =
            "Content-Security-Policy: default-src 'self'; object-src 'none'; base-uri 'none'; form-action 'none'; " +
                "frame-ancestors 'none'\r\nX-Frame-Options: DENY\r\nX-Content-Type-Options: nosniff\r\n" +
                "Referrer-Policy: no-referrer\r\n"
        private const val RETRY_MS = 30_000L
        private const val MAX_BODY = 64 * 1024
        private const val MAX_HEADERS = 64
        private const val REQUEST_MS = 10_000L
    }
}
