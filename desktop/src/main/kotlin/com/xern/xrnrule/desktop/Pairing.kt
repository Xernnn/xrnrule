package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.ExtensionPairing
import com.xern.xrnrule.domain.epochDay
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * The laptop's side of I56 ([ExtensionPairing]): the keys handed to browsers, in
 * `extension-keys.json` beside the world (owner-only, like the data dir). [check] tells the
 * extension's calls from anyone else's; [issue] makes a key for [LocalServer] to open in the
 * browser. [rawWall] is the laptop's own clock, the one the browser signs with; [clock] the
 * guarded one (I54), which the grace and the keys' times go by.
 */
class ExtensionGate(private val file: File, private val clock: Clock, private val rawWall: () -> Long = System::currentTimeMillis) {
    private var state: ExtensionPairing.State = load()

    /** When a caller was last turned away for not being paired (monotonic), for the page and the notice. */
    @Volatile
    private var refusedAtMono: Long? = null

    /** The same, by a caller that spoke for the window in front ([refusedInFront]). */
    @Volatile
    private var frontRefusedAtMono: Long? = null

    /** When a key was last handed out, by the button or by [handAgain]. */
    private var handedAtMono: Long? = null

    private fun load(): ExtensionPairing.State {
        if (!file.exists()) return ExtensionPairing.State()
        return runCatching { json.decodeFromString(ExtensionPairing.State.serializer(), file.readText()) }.getOrElse { e ->
            // Kept aside; and as once paired, so a file broken by hand doesn't open the grace again.
            runCatching { file.copyTo(File(file.parentFile, "${file.nameWithoutExtension}.unreadable-${System.currentTimeMillis()}.json"), overwrite = true) }
            System.err.println("${file.name} unreadable ($e); every browser pairs again")
            ExtensionPairing.State(everPaired = true)
        }
    }

    private fun save(next: ExtensionPairing.State) {
        if (next == state) return
        state = next
        runCatching {
            writeAtomically(file, json.encodeToString(ExtensionPairing.State.serializer(), next))
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
        }.onFailure { System.err.println("Couldn't write ${file.name}: $it") }
    }

    /** Who made this call ([ExtensionPairing.check]). */
    @Synchronized
    fun check(header: String?, method: String, target: String, body: String): ExtensionPairing.Caller {
        val checked = ExtensionPairing.check(state, header, method, target, body, clock.nowWallMs(), rawWall())
        if (checked.state.paired > state.paired) { // it was the browser turned away
            refusedAtMono = null
            frontRefusedAtMono = null
        }
        save(checked.state)
        if (checked.caller == ExtensionPairing.Caller.NotPaired) refusedAtMono = clock.nowMonotonicMs()
        return checked.caller
    }

    /** A new key, for the browser alone. */
    @Synchronized
    fun issue(): ExtensionPairing.Key {
        val (next, key) = ExtensionPairing.issue(state, clock.nowWallMs())
        save(next)
        handedAtMono = clock.nowMonotonicMs()
        return key
    }

    @Synchronized
    fun forget() {
        save(ExtensionPairing.forget(state))
        handedAtMono = null
    }

    /** The caller just turned away said it speaks for the window in front. Nobody's signature on that: it only leads to [handAgain]. */
    fun refusedInFront() {
        frontRefusedAtMono = clock.nowMonotonicMs()
    }

    /**
     * A key to open in the browser without anyone pressing Pair, or null. A browser that lost its
     * key, or never had one when the grace ended, is closed after two minutes and then ten seconds
     * into each return (I49), and the Pair button is on a page in that same browser. So before
     * that, and before the extension has been without an answer for its minute (I48), the browser
     * gets one. [silentMs]: how long the extension has been silent in the browser in front, one
     * known to have it; null without one.
     *
     * No way past anything: like the button's, the key goes to the default browser and nowhere
     * else, an extension turned off asks for nothing, and one that takes the key speaks again.
     * Once in [HAND_AGAIN_MS]: an extension that can't take a key isn't sent a tab after tab.
     */
    @Synchronized
    fun handAgain(silentMs: Long?): ExtensionPairing.Key? {
        if (silentMs == null || silentMs < HAND_MS) return null
        val now = clock.nowMonotonicMs()
        if (frontRefusedAtMono?.let { now - it <= REFUSED_MS } != true) return null
        if (handedAtMono?.let { now - it < HAND_AGAIN_MS } == true) return null
        return issue()
    }

    /** Browsers paired. */
    val paired: Int @Synchronized get() = state.paired

    /** Whether an unsigned caller is still taken as the extension. */
    val graceOpen: Boolean @Synchronized get() = ExtensionPairing.graceOpen(state, clock.nowWallMs())

    /** Nothing has paired, and soon has to have ([ExtensionPairing.pairSoon]). */
    val pairSoon: Boolean @Synchronized get() = ExtensionPairing.pairSoon(state, clock.nowWallMs())

    /** The day ([Clock.epochDay]) that was last said. */
    private var saidOn: Long? = null

    /**
     * Whether to say so now: once a day, a popup being gone in seconds, and only while somebody is
     * there to see it ([here]) and there is a site to close ([sites]).
     */
    @Synchronized
    fun sayPairSoon(here: Boolean, sites: Boolean): Boolean {
        val today = clock.epochDay()
        if (!here || !sites || saidOn == today || !ExtensionPairing.pairSoon(state, clock.nowWallMs())) return false
        saidOn = today
        return true
    }

    /** A caller was turned away for not being paired within the last [REFUSED_MS]: the extension of a browser not paired. */
    fun refusedLately(): Boolean = refusedAtMono?.let { clock.nowMonotonicMs() - it <= REFUSED_MS } == true

    companion object {
        const val FILE = "extension-keys.json"

        /** The extension asks at least once a minute. */
        const val REFUSED_MS = 90_000L

        /** The silence in front after which a refused browser is handed a key: time to press Pair, and before I48's minute. */
        const val HAND_MS = 30_000L
        const val HAND_AGAIN_MS = 10 * 60_000L

        /** The address that hands [key] to the browser it's opened in ([ExtensionPairing]). */
        fun link(engine: String, key: ExtensionPairing.Key) = "$engine/pair#${key.text}"
    }
}
