package com.xern.xrnrule.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.SharedState
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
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
}
