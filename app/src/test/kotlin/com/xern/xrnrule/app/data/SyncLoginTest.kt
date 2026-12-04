package com.xern.xrnrule.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

/** The phone's device login: typed where the password goes, sent as Bearer, a 403 said as what it is. */
class SyncLoginTest {
    private val token = "xrndev_1a2b3c4d_" + "A".repeat(43)

    @Test
    fun aDeviceLoginGoesAsBearerAndNeedsNoUser() {
        assertEquals("Bearer $token", SyncLogin.authorization("alex", token))
        assertEquals("Bearer $token", SyncLogin.authorization("", token))
        assertEquals("Basic " + Base64.getEncoder().encodeToString("alex:hunter2".toByteArray()), SyncLogin.authorization("alex", "hunter2"))
        assertTrue(SyncLogin.complete("", token))
        assertTrue(SyncLogin.complete("alex", "hunter2"))
        assertFalse("a password needs its user", SyncLogin.complete(" ", "hunter2"))
        assertFalse(SyncLogin.complete("alex", ""))
    }

    @Test
    fun aRefusedDeviceLoginSaysWhyAndAPasswordsForbiddenStaysAsItWas() {
        fun refusal(secret: String, body: String): String? = try {
            SyncLogin.checkRefused(secret, 403) { body }
            null
        } catch (e: SyncLogin.Refused) {
            e.message
        }
        assertEquals("Device login doesn't reach xrnloop", refusal(token, "this device's login doesn't reach xrnloop"))
        assertEquals(
            "Device login made for another device: name it phone-…",
            refusal(token, "X-Device names another device than the one this login was made for"),
        )
        assertEquals(null, refusal("hunter2", "refused: sent from another site's page"))
        try {
            SyncLogin.checkRefused(token, 500) { "boom" }
        } catch (_: SyncLogin.Refused) {
            fail("only a 403 is a refusal")
        }
    }
}
