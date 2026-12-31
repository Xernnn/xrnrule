package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Effect
import com.xern.xrnrule.domain.Outcome
import com.xern.xrnrule.domain.HabitEntry
import com.xern.xrnrule.domain.PersistPort
import com.xern.xrnrule.domain.RuleChange
import com.xern.xrnrule.domain.ShieldPlan
import com.xern.xrnrule.domain.ShieldPort
import com.xern.xrnrule.domain.Telemetry
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.applyOutcome
import com.xern.xrnrule.domain.withoutBookkeeping
import com.xern.xrnrule.domain.worthSaving
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.StandardOpenOption
import java.time.ZoneId
import java.util.Properties

/**
 * `~/.config/xrnrule/desktop.properties`:
 *
 *     # Both sync services hang off it: /xrnrule, /xrnloop.
 *     server=https://your-server
 *     user=you
 *     # A file holding just the password (read again after a refused login); or password=...
 *     passwordFile=~/.config/xrnrule/password
 *     # Or this laptop's device login instead (xrndev_…, made with xrn-device as laptop-xrnrule
 *     # for xrnrule and xrnloop): a file holding just it, read again after a refusal. Needs no user=.
 *     # tokenFile=/run/user/1000/xrn-secret/xrnrule.token
 *     # The local page and the browser extension's door.
 *     port=47321
 *     # Only if the two services don't live at server/xrnrule, server/xrnloop:
 *     # ruleUrl=… / loopUrl=…
 *     # Don't open the block page when a blocked app is closed:
 *     # openBlockPage=false
 *
 * A comment goes on a line of its own: a properties file has none after a value, which would
 * keep it as part of the value.
 *
 * Without a server the daemon still enforces, just on its own.
 */
data class Config(
    val server: String,
    val user: String,
    val password: String,
    val port: Int,
    val dataDir: File,
    val ruleUrl: String = "$server/xrnrule",
    val loopUrl: String = "$server/xrnloop",
    val openBlockPage: Boolean = true,
    /** Where the password came from, when `passwordFile` (or `tokenFile`) named it. */
    val passwordFile: File? = null,
    /** A `passwordFile` (or `tokenFile`) named, with no `password`, that wasn't there to read: why sync is off. */
    val missingPasswordFile: File? = null,
) {
    /** [password] is a device login (`xrndev_…`), sent as Bearer: no user name needed. */
    val deviceLogin: Boolean get() = DeviceLogin.isToken(password)
    val syncConfigured: Boolean get() = syncRefusal == null && ruleUrl.startsWith("http") && (user.isNotEmpty() || deviceLogin) && password.isNotEmpty()
    val localUrl: String get() = "http://127.0.0.1:$port"

    /**
     * Why the daemon won't sync with the server it was given, or null. The password (or device
     * login) goes with every request, so over plain HTTP anyone on the way reads it; only this machine is
     * spared that. And a password file that isn't there: at login the daemon can start before the
     * keyring has written its copy, and "not syncing" with no reason sent you to a properties file
     * that was filled in.
     */
    val syncRefusal: String?
        get() = listOf(ruleUrl, loopUrl).firstOrNull { it.startsWith("http") && !private(it) }?.let { "$it isn't https" }
            ?: missingPasswordFile?.let { "${it.path} isn't there" }

    /**
     * The password as its file says now, or the one given in the properties; null when the file
     * named can't be read. Read again after a refused login, so a new password goes in without a restart.
     */
    fun passwordNow(): String? = passwordFile?.let { file -> runCatching { file.readText().trim() }.getOrNull() } ?: password.takeIf { passwordFile == null }

    /** The files holding the sync password that other users can read. */
    fun exposedFiles(configFile: File): List<File> = listOfNotNull(configFile, passwordFile).filter { f ->
        runCatching {
            Files.getPosixFilePermissions(f.toPath()).any { it == PosixFilePermission.GROUP_READ || it == PosixFilePermission.OTHERS_READ }
        }.getOrDefault(false)
    }

    companion object {
        const val DEFAULT_PORT = 47321
        private val home: String = System.getProperty("user.home")

        /** Whether [url] is HTTPS, or HTTP to this machine. */
        private fun private(url: String): Boolean {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            val host = uri.host?.lowercase()?.removeSurrounding("[", "]")
            return when (uri.scheme?.lowercase()) {
                "https" -> true
                "http" -> host == "localhost" || host == "::1" || host?.startsWith("127.") == true
                else -> false
            }
        }

        fun file(): File = System.getenv("XRNRULE_CONFIG")?.let(::File)
            ?: File(System.getenv("XDG_CONFIG_HOME") ?: "$home/.config", "xrnrule/desktop.properties")

        fun load(from: File = file()): Config {
            val props = Properties()
            from.takeIf { it.isFile }?.reader()?.use(props::load)
            fun path(p: String) = File(p.replaceFirst(Regex("^~(?=/|$)"), home))
            // A device login, when named, is what signs in: the password and its file are left alone.
            val token = props.getProperty("tokenFile")?.trim()?.takeIf { it.isNotEmpty() }?.let(::path)
            val named = token ?: props.getProperty("passwordFile")?.trim()?.takeIf { it.isNotEmpty() }?.let(::path)
            val inline = props.getProperty("password")?.takeIf { token == null }
            val passwordFile = named?.takeIf { it.isFile }
            val password = inline ?: passwordFile?.readText()?.trim() ?: ""
            val dataHome = System.getenv("XDG_DATA_HOME") ?: "$home/.local/share"
            val server = props.getProperty("server", "").trim().trimEnd('/')
            return Config(
                server = server,
                user = props.getProperty("user", "").trim(),
                password = password,
                port = props.getProperty("port")?.toIntOrNull() ?: DEFAULT_PORT,
                dataDir = path(props.getProperty("dataDir") ?: "$dataHome/xrnrule"),
                ruleUrl = props.getProperty("ruleUrl")?.trim()?.trimEnd('/') ?: "$server/xrnrule",
                loopUrl = props.getProperty("loopUrl")?.trim()?.trimEnd('/') ?: "$server/xrnloop",
                openBlockPage = props.getProperty("openBlockPage")?.trim() != "false",
                passwordFile = passwordFile.takeIf { inline == null },
                missingPasswordFile = named?.takeIf { passwordFile == null && inline == null },
            )
        }
    }
}

/**
 * The login file the daemon started without: at login it can come up before the keyring has written
 * its copy (`syncRefusal` names the file). [Config] is read once, so sync stayed off until a restart.
 * Watches for the file and calls [restart] once it is there; Main ends the daemon, and its systemd unit
 * (Restart=always) starts it again within seconds, now syncing. Null when nothing is missing.
 */
fun watchLateLogin(config: Config, scope: CoroutineScope, checkMs: Long = LATE_LOGIN_CHECK_MS, restart: () -> Unit): Job? {
    val file = config.missingPasswordFile ?: return null
    return scope.launch {
        while (!file.isFile) delay(checkMs)
        restart()
    }
}

const val LATE_LOGIN_CHECK_MS = 5_000L

/**
 * Wall time is the system clock; "monotonic" is CLOCK_BOOTTIME from `/proc/uptime`, which,
 * like Android's `elapsedRealtime`, keeps counting while the laptop sleeps, so a lid closed on
 * an unlock doesn't stretch it. The file is kept open: every look at the time is a read of it.
 */
class DesktopClock : Clock {
    private var uptime: RandomAccessFile? = null
    private val buffer = ByteArray(64)

    @Synchronized
    override fun nowMonotonicMs(): Long = try {
        val file = uptime ?: RandomAccessFile("/proc/uptime", "r").also { uptime = it }
        file.seek(0) // the kernel writes it afresh for each read from the start
        val length = file.read(buffer)
        (String(buffer, 0, length, Charsets.US_ASCII).substringBefore(' ').toDouble() * 1000).toLong()
    } catch (_: Exception) {
        runCatching { uptime?.close() }
        uptime = null
        System.nanoTime() / 1_000_000
    }

    override fun nowWallMs(): Long = System.currentTimeMillis()
    override fun zone(): ZoneId = ZoneId.systemDefault()
}

/**
 * [clock] read once, for all of one question or one event. The engine asks for the time at every
 * rule, some hundred times for one answer, and each of those was a read of [DesktopClock]'s file
 * and a look for a jump ([ClockGuard]). This one reading is booked as any other: a clock moved by
 * hand is caught by it. Never kept: the next question reads the clock again.
 */
class Moment(clock: Clock) : Clock {
    private val mono = clock.nowMonotonicMs()
    private val wall = clock.nowWallMs()
    private val zone = clock.zone()

    override fun nowMonotonicMs(): Long = mono
    override fun nowWallMs(): Long = wall
    override fun zone(): ZoneId = zone
}

val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * The whole [World] as one JSON file, replaced atomically (written, synced, then moved over).
 * Saves that only move timer bookkeeping forward are held back for up to 30 s, as on the phone:
 * the 1 s tick would otherwise write the disk every second. With nothing counted in use nothing
 * moves that a start would miss ([worthSaving]), and nothing is written. An unreadable file is kept
 * aside rather than overwritten.
 *
 * [sharedBase] is the base of the shared state ([SharedSyncClient]), which means something only
 * beside the world that agreed on it: when the world is gone or unreadable, it is kept, and
 * [SharedSyncClient.holdLocks] takes it in at the start as a first sync (§2.4), so the blocks are
 * back before anything is blocked, network or not.
 */
class FilePersist(private val file: File, private val clock: Clock, private val sharedBase: File? = null) : PersistPort {
    /** The world wasn't there, or couldn't be read, at the last [loadWorld]. */
    @Volatile
    var lostWorld = false
        private set

    private var saved: World? = null

    /** [saved] as the next save is compared with it. */
    private var savedRest: World? = null

    /** When [saved] was written, or found to need no writing. */
    private var savedAtMono = 0L
    private var pending: World? = null

    /** The habit history (contract §2.5) has its own file, written only when it changed. */
    private val entriesFile = File(file.parentFile, "habit-entries.json")
    private val entriesSerializer = MapSerializer(String.serializer(), HabitEntry.serializer())
    private var savedEntries: Map<String, HabitEntry>? = null

    @Synchronized
    override fun loadWorld(): World {
        lostWorld = false
        var world = if (!file.exists()) {
            lostWorld = sharedBase?.exists() == true // a first run has neither
            World()
        } else {
            try {
                json.decodeFromString(World.serializer(), file.readText())
            } catch (e: Exception) {
                lostWorld = true
                keepUnreadable(file, e)
                World()
            }
        }
        val entries = if (!entriesFile.exists()) null else try {
            json.decodeFromString(entriesSerializer, entriesFile.readText())
        } catch (e: Exception) {
            keepUnreadable(entriesFile, e) // the habit server has them; unsent ones are in the copy
            null
        }
        if (entries != null) {
            savedEntries = entries
            world = world.copy(habitEntries = world.habitEntries + entries)
        } else if (world.habitEntries.isEmpty() && world.habitSyncSeq > 0) {
            world = world.copy(habitSyncSeq = 0) // read the history from the habit server's start again (§2.5)
        }
        // A number below zero saved by an older build, or written into the file by hand, is read as
        // what it means (BlockEdits.sane), as what comes by sync is: no limit, an unlock of no
        // length. The engine never meets one: a negative unlock, once redeemed, threw on every event.
        world = BlockEdits.sane(world)
        keep(world)
        return world
    }

    private fun keepUnreadable(f: File, e: Exception) {
        val copy = File(f.parentFile, "${f.nameWithoutExtension}.unreadable-${System.currentTimeMillis()}.json")
        f.copyTo(copy, overwrite = true)
        System.err.println("${f.name} unreadable ($e); kept as ${copy.name}, starting without it")
    }

    @Synchronized
    override fun save(world: World) {
        if (world.withoutBookkeeping() != savedRest) return write(world)
        pending = world
        if (clock.nowMonotonicMs() - savedAtMono >= 30_000) writePending()
    }

    /** What is held back, written now. A write that fails is only said: what it held goes with the next save. */
    @Synchronized
    fun flush() {
        try {
            writePending()
        } catch (e: WriteFailed) {
            System.err.println("xrnrule-desktop: ${e.message}")
        }
    }

    /** What is held back, if there is anything in it. */
    private fun writePending() {
        val world = pending ?: return
        if (world.worthSaving() != saved?.worthSaving()) return write(world)
        savedAtMono = clock.nowMonotonicMs()
        pending = null
    }

    private fun write(world: World) {
        file.parentFile.mkdirs()
        // The entries first: a crash in between leaves them newer, which only means work again.
        if (world.habitEntries !== savedEntries) {
            writeAtomically(entriesFile, json.encodeToString(entriesSerializer, world.habitEntries))
            savedEntries = world.habitEntries
        }
        writeAtomically(file, json.encodeToString(World.serializer(), world.copy(habitEntries = emptyMap())))
        keep(world)
    }

    private fun keep(world: World) {
        saved = world
        savedRest = world.withoutBookkeeping()
        savedAtMono = clock.nowMonotonicMs()
        pending = null
    }
}

/** A data file that couldn't be written; what was there before is still there. */
class WriteFailed(val file: File, cause: Throwable) : IOException("can't write ${file.name}: ${cause.message ?: cause}", cause)

/**
 * Every data file the daemon keeps is replaced this way: written to a copy beside it, synced to
 * the disk, moved over it in one step, and the folder synced, so a power cut leaves the old file
 * or the new one, never a torn one. A torn shared-base.json read as no base at all (the next
 * round merged as a first sync, and the start held no locks); a torn clock.json forgot a clock
 * set by hand. Throws [WriteFailed] when it can't, and the old file stays.
 */
fun writeAtomically(target: File, text: String) {
    val tmp = File(target.path + ".tmp")
    try {
        target.absoluteFile.parentFile?.mkdirs()
        FileChannel.open(tmp.toPath(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { ch ->
            val bytes = java.nio.ByteBuffer.wrap(text.encodeToByteArray())
            while (bytes.hasRemaining()) ch.write(bytes)
            ch.force(true)
        }
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (e: IOException) {
        tmp.delete()
        throw WriteFailed(target, e)
    }
    // The move is a change to the folder: synced too, or it may not outlast a power cut.
    runCatching { FileChannel.open(target.absoluteFile.parentFile.toPath(), StandardOpenOption.READ).use { it.force(true) } }
}

object NoTelemetry : Telemetry {
    override fun onBlockedImpression(pkg: String, atWallMs: Long) = Unit
    override fun onSiteBlocked(host: String, atWallMs: Long) = Unit
    override fun onMinutesBought(blockIds: Set<String>, ms: Long, atWallMs: Long) = Unit
    override fun onBreakTaken(ms: Long, atWallMs: Long) = Unit
    override fun onHabitCompleted(blockId: String, atWallMs: Long) = Unit
    override fun onUnlockConsumed(blockId: String, ms: Long, atWallMs: Long, startedAtWall: Long) = Unit
}

/**
 * The laptop's event log, in the phone's format (`LocalTelemetry`): a blocked app or site opened,
 * a habit done, an unlock used, minutes bought, a break taken, a block's rules changed here (I59),
 * what a block that only watches would have blocked (I63), one `;`-separated line each.
 * [SharedSyncClient] sends new lines to the server for the weekly review in the habits web app.
 */
class FileTelemetry(private val file: File) : Telemetry {
    /** I59. The name last, as it is: it may have a ";" in it, never a line break. */
    override fun onRuleChanged(change: RuleChange, atWallMs: Long) =
        append("rule;${change.blockId};${change.what};${change.ms};$atWallMs;${change.name.replace(LINE_BREAKS, " ")}")
    override fun onWouldBlock(blockId: String, target: String, atWallMs: Long) = append("would;$blockId;$target;$atWallMs")
    override fun onBlockedImpression(pkg: String, atWallMs: Long) = append("blocked;$pkg;$atWallMs")
    override fun onSiteBlocked(host: String, atWallMs: Long) = append("site;$host;$atWallMs")
    override fun onMinutesBought(blockIds: Set<String>, ms: Long, atWallMs: Long) =
        append("bought;${blockIds.joinToString(",")};$ms;$atWallMs")
    override fun onBreakTaken(ms: Long, atWallMs: Long) = append("break;$ms;$atWallMs")
    override fun onHabitCompleted(blockId: String, atWallMs: Long) = append("habit;$blockId;$atWallMs")
    override fun onUnlockConsumed(blockId: String, ms: Long, atWallMs: Long, startedAtWall: Long) =
        append("unlock;$blockId;$ms;$atWallMs;$startedAtWall")

    @Synchronized
    private fun append(line: String) {
        runCatching {
            file.parentFile.mkdirs()
            file.appendText(line + "\n")
        }
    }

    /** The log's size in bytes, a cheap "anything new?" check. */
    fun size(): Long = file.length()

    /** Events after [sinceMs] as the server takes them (`POST /events`), oldest first. */
    @Synchronized
    fun eventsAfter(sinceMs: Long): List<JsonObject> = lines().mapNotNull { line ->
        val f = line.split(';')
        when (f.firstOrNull()) {
            "blocked" -> f.getOrNull(2)?.toLongOrNull()?.let { at ->
                buildJsonObject {
                    put("t", "blocked")
                    put("at", at)
                    put("target", f[1])
                    put("name", DesktopApps.name(f[1]))
                }
            }
            "site" -> f.getOrNull(2)?.toLongOrNull()?.let { at ->
                buildJsonObject {
                    put("t", "blocked")
                    put("at", at)
                    put("target", f[1])
                    put("name", f[1])
                }
            }
            "bought" -> {
                val ms = f.getOrNull(2)?.toLongOrNull()
                val at = f.getOrNull(3)?.toLongOrNull()
                if (ms == null || at == null) {
                    null
                } else {
                    buildJsonObject {
                        put("t", "bought")
                        put("at", at)
                        put("block", f[1])
                        put("ms", ms)
                    }
                }
            }
            "break" -> {
                val ms = f.getOrNull(1)?.toLongOrNull()
                val at = f.getOrNull(2)?.toLongOrNull()
                if (ms == null || at == null) {
                    null
                } else {
                    buildJsonObject {
                        put("t", "break")
                        put("at", at)
                        put("ms", ms)
                    }
                }
            }
            "habit" -> f.getOrNull(2)?.toLongOrNull()?.let { at ->
                buildJsonObject {
                    put("t", "habit")
                    put("at", at)
                    put("block", f[1])
                }
            }
            "unlock" -> {
                val ms = f.getOrNull(2)?.toLongOrNull()
                val at = f.getOrNull(3)?.toLongOrNull()
                val start = f.getOrNull(4)?.toLongOrNull() ?: 0
                if (ms == null || at == null) {
                    null
                } else {
                    buildJsonObject {
                        put("t", "unlock")
                        put("at", at)
                        put("block", f[1])
                        put("ms", ms)
                        if (start > 0) put("start", start)
                    }
                }
            }
            "rule" -> line.split(';', limit = 6).let { r ->
                val at = r.getOrNull(4)?.toLongOrNull()
                val ms = r.getOrNull(3)?.toLongOrNull() ?: 0
                if (at == null) {
                    null
                } else {
                    buildJsonObject {
                        put("t", "rule")
                        put("at", at)
                        put("block", r[1])
                        put("name", r.getOrElse(5) { "" })
                        put("what", r[2])
                        if (ms > 0) put("ms", ms)
                    }
                }
            }
            "would" -> f.getOrNull(3)?.toLongOrNull()?.let { at ->
                buildJsonObject {
                    put("t", "would")
                    put("at", at)
                    put("block", f[1])
                    put("target", f[2])
                }
            }
            else -> null
        }
    }.filter { it["at"]!!.jsonPrimitive.long > sinceMs }

    /** Drops lines older than [keepDays] (the server keeps the same 120). */
    @Synchronized
    fun prune(nowWallMs: Long, keepDays: Int = 120) {
        val cutoff = nowWallMs - keepDays * 86_400_000L
        val lines = lines()
        val kept = lines.filter { line -> eventTime(line)?.let { it >= cutoff } != false }
        if (kept.size == lines.size) return
        runCatching { writeAtomically(file, kept.joinToString("") { it + "\n" }) }
    }

    private fun lines(): List<String> = runCatching { file.readLines() }.getOrDefault(emptyList())

    /** When a line's event happened: the third field, for most. */
    private fun eventTime(line: String): Long? {
        val f = line.split(';')
        return f.getOrNull(
            when (f.firstOrNull()) {
                "unlock", "bought", "would" -> 3
                "rule" -> 4
                else -> 2
            },
        )?.toLongOrNull()
    }

    private companion object {
        val LINE_BREAKS = Regex("[\\r\\n]+")
    }
}

/**
 * Serializes every change to the [World] through one mutex, as the phone's `WorldStore` does,
 * so persist-before-shield (I7) holds whoever calls: the tick, D-Bus, the local page, sync.
 */
class Store(
    val engine: BlockEngine,
    private val persist: PersistPort,
    val clock: Clock,
    private val scope: CoroutineScope,
    private val telemetry: Telemetry = NoTelemetry,
) {
    @Volatile
    var shield: ShieldPort = object : ShieldPort {
        override fun apply(plan: ShieldPlan) = Unit
    }

    private val _world = MutableStateFlow(persist.loadWorld())
    val world: StateFlow<World> = _world.asStateFlow()
    private val mutex = Mutex()
    private val _effects = MutableSharedFlow<Effect>(extraBufferCapacity = 32)
    val effects: SharedFlow<Effect> = _effects.asSharedFlow()

    fun dispatch(event: BlockEvent) {
        scope.launch { dispatchAndGet(event) }
    }

    suspend fun dispatchAndGet(event: BlockEvent): World = dispatchOutcome(event).world

    /**
     * I8 at a start, done before [feed] starts what reports to the engine (the window system, the
     * extension's door). The world as loaded holds the monotonic stamps of before the daemon
     * stopped: the first window or page reported would otherwise charge all the time it was
     * stopped to whatever was in front then, to a limit or to a habit app's timer.
     */
    suspend fun coldStart(locks: suspend () -> Unit = {}, feed: () -> Unit) {
        dispatchAndGet(BlockEvent.BootOrColdStart) // and the first shield plan
        locks() // I39: the world as read from disk can't have got past a lock (SharedSyncClient.holdLocks)
        feed()
    }

    /**
     * [persist] for what this laptop sees for itself (time passing, an app or a site coming in
     * front): that counts whether or not it can be saved. With the disk full, or the data folder
     * made read-only, the world stood still instead: every limit stopped at what it had left, and
     * the extension went on hearing so. What a person asks for still has to be saved to happen, or
     * a restart would give an unlock already used back.
     */
    private val saveIfPossible = object : PersistPort {
        private var failing = false

        override fun loadWorld() = persist.loadWorld()
        override fun save(world: World) {
            val failed = runCatching { persist.save(world) }.exceptionOrNull()
            if (failed != null && failed !is WriteFailed) throw failed
            if (failed != null && !failing) System.err.println("xrnrule-desktop: ${failed.message}; counting on without it")
            failing = failed != null
        }
    }

    private fun seenHere(event: BlockEvent): Boolean = when (event) {
        is BlockEvent.Tick, is BlockEvent.BootOrColdStart, is BlockEvent.ForegroundChanged,
        is BlockEvent.BackgroundChanged, is BlockEvent.VideoChanged,
        -> true
        else -> false
    }

    /** As [dispatchAndGet], with the effects too: the caller wants to know how it went. */
    suspend fun dispatchOutcome(event: BlockEvent): Outcome = mutex.withLock {
        val now = Moment(clock)
        val outcome = engine.reduce(_world.value, event, now)
        applyOutcome(outcome, if (seenHere(event)) saveIfPossible else persist, shield, telemetry, now.nowWallMs())
        _world.value = outcome.world
        outcome.effects.forEach { _effects.tryEmit(it) }
        outcome
    }

    /**
     * A structural edit; a block whose settings or checklist change is stamped, so the later edit
     * wins and a lock can refuse one made without it (contract §2.4, [BlockEdits.stamped]). What it
     * changed of a block's rules goes into the log (I59): here, so never for what comes by sync.
     */
    suspend fun edit(transform: (World) -> World): World = mutex.withLock {
        val before = _world.value
        val now = clock.nowWallMs()
        val edited = BlockEdits.stamped(before, transform(before), now)
        val plan = engine.shieldPlan(edited, Moment(clock))
        val next = edited.copy(appliedShield = plan)
        persist.save(next)
        shield.apply(plan)
        _world.value = next
        BlockEdits.ruleChanges(before, next, now).forEach { telemetry.onRuleChanged(it, now) }
        next
    }
}
