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
        save(checked.state)
        if (checked.caller == ExtensionPairing.Caller.NotPaired) refusedAtMono = clock.nowMonotonicMs()
        return checked.caller
    }

    /** A new key, for the browser alone. */
    @Synchronized
    fun issue(): ExtensionPairing.Key {
        val (next, key) = ExtensionPairing.issue(state, clock.nowWallMs())
        save(next)
        return key
    }

    @Synchronized
    fun forget() = save(ExtensionPairing.forget(state))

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
    }
}
