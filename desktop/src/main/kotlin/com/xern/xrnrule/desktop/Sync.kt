package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.HabitChanges
import com.xern.xrnrule.domain.HabitRecords
import com.xern.xrnrule.domain.HabitWrite
import com.xern.xrnrule.domain.HabitWriteResult
import com.xern.xrnrule.domain.SeenSettings
import com.xern.xrnrule.domain.SharedState
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.sharedSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream

/** How the last attempt went, for the local page. */
@Serializable
data class SyncStatus(val atWallMs: Long, val ok: Boolean, val message: String)

/**
 * The server refused the login: a wrong password or device login (401), or ([why] set) a device
 * login it knows that doesn't reach this service or was made for another device (403).
 */
class AuthException(val deviceLogin: Boolean = false, val why: String? = null) :
    IOException(why ?: "the server refused the ${if (deviceLogin) "device login" else "user name or password"}")

/**
 * JSON over HTTPS to the two sync services, with the sync password (Basic) or a device login
 * (`Bearer xrndev_…`, [DeviceLogin]). Blocking: call on [Dispatchers.IO]. [onServerTime] gets
 * each answer's [serverDate] and how long the request took (I54).
 */
class Http(user: String, password: String, private val onServerTime: (dateMs: Long, tookMs: Long) -> Unit = { _, _ -> }) {
    /** The password every request sends now; [login] changes it. */
    @Volatile
    var password: String = password
        private set

    // HTTP/1.1, not the client's default HTTP/2, which shares one connection and keeps reusing it
    // after a request times out: a VPN dropping or a new Wi-Fi left sync dead until the daemon
    // restarted. Here a request that times out takes its connection with it.
    private val client = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(15))
        .build()
    @Volatile
    private var auth = DeviceLogin.authorization(user, password)

    /** From now on, [user] and [password]: the password file read again after a refusal ([LoginPace]). */
    fun login(user: String, password: String) {
        this.password = password
        auth = DeviceLogin.authorization(user, password)
    }

    /** A refused login, as [AuthException]: any 401, and a device login's 403 (with the server's reason). */
    private fun refused(status: Int, body: () -> String) {
        val token = DeviceLogin.isToken(password)
        if (status == 401) throw AuthException(deviceLogin = token)
        if (status == 403 && token) throw AuthException(deviceLogin = true, why = body().trim().take(200))
    }

    fun send(url: String, method: String = "GET", body: String? = null, headers: Map<String, String> = emptyMap(), timeoutS: Long = 20): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI(url))
            .timeout(Duration.ofSeconds(timeoutS))
            .header("Authorization", auth)
            .header("X-Device", "laptop")
        headers.forEach { (k, v) -> builder.header(k, v) }
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)
        if (body != null) builder.header("Content-Type", "application/json; charset=utf-8")
        val sent = System.nanoTime()
        val response = client.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
        val took = (System.nanoTime() - sent) / 1_000_000
        serverDate(response.uri(), response.headers().firstValue("Date").orElse(null))?.let { onServerTime(it, took) }
        refused(response.statusCode()) { response.body().orEmpty() }
        return response
    }

    /**
     * A GET whose answer may come gzipped, the server's event log for one, which runs to
     * megabytes over 120 days: its text and status.
     */
    fun getText(url: String, timeoutS: Long = 30): Pair<Int, String> {
        val request = HttpRequest.newBuilder(URI(url))
            .timeout(Duration.ofSeconds(timeoutS))
            .header("Authorization", auth)
            .header("X-Device", "laptop")
            .header("Accept-Encoding", "gzip")
            .GET()
            .build()
        val sent = System.nanoTime()
        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        val took = (System.nanoTime() - sent) / 1_000_000
        serverDate(response.uri(), response.headers().firstValue("Date").orElse(null))?.let { onServerTime(it, took) }
        refused(response.statusCode()) { response.body().decodeToString() }
        val gzipped = response.headers().firstValue("Content-Encoding").orElse("").equals("gzip", ignoreCase = true)
        val bytes = if (gzipped) GZIPInputStream(response.body().inputStream()).use { it.readBytes() } else response.body()
        return response.statusCode() to bytes.decodeToString()
    }

    /** A request whose body and answer are bytes, an icon's: the status and the answer. */
    fun bytes(url: String, method: String = "GET", body: ByteArray? = null, timeoutS: Long = 20): Pair<Int, ByteArray> {
        val builder = HttpRequest.newBuilder(URI(url))
            .timeout(Duration.ofSeconds(timeoutS))
            .header("Authorization", auth)
            .header("X-Device", "laptop")
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body)
        if (body != null) builder.header("Content-Type", "application/octet-stream")
        val response = client.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofByteArray())
        refused(response.statusCode()) { response.body().decodeToString() }
        return response.statusCode() to response.body()
    }

    companion object {
        /**
         * The time an answer says it was sent, when it came over HTTPS from another machine: a
         * time setting the laptop's clock doesn't change. Not over plain HTTP, where anything on the
         * way can write it, nor from this machine, where any program can.
         */
        fun serverDate(uri: URI, date: String?): Long? {
            if (date == null || uri.scheme?.lowercase() != "https") return null
            val host = uri.host?.lowercase()?.removeSurrounding("[", "]") ?: return null
            if (host == "localhost" || host.endsWith(".localhost") || host.startsWith("127.") || host == "::1" || host == "0.0.0.0") return null
            return runCatching { ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
        }
    }
}

/**
 * The laptop's side of the shared state (contract §2.4), the same rounds as the phone's
 * `SharedSync`: read, [BlockEvent.SharedStateMerged], write back with If-Match. The server is
 * long-polled, so an unlock on the phone shows up here within a second or two.
 */
class SharedSyncClient(
    private val config: Config,
    private val store: Store,
    private val telemetry: FileTelemetry,
    private val scope: CoroutineScope,
    /** This laptop's screen time, sent once a minute while it changes (docs/laptop-screen-time.md). */
    private val usage: UsageLog? = null,
) : RemoteHistory {
    private val http = Http(config.user, config.password, serverTime(store))
    private val logins = LoginPace(config, http)
    private val baseFile = File(config.dataDir, BASE_FILE)
    private val eventsSentFile = File(config.dataDir, "events-sent")
    private var telemetrySizeSent = -1L
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val _status = MutableStateFlow<SyncStatus?>(null)
    val status: StateFlow<SyncStatus?> = _status.asStateFlow()

    /** When the server last answered, a 304 to a long poll included; "synced" alone would stand still. */
    @Volatile
    var lastContactWall: Long? = null
        private set

    /** The phone's last check-in as the server saw it, and when the server was asked. */
    @Volatile
    private var phoneSeen: Pair<Long?, Long>? = null

    /**
     * How long the phone has been quiet, or null while it's fine or nobody can tell. By the
     * store's clock, which leaves out a time set by hand (ClockGuard, I54): the raw one set a day
     * ahead had the phone quiet for a day.
     */
    fun phoneQuietMs(): Long? = phoneSeen?.let { (seen, asked) -> PhoneWatch.quietMs(seen, asked, store.clock.nowWallMs()) }

    /** The phone's last check-in as the server last said (it's asked every [PhoneWatch.CHECK_MS]), or null. */
    val phoneSeenWall: Long? get() = phoneSeen?.first

    @Serializable
    private data class Base(
        val etag: String,
        val state: SharedState,
        /** I57: the loosenings then waiting here ([World.seenSettings]), so taking a wait out of world.json by hand ends none. */
        val seen: List<SeenSettings> = emptyList(),
    )

    fun start() {
        if (!config.syncConfigured) return
        scope.launch(Dispatchers.IO) {
            while (true) {
                if (!logins.refused) runCatching {
                    val r = http.send("${config.ruleUrl}/devices")
                    if (r.statusCode() == 200) phoneSeen = PhoneWatch.seen(r.body()) to store.clock.nowWallMs()
                }
                delay(PhoneWatch.CHECK_MS)
            }
        }
        scope.launch(Dispatchers.IO) {
            for (r in requests) {
                try {
                    _status.value = SyncStatus(System.currentTimeMillis(), true, round())
                    logins.ok()
                    runCatching { sendEvents() } // best effort: what doesn't go now goes next round
                } catch (e: Exception) {
                    _status.value = SyncStatus(System.currentTimeMillis(), false, describe(e))
                    delay(if (e is AuthException) logins.refusedMs() else 5_000)
                    requests.trySend(Unit)
                }
            }
        }
        // Screen time: what grew each minute, and today's again every ten, for a server that lost it.
        usage?.let { log ->
            scope.launch(Dispatchers.IO) {
                var minute = 0
                while (true) {
                    delay(60_000)
                    if (!logins.refused) runCatching { sendUsage(log, again = minute % 10 == 0) } // best effort: it goes next minute
                    minute++
                }
            }
        }
        // Local changes: everything but allowance use goes out at once; that goes with the minute.
        scope.launch {
            store.world
                .map { SharedState.of(it).withoutUse() }
                .distinctUntilChanged()
                .collect { shared -> if (loadBase()?.state?.withoutUse() != shared) request() }
        }
        // I57: a wait begun or over goes into the base too, for the next start.
        scope.launch {
            store.world.map { it.seenSettings }.distinctUntilChanged().collect { seen -> if (loadBase()?.let { it.seen != seen } == true) request() }
        }
        scope.launch {
            while (true) {
                delay(60_000)
                if (loadBase()?.state != SharedState.of(store.world.value)) request()
            }
        }
        longPoll()
    }

    /** Which [longPoll] is the one: an older one ends once its question comes back. */
    private val polls = AtomicInteger()

    /**
     * The laptop woke up (F14). The long-poll's connection may have died in the sleep and would
     * wait out its 65 s for nothing: a round now, for what the phone did meanwhile, and a long-poll
     * on a new connection for what it does next.
     */
    fun woke() {
        if (!config.syncConfigured) return
        longPoll()
    }

    /** Remote changes: a long-poll that answers as soon as another device writes. */
    private fun longPoll() {
        val mine = polls.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            request()
            while (polls.get() == mine) {
                try {
                    val etag = loadBase()?.etag
                    // While the login is refused the rounds alone try it, at their pace (LoginPace).
                    if (etag == null || logins.refused) {
                        delay(2_000)
                        continue
                    }
                    val r = http.send("${config.ruleUrl}/state?wait=50", headers = mapOf("If-None-Match" to etag), timeoutS = 65)
                    when (r.statusCode()) {
                        304 -> lastContactWall = System.currentTimeMillis()
                        200 -> {
                            lastContactWall = System.currentTimeMillis()
                            request()
                            delay(1_000) // let the round store the new base before asking again
                        }
                        // Any other answer comes at once (a 503 for an unreadable copy, Funnel's 502
                        // while the server restarts, a 429 to a locked-out address): asked again at
                        // once, it was a request a moment for as long as it lasted.
                        else -> {
                            request()
                            delay(SyncPace.afterRefusalMs(r))
                        }
                    }
                } catch (_: Exception) {
                    // A dropped long-poll isn't a failure by itself, and a later 304 wouldn't
                    // clear one: a round says whether the server is really out of reach.
                    delay(10_000)
                    request()
                }
            }
        }
    }

    fun request() {
        requests.trySend(Unit)
    }

    /**
     * I39 at a start, before anything is reported: the world as read from disk, merged with the
     * base as a round in which the server changed nothing. A block locked there and loosened or
     * deleted in `world.json` while the daemon was stopped is as it was again, network or not.
     *
     * A world that was gone or unreadable ([lostWorld], [FilePersist.lostWorld]) takes the base
     * in as a first sync (§2.4): every block the devices last agreed on is back, the locked ones
     * too, before anything is blocked, and nothing reads as deleted anywhere. Against the base as
     * a round, every block missing here would; dropping the base instead left the laptop with no
     * blocks at all until the server answered.
     *
     * The shared settings too (§2.3): one made easier in `world.json` (a shorter phrase, more
     * bought minutes, Block other browsers off) skipped the page's 60 s wait, so it is as in the
     * base again. One made on the page offline, not yet sent, goes with it. And one from the phone
     * waiting here (I57) goes on waiting from when the base says it was first seen.
     */
    suspend fun holdLocks(lostWorld: Boolean = false) {
        val base = loadBase() ?: return
        if (lostWorld) {
            System.err.println("Starting without the world: the blocks come back from ${baseFile.name}")
            store.dispatchAndGet(BlockEvent.SharedStateMerged(null, base.state))
        }
        store.dispatchAndGet(BlockEvent.SettingsHeldTo(base.state.settings, base.seen))
        if (!lostWorld) store.dispatchAndGet(BlockEvent.SharedStateMerged(base.state, base.state))
    }

    companion object {
        /** In the data dir, beside the world (see [FilePersist]). */
        const val BASE_FILE = "shared-base.json"
    }

    private suspend fun round(): String {
        repeat(4) {
            val base = loadBase()
            val local = SharedState.of(store.world.value)
            val cheap = base != null && base.state == local
            val headers = if (cheap) mapOf("If-None-Match" to base!!.etag) else emptyMap()
            val got = withContext(Dispatchers.IO) { http.send("${config.ruleUrl}/state", headers = headers) }
            lastContactWall = System.currentTimeMillis()
            if (got.statusCode() == 304) {
                // I57: a wait that ended (or a boot it went on after) since the base was written.
                val now = store.world.value
                if (base != null && now.sharedSettings == base.state.settings && now.seenSettings != base.seen) saveBase(base.copy(seen = now.seenSettings))
                return "Up to date"
            }
            check(got.statusCode() == 200) { "server answered ${got.statusCode()}" }
            val etag = got.headers().firstValue("ETag").orElse("")
            val against = SharedState.baseFor(base?.state, base?.etag, etag) // I45
            // What a device on an older xrnrule left out of the copy, it didn't change (§2.4).
            val remote = SharedState.fromServer(got.body(), against, local, json)
            val world = store.dispatchAndGet(BlockEvent.SharedStateMerged(against, remote))
            saveBase(Base(etag, remote, world.seenSettings)) // it's all in here now; a retry mustn't undo the other side
            val merged = SharedState.of(world)
            // Compared with the copy as it is, so the server gets back what such a device left out.
            if (merged == json.decodeFromString(SharedState.serializer(), got.body())) return "Up to date"
            val put = withContext(Dispatchers.IO) {
                http.send("${config.ruleUrl}/state", "PUT", json.encodeToString(SharedState.serializer(), merged), mapOf("If-Match" to etag))
            }
            if (put.statusCode() == 412) return@repeat
            check(put.statusCode() == 200) { "server answered ${put.statusCode()}" }
            saveBase(Base(put.headers().firstValue("ETag").orElse(""), merged, world.seenSettings))
            return "Sent"
        }
        throw IOException("the server kept changing; trying again")
    }

    /** The laptop's event log newer than what the server has, for the weekly review. */
    private fun sendEvents() {
        val size = telemetry.size()
        if (size == telemetrySizeSent) return
        val since = eventsSentFile.takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: 0
        val fresh = telemetry.eventsAfter(since)
        if (fresh.isNotEmpty()) {
            val body = JsonObject(mapOf("events" to JsonArray(fresh))).toString()
            val r = http.send("${config.ruleUrl}/events", "POST", body)
            check(r.statusCode() == 200) { "server answered ${r.statusCode()}" }
            writeAtomically(eventsSentFile, fresh.maxOf { it["at"]!!.jsonPrimitive.long }.toString())
        }
        telemetrySizeSent = size
    }

    /** This laptop's screen time the server hasn't got (`POST /usage`). Blocking. */
    fun sendUsage(log: UsageLog, again: Boolean = false) {
        val days = log.toSend(again)
        if (days.isEmpty()) return
        val r = http.send("${config.ruleUrl}/usage", "POST", UsageLog.body(days, DesktopApps::name).toString())
        check(r.statusCode() == 200) { "server answered ${r.statusCode()}" }
        log.sentOk(days)
    }

    /** Every device's screen time from [sinceDay] ("2026-11-26"), as the server keeps it. Blocking. */
    override fun usage(sinceDay: String): JsonObject? = runCatching {
        if (logins.refused) return@runCatching null // a refused login isn't asked again from here
        val (code, text) = http.getText("${config.ruleUrl}/usage?since=$sinceDay")
        if (code != 200) null else json.parseToJsonElement(text) as? JsonObject
    }.getOrNull()

    /** Both devices' events since [sinceMs], for the Insights page ([History]). Blocking. */
    override fun events(sinceMs: Long): List<JsonObject>? = runCatching {
        if (logins.refused) return@runCatching null // a refused login isn't asked again from here
        val (code, text) = http.getText("${config.ruleUrl}/events?since=$sinceMs")
        if (code != 200) null else (json.parseToJsonElement(text) as? JsonObject)?.objects("events")
    }.getOrNull()

    /** Each block's daily limit use as the server kept it, for the Insights page. Blocking. */
    override fun limits(): JsonObject? = runCatching {
        if (logins.refused) return@runCatching null // a refused login isn't asked again from here
        val (code, text) = http.getText("${config.ruleUrl}/limits")
        if (code != 200) null else (json.parseToJsonElement(text) as? JsonObject)?.get("limits") as? JsonObject
    }.getOrNull()

    private fun loadBase(): Base? = try {
        json.decodeFromString(Base.serializer(), baseFile.readText())
    } catch (_: Exception) {
        null
    }

    /** Fails the round when it can't be written: a base that didn't land passed as written once (WriteFailed). */
    private fun saveBase(base: Base) = writeAtomically(baseFile, json.encodeToString(Base.serializer(), base))
}

/**
 * The laptop's side of the habit server (contract §2.5), the same rounds as the phone's
 * `HabitSync`: read every record after [World.habitSyncSeq] → [BlockEvent.HabitServerPulled],
 * send what changed here naming the version it was made from → [BlockEvent.HabitServerPushed].
 * The server is long-polled, so a tick on the phone or in the web app shows up here within a
 * second or two.
 */
class HabitClient(
    private val config: Config,
    private val store: Store,
    private val scope: CoroutineScope,
) {
    private val http = Http(config.user, config.password, serverTime(store))
    private val logins = LoginPace(config, http)
    private val json = HabitRecords.json
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val _status = MutableStateFlow<SyncStatus?>(null)
    val status: StateFlow<SyncStatus?> = _status.asStateFlow()

    fun start() {
        if (!config.syncConfigured) return
        scope.launch(Dispatchers.IO) {
            for (r in requests) {
                try {
                    _status.value = SyncStatus(System.currentTimeMillis(), true, round())
                    logins.ok()
                } catch (e: Exception) {
                    _status.value = SyncStatus(System.currentTimeMillis(), false, describe(e))
                    delay(if (e is AuthException) logins.refusedMs() else 5_000)
                    requests.trySend(Unit)
                }
            }
        }
        // Local changes: a log, a tick, an edit (after a second, so a run of clicks goes as one).
        scope.launch {
            store.world
                .map { w -> w.habits.count { it.dirty } + w.habitTombstones.size + w.habitEntries.values.count { it.dirty } }
                .distinctUntilChanged()
                .collect { dirty ->
                    if (dirty > 0) {
                        delay(1_000)
                        request()
                    }
                }
        }
        longPoll()
    }

    /** Which [longPoll] is the one: an older one ends once its question comes back. */
    private val polls = AtomicInteger()

    /** The laptop woke up: a round now, and a long-poll on a new connection ([SharedSyncClient.woke]). */
    fun woke() {
        if (!config.syncConfigured) return
        longPoll()
    }

    /** Remote changes: a long-poll that answers as soon as anything is written. */
    private fun longPoll() {
        val mine = polls.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            request()
            while (polls.get() == mine) {
                try {
                    if (logins.refused) { // the rounds alone try the login while it's refused (LoginPace)
                        delay(2_000)
                        continue
                    }
                    val seq = store.world.value.habitSyncSeq
                    val page = changes(seq, waitS = 50)
                    if (page.seq > seq || HabitRecords.wentBack(store.world.value, page) || (page.dayStartHour != null && page.dayStartHour != store.world.value.habitDayStartHour)) {
                        request()
                        delay(1_000) // let the round move the seq on before asking again
                    }
                } catch (_: Exception) {
                    delay(10_000) // a round says whether the server is really out of reach
                    request()
                }
            }
        }
    }

    fun request() {
        requests.trySend(Unit)
    }

    private suspend fun round(): String {
        var world = pull()
        var sent = 0
        repeat(4) {
            val (habits, entries, push) = HabitRecords.pending(world)
            if (push.isEmpty) return if (sent == 0) "Up to date" else "Sent $sent"
            val r = http.send("${config.loopUrl}/api/changes", "POST", json.encodeToString(HabitWrite.serializer(), HabitWrite(habits, entries)))
            check(r.statusCode() == 200) { "server answered ${r.statusCode()}" }
            val result = json.decodeFromString(HabitWriteResult.serializer(), r.body())
            sent += result.accepted.habits.size + result.accepted.entries.size
            world = store.dispatchAndGet(
                BlockEvent.HabitServerPushed(push, result.acceptance(), result.rejected.habits, result.rejected.entries),
            )
        }
        throw IOException("the server kept changing; will try again")
    }

    /** Every record after what the laptop has read, a page at a time. */
    private suspend fun pull(): World {
        var world = store.world.value
        repeat(200) {
            val page = changes(world.habitSyncSeq)
            if (HabitRecords.wentBack(world, page)) {
                // §2.5: the server went back (restored from a backup). Read all of it again and
                // send back whatever it lost; otherwise nothing it gets until it passes our seq shows here.
                val all = HabitRecords.readAll(200) { changes(it) }
                return store.dispatchAndGet(
                    BlockEvent.HabitServerPulled(all.habits, all.entries, all.seq, all.dayStartHour, full = true, epoch = all.epoch),
                )
            }
            if (HabitRecords.nothingNew(world, page)) return world
            world = store.dispatchAndGet(BlockEvent.HabitServerPulled(page.habits, page.entries, page.seq, page.dayStartHour, epoch = page.epoch))
            if (!page.more) return world
        }
        return world
    }

    private fun changes(since: Long, waitS: Int = 0): HabitChanges {
        val r = http.send(
            // The epoch the laptop knows: one that has gone back gets everyone a new one (§2.5).
            "${config.loopUrl}/api/changes?since=$since" + (store.world.value.habitServerEpoch?.let { "&epoch=$it" } ?: "") +
                if (waitS > 0) "&wait=$waitS" else "",
            timeoutS = if (waitS > 0) waitS + 15L else 20,
        )
        check(r.statusCode() == 200) { "server answered ${r.statusCode()}" }
        return json.decodeFromString(HabitChanges.serializer(), r.body())
    }
}

/**
 * A login the sync server refused: the password file read again at once (a new password since
 * the start goes in without a restart), and while that changes nothing, a wait that doubles from a
 * minute up to [SyncPace.LONGEST_MS] before the next try, the rounds alone trying. Retried every 5
 * and 10 s by every part, a changed password locked the laptop's address out within half a minute
 * (10 wrong logins in 15 minutes), on xrnrule-sync and xrnloop-sync, and with it the status page,
 * the habits web page and the bar widgets on this laptop, for as long as the daemon ran.
 */
class LoginPace(private val config: Config, private val http: Http) {
    @Volatile
    private var refusals = 0

    /** The last login was refused: nothing but the rounds asks the server till one works. */
    val refused: Boolean get() = refusals > 0

    /** After a refused login: how long before the next try. */
    fun refusedMs(): Long {
        val now = config.passwordNow()
        if (now != null && now.isNotEmpty() && now != http.password) {
            http.login(config.user, now)
            return SHORT_MS
        }
        refusals++
        return (FIRST_MS shl (refusals - 1).coerceAtMost(5)).coerceAtMost(SyncPace.LONGEST_MS)
    }

    /** A login went through. */
    fun ok() {
        refusals = 0
    }

    companion object {
        /** Before trying a password read anew. */
        const val SHORT_MS = 5_000L
        const val FIRST_MS = 60_000L
    }
}

/** How long the laptop leaves the sync servers alone after an answer that isn't the usual one. */
object SyncPace {
    /** After an answer that's neither the copy nor "unchanged". */
    const val REFUSED_MS = 10_000L

    /** At most this long, whatever a Retry-After asks. */
    const val LONGEST_MS = 15 * 60_000L

    /** [REFUSED_MS], or what the answer's Retry-After asks (a 429 to an address locked out), up to [LONGEST_MS]. */
    fun afterRefusalMs(r: HttpResponse<*>): Long {
        val asked = r.headers().firstValue("Retry-After").orElse(null)?.trim()?.toLongOrNull()
        return asked?.let { (it * 1_000).coerceIn(REFUSED_MS, LONGEST_MS) } ?: REFUSED_MS
    }
}

/** The sync server's time, for the clock guard to check the laptop's clock against (I54). */
private fun serverTime(store: Store): (Long, Long) -> Unit = { date, took -> (store.clock as? ClockGuard)?.serverTime(date, took) }

/**
 * A device login (`xrndev_<id>_<secret>`, made on the server with `xrn-device`; home-server
 * docs/device-tokens.md): one device's login to the services it names, sent as `Bearer` instead
 * of the sync password, which opens every service. The server takes it as this laptop only when
 * its name is the laptop's (`laptop-…`, X-Device: laptop), and it needs both xrnrule and xrnloop.
 */
object DeviceLogin {
    const val PREFIX = "xrndev_"

    fun isToken(secret: String): Boolean = secret.startsWith(PREFIX)

    /** The Authorization header: Bearer for a device login (the user name isn't needed), else Basic. */
    fun authorization(user: String, secret: String): String =
        if (isToken(secret)) "Bearer $secret" else "Basic " + Base64.getEncoder().encodeToString("$user:$secret".toByteArray())

    /** A refused device login in a few words: from the server's reason when it gave one (403). */
    fun refusal(why: String?): String = when {
        why == null -> "Device login refused"
        "another device" in why -> "Device login made for another device: name it laptop-…"
        "doesn't reach" in why -> "Device login doesn't reach ${why.substringAfter("doesn't reach").trim()}"
        else -> "Device login refused ($why)"
    }
}

fun describe(e: Exception): String = when (e) {
    is AuthException -> if (e.deviceLogin) DeviceLogin.refusal(e.why) else "Wrong user name or password"
    is WriteFailed -> "Can't write ${e.file.name} (${e.cause?.message ?: e.cause})"
    is java.net.ConnectException, is java.net.http.HttpTimeoutException -> "Can't reach the server"
    is IOException -> "Can't reach the server (${e.message ?: e.javaClass.simpleName})"
    else -> "Failed: ${e.message ?: e}"
}
