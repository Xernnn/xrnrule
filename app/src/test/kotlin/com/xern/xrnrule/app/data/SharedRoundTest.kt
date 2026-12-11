package com.xern.xrnrule.app.data

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.BlockLock
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.SharedState
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.zip.GZIPInputStream

/** A phone's rounds ([SharedRound]) against a made-up server that keeps versions as `server/xrnrule-sync.py` does. */
class SharedRoundTest {
    private val now = 1_800_000_000_000L
    private val json = SharedState.json
    private val clock = object : Clock {
        override fun nowMonotonicMs() = 1_000_000L
        override fun nowWallMs() = now
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private fun block(id: String, vararg sites: String, lock: BlockLock? = null, editedAt: Long = now - 60_000) = Block(
        id = id,
        name = id,
        targetSites = sites.toSet(),
        trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS),
        mode = BlockMode.SCHEDULE,
        enforcementTier = EnforcementTier.HARDCORE,
        lock = lock,
        editedAtWall = editedAt,
    )

    /** The server's copy, its version, and what was asked of it. */
    private inner class Server(first: SharedState) {
        var version = 7
        var text = write(first)
        val log = mutableListOf<String>()
        /** Runs once, just before the next write: another device that got there first. */
        var meanwhile: (() -> Unit)? = null

        val state get() = json.decodeFromString(SharedState.serializer(), text)
        fun write(s: SharedState) = json.encodeToString(SharedState.serializer(), s)
        fun elsewhere(s: SharedState) { version++; text = write(s) }

        fun get(known: String?): Remote? = when (known) {
            "\"$version\"" -> null.also { log += "unchanged" }
            else -> Remote("\"$version\"", text).also { log += "copy" }
        }

        fun put(s: SharedState, ifMatch: String): String? {
            meanwhile?.also { meanwhile = null }?.invoke()
            if (ifMatch != "\"$version\"") return null.also { log += "refused" }
            elsewhere(s)
            log += "written"
            return "\"$version\""
        }
    }

    private inner class Phone(val server: Server, var world: World) {
        var base: Pair<String, SharedState>? = null

        fun round(): String = runBlocking {
            SharedRound(
                get = server::get,
                put = server::put,
                base = { base },
                agreed = { etag, state -> base = etag to state },
                local = { SharedState.of(world) },
                merge = { against, state ->
                    world = BlockEngine().reduce(world, BlockEvent.SharedStateMerged(against, state), clock).world
                    SharedState.of(world)
                },
                json = json,
            ).run()
        }

        fun edit(b: Block) { world = world.copy(blocks = world.blocks.filter { it.id != b.id } + b) }
    }

    /** A phone in step with the server: both hold [blocks]. */
    private fun synced(vararg blocks: Block): Phone {
        val world = World(blocks = blocks.toList(), deviceId = "phone-1")
        val phone = Phone(Server(SharedState.of(world)), world)
        phone.round()
        assertEquals("Up to date", phone.round())
        phone.server.log.clear()
        return phone
    }

    /** Every minute a limit was being used up, the whole copy came down again only to be written over. */
    @Test
    fun aChangeHereIsSentWithoutFetchingTheCopyItAlreadyHas() {
        val phone = synced(block("b1", "reddit.com"))
        phone.edit(block("b1", "reddit.com", "example.org", editedAt = now))
        assertEquals("Sent", phone.round())
        assertEquals(listOf("unchanged", "written"), phone.server.log)
        assertEquals(setOf("reddit.com", "example.org"), phone.server.state.blocks.getValue("b1").targetSites)
        assertEquals("Up to date", phone.round())
    }

    @Test
    fun changesOnBothSidesAreBothKept() {
        val phone = synced(block("b1", "reddit.com"))
        val mine = block("b2", "example.org", editedAt = now)
        val theirs = block("b3", "example.net", editedAt = now)
        phone.edit(mine)
        phone.server.elsewhere(phone.server.state.let { it.copy(blocks = it.blocks + ("b3" to theirs)) })
        assertEquals("Sent", phone.round())
        assertEquals(listOf("copy", "written"), phone.server.log)
        assertEquals(setOf("b1", "b2", "b3"), phone.server.state.blocks.keys)
        assertEquals(setOf("b1", "b2", "b3"), phone.world.blocks.map { it.id }.toSet())
    }

    @Test
    fun anotherDeviceWritingInBetweenMakesItReadAgain() {
        val phone = synced(block("b1", "reddit.com"))
        phone.edit(block("b2", "example.org", editedAt = now))
        phone.server.meanwhile = {
            phone.server.elsewhere(phone.server.state.let { it.copy(blocks = it.blocks + ("b3" to block("b3", "example.net", editedAt = now))) })
        }
        assertEquals("Sent", phone.round())
        assertEquals(listOf("unchanged", "refused", "copy", "written"), phone.server.log)
        assertEquals(setOf("b1", "b2", "b3"), phone.server.state.blocks.keys)
    }

    /** I39: the merge runs although no copy came, or a lock taken off in the phone's files would have gone out. */
    @Test
    fun aLockedBlockLoosenedInTheWorldFileIsAsItWasAgain() {
        val lock = BlockLock(untilWall = now + 86_400_000L, setAtWall = now - 60_000)
        val phone = synced(block("b1", "reddit.com", lock = lock))
        phone.edit(block("b1", editedAt = now))
        phone.round()
        assertEquals(lock, phone.server.state.blocks.getValue("b1").lock)
        assertEquals(setOf("reddit.com"), phone.server.state.blocks.getValue("b1").targetSites)
        assertEquals(setOf("reddit.com"), phone.world.block("b1")!!.targetSites)
    }

    /** I45: a server back from a backup is behind what was agreed, so it's filled again rather than read as deletions. */
    @Test
    fun aServerBackFromABackupIsFilledAgain() {
        val phone = synced(block("b1", "reddit.com"), block("b2", "example.org"))
        phone.server.version = 3
        phone.server.text = phone.server.write(phone.server.state.let { it.copy(blocks = it.blocks - "b2") })
        assertEquals("Sent", phone.round())
        assertEquals(setOf("b1", "b2"), phone.server.state.blocks.keys)
    }

    @Test
    fun whatIsSentIsSmallAndReadsBackTheSame() {
        val state = SharedState.of(World(blocks = (1..12).map { block("b$it", "site$it.example", "www.site$it.example") }, deviceId = "phone-1"))
        val plain = json.encodeToString(SharedState.serializer(), state).encodeToByteArray()
        val sent = gzipped(plain)
        assertTrue("${sent.size} of ${plain.size}", sent.size < plain.size / 4)
        assertArrayEquals(plain, GZIPInputStream(sent.inputStream()).readBytes())
    }
}
