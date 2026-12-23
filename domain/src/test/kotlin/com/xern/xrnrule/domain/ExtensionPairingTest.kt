package com.xern.xrnrule.domain

import com.xern.xrnrule.domain.ExtensionPairing.Caller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** I56: only a call signed with a key the engine handed to the browser speaks for the extension. */
class ExtensionPairingTest {

    private val after = ExtensionPairing.GRACE_END_WALL + 86_400_000L
    private val before = ExtensionPairing.GRACE_END_WALL - 86_400_000L

    private fun check(state: ExtensionPairing.State, header: String?, now: Long, body: String = "", target: String = "/ext/rules?focused=1", method: String = "GET") =
        ExtensionPairing.check(state, header, method, target, body, now, now)

    @Test
    fun theExtensionAndTheEngineSignAlike() {
        // The same figures as extension/test/shared.test.mjs: one HMAC, two languages.
        val key = ExtensionPairing.Key("00112233aabbccdd", "0123456789abcdef".repeat(4), 0)
        assertEquals(
            "00112233aabbccdd.1798761600000.c92bec30488581072b72aafb08db412a142cb38accb51d41fe59cbbc4b760375",
            ExtensionPairing.sign(key, 1_798_761_600_000L, "POST", "/ext/heartbeat", """{"host":"example.com","focused":true}"""),
        )
        assertEquals(
            "00112233aabbccdd.1798761600000.373bfa234e6c32ed1ca7a0bad01788216911fa22742da3388bc0b346e36f19c0",
            ExtensionPairing.sign(key, 1_798_761_600_000L, "GET", "/ext/rules?focused=1", ""),
        )
    }

    @Test
    fun i56_aCallerWithoutTheKeyIsNotTheExtension() {
        val (paired, key) = ExtensionPairing.issue(ExtensionPairing.State(), after)
        val used = check(paired, ExtensionPairing.sign(key, after, "GET", "/ext/rules?focused=1", ""), after)
        assertEquals(Caller.Extension(key.id), used.caller)
        val state = used.state
        assertEquals(1, state.paired)
        // X-Xrnrule alone, as any program can send it.
        assertEquals(Caller.NotPaired, check(state, null, after).caller)
        // Another key, made up.
        val made = ExtensionPairing.Key(key.id, "f".repeat(64), after)
        assertEquals(Caller.NotPaired, check(state, ExtensionPairing.sign(made, after, "GET", "/ext/rules?focused=1", ""), after).caller)
        // The key's signature on one call doesn't do for another: another site in front, another path.
        val beat = ExtensionPairing.sign(key, after, "POST", "/ext/heartbeat", """{"host":"example.org","focused":true}""")
        assertEquals(Caller.Extension(key.id), check(state, beat, after, """{"host":"example.org","focused":true}""", "/ext/heartbeat", "POST").caller)
        assertEquals(Caller.NotPaired, check(state, beat, after, """{"host":"example.com","focused":true}""", "/ext/heartbeat", "POST").caller)
        assertEquals(Caller.NotPaired, check(state, beat, after, "", "/ext/rules", "GET").caller)
        // Nor one from long ago, taken down and sent again.
        val old = ExtensionPairing.sign(key, after - ExtensionPairing.SKEW_MS - 1, "GET", "/ext/rules?focused=1", "")
        assertEquals(Caller.NotPaired, check(state, old, after).caller)
        // Nor what isn't a signature at all.
        for (junk in listOf("", "1", "${key.id}..", "${key.id}.x.y", "a.b.c.d")) assertEquals(junk, Caller.NotPaired, check(state, junk, after).caller)
    }

    @Test
    fun i56_theGracesLastWeekSaysNothingHasPaired() {
        // Nothing said a word before 1 January 2027, and that morning every site with a rule would have closed.
        val end = ExtensionPairing.GRACE_END_WALL
        val fresh = ExtensionPairing.State()
        assertFalse(ExtensionPairing.pairSoon(fresh, end - ExtensionPairing.NOTICE_MS - 1))
        assertTrue(ExtensionPairing.pairSoon(fresh, end - ExtensionPairing.NOTICE_MS))
        assertTrue(ExtensionPairing.pairSoon(fresh, end - 1))
        assertFalse("then it's refused, which has words of its own", ExtensionPairing.pairSoon(fresh, end))
        // A key handed out isn't a browser paired until the browser has used it.
        val (waiting, key) = ExtensionPairing.issue(fresh, before)
        assertTrue(ExtensionPairing.pairSoon(waiting, before))
        val paired = check(waiting, ExtensionPairing.sign(key, before, "GET", "/ext/rules?focused=1", ""), before).state
        assertFalse(ExtensionPairing.pairSoon(paired, before))
        assertFalse(ExtensionPairing.pairSoon(ExtensionPairing.forget(paired), before))
        assertEquals("Every site with a rule closes on 1 January", ExtensionPairing.closesText(java.time.ZoneId.of("Australia/Sydney")))
        assertEquals("Every site with a rule closes on 31 December", ExtensionPairing.closesText(java.time.ZoneId.of("America/New_York")))
    }

    @Test
    fun i56_untilTheFirstPairingOrTheGracesEndAnyCallerWithTheHeaderIsTheExtension() {
        // Engines go out first, the extension after: an unsigned one (2.3.15 and before) keeps working meanwhile.
        val fresh = ExtensionPairing.State()
        assertEquals(Caller.Extension(null), check(fresh, null, before).caller)
        assertEquals("after the date, never", Caller.NotPaired, check(fresh, null, after).caller)
        // The first pairing ends it on that engine, before the date too, and forgetting the keys doesn't open it again.
        val (issued, key) = ExtensionPairing.issue(fresh, before)
        assertEquals("a key handed out but never used isn't a pairing", Caller.Extension(null), check(issued, null, before).caller)
        val paired = check(issued, ExtensionPairing.sign(key, before, "GET", "/ext/rules?focused=1", ""), before).state
        assertTrue(paired.everPaired)
        assertEquals(Caller.NotPaired, check(paired, null, before).caller)
        assertEquals(Caller.NotPaired, check(ExtensionPairing.forget(paired), null, before).caller)
    }

    @Test
    fun i56_aKeyNotTakenUpInTimeIsDropped() {
        val (state, key) = ExtensionPairing.issue(ExtensionPairing.State(), after)
        val late = after + ExtensionPairing.PENDING_MS + 1
        assertEquals(Caller.NotPaired, check(state, ExtensionPairing.sign(key, late, "GET", "/ext/rules?focused=1", ""), late).caller)
        // Taken up in time, it stays: a browser's key lasts.
        val used = check(state, ExtensionPairing.sign(key, after, "GET", "/ext/rules?focused=1", ""), after).state
        assertEquals(Caller.Extension(key.id), check(used, ExtensionPairing.sign(key, late, "GET", "/ext/rules?focused=1", ""), late).caller)
    }

    @Test
    fun i56_eachBrowserHasAKeyAndAKeyWaitingIsReplacedByTheNext() {
        var state = ExtensionPairing.State()
        val keys = (1..ExtensionPairing.MAX_KEYS + 2).map { i ->
            val (issued, key) = ExtensionPairing.issue(state, after + i)
            // Asked for again before it was taken up (Pair pressed twice): only the newer one stands.
            val (again, key2) = ExtensionPairing.issue(issued, after + i)
            assertFalse(again.keys.any { it.id == key.id })
            state = check(again, ExtensionPairing.sign(key2, after + i, "GET", "/ext/rules", ""), after + i, target = "/ext/rules").state
            key2
        }
        assertEquals(ExtensionPairing.MAX_KEYS, state.paired)
        assertEquals("the newest kept", keys.takeLast(ExtensionPairing.MAX_KEYS).map { it.id }.toSet(), state.keys.map { it.id }.toSet())
        assertEquals(0, ExtensionPairing.forget(state).paired)
    }
}
