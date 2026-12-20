package com.xern.xrnrule.desktop

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue

/** The laptop's device login (`tokenFile=`): sent as Bearer instead of the sync password, which opens ten services. */
class DeviceLoginTest {
    private val dir: File = Files.createTempDirectory("xrnrule-login").toFile()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val token = "xrndev_1a2b3c4d_" + "A".repeat(43)

    @After
    fun stop() {
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun config(text: String): Config = Config.load(File(dir, "desktop.properties").apply { writeText(text) })

    @Test
    fun aTokenFileSignsInInsteadOfThePasswordAndNeedsNoUser() {
        val tokenFile = File(dir, "xrnrule.token").apply { writeText("$token\n") }
        val passwordFile = File(dir, "sync.password").apply { writeText("hunter2\n") }
        val c = config("server=https://example.org\ntokenFile=${tokenFile.path}\npasswordFile=${passwordFile.path}\npassword=inline\n")
        assertEquals(token, c.password)
        assertTrue(c.deviceLogin)
        assertTrue("no user= needed", c.syncConfigured)
        assertEquals("read again after a refusal", tokenFile, c.passwordFile)

        // Not there yet (the keyring's copy comes after login): sync waits, and says why, as for the password file.
        val missing = config("server=https://example.org\ntokenFile=${File(dir, "none").path}\npassword=inline\n")
        assertFalse(missing.syncConfigured)
        assertEquals("", missing.password)
        assertTrue(missing.syncRefusal.orEmpty().contains("isn't there"))

        // Without one, the password as before; and a password file holding a token is a token too.
        val old = config("server=https://example.org\nuser=alex\npasswordFile=${passwordFile.path}\n")
        assertFalse(old.deviceLogin)
        assertTrue(old.syncConfigured)
        assertFalse("a password still needs its user", config("server=https://example.org\npassword=hunter2\n").syncConfigured)
        passwordFile.writeText(token)
        assertTrue(config("server=https://example.org\npasswordFile=${passwordFile.path}\n").syncConfigured)
    }

    @Test
    fun aDeviceLoginGoesAsBearerAndAPasswordAsBasic() {
        val seen = ConcurrentLinkedQueue<Pair<String?, String?>>()
        val versions = ConcurrentLinkedQueue<String?>()
        server.createContext("/") { ex ->
            seen += ex.requestHeaders.getFirst("Authorization") to ex.requestHeaders.getFirst("X-Device")
            versions += ex.requestHeaders.getFirst("X-Version")
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/xrnrule/state"
        Http("", token).send(url)
        Http("alex", "hunter2").send(url)
        val basic = "Basic " + Base64.getEncoder().encodeToString("alex:hunter2".toByteArray())
        assertEquals(listOf("Bearer $token" to "laptop", basic to "laptop"), seen.toList())
        assertEquals("each request says which version is asking", List(2) { LocalServer.DAEMON_VERSION }, versions.toList())
        assertTrue(Regex("""\d+\.\d+\.\d+""").matches(LocalServer.DAEMON_VERSION.orEmpty()))
        assertEquals("Bearer $token", DeviceLogin.authorization("alex", token))
    }

    @Test
    fun aRefusedDeviceLoginSaysWhy() {
        var answer = 403 to "this device's login doesn't reach xrnrule"
        server.createContext("/") { ex ->
            val bytes = answer.second.toByteArray()
            ex.sendResponseHeaders(answer.first, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/xrnrule/state"
        fun refusal(http: Http): AuthException? = try {
            http.send(url)
            null
        } catch (e: AuthException) {
            e
        }
        assertEquals("Device login doesn't reach xrnrule", describe(refusal(Http("", token))!!))
        answer = 403 to "X-Device names another device than the one this login was made for"
        assertEquals("Device login made for another device: name it laptop-…", describe(refusal(Http("", token))!!))
        answer = 401 to "login required"
        assertEquals("Device login refused", describe(refusal(Http("", token))!!))
        assertEquals("Wrong user name or password", describe(refusal(Http("alex", "hunter2"))!!))
        // A 403 to the password is the server's own (another site's page): not a login refused.
        answer = 403 to "refused: sent from another site's page"
        assertNull(refusal(Http("alex", "hunter2")))
    }

    @Test
    fun aNewTokenInItsFileIsTakenAfterARefusal() {
        val file = File(dir, "xrnrule.token").apply { writeText("$token\n") }
        val c = config("server=https://example.org\ntokenFile=${file.path}\n")
        val http = Http(c.user, c.password)
        val pace = LoginPace(c, http)
        assertEquals(LoginPace.FIRST_MS, pace.refusedMs())
        // Revoked, and a new one written (xrn-secret): read at the next refusal, tried soon.
        val next = "xrndev_9f8e7d6c_" + "B".repeat(43)
        file.writeText("$next\n")
        assertEquals(LoginPace.SHORT_MS, pace.refusedMs())
        assertEquals(next, http.password)
        if (!DeviceLogin.isToken(http.password)) fail("still a device login")
    }
}
