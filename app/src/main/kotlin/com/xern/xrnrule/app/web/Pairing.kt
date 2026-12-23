package com.xern.xrnrule.app.web

import android.content.SharedPreferences
import com.xern.xrnrule.domain.ExtensionPairing
import kotlinx.serialization.json.Json

/**
 * The phone's side of I56 ([ExtensionPairing]): the keys handed to the browser, in the app's own
 * preferences, which no other app can read. [check] tells the extension's calls from any other
 * app's; [issue] makes a key for the Pair button to send to the extension's browser in a link.
 * [wall] is the guarded clock (I54), which the grace and the keys' times go by; [rawWall] the
 * phone's own, which the browser signs with; [mono] for "refused lately".
 */
class PhonePairing(
    private val prefs: SharedPreferences,
    private val wall: () -> Long,
    private val rawWall: () -> Long = System::currentTimeMillis,
    private val mono: () -> Long,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var state: ExtensionPairing.State = load()

    @Volatile
    private var refusedAt: Long? = null

    private fun load(): ExtensionPairing.State {
        val text = prefs.getString(KEY, null) ?: return ExtensionPairing.State()
        // Unreadable (it never should be): as once paired, so the grace isn't open again.
        return runCatching { json.decodeFromString(ExtensionPairing.State.serializer(), text) }.getOrElse { ExtensionPairing.State(everPaired = true) }
    }

    private fun save(next: ExtensionPairing.State) {
        if (next == state) return
        state = next
        // commit(), not apply(): a key's first use ends the grace, and must be on disk before the answer.
        prefs.edit().putString(KEY, json.encodeToString(ExtensionPairing.State.serializer(), next)).commit()
    }

    /** Who made this call ([ExtensionPairing.check]). */
    @Synchronized
    fun check(header: String?, method: String, target: String, body: String): ExtensionPairing.Caller {
        val checked = ExtensionPairing.check(state, header, method, target, body, wall(), rawWall())
        save(checked.state)
        if (checked.caller == ExtensionPairing.Caller.NotPaired) refusedAt = mono()
        return checked.caller
    }

    /** A new key, for the extension's browser alone. */
    @Synchronized
    fun issue(): ExtensionPairing.Key {
        val (next, key) = ExtensionPairing.issue(state, wall())
        save(next)
        return key
    }

    /** Browsers paired. */
    val paired: Int @Synchronized get() = state.paired

    /** Whether an unsigned caller is still taken as the extension. */
    val graceOpen: Boolean @Synchronized get() = ExtensionPairing.graceOpen(state, wall())

    /** Nothing has paired, and soon has to have ([ExtensionPairing.pairSoon]). */
    val pairSoon: Boolean @Synchronized get() = ExtensionPairing.pairSoon(state, wall())

    /** A caller was turned away for not being paired lately: the extension, in a browser not paired. */
    fun refusedLately(): Boolean = refusedAt?.let { mono() - it <= REFUSED_MS } == true

    private companion object {
        const val KEY = "pairing"

        /** The extension asks at least once a minute. */
        const val REFUSED_MS = 90_000L
    }
}
