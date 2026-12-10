package com.xern.xrnrule.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Settings
import com.xern.xrnrule.domain.SharedState
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/** How often the laptop asks the sync server again when its answers aren't the usual ones. */
class SyncPaceTest {

    private object TestClock : Clock {
        override fun nowMonotonicMs() = System.nanoTime() / 1_000_000
        override fun nowWallMs() = System.currentTimeMillis()
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private val dir: File = Files.createTempDirectory("xrnrule-pace").toFile()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun stop() {
        scope.cancel()
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun HttpExchange.answer(code: Int, body: String = "", headers: Map<String, String> = emptyMap()) {
        headers.forEach { (k, v) -> responseHeaders.add(k, v) }
        val bytes = body.toByteArray()
        sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.use { it.write(bytes) }
        close()
    }

    @Test
    fun theLongPollWaitsAfterAnAnswerThatIsNeither200Nor304() {
        // An unreadable state.json is a 503 until someone mends it; Funnel answers 502 while the
        // server restarts; a locked-out address gets 429. The long-poll took none of them for a
        // reason to wait and asked again at once: hundreds of requests a minute at the old phone.
        val polls = AtomicInteger()
        val state = json.encodeToString(SharedState.serializer(), SharedState.of(World()))
        server.createContext("/xrnrule/") { ex ->
            val query = ex.requestURI.query.orEmpty()
            when {
                ex.requestURI.path.endsWith("/state") && "wait=" in query -> {
                    polls.incrementAndGet()
                    ex.answer(503, "the stored state can't be read")
                }
                ex.requestURI.path.endsWith("/state") && ex.requestMethod == "GET" -> ex.answer(200, state, mapOf("ETag" to "\"1\""))
                ex.requestURI.path.endsWith("/state") -> ex.answer(200, "", mapOf("ETag" to "\"2\""))
                else -> ex.answer(200, "{}")
            }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}"
        val config = Config(url, "alex", "secret", 0, dir)
        val store = Store(BlockEngine(), FilePersist(File(dir, "world.json"), TestClock), TestClock, scope)
        SharedSyncClient(config, store, FileTelemetry(File(dir, "telemetry.log")), scope).start()
        Thread.sleep(3_000)
        assertTrue("asked ${polls.get()} times in 3 s", polls.get() in 1..2)
    }

    @Test
    fun anAuthFailureBacksOffAndReadsThePasswordFileAgain() {
        // A refused login was tried again every 5 s by the rounds and every 10 s by the long-poll,
        // on both servers, with the password read at start only: once the password changed, the
        // laptop's address was locked out within half a minute (10 wrong logins in 15 minutes),
        // and the status page, the habits page and the bar widgets with it, until a restart.
        val file = File(dir, "sync.password").apply { writeText("old\n") }
        val config = Config("https://example.org", "alex", "old", 0, dir, passwordFile = file)
        val http = Http(config.user, config.password)
        val pace = LoginPace(config, http)
        assertFalse(pace.refused)
        val waits = (1..7).map { pace.refusedMs() }
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 480_000L, 900_000L, 900_000L, 900_000L), waits)
        assertTrue("nothing but the rounds asks meanwhile", pace.refused)
        // The password changed (xrn-secret rewrote its file): it's read at the next refusal and tried soon.
        file.writeText("new\n")
        assertEquals(LoginPace.SHORT_MS, pace.refusedMs())
        assertEquals("new", http.password)
        pace.ok()
        assertFalse(pace.refused)
        assertEquals("a refusal after a good login starts at a minute again", 60_000L, pace.refusedMs())
    }

    private fun waitFor(what: String, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!ok()) {
            check(System.currentTimeMillis() < until) { "timed out waiting for: $what" }
            Thread.sleep(20)
        }
    }

    @Test
    fun aClockSetAheadByHandIsNoQuietPhone() {
        // The laptop's clock set a day ahead by hand; ClockGuard takes the day back out (I54), but
        // the phone check went by the raw clock: "The phone has gone quiet" for a phone that wasn't.
        val guarded = object : Clock {
            override fun nowMonotonicMs() = System.nanoTime() / 1_000_000
            override fun nowWallMs() = System.currentTimeMillis() - 24 * 3_600_000L // the raw clock, less the day ClockGuard took out
            override fun zone(): ZoneId = ZoneId.of("UTC")
        }
        server.createContext("/xrnrule/") { ex ->
            when {
                ex.requestURI.path.endsWith("/devices") -> ex.answer(200, """{"phone": ${guarded.nowWallMs() - 60_000}}""")
                else -> ex.answer(503)
            }
        }
        server.start()
        val config = Config("http://127.0.0.1:${server.address.port}", "alex", "secret", 0, dir)
        val store = Store(BlockEngine(), FilePersist(File(dir, "world.json"), guarded), guarded, scope)
        val shared = SharedSyncClient(config, store, FileTelemetry(File(dir, "telemetry.log")), scope)
        shared.start()
        waitFor("the phone's check-in") { shared.phoneSeenWall != null }
        assertEquals(null, shared.phoneQuietMs())
    }

    @Test
    fun wakingUpAsksAtOnceAndListensOnANewConnection() {
        // A long-poll whose connection died in the sleep waits out its 65 s: a lock set on the
        // phone meanwhile reached the laptop up to ~75 s after it woke.
        val rounds = AtomicInteger()
        val polls = AtomicInteger()
        val state = json.encodeToString(SharedState.serializer(), SharedState.of(World()))
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/xrnrule/") { ex ->
            val query = ex.requestURI.query.orEmpty()
            when {
                ex.requestURI.path.endsWith("/state") && "wait=" in query -> {
                    // The first one is the connection that died: it never answers.
                    if (polls.incrementAndGet() == 1) Thread.sleep(30_000)
                    ex.answer(304)
                }
                ex.requestURI.path.endsWith("/state") && ex.requestMethod == "GET" -> {
                    rounds.incrementAndGet()
                    ex.answer(200, state, mapOf("ETag" to "\"1\""))
                }
                else -> ex.answer(200, "{}")
            }
        }
        server.start()
        val config = Config("http://127.0.0.1:${server.address.port}", "alex", "secret", 0, dir)
        val store = Store(BlockEngine(), FilePersist(File(dir, "world.json"), TestClock), TestClock, scope)
        val shared = SharedSyncClient(config, store, FileTelemetry(File(dir, "telemetry.log")), scope)
        shared.start()
        waitFor("the first long-poll") { polls.get() == 1 && rounds.get() >= 1 }
        val before = rounds.get()

        shared.woke()

        waitFor("a round on waking") { rounds.get() > before }
        waitFor("a long-poll on a new connection") { polls.get() >= 2 }
    }

    @Test
    fun aBaseThatCantBeWrittenFailsTheRoundInsteadOfPassingAsWritten() {
        // shared-base.json went to disk by a rename whose answer nobody read: a base that couldn't
        // be put in place passed as written, sync said all was well, and the next start held the
        // locks against an older base. (The write is now synced to disk before the rename, too.)
        val state = json.encodeToString(SharedState.serializer(), SharedState.of(World(deviceId = "phone-1")))
        server.createContext("/xrnrule/") { ex ->
            when {
                ex.requestURI.path.endsWith("/state") && "wait=" in ex.requestURI.query.orEmpty() -> Thread.sleep(5_000).also { ex.answer(304) }
                ex.requestURI.path.endsWith("/state") && ex.requestMethod == "GET" -> ex.answer(200, state, mapOf("ETag" to "\"1\""))
                ex.requestURI.path.endsWith("/state") -> ex.answer(200, "", mapOf("ETag" to "\"2\""))
                else -> ex.answer(200, "{}")
            }
        }
        server.start()
        // Something in the way of the rename: a folder of that name, not empty.
        File(dir, SharedSyncClient.BASE_FILE).apply { mkdirs(); File(this, "x").writeText("x") }
        val config = Config("http://127.0.0.1:${server.address.port}", "alex", "secret", 0, dir)
        val store = Store(BlockEngine(), FilePersist(File(dir, "world.json"), TestClock), TestClock, scope)
        val client = SharedSyncClient(config, store, FileTelemetry(File(dir, "telemetry.log")), scope)
        client.start()
        val until = System.currentTimeMillis() + 5_000
        while (client.status.value == null && System.currentTimeMillis() < until) Thread.sleep(20)
        val status = client.status.value
        assertFalse("said: $status", status?.ok ?: true)
        assertTrue(status!!.message, BASE_FILE_NAME in status.message)
    }

    @Test
    fun i57_aLooseningThatCameByARoundWaitsThroughARestartWithoutTheWorld() {
        // The round leaves the wait in shared-base.json too: with world.json deleted, the next
        // start took the looser settings from the base as if they had held here already.
        val loose = Settings(overridesPerDay = 9, blockOtherBrowsers = false)
        val state = json.encodeToString(SharedState.serializer(), SharedState.of(World(settings = loose)))
        server.executor = java.util.concurrent.Executors.newCachedThreadPool() // the long poll mustn't hold up the round
        server.createContext("/xrnrule/") { ex ->
            when {
                ex.requestURI.path.endsWith("/state") && "wait=" in ex.requestURI.query.orEmpty() -> Thread.sleep(5_000).also { ex.answer(304) }
                ex.requestURI.path.endsWith("/state") && ex.requestMethod == "GET" -> ex.answer(200, state, mapOf("ETag" to "\"1\""))
                ex.requestURI.path.endsWith("/state") -> ex.answer(200, "", mapOf("ETag" to "\"2\""))
                else -> ex.answer(200, "{}")
            }
        }
        server.start()
        val config = Config("http://127.0.0.1:${server.address.port}", "alex", "secret", 0, dir)
        val worldFile = File(dir, "world.json")
        val base = File(dir, SharedSyncClient.BASE_FILE)
        val none = Settings(overridesPerDay = 0)
        FilePersist(worldFile, TestClock).save(World(settings = none))
        base.writeText("""{"etag": "\"0\"", "state": ${json.encodeToString(SharedState.serializer(), SharedState.of(World(settings = none)))}}""")
        val client = SharedSyncClient(config, Store(BlockEngine(), FilePersist(worldFile, TestClock), TestClock, scope), FileTelemetry(File(dir, "telemetry.log")), scope)
        client.start()
        waitFor("a round") { client.status.value?.ok == true }
        scope.cancel()

        assertTrue(worldFile.delete())
        val persist = FilePersist(worldFile, TestClock, base)
        val again = Store(BlockEngine(), persist, TestClock, CoroutineScope(Dispatchers.Unconfined))
        val offline = SharedSyncClient(Config("", "", "", 0, dir), again, FileTelemetry(File(dir, "telemetry.log")), CoroutineScope(Dispatchers.Unconfined))
        runBlocking { again.coldStart(locks = { offline.holdLocks(persist.lostWorld) }) {} }
        assertEquals(none, again.world.value.settings)
        assertEquals("still what the devices share", loose, SharedState.of(again.world.value).settings)
    }

    private companion object {
        const val BASE_FILE_NAME = SharedSyncClient.BASE_FILE
    }
}
