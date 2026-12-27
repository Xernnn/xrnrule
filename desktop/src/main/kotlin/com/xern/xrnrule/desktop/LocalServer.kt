package com.xern.xrnrule.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockDraft
import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.BlockReason
import com.xern.xrnrule.domain.BlockState
import com.xern.xrnrule.domain.BlockTexts
import com.xern.xrnrule.domain.DayLimitForm
import com.xern.xrnrule.domain.Defaults
import com.xern.xrnrule.domain.Effect
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.ExtensionApi
import com.xern.xrnrule.domain.ExtensionPairing
import com.xern.xrnrule.domain.HabitEntry
import com.xern.xrnrule.domain.HabitKind
import com.xern.xrnrule.domain.Icons
import com.xern.xrnrule.domain.LinkedDay
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.Settings
import com.xern.xrnrule.domain.SiteIcons
import com.xern.xrnrule.domain.Sites
import com.xern.xrnrule.domain.Target
import com.xern.xrnrule.domain.TargetCap
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.appliesHere
import com.xern.xrnrule.domain.epochDay
import com.xern.xrnrule.domain.itemsLoosen
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private val LOCK_END = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm")

/**
 * The daemon's door on `127.0.0.1`: the local page (what's blocked, unlock, laptop setup), the
 * block page blocked apps and sites land on, and the browser extension's calls.
 *
 * Every write needs an `X-Xrnrule` header. A web page elsewhere can't add one without a CORS
 * preflight, which this server never approves, so only our own page and the extension can
 * change anything; and a request must name this server as its Host (DNS rebinding). Any program
 * on the laptop can still send both, so the extension's door (`/ext/…`) takes only calls signed
 * with a key this daemon handed to the browser ([ExtensionGate], I56). (It's a self-control tool,
 * not a lock: anyone at the keyboard can stop it.)
 */

class LocalServer(
    private val config: Config,
    private val store: Store,
    private val foreground: Foreground,
    private val enforcer: Enforcer,
    private val shared: SharedSyncClient,
    private val habitClient: HabitClient,
    private val siteIcons: SiteIconCache,
    private val telemetry: FileTelemetry,
    /** Both devices' history on the server, with sync on (the Insights page). */
    remote: RemoteHistory? = shared.takeIf { config.syncConfigured },
    /** Laptop apps' own icons ([LaptopAppIcons]). */
    private val laptopIcons: LaptopAppIcons = LaptopAppIcons(),
    /** The server's copies of every device's logos, with sync on ([ServerIcons]). */
    private val serverIcons: ServerIcons? = null,
    /** This laptop's screen time, for Insights. */
    usage: UsageLog? = null,
    /** Who speaks for the extension (I56). */
    private val gate: ExtensionGate = ExtensionGate(File(config.dataDir, ExtensionGate.FILE), store.clock),
    /** Opens an address in the default browser: where a pairing key goes, and nowhere else. */
    private val opener: (String) -> Unit = {},
    /** Cards left today (I20), and focus hours already dispatched from [OutsideReads]. */
    private val outside: OutsideReads? = null,
) {
    private val guards = ConcurrentHashMap<String, Guard>()
    private val suggested = Suggested(File(config.dataDir, Suggested.FILE), usage, store.clock)
    private val history = History(telemetry, remote, store.clock, usageLog = usage, suggested = suggested)

    /**
     * A loosening change waiting out its time (contract §2.3), [waitMs] as it is now: the more a
     * block was loosened this week the longer (I62), also by what was confirmed since this began.
     * Applied only if confirmed in time, and only if [refusal], asked then, finds nothing in the way.
     */
    private class Guard(val startedAtMono: Long, val waitMs: () -> Long, val refusal: () -> String?, val apply: suspend () -> Unit)

    fun start() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", config.port), 32)
        server.executor = Executors.newFixedThreadPool(4) { r -> Thread(r, "http").apply { isDaemon = true } }
        server.createContext("/") { ex ->
            try {
                handle(ex)
            } catch (e: Exception) {
                send(ex, 500, """{"error":${json.encodeToString(String.serializer(), e.message ?: e.toString())}}""")
            } finally {
                ex.close()
            }
        }
        server.start()
    }

    private fun handle(ex: HttpExchange) {
        // DNS rebinding: a site that points its own name at 127.0.0.1 is same-origin with itself,
        // so it needs no preflight to add the header; but its requests carry its name as Host.
        val host = ex.requestHeaders.getFirst("Host").orEmpty()
        if (host != "127.0.0.1:${config.port}" && host != "localhost:${config.port}") return send(ex, 403, "wrong host")
        val path = ex.requestURI.path
        val query = parseQuery(ex.requestURI.rawQuery)
        if (ex.requestMethod == "OPTIONS") return send(ex, 403, "no") // never approve a cross-origin preflight
        // Every write needs X-Xrnrule, and so does the rule list: asking for it says the extension
        // is there (I49), which a page polling it would otherwise say for a browser with it off.
        val needsHeader = ex.requestMethod == "POST" || path.startsWith("/ext/")
        if (needsHeader && ex.requestHeaders.getFirst("X-Xrnrule") == null) return send(ex, 403, "missing X-Xrnrule")
        if (path.startsWith("/ext/")) return extension(ex, path, query)
        when {
            ex.requestMethod == "GET" && path == "/api/state" -> send(ex, 200, json.encodeToString(UiState.serializer(), view(query["app"], query["site"])))
            ex.requestMethod == "GET" && path == "/api/front" -> send(ex, 200, front())
            ex.requestMethod == "GET" && path == "/api/habits" -> send(ex, 200, habits())
            ex.requestMethod == "GET" && path == "/api/history" ->
                send(ex, 200, history.json(store.world.value, query["days"]?.toIntOrNull() ?: History.KEEP_DAYS))
            ex.requestMethod == "GET" && path == "/api/site-icon" -> siteIcon(ex, query["host"].orEmpty())
            ex.requestMethod == "GET" && path == "/api/icon" -> icon(ex, query["key"].orEmpty())
            ex.requestMethod == "POST" && path == "/api/block" -> send(ex, 200, saveBlock(body(ex)))
            ex.requestMethod == "GET" && path == "/api/combine" -> send(ex, 200, combining(query["ids"].orEmpty().split(',').filter { it.isNotEmpty() }.toSet()))
            ex.requestMethod == "POST" && path == "/api/enforce" -> send(ex, 200, enforce(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "POST" && path == "/api/keep" -> send(ex, 200, keep(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "POST" && path == "/api/suggestion/dismiss" -> {
                json.parseToJsonElement(body(ex)).jsonObject["target"]?.jsonPrimitive?.contentOrNull?.let(suggested::dismiss)
                send(ex, 200, "{}")
            }
            ex.requestMethod == "GET" && path == "/api/copy" -> send(ex, 200, copying(query["id"].orEmpty()))
            ex.requestMethod == "POST" && path == "/api/block/delete" -> send(ex, 200, deleteBlock(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "POST" && path == "/api/item" -> send(ex, 200, item(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "POST" && path == "/api/enabled" -> send(ex, 200, enabled(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "POST" && path == "/api/lock" -> send(ex, 200, lock(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "POST" && path == "/api/lockdown" -> send(ex, 200, lockdownAll(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "GET" && path == "/api/apps" -> send(ex, 200, json.encodeToString(kotlinx.serialization.builtins.ListSerializer(DesktopApps.App.serializer()), DesktopApps.all()))
            ex.requestMethod == "POST" && path == "/api/heartbeat" -> {
                val beat = json.decodeFromString(Foreground.Heartbeat.serializer(), body(ex))
                foreground.onHeartbeat(beat.copy(fromBlockPage = true))
                send(ex, 200, "{}")
            }
            ex.requestMethod == "POST" && path == "/api/event" -> send(ex, 200, event(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "POST" && path == "/api/confirm" -> send(ex, 200, confirm(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "POST" && path == "/api/override" -> send(ex, 200, override(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "POST" && path == "/api/settings" -> send(ex, 200, settings(json.parseToJsonElement(body(ex)).jsonObject))
            ex.requestMethod == "POST" && path == "/api/pair" -> send(ex, 200, pair())
            ex.requestMethod == "POST" && path == "/api/pair/forget" -> {
                gate.forget() // fewer voices for the extension: at once
                send(ex, 200, "{}")
            }
            ex.requestMethod == "GET" -> static(ex, path)
            else -> send(ex, 404, "not found")
        }
    }

    // ---- extension -----------------------------------------------------------------------

    /**
     * The extension's door (I56): a call it signed with the key this daemon handed its browser,
     * or, until the grace ends on a daemon never paired, any call with X-Xrnrule. Anyone else's is
     * refused before it counts for anything: no "the extension is here" (I49), no site in front,
     * no rule list.
     */
    private fun extension(ex: HttpExchange, path: String, query: Map<String, String>) {
        val body = if (ex.requestMethod == "POST") body(ex) else ""
        val target = ex.requestURI.rawPath + (ex.requestURI.rawQuery?.let { "?$it" } ?: "")
        val caller = gate.check(ex.requestHeaders.getFirst(ExtensionPairing.HEADER), ex.requestMethod, target, body)
        if (caller !is ExtensionPairing.Caller.Extension) return send(ex, 401, NOT_PAIRED)
        when {
            ex.requestMethod == "GET" && path == "/ext/check" -> send(ex, 200, siteVerdict(query["host"]))
            ex.requestMethod == "GET" && path == "/ext/rules" -> {
                foreground.heardExtension(query["focused"]?.let { it == "1" })
                send(ex, 200, json.encodeToString(ExtensionApi.SiteRules.serializer(), ExtensionApi.rules(store.world.value, blockPage)))
            }
            ex.requestMethod == "POST" && path == "/ext/heartbeat" -> {
                val beat = json.decodeFromString(Foreground.Heartbeat.serializer(), body)
                // A page speaks for a site, never for an app: an app named in front would run that
                // app's timer (I16) with the app never opened.
                foreground.onHeartbeat(beat.copy(app = null, fromBlockPage = false))
                send(ex, 200, siteVerdict(beat.host))
            }
            // The logo a tab shows, for a site that gives this daemon none.
            ex.requestMethod == "POST" && path == "/ext/icon" -> {
                val sent = runCatching { json.decodeFromString(ExtensionApi.TabIcon.serializer(), body) }.getOrNull()
                val host = Icons.siteAt(sent?.host, store.world.value.blocks)
                val png = Icons.ofTab(sent?.png)
                if (host != null && png != null) siteIcons.give(host, png)
                send(ex, 200, "{}")
            }
            // The extension trying a key it found in a tab: only one this daemon handed out will do.
            ex.requestMethod == "GET" && path == "/ext/pair" ->
                if (caller.keyId == null) send(ex, 401, NOT_PAIRED) else send(ex, 200, """{"paired":true,"next":"/"}""")
            else -> send(ex, 404, "not found")
        }
    }

    /**
     * Pairs the browser: a new key goes to it alone, in `/pair#<key>` opened by the system
     * (xdg-open, the default browser), where the extension takes it. The answer never carries it:
     * any program here can call this, and gets nothing to speak with.
     */
    private fun pair(): String {
        val key = gate.issue()
        return runCatching { opener("${config.localUrl}/pair#${key.text}") }.fold({ "{}" }, { error("Couldn't open the browser.") })
    }

    /** Where the extension sends a blocked tab: this daemon's block page. */
    private val blockPage get() = "${config.localUrl}/block"

    private fun siteVerdict(host: String?): String {
        val verdict = ExtensionApi.verdict(store.engine, store.world.value, host, store.clock, blockPage)
        val icon = !verdict.blocked && Icons.siteAt(host, store.world.value.blocks)?.let(siteIcons::lacks) == true
        return json.encodeToString(ExtensionApi.SiteVerdict.serializer(), verdict.copy(icon = icon))
    }

    // ---- buying minutes (contract I34) -----------------------------------------------------

    /** Starts, finishes or drops buying minutes past whatever blocks [app] or [site]. */
    private fun override(body: JsonObject): String {
        val world = store.world.value
        return when (body["op"]?.jsonPrimitive?.contentOrNull) {
            "begin" -> {
                val blockers = store.engine.blockersOf(world, body["app"]?.jsonPrimitive?.contentOrNull, body["site"]?.jsonPrimitive?.contentOrNull?.let(Sites::normalizeTarget), store.clock)
                store.engine.overrideRejection(world, blockers, store.clock)?.let { return error(overrideText(it.name)) }
                runBlocking { store.dispatchAndGet(BlockEvent.BeginOverride(blockers.map { it.id }.toSet())) }
                "{}"
            }
            "claim" -> {
                val phrase = body["phrase"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val outcome = runBlocking { store.dispatchOutcome(BlockEvent.ClaimOverride(phrase)) }
                outcome.effects.filterIsInstance<Effect.OverrideRejected>().firstOrNull()?.let { error(overrideText(it.reason.name)) } ?: "{}"
            }
            "cancel" -> {
                runBlocking { store.dispatchAndGet(BlockEvent.CancelOverride) }
                "{}"
            }
            else -> error("unknown change")
        }
    }

    private fun overrideText(reason: String): String = when (reason) {
        "OFF" -> "Buying minutes is turned off."
        "NOT_OVERRIDABLE" -> "This can't be bought off: a habit, a lockdown, a hardcore or locked block, or a forced break is in the way."
        "NONE_LEFT" -> "Today's bought minutes for this are used up."
        "NOT_STARTED" -> "Start again."
        "TOO_EARLY" -> "Not yet: wait for the countdown."
        "TOO_LATE" -> "That took too long. Start again."
        "WRONG_PHRASE" -> "That isn't the sentence. Type it exactly."
        else -> reason
    }

    /** The override settings, the corner clock, when loosenings take hold; anything that makes it easier waits, or comes in the morning (I61). */
    private fun settings(body: JsonObject): String {
        val old = store.world.value.settings
        val new = old.copy(
            overridePhrase = body["phrase"]?.jsonPrimitive?.contentOrNull?.trim() ?: old.overridePhrase,
            overrideWaitMs = body["waitSec"]?.jsonPrimitive?.longOrNull?.let { it.coerceIn(0, 3600) * 1000 } ?: old.overrideWaitMs,
            overrideGrantMs = body["grantMin"]?.jsonPrimitive?.longOrNull?.let { it.coerceIn(1, 120) * 60_000 } ?: old.overrideGrantMs,
            overridesPerDay = body["perDay"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 20) ?: old.overridesPerDay,
            showClock = body["showClock"]?.jsonPrimitive?.booleanOrNull ?: old.showClock,
            blockOtherBrowsers = body["blockOtherBrowsers"]?.jsonPrimitive?.booleanOrNull ?: old.blockOtherBrowsers,
            loosenNextDay = body["loosenNextDay"]?.jsonPrimitive?.booleanOrNull ?: old.loosenNextDay,
        )
        val change = { w: World -> w.copy(settings = BlockEdits.settingsRebased(old, new, w.settings)) }
        if (!BlockEdits.settingsLoosen(old, new)) return done(change)
        if (old.loosenNextDay) return inTheMorning(change)
        return guarded({ loosenWaitMs(setOf(BlockEdits.SETTINGS)) }) { store.edit(change) }
    }

    /** I61: "Keep as it is": a change waiting for the morning is dropped, a block's or the settings'. Only tightens. */
    private fun keep(body: JsonObject): String {
        val id = body["blockId"]?.jsonPrimitive?.contentOrNull
        return done { w -> if (id == null) w.copy(pendingSettings = null) else BlockEdits.withoutPending(w, id) }
    }

    // ---- actions -------------------------------------------------------------------------

    private fun event(body: JsonObject): String {
        val blockId = body["blockId"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val event = when (body["type"]?.jsonPrimitive?.contentOrNull) {
            "redeem" -> BlockEvent.Redeem(blockId)
            "lockdown" -> BlockEvent.StartLockdown(blockId)
            "saveCredit" -> BlockEvent.SaveCredit(blockId) // I74
            "openBank" -> BlockEvent.OpenBank(blockId) // I74
            "timer" -> BlockEvent.TimerControl(blockId, body["running"]!!.jsonPrimitive.boolean)
            "toggle" -> BlockEvent.ToggleChecklistItem(body["itemId"]!!.jsonPrimitive.content, body["done"]!!.jsonPrimitive.boolean)
            "reset" -> BlockEvent.UserResetEarned(blockId)
            // Shared habits (I35, I37): logged here, they count on the phone too.
            "log" -> BlockEvent.LogHabit(body["habitId"]!!.jsonPrimitive.content, body["amount"]!!.jsonPrimitive.long)
            "set" -> BlockEvent.SetHabitEntry(
                body["habitId"]!!.jsonPrimitive.content,
                body["day"]!!.jsonPrimitive.long,
                body["value"]!!.jsonPrimitive.long,
            )
            "focus" -> BlockEvent.StartFocus(body["habitId"]!!.jsonPrimitive.content)
            "focusPause" -> BlockEvent.PauseFocus()
            "focusEnd" -> BlockEvent.EndFocus
            "endPause" -> BlockEvent.EndPause
            // A break lifts blocks: it waits like any loosening (contract §2.3, I25), though no longer for being the third.
            "pause" -> return guarded({ GUARD_MS }) { store.dispatchAndGet(BlockEvent.StartPause()) }
            else -> return """{"error":"unknown event"}"""
        }
        // Said on the page that asked, not only in a notification.
        if (event is BlockEvent.Redeem) {
            store.engine.redeemRejection(store.world.value, blockId, store.clock)?.let { return error(BlockTexts.refusal(it)) }
        }
        runBlocking { store.dispatchAndGet(event) }
        return "{}"
    }

    /**
     * Applies a change to [old] at once, unless it loosens the block ([new] null: always), or its
     * unlock would open more of what other habit blocks block ([BlockEdits.opens], I6): then it
     * waits out the guard of each (contract §2.3), and a hardcore one only loosens on the phone.
     */
    private fun loosening(old: Block, new: Block?, itemsLoosened: Boolean = false, change: (World) -> World): String {
        val loosens = new == null || itemsLoosened || BlockEdits.loosens(old, new)
        val opened = new?.let { BlockEdits.opens(store.world.value, old, it, loosens) }.orEmpty()
        return guardedBy(listOfNotNull(old.takeIf { loosens }), opened, change = change)
    }

    private fun done(change: (World) -> World): String {
        runBlocking { store.edit(change) }
        return "{}"
    }

    /** I61: what of [change] loosens waits for tomorrow at six, without a wait now; the rest applies. */
    private fun inTheMorning(change: (World) -> World): String = done { w -> BlockEdits.postponed(w, change(w), store.clock) }

    /** I62: how long loosening any of [ids] waits now. */
    private fun loosenWaitMs(ids: Set<String>): Long = BlockEdits.loosenWaitMs(store.world.value, ids, store.clock.nowWallMs())

    /**
     * Applies a change at once unless it makes [loosened] easier to get past, or opens what
     * [opened] block (I6): then the guard of each that has one (§2.3). A locked one refuses it
     * (I39), a hardcore one sends it to the phone, which has the password; the rest wait, the
     * longest of their waits (I62), or have it in the morning (I61). [unless]: what else refuses
     * it once the wait is over.
     */
    private fun guardedBy(loosened: List<Block>, opened: List<Block>, unless: () -> String? = { null }, change: (World) -> World): String {
        val world = store.world.value
        fun held(blocks: List<Block>) = blocks.filter { BlockEdits.guardNeeded(store.engine, world, it, store.clock) }
        val own = held(loosened)
        val others = held(opened).filter { o -> own.none { it.id == o.id } }
        if (own.isEmpty() && others.isEmpty()) return done(change)
        own.firstNotNullOfOrNull { lockedError(it) }?.let { return it }
        others.firstNotNullOfOrNull { lockedError(it, opened = true) }?.let { return it }
        own.firstNotNullOfOrNull { hardcoreError(it) }?.let { return it }
        others.firstNotNullOfOrNull { hardcoreError(it, opened = true) }?.let { return it }
        if (world.settings.loosenNextDay) return inTheMorning(change)
        val label = others.takeIf { it.isNotEmpty() }?.let { o -> "Saving (its unlock would open what ${o.joinToString(" and ") { it.name }} blocks too)" }
        // As the blocks are at confirming: a lock set on the phone during the wait still holds
        // (I39), and a block made hardcore there only loosens on the phone, with its password.
        val refusal = {
            own.firstNotNullOfOrNull { lockedError(it) ?: hardcoreError(it) }
                ?: others.firstNotNullOfOrNull { lockedError(it, opened = true) ?: hardcoreError(it, opened = true) }
                ?: unless()
        }
        val ids = (own + others).map { it.id }.toSet()
        return guarded({ loosenWaitMs(ids) }, label, refusal) { store.edit(change) }
    }

    /** A hardcore block, as it is now, loosens only on the phone, which has the password. */
    private fun hardcoreError(old: Block, opened: Boolean = false): String? {
        val current = store.world.value.block(old.id) ?: old
        if (current.enforcementTier != EnforcementTier.HARDCORE) return null
        return error(
            if (opened) "Its unlock would open what ${current.name} blocks, a hardcore block: do this on the phone, with its password."
            else "This is a hardcore block: loosen it on the phone, with its password.",
        )
    }

    /**
     * I39: a locked block refuses every loosening, and every change whose unlock would open what it
     * blocks ([opened], I6); only the phone has emergency unlocks (I40).
     */
    private fun lockedError(old: Block, opened: Boolean = false): String? {
        val current = store.world.value.block(old.id) ?: old
        if (!BlockEdits.locked(current, store.clock.nowWallMs())) return null
        val until = LOCK_END.format(Instant.ofEpochMilli(current.lock!!.untilWall).atZone(store.clock.zone()))
        val what = if (opened) "Its unlock would open what ${current.name} blocks, and that is locked" else "This block is locked"
        return error("$what until $until: nothing can make it easier before then, except an emergency unlock on the phone.")
    }

    private fun error(text: String) = """{"error":${json.encodeToString(String.serializer(), text)}}"""

    /** The habits a block can ask for (contract §2.5): not archived, and able to open one (I36). */
    private fun habits(): String {
        val list = store.world.value.habits.filter { !it.archived && it.unlockUnit != null }.sortedBy { it.position }
            .map {
                buildJsonObject {
                    put("uuid", it.id)
                    put("name", it.name)
                    put("numerical", it.numerical) // I73: the form's "every N" only for an amount habit
                    put("unlockUnit", it.unlockUnit ?: 0)
                }
            }
        return JsonArray(list).toString()
    }

    /** Creates a block, or edits one ([BlockForms]); an edit that loosens it waits. */
    private fun saveBlock(raw: String): String {
        val form = try {
            json.decodeFromString(BlockForms.Form.serializer(), raw)
        } catch (_: Exception) {
            return error("That form didn't make sense.")
        }
        val world = store.world.value
        if (form.replaces.isNotEmpty()) return combine(world, form)
        if (form.id == null) {
            fun make(w: World) = if (form.copies == null) BlockForms.create(w, form, store.clock) else BlockForms.copy(w, form, store.clock)
            val made = when (val r = make(world)) {
                is BlockForms.Result.Invalid -> return error(r.reason)
                is BlockForms.Result.Ok -> r.block
            }
            // I6: a new habit block on another one's targets is a way past that one, so it asks that one's guard.
            // Built again inside the edit, against the world as it is by then.
            return guardedBy(emptyList(), BlockEdits.opens(world, null, made)) { w ->
                (make(w) as? BlockForms.Result.Ok)?.world ?: w
            }
        }
        val old = world.block(form.id) ?: return error("That block is gone.")
        val made = when (val r = BlockForms.edit(world, form, store.clock)) {
            is BlockForms.Result.Invalid -> return error(r.reason)
            is BlockForms.Result.Ok -> r
        }
        val new = made.block
        val (wasItems, newItems) = world.items(old.id) to made.world.items(old.id)
        // Applied as what the form changed, onto the block as it is by then (§2.3): what the phone
        // added or tightened meanwhile, during the wait above all, stays.
        return loosening(old, new, itemsLoosen(wasItems, newItems)) { w ->
            if (w.block(old.id) == null) return@loosening w // deleted meanwhile
            val next = w.copy(blocks = w.blocks.map { if (it.id == old.id) BlockForms.onto(old, new, it) else it })
            if (newItems == wasItems) next
            else with(BlockForms) { next.withItems(old.id, BlockEdits.rebasedItems(wasItems, newItems, w.items(old.id))) }
        }
    }

    /**
     * I64: the form's block in place of several, one change: all of them go, so each one's lock and
     * tier can refuse it, and the longest of their waits is waited once. Made again from them as
     * they are by then, so one that was changed meanwhile (on the phone) stops it: what it was
     * given there isn't in the form.
     */
    private fun combine(world: World, form: BlockForms.Form): String {
        (BlockForms.combine(store.engine, world, form, store.clock) as? BlockForms.Result.Invalid)?.let { return error(it.reason) }
        fun replaced(w: World) = w.blocks.filter { it.id in form.replaces }.map { it.copy(state = BlockState.ARMED) }
        val was = replaced(world)
        val changed = { error("Those blocks changed. Start again.").takeIf { replaced(store.world.value) != was } }
        return guardedBy(was, emptyList(), changed) { w ->
            if (replaced(w) != was) w else (BlockForms.combine(store.engine, w, form, store.clock) as? BlockForms.Result.Ok)?.world ?: w
        }
    }

    /** A copy of block [id], as the page shows a block, for its form to open on. */
    private fun copying(id: String): String {
        val world = store.world.value
        val (block, items) = BlockForms.copied(world, id, store.clock) ?: return error("That block is gone.")
        return json.encodeToString(UiBlock.serializer(), uiBlock(world.copy(checklist = world.checklist + (block.id to items)), block))
    }

    /** The block [ids] would become, as the page shows a block, for its form to open on (I64). */
    private fun combining(ids: Set<String>): String {
        val world = store.world.value
        val block = BlockForms.combined(world, ids, store.clock) ?: return error("Those blocks can't be one.")
        return json.encodeToString(UiBlock.serializer(), uiBlock(world, block))
    }

    /**
     * I39: locks a block for one of the card's lengths ([BlockEdits.LOCK_DAYS]), from now by this
     * laptop's clock (ClockGuard, I54). Locking only tightens, so no wait: it applies at once, and
     * a lock that already ends later stays as it is. Only the phone ends one early (I40).
     */
    private fun lock(body: JsonObject): String {
        val id = body["blockId"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val days = body["days"]?.jsonPrimitive?.intOrNull
        if (days == null || days !in BlockEdits.LOCK_DAYS) return error("Lock for ${BlockEdits.LOCK_DAYS.joinToString(", ")} days.")
        if (store.world.value.block(id) == null) return error("That block is gone.")
        var locked = false
        runBlocking {
            store.edit { w -> BlockEdits.lockFor(w, id, store.clock.nowWallMs(), days * 86_400_000L)?.also { locked = true } ?: w }
        }
        return if (locked) "{}" else error("It's locked for longer already.")
    }

    /**
     * I58: the switch on a block's card, as on the phone's. On applies at once; off is for one of
     * [BlockEdits.OFF_DAYS] and loosens, so it goes through the block's guard: its wait or the
     * morning, a lock refuses it, a hardcore block sends it to the phone.
     */
    private fun enabled(body: JsonObject): String {
        val id = body["blockId"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val old = store.world.value.block(id) ?: return error("That block is gone.")
        val on = body["on"]?.jsonPrimitive?.booleanOrNull ?: return error("On or off?")
        if (on) return done { w -> w.copy(blocks = w.blocks.map { if (it.id == id) it.copy(enabled = true) else it }) }
        val days = body["days"]?.jsonPrimitive?.intOrNull?.takeIf { it in BlockEdits.OFF_DAYS } ?: return error("Pick how long to turn it off for.")
        if (!old.enabled) return "{}"
        return guardedBy(listOf(old), emptyList()) { w ->
            // Off from the morning (I61), the days count from there.
            val from = if (w.settings.loosenNextDay) BlockEdits.nextMorning(store.clock) else store.clock.nowWallMs()
            if (w.block(id)?.enabled != true) w else BlockEdits.turnedOff(w, id, days, from, store.clock)
        }
    }

    /** I63: a block that only watched blocks from now on: that only tightens. */
    private fun enforce(body: JsonObject): String {
        val id = body["blockId"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (store.world.value.block(id) == null) return error("That block is gone.")
        return done { w -> w.copy(blocks = w.blocks.map { if (it.id == id) it.copy(watchSinceWall = 0) else it }) }
    }

    /** Deleting a block always loosens it. */
    private fun deleteBlock(body: JsonObject): String {
        val id = body["blockId"]!!.jsonPrimitive.content
        val old = store.world.value.block(id) ?: return "{}"
        return loosening(old, null) { w -> BlockForms.delete(w, id) }
    }

    /** A checklist item added, linked to a habit (both at once), or removed (that waits). */
    private fun item(body: JsonObject): String {
        val blockId = body["blockId"]!!.jsonPrimitive.content
        val old = store.world.value.block(blockId) ?: return error("That block is gone.")
        if (old.mode != BlockMode.HABIT || old.trigger.type == TriggerType.TIMER) return error("This block doesn't unlock with tasks.")
        return when (body["op"]?.jsonPrimitive?.contentOrNull) {
            "add" -> {
                val text = body["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (text.isEmpty()) return error("Write the task first.")
                runBlocking { store.edit { w -> BlockForms.addItem(w, blockId, text) } }
                "{}"
            }
            "link" -> {
                val habit = json.decodeFromJsonElement(BlockForms.LinkedHabit.serializer(), body["habit"]!!)
                runBlocking { store.edit { w -> BlockForms.linkHabit(w, blockId, habit) } }
                "{}"
            }
            "remove" -> {
                val itemId = body["itemId"]!!.jsonPrimitive.content
                // Its own task only: this block's wait, lock and tier are the ones checked below,
                // and those of the habit blocks it shares a target with, made easier with it (I6).
                if (store.world.value.items(blockId).none { it.id == itemId }) return error("That task is gone.")
                val opened = BlockEdits.opens(store.world.value, old, old, loosened = true)
                guardedBy(listOf(old), opened) { w -> BlockForms.removeItem(w, blockId, itemId) }
            }
            else -> error("unknown change")
        }
    }

    /** Starts a wait of [waitMs] for [apply]; [label] says what it is for, if the page's own words don't. */
    private fun guarded(waitMs: () -> Long, label: String? = null, refusal: () -> String? = { null }, apply: suspend () -> Unit): String {
        val now = store.clock.nowMonotonicMs()
        // A wait nobody confirmed or cancelled (the page went before it could say) goes once it
        // can't be confirmed any more, rather than staying for as long as the daemon runs.
        guards.values.removeIf { now - it.startedAtMono > it.waitMs() + CONFIRM_MS }
        val token = UUID.randomUUID().toString()
        guards[token] = Guard(now, waitMs, refusal, apply)
        val said = label?.let { ""","label":${json.encodeToString(String.serializer(), it)}""" }.orEmpty()
        return """{"token":"$token","waitMs":${waitMs()}$said}"""
    }

    private fun confirm(body: JsonObject): String {
        val token = body["token"]?.jsonPrimitive?.contentOrNull ?: return """{"error":"no token"}"""
        if (body["cancel"]?.jsonPrimitive?.booleanOrNull == true) {
            guards.remove(token)
            return "{}"
        }
        val guard = guards[token] ?: return """{"error":"That wait was cancelled. Start again."}"""
        val waited = store.clock.nowMonotonicMs() - guard.startedAtMono
        val left = guard.waitMs() - waited
        if (left > 0) return """{"error":"Not yet: ${(left + 999) / 1000} s to go.","waitMs":$left}"""
        guards.remove(token)
        if (-left > CONFIRM_MS) return """{"error":"That wait ran out. Start again."}"""
        guard.refusal()?.let { return it }
        runBlocking { guard.apply() }
        return "{}"
    }

    // ---- view ----------------------------------------------------------------------------

    @Serializable
    data class UiItem(
        val id: String,
        val text: String,
        val done: Boolean,
        /** Set on a habit item (I23, I36): the habit and where it stands. */
        val habit: UiHabit? = null,
        /** An NFC tag item (I43): only the phone, reading the tag, ticks it. */
        val tag: Boolean = false,
    )

    /**
     * A habit as a block's item shows it (I23, I36). Amounts are thousandths of the unit (minutes
     * for a timer); a check's [amount] and [unlock] are 1. [amount] counts toward this block's
     * next unlock, [spent] is what earlier ones used on [day], the habit day the item counts, and
     * [dayValue] is that day's entry. [unlock] is null for an "at most" habit, which never opens.
     * [color] is the habit's own colour, as Loop's palette index (0..19), which the page draws it in.
     */
    @Serializable
    data class UiHabit(
        val id: String,
        val name: String,
        val color: Int,
        val kind: String,
        val unit: String,
        val unlock: Long?,
        val amount: Long,
        val spent: Long,
        val day: Long,
        val dayValue: Long,
        val yesterday: Boolean,
        val focusing: Boolean,
        val onBreak: Boolean,
        /** Its last 14 habit days, oldest first: DONE, PART or NONE ([BlockEngine.habitDays]), the row's squares. */
        val days: List<String> = emptyList(),
    )

    @Serializable
    data class UiWindow(val days: List<Int>, val startMin: Int, val endMin: Int)

    @Serializable
    data class UiBlock(
        val id: String,
        val name: String,
        val mode: String,
        val hardcore: Boolean,
        val enabled: Boolean,
        val state: String,
        val blocking: Boolean,
        val phoneApps: Int,
        /** The phone apps it covers, by package: the page shows their logos (`/api/icon?key=app:<package>`). */
        val phonePackages: List<String>,
        val sites: List<String>,
        /** [sites] as the page lists them: `redd.it` folded into `reddit.com` ([Sites.shown]). */
        val shownSites: List<String>,
        val exceptSites: List<String>,
        /** I70: every site except [exceptSites]. */
        val everything: Boolean = false,
        /** I71: free channel keys. */
        val freeChannels: List<String> = emptyList(),
        /** I72: finish-video minutes (0 = off). */
        val finishVideoMs: Long = 0,
        /** I76. */
        val followFocus: Boolean = false,
        val followBed: Boolean = false,
        /** I74. */
        val bank: Boolean = false,
        /** I74: how much Save would put away now; 0 when it can't. */
        val bankSaveMs: Long = 0,
        /** I74: how long Open saved would open for; 0 when it can't. */
        val bankOpenMs: Long = 0,
        val bankLeftMs: Long = 0,
        val desktopApps: List<String>,
        val trigger: String,
        val requiredMs: Long,
        val requiredItems: Long,
        val combineOr: Boolean,
        val unlockMs: Long,
        /** What the unlock earned opens: set when it was earned, so an edit since is for the next one. */
        val earnedMs: Long? = null,
        /** I42: BOTH, PHONE or LAPTOP. A phone-only block shows how it stands on the phone. */
        val devices: String,
        val selfPaced: Boolean,
        val lockdownRemainingMs: Long,
        val lockdownMs: Long,
        val allowanceMs: Long,
        val allowanceUsedMs: Long,
        /** The row rule (I32): its length and break, 0 when off; how much of this row is used; a running break. */
        val rowMs: Long,
        val rowBreakMs: Long,
        val rowUsedMs: Long,
        val rowBreakRemainingMs: Long,
        val opensPerDay: Int,
        val opensUsed: Int,
        val openWaitS: Int,
        val perDevice: Boolean,
        val timerMs: Long,
        val timerRunning: Boolean,
        /** I16: the phone's apps whose time counts, by the last part of their package; empty for a wait on the block page. */
        val habitApps: List<String> = emptyList(),
        /** The same by their packages, for the form. */
        val habitPackages: List<String> = emptyList(),
        val items: List<UiItem>,
        val redeemRejection: String?,
        val scheduleText: String?,
        val scheduleDays: List<Int>,
        val scheduleStart: Int?,
        val scheduleEnd: Int?,
        val moreWindows: List<UiWindow>,
        /** I44: what's keeping it blocked (a [BlockReason]'s name), null when it isn't blocking. */
        val reason: String?,
        val headline: UiHeadline,
        val hasLimit: Boolean,
        val limitFirst: Boolean,
        val habitFirst: Boolean,
        /** Hours blocked outright (I44); null days when it has none, a null start when they are whole days. */
        val hoursText: String?,
        val hoursDays: List<Int>?,
        val hoursStart: Int?,
        val hoursEnd: Int?,
        val hoursMore: List<UiWindow>,
        /** I39: when its lock ends, while it is locked. */
        val lockedUntilWall: Long? = null,
        /** I9: an earned unlock that can open now, what it spends of today's unlock time ([BlockTexts.unlockCost]). */
        val unlockCost: String? = null,
        /** On and doing its work: not off (I58), and not only watching (I63). */
        val inForce: Boolean = enabled,
        /** Holding anything back now, a group of its targets with minutes of its own included (I64). */
        val holding: Boolean = blocking,
        /** I63: since when it only watches; null when it does more, or is off. */
        val watchSinceWall: Long? = null,
        /** I61: a change waiting for the morning: "tomorrow 06:00", and whether it deletes the block. */
        val pending: UiPending? = null,
        /** The daily limit as the form has it (I65); null without one. [allowanceMs] is what today has. */
        val daily: DayLimit? = null,
        val byDayText: String? = null,
        val stepText: String? = null,
        val carryHalf: Boolean = false,
        val caps: List<UiCap> = emptyList(),
        val windDownMs: Long = 0,
        /** I67: the kinds of app it blocks on the phone, by [com.xern.xrnrule.domain.AppKind.id]; the page has their names. */
        val kinds: List<String> = emptyList(),
        /** I60: when it is locked every week; null days when never, a null start for whole days. */
        val lockText: String? = null,
        val lockDays: List<Int>? = null,
        val lockStart: Int? = null,
        val lockEnd: Int? = null,
        val lockMore: List<UiWindow> = emptyList(),
        /** I64: whether it can be one of those made into one. */
        val combinable: Boolean = false,
        /** What tomorrow is that today isn't ([BlockTexts.tomorrow]). */
        val tomorrow: String? = null,
    )

    /** Time left on what's in front, for the bar widget. */
    @Serializable
    data class UiFront(val left: UiLeft? = null, val label: String? = null, val app: String? = null, val site: String? = null)

    @Serializable
    data class UiLeft(val ms: Long, val kind: String)

    /** One better thing on the block page: cards due, else the next open habit. */
    @Serializable
    data class UiBetter(val kind: String, val label: String, val href: String? = null, val habitId: String? = null)

    @Serializable
    data class UiPending(val at: String, val deletes: Boolean, val turnsOff: Boolean = false)

    /** Minutes: each day's, those of weekdays with their own, and where they are going, [stepBy] less a week. */
    @Serializable
    data class DayLimit(val minutes: Long, val byDay: Map<Int, Long> = emptyMap(), val stepTo: Long? = null, val stepBy: Long? = null)

    /** I64: some of a block's targets, as [TargetCap.keys] names them, with minutes of their own. */
    @Serializable
    data class UiCap(val targets: List<String>, val limitMs: Long, val usedMs: Long)

    /** The block page's app or site: what blocks it, and whether minutes can be bought past it (I34). */
    @Serializable
    data class UiSubject(
        val blocked: Boolean,
        val blockers: List<String>,
        /** Why minutes can't be bought, or null if they can. */
        val overrideRejection: String?,
        /** A wait under way for these blockers: when it's over (wall ms). */
        val overrideReadyAtWall: Long?,
        /** What the block page leads with: when it's back, and why it isn't now. */
        val back: String? = null,
        val why: String? = null,
        /** I53: it's only pausing before it opens by itself. */
        val opening: Boolean = false,
        /** Each blocker's reason for this app or site itself: its own minutes (I60) can hold it while the block as a whole is open. */
        val reasons: Map<String, String> = emptyMap(),
        /** The blocker that is earned and can open now, when it's the one the page speaks for. */
        val ready: String? = null,
    )

    @Serializable
    data class UiSettings(
        val phrase: String,
        val waitMs: Long,
        val grantMs: Long,
        val perDay: Int,
        val showClock: Boolean,
        val blockOtherBrowsers: Boolean,
        /** I61: loosenings take hold the next morning; [pending]: one of these settings is waiting for it. */
        val loosenNextDay: Boolean = false,
        val pending: String? = null,
    )

    /** A block being made that has to wait for the morning (I61): it would open what others block. */
    @Serializable
    data class UiComing(val id: String, val name: String, val at: String)

    @Serializable
    data class UiHeadline(val text: String, val tone: String)

    @Serializable
    data class UiState(
        val nowWall: Long,
        val blocks: List<UiBlock>,
        val pauseRemainingMs: Long,
        val canPause: Boolean,
        /** Whether a break would lift anything: not with every soft block locked (I50). */
        val breakLifts: Boolean,
        /** Set when the phone has stopped reaching the server. */
        val phoneQuiet: String?,
        val unlockUsedMs: Long,
        /** I9: with every open unlock at its full length, which is what the next one is measured against. */
        val unlockCommittedMs: Long,
        /** I9: how much of it is last evening's, which counts until 04:00. */
        val eveningUsedMs: Long = 0,
        val dailyCapMs: Long,
        /** I40: emergency unlocks left, on every device together; the lock dialog shows it. */
        val emergencyLeft: Int = Defaults.EMERGENCY_UNLOCKS,
        val sync: SyncStatus?,
        val loop: SyncStatus?,
        val syncConfigured: Boolean,
        /** Why it isn't syncing with the server it was given ([Config.syncRefusal]), or null. */
        val syncOff: String? = null,
        val habitsUrl: String?,
        val kwinSeenAgoMs: Long?,
        /** What reports the windows: "kwin" or "hyprland". */
        val windowSystem: String = "kwin",
        val extensionMissing: Boolean,
        /** What blocks are doing now, in a line (BlockTexts.summary). */
        val summary: String? = null,
        /** When the home server last answered, 304s and long polls included. */
        val lastContactWall: Long? = null,
        /** When the phone last checked in with the home server, as the server last said; for the page's title. */
        val phoneSeenWall: Long? = null,
        val extensionVersion: String?,
        /** I56: browsers paired; whether one was refused lately for not being paired; whether an unpaired one is still taken. */
        val extensionPaired: Int = 0,
        val extensionRefused: Boolean = false,
        val pairingGrace: Boolean = false,
        val extensionNoIncognito: Boolean = false,
        val extensionLatest: String?,
        val blockedApps: List<String>,
        val blockedSites: List<String>,
        val siteExceptions: Map<String, List<String>>,
        val appNames: Map<String, String>,
        val settings: UiSettings,
        /** A clock or time zone set by hand, which blocks leave out (ClockGuard, I54). */
        val clockNote: String? = null,
        val subject: UiSubject?,
        val coming: List<UiComing> = emptyList(),
        /** This daemon's version, and the checkout it was built from. */
        val version: String? = DAEMON_VERSION,
        val build: String? = DAEMON_BUILD,
        /** Cards still to do today, when last heard. */
        val cardsLeft: Int? = null,
        /** One better thing on the block page (cards, else a habit). */
        val better: UiBetter? = null,
        /** Where the learn page is, for the cards button (`#review`). */
        val learnUrl: String? = null,
    )

    private fun view(app: String? = null, site: String? = null): UiState {
        val world = store.world.value
        val engine = store.engine
        val clock = store.clock
        val blocks = world.blocks.map { b -> uiBlock(world, b) }
        val appIds = world.blocks.flatMap { it.targetDesktopApps }.toSet()
        val subject = if (app == null && site == null) null else subject(world, app, site?.let(Sites::normalizeTarget))
        return UiState(
            nowWall = clock.nowWallMs(),
            blocks = blocks,
            pauseRemainingMs = engine.pauseRemainingMs(world, clock),
            canPause = engine.canPause(world, clock),
            breakLifts = world.blocks.any { engine.pausable(it, clock) },
            phoneQuiet = shared.phoneQuietMs()?.let(PhoneWatch::text),
            unlockUsedMs = engine.unlockUsedTodayMs(world, clock),
            unlockCommittedMs = engine.unlockCommittedMs(world, clock),
            eveningUsedMs = engine.eveningUsedMs(world, clock),
            dailyCapMs = world.settings.dailyCapMs,
            emergencyLeft = BlockEdits.emergencyLeft(world),
            sync = shared.status.value,
            loop = habitClient.status.value,
            syncConfigured = config.syncConfigured,
            syncOff = config.syncRefusal,
            habitsUrl = if (config.syncConfigured) "${config.loopUrl}/" else null,
            // Losing Hyprland reports once more (nothing in front), so having been seen doesn't say it is still there.
            kwinSeenAgoMs = enforcer.kwinSeenAtMs.takeIf { it > 0 && enforcer.windowSystem.watching() != false }?.let { System.currentTimeMillis() - it },
            windowSystem = enforcer.windowSystem.name,
            extensionMissing = foreground.extensionMissing() && world.blocks.any { it.hasSites },
            summary = BlockTexts.summary(engine, world, clock),
            lastContactWall = shared.lastContactWall,
            phoneSeenWall = shared.phoneSeenWall,
            extensionVersion = foreground.extensionVersion,
            extensionPaired = gate.paired,
            extensionRefused = gate.refusedLately(),
            pairingGrace = gate.graceOpen,
            extensionNoIncognito = foreground.incognitoAllowed == false,
            extensionLatest = BUILT_WITH_EXTENSION?.takeIf { latest -> foreground.extensionVersion?.let { ExtensionApi.isOlder(it, latest) } == true },
            blockedApps = world.appliedShield.blockedPackages.filter { it in appIds },
            blockedSites = world.appliedShield.blockedSites.toList(),
            siteExceptions = world.appliedShield.siteExceptions.mapValues { it.value.sorted() },
            appNames = appIds.associateWith(DesktopApps::name),
            settings = world.settings.let {
                UiSettings(
                    it.overridePhrase, it.overrideWaitMs, it.overrideGrantMs, it.overridesPerDay, it.showClock, it.blockOtherBrowsers,
                    it.loosenNextDay, world.pendingSettings?.let { p -> BlockTexts.dayTime(p.dueWall, clock) },
                )
            },
            subject = subject,
            clockNote = (clock as? ClockGuard)?.note(),
            coming = world.pendingEdits.mapNotNull { (id, p) ->
                p.after?.takeIf { p.before == null && world.block(id) == null }?.let { UiComing(id, it.name, BlockTexts.dayTime(p.dueWall, clock)) }
            },
            cardsLeft = outside?.cards?.left(clock.nowMonotonicMs()),
            better = better(world, outside?.cards?.left(clock.nowMonotonicMs()), subject?.blockers.orEmpty()),
            learnUrl = config.server.takeIf { it.isNotEmpty() }?.let { "$it/xrnlrn" },
        )
    }

    /** Time left on the app or site in front (the bar's feed). */
    private fun front(): String {
        val (app, site) = foreground.sent ?: (null to null)
        val left = store.engine.timeLeft(store.world.value, app, site, store.clock)
        val label = left?.blockId?.let { store.world.value.block(it)?.name }
        return json.encodeToString(
            UiFront.serializer(),
            UiFront(left?.let { UiLeft(it.ms, it.kind.name) }, label, app, site),
        )
    }

    /**
     * I69: hold every block in force until [minutes] from now. Never shortens an existing hold.
     * Used by the 50-minute focus key.
     */
    private fun lockdownAll(body: JsonObject): String {
        val minutes = body["minutes"]?.jsonPrimitive?.longOrNull?.coerceIn(1, Defaults.HOLD_MAX_MS / 60_000) ?: return error("Set how many minutes")
        val until = store.clock.nowWallMs() + minutes * 60_000
        val world = store.world.value
        val ids = world.blocks.filter { it.inForce && world.appliesHere(it) && world.locksOnLaptop(it) }.map { it.id }
        for (id in ids) runBlocking { store.dispatchAndGet(BlockEvent.StartLockdown(id, until)) }
        return """{"held":${ids.size},"untilWall":$until}"""
    }

    /**
     * Cards due, else the next timer habit that could open something: only a timer can be started
     * from a button (I37). Those of the blocks holding this page ([holding]) come first.
     */
    private fun better(world: World, cards: Int?, holding: List<String>): UiBetter? {
        if (cards != null && cards > 0) {
            val href = config.server.takeIf { it.isNotEmpty() }?.let { "$it/xrnlrn#review" }
            return UiBetter("cards", if (cards == 1) "Review 1 card" else "Review $cards cards", href = href)
        }
        val habit = world.blocks.asSequence()
            .filter { it.mode == BlockMode.HABIT && it.inForce && world.appliesHere(it) && it.state == BlockState.ARMED }
            .sortedBy { it.id !in holding }
            .flatMap { world.items(it.id) }
            .mapNotNull { item -> item.habitId?.let(world::habit)?.takeIf { !item.done && it.kind == HabitKind.TIMER }?.let { item to it } }
            .firstOrNull()
            ?: return null
        return UiBetter("habit", habit.second.name, habitId = habit.second.id)
    }

    private fun subject(world: World, app: String?, site: String?): UiSubject {
        val target = Target(pkg = app, site = site)
        val blockers = store.engine.blockersOf(world, app, site, store.clock)
        val ids = blockers.map { it.id }.toSet()
        val pending = world.pendingOverride?.takeIf { it.blockIds == ids }
        val lead = BlockTexts.leading(store.engine, world, blockers, store.clock, target)
        val back = lead?.let { BlockTexts.back(store.engine, world, it, store.clock, target) }
        return UiSubject(
            blocked = blockers.isNotEmpty(),
            blockers = ids.toList(),
            overrideRejection = if (blockers.isEmpty()) null else store.engine.overrideRejection(world, blockers, store.clock)?.name,
            overrideReadyAtWall = pending?.let { it.sinceWall + world.settings.overrideWaitMs },
            back = back?.at,
            why = BlockTexts.why(store.engine, world, back, lead, store.clock),
            reasons = blockers.mapNotNull { b -> store.engine.blockReason(world, b, store.clock, target)?.let { b.id to it.name } }.toMap(),
            ready = lead?.id?.takeIf { back == null && store.engine.redeemRejection(world, it, store.clock) == null },
            opening = lead != null && store.engine.blockReason(world, lead, store.clock, target) == BlockReason.WAIT,
        )
    }

    private fun uiBlock(here: World, b: Block): UiBlock {
        // A phone-only block shows how it stands on the phone, not "not blocking" (I42).
        val world = if (here.appliesHere(b)) here else here.copy(deviceKind = null)
        val engine = store.engine
        val clock = store.clock
        val progress = world.progress[b.id]
        val w = b.schedule.activeWindow
        val days = b.schedule.activeDays
        val hours = b.blockedHours
        fun windows(s: Schedule?) = s?.moreWindows.orEmpty().map { UiWindow(it.days.sorted(), it.window.startMinuteOfDay, it.window.endMinuteOfDay) }
        val today = clock.epochDay()
        val daily = if (b.dailyAllowanceMs > 0) DayLimitForm.of(b, today) else null // as stepped down by today (I65)
        return UiBlock(
            id = b.id,
            name = b.name,
            mode = b.mode.name,
            hardcore = b.enforcementTier == EnforcementTier.HARDCORE,
            enabled = b.enabled,
            state = b.state.name,
            blocking = engine.isBlocking(world, b, clock),
            phoneApps = b.targetPackages.size,
            phonePackages = b.targetPackages.sorted(),
            sites = b.targetSites.sorted(),
            shownSites = Sites.shown(b.targetSites.sorted()),
            exceptSites = b.exceptSites.sorted(),
            everything = b.everything,
            freeChannels = b.freeChannels.sorted(),
            finishVideoMs = b.finishVideoMs,
            followFocus = b.followFocus,
            followBed = b.followBed,
            bank = b.bank,
            bankSaveMs = engine.bankSaveMs(world, b.id, clock),
            bankOpenMs = engine.bankOpenMs(world, b.id, clock),
            bankLeftMs = engine.bankLeftMs(world, b, clock),
            desktopApps = b.targetDesktopApps.sorted(),
            trigger = b.trigger.type.name,
            requiredMs = if (b.trigger.type == TriggerType.CHECKLIST) 0 else b.trigger.requiredAmount,
            requiredItems = if (b.trigger.type == TriggerType.CHECKLIST) b.trigger.requiredAmount else Defaults.ALL_ITEMS,
            combineOr = b.trigger.combineMode.name == "OR",
            unlockMs = b.reward.unlockDurationMs,
            earnedMs = world.credits[b.id]?.amountMs?.takeIf { b.state == BlockState.EARNED },
            devices = b.devices.name,
            selfPaced = b.selfPaced,
            lockdownRemainingMs = engine.lockdownRemainingMs(world, b.id, clock),
            lockdownMs = b.lockdownMs,
            allowanceMs = engine.limitTodayMs(world, b, clock),
            allowanceUsedMs = if (b.hasLimit) engine.allowanceUsedMs(world, b, clock) else 0,
            rowMs = b.sessionMs,
            rowBreakMs = b.sessionBreakMs,
            rowUsedMs = engine.rowUsedMs(world, b, clock),
            rowBreakRemainingMs = engine.rowBreakRemainingMs(world, b, clock),
            opensPerDay = b.opensPerDay,
            opensUsed = engine.opensUsed(world, b, clock),
            openWaitS = b.openWaitS,
            perDevice = b.perDevice,
            timerMs = progress?.accumulatedMs ?: 0,
            timerRunning = progress?.timerRunning == true,
            habitPackages = b.trigger.habitPackages.sorted(),
            habitApps = b.trigger.habitPackages.map { it.substringAfterLast('.') }.sorted(),
            items = world.items(b.id).map { item ->
                val habit = item.habitId?.let(world::habit)
                UiItem(
                    item.id, habit?.name ?: item.text, item.done,
                    tag = item.tag != null,
                    habit = habit?.let { h ->
                        val focus = world.focus?.takeIf { it.habitId == h.id }
                        val day = engine.itemDay(world, item, clock)
                        UiHabit(
                            id = h.id,
                            name = h.name,
                            color = h.paletteColor.coerceIn(0, 19),
                            kind = h.kind.name,
                            unit = h.unit,
                            unlock = h.unlockUnit,
                            amount = engine.habitAvailable(world, item, clock),
                            spent = item.spentOn(day),
                            day = day,
                            dayValue = when {
                                h.numerical -> engine.habitAmount(world, h.id, day, clock)
                                item.countsGoal -> engine.checkValue(world, h, day)
                                else -> world.entry(h.id, day)?.value ?: HabitEntry.UNKNOWN
                            },
                            yesterday = item.linkedDay == LinkedDay.YESTERDAY,
                            focusing = focus?.running == true,
                            onBreak = focus?.resumeAtWall != null,
                            days = engine.habitDays(world, h, clock).map { it.name },
                        )
                    },
                )
            },
            redeemRejection = if (b.state == BlockState.EARNED) engine.redeemRejection(world, b.id, clock)?.name else null,
            scheduleText = scheduleText(b.schedule),
            scheduleDays = days.sorted(),
            scheduleStart = w?.startMinuteOfDay,
            scheduleEnd = w?.endMinuteOfDay,
            moreWindows = windows(b.schedule),
            reason = engine.blockReason(world, b, clock)?.name,
            headline = BlockTexts.headline(engine, world, b, clock).let { UiHeadline(it.text, it.tone.name) },
            hasLimit = b.hasLimit,
            limitFirst = b.limitComesFirst,
            habitFirst = b.habitFirst,
            hoursText = hours?.let { scheduleText(it) ?: "all day" },
            hoursDays = hours?.activeDays?.sorted(),
            hoursStart = hours?.activeWindow?.startMinuteOfDay,
            hoursEnd = hours?.activeWindow?.endMinuteOfDay,
            hoursMore = windows(hours),
            lockedUntilWall = b.lock?.untilWall?.takeIf { BlockEdits.locked(b, clock.nowWallMs()) },
            unlockCost = if (b.state == BlockState.EARNED) BlockTexts.unlockCost(engine, world, b.id, clock) else null,
            inForce = b.inForce,
            holding = engine.isBlockingAny(world, b, clock),
            watchSinceWall = b.watchSinceWall.takeIf { it > 0 && b.enabled },
            pending = world.pendingEdits[b.id]?.let { UiPending(BlockTexts.dayTime(it.dueWall, clock), deletes = it.after == null, turnsOff = b.enabled && it.after?.enabled == false) },
            daily = daily?.let { DayLimit(it.minutes, it.byDay, it.stepTo, it.stepBy) },
            byDayText = daily?.let { form -> BlockTexts.byDay(form.byDay.mapValues { (_, minutes) -> minutes * 60_000L }) },
            stepText = b.stepDown?.takeIf { b.limitOn(today) > it.toMs }?.let(BlockTexts::stepDown),
            carryHalf = b.carryHalf,
            caps = b.caps.map { UiCap(it.keys.sorted(), it.ms, engine.capUsedMs(world, b, it, clock)) },
            windDownMs = b.windDownMs,
            kinds = b.targetCategories.sorted(),
            lockText = b.lockHours?.let { scheduleText(it) ?: "all day" },
            lockDays = b.lockHours?.activeDays?.sorted(),
            lockStart = b.lockHours?.activeWindow?.startMinuteOfDay,
            lockEnd = b.lockHours?.activeWindow?.endMinuteOfDay,
            lockMore = windows(b.lockHours),
            combinable = BlockDraft.combinable(b),
            tomorrow = BlockTexts.tomorrow(b, clock),
        )
    }

    /** A schedule in words; null when it's simply always. */
    private fun scheduleText(s: Schedule): String? = BlockTexts.schedule(s).takeUnless { s == Schedule.ALWAYS }

    // ---- plumbing ------------------------------------------------------------------------

    private fun static(ex: HttpExchange, path: String) {
        val name = when (path) {
            "/", "/block", "/pair" -> "index.html"
            else -> path.removePrefix("/")
        }
        if (name.contains("..") || name.contains('/')) return send(ex, 404, "not found")
        val bytes = javaClass.getResourceAsStream("/web/$name")?.use { it.readBytes() } ?: return send(ex, 404, "not found")
        val type = when (name.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "js" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "svg" -> "image/svg+xml"
            "woff2" -> "font/woff2"
            else -> "application/octet-stream"
        }
        ex.responseHeaders.add("Content-Type", type)
        // Fonts never change within a version; everything else is read fresh.
        ex.responseHeaders.add("Cache-Control", if (type == "font/woff2") "private, max-age=86400" else "no-store")
        secure(ex)
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun body(ex: HttpExchange): String = ex.requestBody.use { it.readBytes().decodeToString() }

    /**
     * A website's own icon ([SiteIconCache]); 404 until the laptop has it. Only for a site a block
     * names, or a host under one (the block page shows the host it stands in for): an `<img>` on
     * any web page can ask, and would have the daemon fetch any host's home page and keep a file
     * for each. [secure] keeps such a page from telling by the answer which sites are blocked.
     */
    private fun siteIcon(ex: HttpExchange, host: String) {
        val icon = (if (named(host)) siteIcons.icon(host) else null) ?: return send(ex, 404, "no icon yet")
        sendIcon(ex, icon)
    }

    /** Whether a block names [host], or a site [host] is under, or covers every site (I70). */
    private fun named(host: String): Boolean =
        store.world.value.blocks.any { b ->
            b.everything || (b.targetSites + b.exceptSites).any { Sites.matches(host, Sites.hostOf(it)) }
        }

    /**
     * The logo of what an [Icons] key names, for the pages' rows and tiles; 404 when there's none:
     * a site's from the laptop's own [siteIcons] (under the same rule as [siteIcon]), a laptop
     * app's own ([laptopIcons]), else the copy kept of the server's, which is how the phone's apps
     * get here ([serverIcons]).
     */
    private fun icon(ex: HttpExchange, key: String) {
        if (!Icons.valid(key)) return send(ex, 404, "no icon")
        val own = when {
            key.startsWith("site:") -> key.removePrefix("site:").takeIf(::named)?.let(siteIcons::icon)
            key.startsWith("desk:") -> laptopIcons.icon(key.removePrefix("desk:"))
            else -> null
        }
        val icon = own ?: serverIcons?.icon(key) ?: return send(ex, 404, "no icon")
        sendIcon(ex, icon)
    }

    private fun sendIcon(ex: HttpExchange, icon: SiteIcons.Icon) {
        ex.responseHeaders.add("Content-Type", icon.type) // a raster type, from the bytes themselves
        ex.responseHeaders.add("Cache-Control", "private, max-age=86400")
        secure(ex)
        ex.sendResponseHeaders(200, icon.bytes.size.toLong())
        ex.responseBody.use { it.write(icon.bytes) }
    }

    private fun send(ex: HttpExchange, code: Int, text: String) {
        val bytes = text.encodeToByteArray()
        ex.responseHeaders.add("Content-Type", if (text.startsWith("{") || text.startsWith("[")) "application/json" else "text/plain; charset=utf-8")
        ex.responseHeaders.add("Cache-Control", "no-store")
        secure(ex)
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    /**
     * No other site may frame these pages (a click there could press our buttons), run scripts
     * in them that aren't ours, learn from a Referer where a blocked tab went back from, or load
     * what we answer as its own image or script, which would tell it, for one, an icon from a 404.
     */
    private fun secure(ex: HttpExchange) {
        ex.responseHeaders.add("Content-Security-Policy", CONTENT_POLICY)
        ex.responseHeaders.add("Cross-Origin-Resource-Policy", "same-origin")
        ex.responseHeaders.add("X-Frame-Options", "DENY")
        ex.responseHeaders.add("X-Content-Type-Options", "nosniff")
        ex.responseHeaders.add("Referrer-Policy", "no-referrer")
    }

    private fun parseQuery(raw: String?): Map<String, String> =
        raw.orEmpty().split('&').filter { it.contains('=') }.associate {
            URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
        }

    companion object {
        const val GUARD_MS = Defaults.LOOSEN_WAIT_MS

        /** A call to the extension's door that isn't the extension's (I56). */
        private const val NOT_PAIRED = """{"error":"not paired"}"""

        /** How long after its wait a loosening can still be confirmed. */
        private const val CONFIRM_MS = 5 * 60_000L
        private const val CONTENT_POLICY = "default-src 'self'; style-src 'self'; img-src 'self' data:; object-src 'none'; " +
            "base-uri 'none'; form-action 'self'; frame-ancestors 'none'"

        private val VERSION_LINES: List<String> = runCatching {
            LocalServer::class.java.getResourceAsStream("/xrnrule-desktop.version")!!.use { it.readBytes().decodeToString() }.lines().map { it.trim() }
        }.getOrDefault(emptyList())

        /** This daemon's version, and `git describe` of the checkout it was built from (desktop/build.gradle.kts writes both). */
        val DAEMON_VERSION: String? = VERSION_LINES.getOrNull(0)?.takeIf { it.isNotEmpty() && it.length <= 64 }
        val DAEMON_BUILD: String? = VERSION_LINES.getOrNull(1)?.takeIf { it.isNotEmpty() && it.length <= 64 }

        /** The extension's version when this daemon was built (`extension-manifest.json`, see the build). */
        private val BUILT_WITH_EXTENSION: String? = runCatching {
            val text = LocalServer::class.java.getResourceAsStream("/extension-manifest.json")!!.use { it.readBytes().decodeToString() }
            Regex("\"version\"\\s*:\\s*\"([0-9.]+)\"").find(text)?.groupValues?.get(1)
        }.getOrNull()
    }
}
