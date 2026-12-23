package com.xern.xrnrule.app.web

import com.xern.xrnrule.app.data.MemoryPrefs
import com.xern.xrnrule.domain.ExtensionPairing
import com.xern.xrnrule.domain.ExtensionPairing.Caller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone's door on 127.0.0.1: what a request may do, and whom it counts as. */
class ExtensionServerTest {

    private val host = "127.0.0.1:${ExtensionServer.PORT}"

    private val after = ExtensionPairing.GRACE_END_WALL + 86_400_000L

    /** The app's keys, its clock at [wall]; [paired]: the extension's key, handed out and used. */
    private fun pairing(wall: Long = after, paired: Boolean = true): Pair<PhonePairing, ExtensionPairing.Key?> {
        var mono = 0L
        val pairing = PhonePairing(MemoryPrefs(), { wall }, { wall }, { mono++ })
        val key = if (!paired) null else pairing.issue().also { pairing.check(ExtensionPairing.sign(it, wall, "GET", "/ext/pair", ""), "GET", "/ext/pair", "") }
        return pairing to key
    }

    private fun signed(key: ExtensionPairing.Key, method: String, target: String, body: String = "") =
        mapOf("host" to host, "x-xrnrule" to "1", "x-xrnrule-key" to ExtensionPairing.sign(key, after, method, target, body))

    @Test
    fun onlyTheExtensionSaysTheExtensionIsThere() {
        // With the extension turned off, a page fetching this address every minute kept the
        // "sites aren't blocked" alert away: any request counted as the extension speaking.
        val page = mapOf("host" to host)
        assertEquals("missing X-Xrnrule", ExtensionServer.refusal("GET", "/ext/rules", page))
        assertEquals("missing X-Xrnrule", ExtensionServer.refusal("GET", "/ext/check", page))
        assertNull(ExtensionServer.refusal("GET", "/ext/rules", page + ("x-xrnrule" to "1")))
        // The block page's own files are anyone's to load.
        assertNull(ExtensionServer.refusal("GET", "/block", page))
    }

    @Test
    fun i56_anotherAppWithTheHeaderIsNotTheExtension() {
        // Any app on the phone can send X-Xrnrule: Termux's curl asking for the rules every minute
        // kept the extension counted as there, in a browser it had been turned off in (I49).
        val (pairing, key) = pairing()
        val forged = mapOf("host" to host, "x-xrnrule" to "1")
        assertEquals(Caller.NotPaired, ExtensionServer.caller("GET", "/ext/rules?focused=1", forged, "", pairing))
        assertEquals(Caller.NotPaired, ExtensionServer.caller("POST", "/ext/heartbeat", forged, """{"host":"example.org","focused":true}""", pairing))
        assertTrue(pairing.refusedLately())
        val madeUp = ExtensionPairing.Key(key!!.id, "f".repeat(64), 0)
        assertEquals(Caller.NotPaired, ExtensionServer.caller("GET", "/ext/rules?focused=1", signed(madeUp, "GET", "/ext/rules?focused=1"), "", pairing))
        // The extension, signing with its key: itself.
        assertEquals(Caller.Extension(key.id), ExtensionServer.caller("GET", "/ext/rules?focused=1", signed(key, "GET", "/ext/rules?focused=1"), "", pairing))
        val beat = """{"host":"example.org","focused":true}"""
        assertEquals(Caller.Extension(key.id), ExtensionServer.caller("POST", "/ext/heartbeat", signed(key, "POST", "/ext/heartbeat", beat), beat, pairing))
        // The served block page has a door of its own, and is never the extension there.
        assertNull(ExtensionServer.caller("POST", "/block/beat", forged, """{"host":"example.org","standIn":true}""", pairing))
    }

    @Test
    fun i56_aPhoneNeverPairedSaysSoBeforeTheGraceEnds() {
        val before = ExtensionPairing.GRACE_END_WALL - 86_400_000L
        assertTrue(pairing(wall = before, paired = false).first.pairSoon)
        assertFalse(pairing(wall = before).first.pairSoon)
        assertFalse(pairing(wall = before - ExtensionPairing.NOTICE_MS, paired = false).first.pairSoon)
    }

    @Test
    fun i56_pairingTakesOnlyTheKeyHandedOutAndTheGraceEndsWithIt() {
        val before = ExtensionPairing.GRACE_END_WALL - 86_400_000L
        val (fresh, _) = pairing(wall = before, paired = false)
        val unsigned = mapOf("host" to host, "x-xrnrule" to "1")
        // Phone app first, extension after: 2.3.15, which can't sign, keeps working meanwhile.
        assertEquals(Caller.Extension(null), ExtensionServer.caller("GET", "/ext/rules", unsigned, "", fresh))
        val key = fresh.issue()
        assertEquals(0, fresh.paired)
        val headers = mapOf("host" to host, "x-xrnrule" to "1", "x-xrnrule-key" to ExtensionPairing.sign(key, before, "GET", "/ext/pair", ""))
        assertEquals(Caller.Extension(key.id), ExtensionServer.caller("GET", "/ext/pair", headers, "", fresh))
        assertEquals(1, fresh.paired)
        assertEquals(Caller.NotPaired, ExtensionServer.caller("GET", "/ext/rules", unsigned, "", fresh))
        assertTrue(ExtensionServer.PAIR_PAGE.startsWith("http://127.0.0.1:${ExtensionServer.PORT}/"))
    }

    @Test
    fun writesNeedTheHeaderAndOurOwnName() {
        assertEquals("missing X-Xrnrule", ExtensionServer.refusal("POST", "/ext/heartbeat", mapOf("host" to host)))
        assertEquals("wrong host", ExtensionServer.refusal("POST", "/ext/heartbeat", mapOf("host" to "evil.example:47321", "x-xrnrule" to "1")))
        assertEquals("no", ExtensionServer.refusal("OPTIONS", "/ext/heartbeat", mapOf("host" to host)))
        assertNull(ExtensionServer.refusal("POST", "/ext/heartbeat", mapOf("host" to "localhost:${ExtensionServer.PORT}", "x-xrnrule" to "1")))
    }
}
