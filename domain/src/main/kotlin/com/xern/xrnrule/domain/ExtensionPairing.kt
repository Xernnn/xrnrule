package com.xern.xrnrule.domain

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * I56: which caller on `127.0.0.1` speaks for the browser extension. Any program on the device can
 * call the engine's address (the laptop daemon's, the phone app's) and add `X-Xrnrule`: with the
 * extension turned off, a one-line loop asking for the rule list every minute kept the browser
 * counted as having it (I49), and a heartbeat naming another site kept a limited one's minutes
 * from counting.
 *
 * So the engine takes a call as the extension's only when it is signed with a key the engine
 * handed to the browser at pairing: [Key.text] goes into `<engine>/pair#<key>`, which the engine
 * opens in the browser itself (the laptop through `xdg-open`, the phone with a link to the
 * extension's browser), never in an answer to a call. The extension keeps it and sends with each
 * call only `X-Xrnrule-Key: <id>.<ts>.<mac>` ([sign]): a program that took the port while the
 * engine was down learns nothing it could speak with.
 *
 * Until [GRACE_END_WALL], an engine no extension has paired with yet ([State.everPaired]) takes
 * any caller with `X-Xrnrule` as before, so updating the engines first and the extension after
 * blocks nothing; the first pairing ends that for good on that engine.
 */
object ExtensionPairing {
    /** The header a signed call carries. */
    const val HEADER = "X-Xrnrule-Key"

    /**
     * 2027-01-01 00:00 UTC: until then an engine that has never been paired takes an unsigned
     * caller (extensions up to 2.3.15 can't sign). A fixed date, not one counted from a file: a
     * file deleted can't open it again.
     */
    const val GRACE_END_WALL = 1_798_761_600_000L

    /** How long before [GRACE_END_WALL] an engine never paired starts saying so ([pairSoon]). */
    const val NOTICE_MS = 7 * 24 * 60 * 60_000L

    /** How far a signed call's time may be from the engine's: it's the same device's clock. */
    const val SKEW_MS = 5 * 60_000L

    /** How long a key handed out may wait for the extension's first call before it's dropped. */
    const val PENDING_MS = 10 * 60_000L

    /** Keys kept: one per browser with the extension, the oldest let go. */
    const val MAX_KEYS = 8

    /** One browser's key; [usedAtWall] its first signed call, null while it waits for one. */
    @Serializable
    data class Key(val id: String, val secret: String, val issuedAtWall: Long, val usedAtWall: Long? = null) {
        /** What the browser is handed: `<id>.<secret>`. */
        val text: String get() = "$id.$secret"
    }

    /** The engine's keys, and whether any extension has ever paired with it (which ends the grace for good). */
    @Serializable
    data class State(val keys: List<Key> = emptyList(), val everPaired: Boolean = false) {
        /** Browsers paired: keys a signed call has come with. */
        val paired: Int get() = keys.count { it.usedAtWall != null }
    }

    /** Whether an unsigned caller still counts as the extension ([GRACE_END_WALL]). */
    fun graceOpen(state: State, nowWall: Long): Boolean = !state.everPaired && nowWall < GRACE_END_WALL

    /**
     * Whether it's time to say that nothing has paired here: the grace's last week. Once it ends the
     * extension is refused, and closes every site with a rule ([GRACE_END_WALL]).
     */
    fun pairSoon(state: State, nowWall: Long): Boolean = graceOpen(state, nowWall) && nowWall >= GRACE_END_WALL - NOTICE_MS

    /** "Every site with a rule closes on 1 January": the day the grace ends in [zone]. */
    fun closesText(zone: ZoneId): String {
        val day = Instant.ofEpochMilli(GRACE_END_WALL).atZone(zone).toLocalDate()
        return "Every site with a rule closes on ${day.dayOfMonth} ${day.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}"
    }

    /** The same once it has ended, or in any browser refused: the extension closes them itself (I48). */
    const val CLOSED_TEXT = "Every site with a rule is closed"

    /** A new key to hand to a browser: the one waiting before it is dropped, as are keys past [MAX_KEYS]. */
    fun issue(state: State, nowWall: Long, random: SecureRandom = SecureRandom()): Pair<State, Key> {
        fun hex(bytes: Int) = hex(ByteArray(bytes).also(random::nextBytes))
        val key = Key(hex(8), hex(32), nowWall)
        val used = state.keys.filter { it.usedAtWall != null }.sortedByDescending { it.usedAtWall }.take(MAX_KEYS - 1)
        return state.copy(keys = used + key) to key
    }

    /** Every key dropped: each browser pairs again. An engine once paired stays out of the grace. */
    fun forget(state: State): State = state.copy(keys = emptyList())

    /** The mac of one call: HMAC-SHA256 under [secret] of [id], [ts], [method], [target] and [body], a line each. */
    fun mac(secret: String, id: String, ts: Long, method: String, target: String, body: String): String {
        val hmac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256")) }
        return hex(hmac.doFinal("$id\n$ts\n$method\n$target\n$body".toByteArray(Charsets.UTF_8)))
    }

    /** Two digits a byte, put down one by one: every call of a page is signed, and a format for each byte cost more than the mac. */
    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) append(Character.forDigit(b.toInt() shr 4 and 0xf, 16)).append(Character.forDigit(b.toInt() and 0xf, 16))
    }

    /** What the extension sends as [HEADER] (extension/shared.js `signature`, the same). */
    fun sign(key: Key, ts: Long, method: String, target: String, body: String): String =
        "${key.id}.$ts.${mac(key.secret, key.id, ts, method, target, body)}"

    /** Who called: the extension (by its key; null in the grace), or not. */
    sealed interface Caller {
        data class Extension(val keyId: String?) : Caller
        data object NotPaired : Caller
    }

    /** [caller], and the state after it: a key's first call marks it used. */
    data class Checked(val caller: Caller, val state: State)

    /**
     * Who made a call with [header] ([HEADER]'s value, or null) for [method] [target] (the path and
     * its query as sent) with [body]. [nowWall] is the engine's guarded clock (I54), for the grace
     * and the keys' times; [rawWall] the device's own, which the browser signs with.
     */
    fun check(state: State, header: String?, method: String, target: String, body: String, nowWall: Long, rawWall: Long): Checked {
        val key = header?.let { verified(state, it, method, target, body, nowWall, rawWall) }
        if (key == null) return Checked(if (graceOpen(state, nowWall)) Caller.Extension(null) else Caller.NotPaired, state)
        if (key.usedAtWall != null) return Checked(Caller.Extension(key.id), state)
        val used = key.copy(usedAtWall = nowWall)
        return Checked(Caller.Extension(key.id), state.copy(keys = state.keys.map { if (it.id == key.id) used else it }, everPaired = true))
    }

    private fun verified(state: State, header: String, method: String, target: String, body: String, nowWall: Long, rawWall: Long): Key? {
        val parts = header.trim().split('.')
        if (parts.size != 3) return null
        val (id, tsText, mac) = parts
        val ts = tsText.toLongOrNull() ?: return null
        if (kotlin.math.abs(rawWall - ts) > SKEW_MS) return null
        val key = state.keys.firstOrNull { it.id == id } ?: return null
        // Handed out and never used in time: whoever has it now isn't the browser it went to.
        if (key.usedAtWall == null && nowWall - key.issuedAtWall > PENDING_MS) return null
        val want = mac(key.secret, id, ts, method, target, body)
        return key.takeIf { MessageDigest.isEqual(want.toByteArray(), mac.lowercase().toByteArray()) }
    }
}
