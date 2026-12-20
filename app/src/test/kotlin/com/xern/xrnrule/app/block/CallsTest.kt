package com.xern.xrnrule.app.block

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** I68: calls get through, and nothing else does because of one. */
class CallsTest {
    private var serving = emptySet<String>()
    private val owner = CallOwner({ pkg ->
        when (pkg) {
            "com.example.dialer" -> CallRole.PHONE
            "com.example.chat", "com.example.meet" -> CallRole.APP
            else -> null
        }
    }) { serving }
    private val talking = AudioManager.MODE_IN_COMMUNICATION

    @Test
    fun theAppInTheCallGetsThroughUntilItEnds() {
        assertNull("no call, no way through", owner.of(AudioManager.MODE_NORMAL, "com.example.chat", 0))
        assertEquals("com.example.chat", owner.of(talking, "com.example.chat", 1_000))
        assertEquals("still in it an hour later", "com.example.chat", owner.of(talking, "com.example.chat", 3_600_000))
        assertTrue(owner.holds("com.example.chat"))
        assertNull(owner.of(AudioManager.MODE_NORMAL, "com.example.chat", 3_700_000))
        assertFalse("over: it's a blocked app again", owner.holds("com.example.chat"))
    }

    @Test
    fun aCallHeldInTheBackgroundOpensNoOtherApp() {
        assertEquals("com.example.chat", owner.of(talking, "com.example.chat", 1_000))
        assertNull("a feed makes no calls", owner.of(talking, "com.example.feed", 2_000))
        assertNull("another that could, right after it began", owner.of(talking, "com.example.meet", 3_000))
        assertEquals("back to the call", "com.example.chat", owner.of(talking, "com.example.chat", 200_000))
    }

    @Test
    fun aPhoneCallIsThePhoneAppsAlone() {
        assertNull(owner.of(AudioManager.MODE_IN_CALL, "com.example.chat", 1_000))
        assertEquals("com.example.dialer", owner.of(AudioManager.MODE_IN_CALL, "com.example.dialer", 2_000))
    }

    @Test
    fun anAppAnsweredLateStillCounts() {
        // Ringing with another app in front; the call screen comes up once it's answered.
        assertNull(owner.of(AudioManager.MODE_RINGTONE, "com.example.feed", 0))
        assertNull(owner.of(AudioManager.MODE_RINGTONE, null, 1_000))
        assertEquals("com.example.meet", owner.of(talking, "com.example.meet", 90_000))
    }

    @Test
    fun theAppRunningTheCallIsTheOneThatCounts() {
        // Answered with another app that could call in front: it isn't its call, and the one it is gets through.
        serving = setOf("com.example.player", "com.example.meet")
        assertNull(owner.of(talking, "com.example.chat", 0))
        assertEquals("com.example.meet", owner.of(talking, "com.example.meet", 2_000))
        assertNull("nor does the call open it later", owner.of(talking, "com.example.chat", 5_000))

        // Nothing known yet, the wrong one in front first: the one in the call still gets through.
        assertNull(owner.of(AudioManager.MODE_NORMAL, "com.example.chat", 10_000))
        serving = emptySet()
        assertEquals("com.example.chat", owner.of(talking, "com.example.chat", 11_000))
        assertNull(owner.of(talking, "com.example.meet", 12_000))
        serving = setOf("com.example.meet")
        assertEquals("com.example.meet", owner.of(talking, "com.example.meet", 13_000))

        // A browser's call, which no manifest tells of: it runs a service, and was in front as it began.
        assertNull(owner.of(AudioManager.MODE_NORMAL, null, 20_000))
        serving = setOf("com.example.browser")
        assertNull(owner.of(talking, "com.example.browser", 21_000))
        assertNull("so it opens nothing else", owner.of(talking, "com.example.chat", 25_000))
    }

    @Test
    fun whatAnAppsManifestSaysAboutCalls() {
        fun role(asks: Set<String> = emptySet(), guardedBy: Set<String> = emptySet(), service: Boolean = false) = CallApps.roleOf(asks, guardedBy, service)
        assertEquals(CallRole.PHONE, role(guardedBy = setOf("android.permission.BIND_INCALL_SERVICE")))
        assertEquals(CallRole.APP, role(guardedBy = setOf("android.permission.BIND_TELECOM_CONNECTION_SERVICE")))
        assertEquals(CallRole.APP, role(asks = setOf("android.permission.MANAGE_OWN_CALLS")))
        assertEquals(CallRole.APP, role(asks = setOf("android.permission.FOREGROUND_SERVICE_PHONE_CALL")))
        assertEquals(CallRole.APP, role(service = true))
        assertNull("the microphone alone isn't a call", role(asks = setOf("android.permission.RECORD_AUDIO", "android.permission.CALL_PHONE")))
    }
}
