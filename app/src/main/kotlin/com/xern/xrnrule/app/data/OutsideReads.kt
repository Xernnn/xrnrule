package com.xern.xrnrule.app.data

import android.content.Context
import android.net.Uri
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.OutsideHours
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * What blocks hear from outside the app (I76), and the number of cards left for the block screen:
 * the focus events in the owner's calendar and the cards left today, from the sync server set in
 * Settings with its login ([server] null: sync is off, and nothing is asked), at most every
 * [SERVER_MS]; and the nights from xrntool's bedtime ([nights]), at most every [BED_MS]. The hours
 * only while a block goes by them, and as soon as one does. Each read the service asks for right
 * after it starts. Hours that can't be read are never sent: the engine
 * keeps the ones it has, so a server down or xrntool gone opens nothing. Nothing here throws.
 */
class OutsideReads(
    private val server: () -> IconUpload.Server?,
    /** xrntool's nights as its provider hands them out, or null when they can't be read. Blocking. */
    private val nights: () -> String?,
    private val dispatch: (BlockEvent) -> Unit,
    private val clock: Clock,
    private val scope: CoroutineScope,
    /** The world, for whether any block goes by a kind of hours: none does, and nobody asks for them. */
    private val world: () -> World,
) {
    /** The cards left today, in memory only: the block screen's, never shared. */
    val cards = CardsLeft()

    @Volatile
    private var focusAt: Long? = null

    @Volatile
    private var cardsAt: Long? = null

    @Volatile
    private var bedAt: Long? = null

    /** The service started: the next [look] reads everything. */
    fun restart() {
        focusAt = null
        cardsAt = null
        bedAt = null
    }

    /** From the blocker service's tick: starts whatever read is due, off the caller's thread. */
    fun look() {
        val now = clock.nowMonotonicMs()
        val blocks = world().blocks
        fun due(at: Long?, every: Long) = at == null || now - at >= every
        // The first look after a block starts following them reads them at once.
        if (blocks.none { it.followFocus }) {
            focusAt = null
        } else if (due(focusAt, SERVER_MS)) {
            focusAt = now
            scope.launch(Dispatchers.IO) { readFocus() }
        }
        if (due(cardsAt, SERVER_MS)) {
            cardsAt = now
            scope.launch(Dispatchers.IO) { readCards() }
        }
        if (blocks.none { it.followBed }) {
            bedAt = null
        } else if (due(bedAt, BED_MS)) {
            bedAt = now
            scope.launch(Dispatchers.IO) { readNights() }
        }
    }

    /** The focus hours, from the sync server. Blocking. */
    fun readFocus() {
        val to = server() ?: return
        val (code, body) = runCatching { get(to, "/outside?kind=focus") }.getOrNull() ?: return
        if (code == 200) focusHours(body)?.let { dispatch(BlockEvent.OutsideRead(OutsideHours.FOCUS, it)) }
    }

    /** The cards left, from the sync server. Blocking. */
    fun readCards() {
        val to = server() ?: return
        // Not reached: what was heard last ages out by itself.
        val (code, body) = runCatching { get(to, "/cards") }.getOrNull() ?: return
        val left = if (code == 200) cardsLeft(body) else null
        if (left == null) cards.unknown() else cards.heard(left, clock.nowMonotonicMs())
    }

    /** The nights from xrntool. Blocking. */
    fun readNights() {
        val text = runCatching { nights() }.getOrNull() ?: return
        bedNights(text)?.let { dispatch(BlockEvent.OutsideRead(OutsideHours.BED, it)) }
    }

    private fun get(to: IconUpload.Server, path: String): Pair<Int, String> {
        val conn = (URL("${to.url}$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Authorization", SyncLogin.authorization(to.user, to.password))
            setRequestProperty("X-Device", UsageUpload.DEVICE)
            setRequestProperty(VERSION_HEADER, to.appVersion)
        }
        try {
            val code = conn.responseCode
            if (code != 200) return code to ""
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8_192)
            conn.inputStream.use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > MAX_BODY) return -1 to ""
                }
            }
            return code to out.toByteArray().decodeToString()
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val SERVER_MS = 5 * 60_000L
        const val BED_MS = 15 * 60_000L
        private const val TIMEOUT_MS = 15_000
        private const val MAX_BODY = 256 * 1024

        /** xrntool's bedtime: its provider, the method it answers and the key of what it hands back. */
        const val BEDTIME_AUTHORITY = "com.xern.xrntool.bedtime"
        private const val BEDTIME_METHOD = "nights"
        private const val BEDTIME_KEY = "nights"

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * `GET /outside?kind=focus`'s answer as [BlockEvent.OutsideRead] wants it, "focus:<id>" each;
         * an event whose times aren't numbers is left out. Null for an answer that isn't one.
         */
        fun focusHours(body: String): Map<String, OutsideHours>? {
            val o = parse(body) as? JsonObject ?: return null
            if ((o["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content != OutsideHours.FOCUS) return null
            val hours = o["hours"] as? JsonObject ?: return null
            return hours.entries.mapNotNull { (id, h) -> span(h)?.let { (start, end) -> "${OutsideHours.FOCUS}:$id" to OutsideHours(OutsideHours.FOCUS, start, end) } }.toMap()
        }

        /** `GET /cards`'s cards still to do today, or null for an answer that doesn't say. */
        fun cardsLeft(body: String): Int? {
            val o = parse(body) as? JsonObject ?: return null
            val left = (o["left"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
            return left.takeIf { it in 0..MAX_CARDS }?.toInt()
        }

        /** xrntool's nights (a JSON array of id, start, end) as "bed:<id>" each; null for what isn't such a list. */
        fun bedNights(text: String): Map<String, OutsideHours>? {
            val list = parse(text) as? JsonArray ?: return null
            return list.mapNotNull { n ->
                val o = n as? JsonObject ?: return@mapNotNull null
                val id = (o["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                span(o)?.let { (start, end) -> "${OutsideHours.BED}:$id" to OutsideHours(OutsideHours.BED, start, end) }
            }.toMap()
        }

        /** xrntool's provider's answer: the nights' JSON, or null when it's missing, refuses or says nothing. Blocking. */
        fun askXrntool(context: Context): String? = runCatching {
            context.contentResolver.call(Uri.parse("content://$BEDTIME_AUTHORITY"), BEDTIME_METHOD, null, null)?.getString(BEDTIME_KEY)
        }.getOrNull()

        private fun span(e: JsonElement): Pair<Long, Long>? {
            val o = e as? JsonObject ?: return null
            val start = (o["start"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
            val end = (o["end"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
            return start to end
        }

        private fun parse(text: String): JsonElement? = runCatching { json.parseToJsonElement(text) }.getOrNull()

        private const val MAX_CARDS = 100_000L
    }
}

/** How many cards are left today, as last heard; unknown once [MAX_AGE_MS] old. Pure. */
class CardsLeft {
    @Volatile
    private var known: Pair<Int, Long>? = null

    fun heard(left: Int, atMonotonic: Long) {
        known = left to atMonotonic
    }

    fun unknown() {
        known = null
    }

    /** The cards left, or null when unknown or older than [MAX_AGE_MS] at [nowMonotonic]. */
    fun left(nowMonotonic: Long): Int? = known?.takeIf { (_, at) -> nowMonotonic - at in 0..MAX_AGE_MS }?.first

    companion object {
        const val MAX_AGE_MS = 30 * 60_000L
    }
}
