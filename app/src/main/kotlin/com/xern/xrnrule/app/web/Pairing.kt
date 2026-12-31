package com.xern.xrnrule.app.web

import android.content.SharedPreferences
import com.xern.xrnrule.domain.ExtensionPairing
import kotlinx.serialization.json.Json

/**
 * The phone's side of I56 ([ExtensionPairing]): the keys handed to the browser, in the app's own
 * preferences, which no other app can read. [check] tells the extension's calls from any other
 * app's; [issue] makes a key for the Pair button to send to the extension's browser in a link.
 * [wall] is the guarded clock (I54), which the grace and the keys' times go by; [rawWall] the
 * phone's own, which the browser signs with; [mono] for "refused lately". [onPaired]: a browser
 * made its first call with the key it was handed.
 */
class PhonePairing(
    private val prefs: SharedPreferences,
    private val wall: () -> Long,
    private val rawWall: () -> Long = System::currentTimeMillis,
    private val mono: () -> Long,
    private val onPaired: () -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var state: ExtensionPairing.State = load()

    @Volatile
    private var refusedAt: Long? = null

    /** Since when every call from an extension was turned away: none signed with a key since. */
    @Volatile
    private var turnedAwaySince: Long? = null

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
        val justPaired = checked.state.paired > state.paired
        save(checked.state)
        when (val caller = checked.caller) {
            is ExtensionPairing.Caller.NotPaired -> {
                refusedAt = mono()
                turnedAwaySince = turnedAwaySince ?: refusedAt
            }
            is ExtensionPairing.Caller.Extension -> if (caller.keyId != null) turnedAwaySince = null
        }
        if (justPaired) {
            refusedAt = null // that was this browser
            onPaired()
        }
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

    /**
     * Whether to say the browser isn't paired: before the grace ends ([pairSoon]), and whenever the
     * extension has been turned away for a while, whatever it was before (never paired, its data
     * cleared, installed again).
     */
    val toPair: Boolean get() = pairSoon || turnedAway

    /** For longer than a paired browser goes between two calls: with one of those in use too, it isn't said. */
    private val turnedAway: Boolean get() = turnedAwaySince?.let { mono() - it >= TURNED_AWAY_MS } == true

    /** A caller was turned away for not being paired lately: the extension, in a browser not paired. */
    fun refusedLately(): Boolean = refusedAt?.let { mono() - it <= REFUSED_MS } == true

    private companion object {
        const val KEY = "pairing"

        /** The extension asks at least once a minute. */
        const val REFUSED_MS = 90_000L
        const val TURNED_AWAY_MS = 75_000L
    }
}
