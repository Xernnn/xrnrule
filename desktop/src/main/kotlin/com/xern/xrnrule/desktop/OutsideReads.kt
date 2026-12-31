package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.OutsideHours
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Focus events from the sync server (I76) and today's cards left for the block page: the same
 * `GET /outside?kind=focus` and `GET /cards` the phone asks, with the same login as `/state`.
 * Hours that can't be read are never sent. Cards stay in memory only. Each at most every
 * [SERVER_MS]: the hours only while a block goes by them, and as soon as one does; the cards only
 * while somebody is there to see them ([inUse]).
 */
class OutsideReads(
    private val config: Config,
    private val http: () -> Http?,
    private val dispatch: (BlockEvent) -> Unit,
    private val clock: () -> Long,
    private val scope: CoroutineScope,
    private val world: () -> World,
    private val inUse: () -> Boolean = { true },
) {
    val cards = CardsLeft()

    private var focusAt: Long? = null
    private var cardsAt: Long? = null

    fun start() {
        if (!config.syncConfigured) return
        scope.launch(Dispatchers.IO) {
            while (true) {
                runCatching { look() }
                delay(LOOK_MS)
            }
        }
    }

    /** Reads what is due: focus hours, then cards. Blocking. */
    fun look() {
        fun due(at: Long?) = at == null || clock() - at >= SERVER_MS
        if (world().blocks.none { it.followFocus }) {
            focusAt = null
        } else if (due(focusAt)) {
            focusAt = clock()
            readFocus()
        }
        if (inUse() && due(cardsAt)) {
            cardsAt = clock()
            readCards()
        }
    }

    private fun readFocus() {
        val client = http() ?: return
        val r = runCatching { client.send("${config.ruleUrl}/outside?kind=focus") }.getOrNull() ?: return
        if (r.statusCode() == 200) focusHours(r.body())?.let { dispatch(BlockEvent.OutsideRead(OutsideHours.FOCUS, it)) }
    }

    private fun readCards() {
        val client = http() ?: return
        val r = runCatching { client.send("${config.ruleUrl}/cards") }.getOrNull() ?: return
        val left = if (r.statusCode() == 200) cardsLeft(r.body()) else null
        if (left == null) cards.unknown() else cards.heard(left, clock())
    }

    companion object {
        const val SERVER_MS = 5 * 60_000L

        /** How often [look] sees whether anything is due. */
        const val LOOK_MS = 5_000L
        private val json = Json { ignoreUnknownKeys = true }

        fun focusHours(body: String): Map<String, OutsideHours>? {
            val o = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            if ((o["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content != OutsideHours.FOCUS) return null
            val hours = o["hours"] as? JsonObject ?: return null
            return hours.entries.mapNotNull { (id, h) ->
                val span = h as? JsonObject ?: return@mapNotNull null
                val start = (span["start"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return@mapNotNull null
                val end = (span["end"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return@mapNotNull null
                if (end <= start) return@mapNotNull null
                "${OutsideHours.FOCUS}:$id" to OutsideHours(OutsideHours.FOCUS, start, end)
            }.toMap()
        }

        fun cardsLeft(body: String): Int? {
            val o = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            val left = (o["left"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
            return left.takeIf { it in 0..MAX_CARDS }?.toInt()
        }

        private const val MAX_CARDS = 100_000L
    }
}

/** How many cards are left today, as last heard; unknown once [MAX_AGE_MS] old. */
class CardsLeft {
    @Volatile
    private var known: Pair<Int, Long>? = null

    fun heard(left: Int, atMonotonic: Long) {
        known = left to atMonotonic
    }

    fun unknown() {
        known = null
    }

    fun left(nowMonotonic: Long): Int? = known?.takeIf { (_, at) -> nowMonotonic - at in 0..MAX_AGE_MS }?.first

    companion object {
        const val MAX_AGE_MS = 30 * 60_000L
    }
}
