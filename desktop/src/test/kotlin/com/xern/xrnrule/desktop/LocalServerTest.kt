package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.BlockLock
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.ChecklistItem
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Defaults
import com.xern.xrnrule.domain.DeviceKind
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.ExtensionPairing
import com.xern.xrnrule.domain.Habit
import com.xern.xrnrule.domain.PersistPort
import com.xern.xrnrule.domain.Reward
import com.xern.xrnrule.domain.SiteIcons
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * The daemon's door on `127.0.0.1`, over HTTP as the extension and any web page reach it: what
 * a request may change, and whom it counts as. The server runs on a free port with a clock the
 * test moves; nothing here syncs, notifies or fetches from the network.
 */
class LocalServerTest {

    /** [base]: the wall clock at mono 0, after the pairing grace's end (I56) unless a test says. */
    private class TestClock(var mono: Long = 1_000_000, val base: Long = 1_800_000_000_000) : Clock {
        override fun nowMonotonicMs() = mono
        override fun nowWallMs() = base + mono
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private val dir = Files.createTempDirectory("xrnrule-local").toFile()

    @After
    fun clean() {
        dir.deleteRecursively()
    }

    /**
     * A daemon holding [blocks], with [known] the browsers that have had the extension (I49), and
     * [fetcher] what fetches site icons (nothing, by default). [paired]: the extension paired with
     * it (I56), and the calls to its door signed, unless a call says otherwise; [wallBase] its clock.
     */
    private inner class Daemon(
        blocks: List<Block> = emptyList(),
        checklist: Map<String, List<ChecklistItem>> = emptyMap(),
        habits: List<Habit> = emptyList(),
        known: String? = null,
        fetcher: (String, Int) -> SiteIcons.Fetched? = { _, _ -> null },
        laptopIcons: LaptopAppIcons = LaptopAppIcons({ null }, emptyList(), rsvg = null, homeIcons = null),
        serverIcons: ServerIcons? = null,
        paired: Boolean = true,
        wallBase: Long = 1_800_000_000_000,
    ) {
        val clock = TestClock(base = wallBase)
        val port = ServerSocket(0).use { it.localPort }
        private val config = Config(server = "", user = "", password = "", port = port, dataDir = dir)
        private val scope = CoroutineScope(Dispatchers.Unconfined)
        private val world = World(blocks = blocks, checklist = checklist, habits = habits, deviceId = "laptop-1", deviceKind = DeviceKind.LAPTOP)
        val store = Store(
            BlockEngine(),
            object : PersistPort {
                override fun loadWorld() = world
                override fun save(world: World) = Unit
            },
            clock,
            scope,
        ).also { runBlocking { it.dispatchAndGet(BlockEvent.BootOrColdStart) } }
        val foreground = Foreground(store, File(dir, "browsers.txt").apply { known?.let(::writeText) })
        val icons = File(dir, "site-icons")
        val gate = ExtensionGate(File(dir, ExtensionGate.FILE), clock)

        /** What the daemon opened in the browser. */
        val opened = mutableListOf<String>()

        /** The extension's key: handed out, and its first call made. */
        val key: ExtensionPairing.Key? = if (!paired) null else gate.issue().also {
            gate.check(ExtensionPairing.sign(it, System.currentTimeMillis(), "GET", "/ext/pair", ""), "GET", "/ext/pair", "")
        }

        init {
            val telemetry = FileTelemetry(File(dir, "telemetry.log"))
            val quiet = object : Notifier(config) {
                override fun notify(title: String, body: String, urgent: Boolean) = Unit
                override fun blocked(appId: String) = Unit
            }
            val enforcer = Enforcer(store, quiet, config).also { it.foreground = foreground }
            val shared = SharedSyncClient(config, store, telemetry, scope)
            LocalServer(
                config, store, foreground, enforcer, shared, HabitClient(config, store, scope), SiteIconCache(icons, scope, fetcher), telemetry,
                laptopIcons = laptopIcons, serverIcons = serverIcons, gate = gate, opener = { opened += it },
            ).start()
        }

        /** A GET as a page's <img> makes it: (status, body, headers). */
        fun image(path: String): Triple<Int, ByteArray, Map<String, List<String>>> {
            val conn = URI("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection
            val code = conn.responseCode
            val body = (if (code < 400) conn.inputStream else conn.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
            val headers = java.util.TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER).apply { putAll(conn.headerFields.filterKeys { it != null }) }
            return Triple(code, body, headers)
        }

        /**
         * The answer's status code. [xrnrule]: with the header that only our pages and the extension
         * can send; [signWith]: a call to the extension's door signed with that key (I56), the
         * extension's own by default.
         */
        fun get(path: String, xrnrule: Boolean = true, signWith: ExtensionPairing.Key? = key): Int = request("GET", path, null, xrnrule, signWith)

        /** What a GET answers, as JSON. */
        fun getJson(path: String, signWith: ExtensionPairing.Key? = key): JsonObject {
            var answer = ""
            request("GET", path, null, xrnrule = true, signWith = signWith) { answer = it }
            return Json.parseToJsonElement(answer).jsonObject
        }

        /** What a GET answers: its status and text. */
        fun getText(path: String, signWith: ExtensionPairing.Key? = key): Pair<Int, String> {
            var answer = ""
            return request("GET", path, null, xrnrule = true, signWith = signWith) { answer = it } to answer
        }

        fun post(path: String, body: String, signWith: ExtensionPairing.Key? = key): Int = request("POST", path, body, xrnrule = true, signWith = signWith)

        /** A POST as another site's page can make it: without X-Xrnrule. */
        fun postWithoutHeader(path: String, body: String): Int = request("POST", path, body, xrnrule = false)

        /** What a POST answers, as JSON. */
        fun postJson(path: String, body: String): JsonObject {
            var answer = ""
            request("POST", path, body, xrnrule = true) { answer = it }
            return Json.parseToJsonElement(answer).jsonObject
        }

        private fun request(method: String, path: String, body: String?, xrnrule: Boolean, signWith: ExtensionPairing.Key? = key, read: (String) -> Unit = {}): Int {
            val conn = URI("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection
            conn.requestMethod = method
            if (xrnrule) conn.setRequestProperty("X-Xrnrule", "1")
            if (xrnrule && signWith != null && path.startsWith("/ext/")) {
                conn.setRequestProperty(ExtensionPairing.HEADER, ExtensionPairing.sign(signWith, System.currentTimeMillis(), method, path, body.orEmpty()))
            }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            (if (code < 400) conn.inputStream else conn.errorStream)?.use { read(it.readBytes().decodeToString()) }
            return code
        }
    }

    @Test
    fun i49_aWindowInFrontTheExtensionCantSeeIsTheExtensionOff() {
        val d = Daemon(known = "zen\n")
        // A private window the extension may not run in is in front, or another profile's. Behind
        // it a window of the extension's stays in sight, its page beating unfocused, and the
        // extension's minute poll says that no window it can see has focus.
        d.foreground.active = AppWindow("zen", "zen", 10)
        var waited = 0L
        while (waited < BrowserWatch.SILENT_GRACE_MS) {
            d.clock.mono += 2_500
            waited += 2_500
            assertEquals(200, d.post("/ext/heartbeat", """{"host":"docs.example.com","focused":false}"""))
            if (waited % 60_000 == 0L) assertEquals(200, d.get("/ext/rules?focused=0"))
        }
        assertTrue(d.foreground.extensionMissing())
        assertEquals("closed as with the extension off", "zen", d.foreground.browsers.toClose(d.clock.mono))
    }

    @Test
    fun i49_aWindowTheExtensionSeesStaysWithoutAPageBeating() {
        val d = Daemon(known = "zen\n")
        // about:addons, the new tab page, our block page: no content script beats there, but the
        // extension sees its own window has focus.
        d.foreground.active = AppWindow("zen", "zen", 10)
        repeat(10) {
            d.clock.mono += 60_000
            assertEquals(200, d.get("/ext/rules?focused=1"))
            assertFalse(d.foreground.extensionMissing())
            assertNull(d.foreground.browsers.toClose(d.clock.mono))
        }
        // An extension up to 2.3.5 doesn't say: its poll counts as before, until it is updated.
        repeat(10) {
            d.clock.mono += 60_000
            assertEquals(200, d.get("/ext/rules"))
            assertNull(d.foreground.browsers.toClose(d.clock.mono))
        }
    }

    private fun await(what: String, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!ok()) {
            check(System.currentTimeMillis() < until) { "timed out waiting for: $what" }
            Thread.sleep(20)
        }
    }

    @Test
    fun aSiteIconIsOnlyLookedForForASiteABlockNames() {
        val looked = ConcurrentHashMap.newKeySet<String>()
        val block = Block(
            "b", "B", targetSites = setOf("youtube.com"), exceptSites = setOf("music.youtube.com"),
            trigger = Trigger(TriggerType.TIMER, 60_000, TriggerUnit.MS),
        )
        val d = Daemon(listOf(block), fetcher = { url, _ -> looked += URI(url).host; null })
        // Any web page can ask, in an <img>, with no X-Xrnrule: no host of its choosing is fetched.
        assertEquals(404, d.get("/api/site-icon?host=tracker.example", xrnrule = false))
        // A block's sites are, and a host under one: the block page shows the host it stands in for.
        for (host in listOf("youtube.com", "m.youtube.com", "music.youtube.com")) {
            assertEquals(404, d.get("/api/site-icon?host=$host", xrnrule = false))
        }
        await("the block's sites looked for") { looked.containsAll(listOf("youtube.com", "m.youtube.com", "music.youtube.com")) }
        Thread.sleep(300) // a fetch started before those would have come by now
        assertFalse(looked.toString(), "tracker.example" in looked)
        assertFalse("nothing kept for it", File(d.icons, "tracker.example.miss").exists())
    }

    @Test
    fun thePageSaysWhichBuildOfTheDaemonThisIs() {
        // Whether the installed daemon was behind main could only be guessed from file times.
        val version = Daemon(emptyList()).getJson("/api/state")["version"]?.jsonPrimitive?.content
        assertTrue("git describe of the checkout it was built from: $version", version != null && Regex("""[\w.\-]+""").matches(version))
    }

    @Test
    fun aBlockNamesItsPhoneAppsAndAHabitItsOwnColourForThePage() {
        // The page draws a block's phone apps by their logos (/api/icon?key=app:<package>) and a
        // habit's row in its own colour: a count of apps and the data orange were all it had.
        val block = Block(
            "social", "Social", targetPackages = setOf("com.example.video", "com.example.chat"), targetSites = setOf("example.org"),
            trigger = Trigger(TriggerType.CHECKLIST, -1, TriggerUnit.ITEMS),
        )
        val d = Daemon(
            listOf(block),
            checklist = mapOf("social" to listOf(ChecklistItem("i1", "social", "Plank", 0, habitId = "plank"))),
            habits = listOf(Habit("plank", "Plank", paletteColor = 3)),
        )
        val shown = d.getJson("/api/state")["blocks"]!!.jsonArray.single().jsonObject
        assertEquals(listOf("com.example.chat", "com.example.video"), shown["phonePackages"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(2, shown["phoneApps"]!!.jsonPrimitive.int)
        val habit = shown["items"]!!.jsonArray.single().jsonObject["habit"]!!.jsonObject
        assertEquals(3, habit["color"]!!.jsonPrimitive.int)

        // Its last 14 days as squares, today last: ticked today, nothing before.
        fun days() = d.getJson("/api/state")["blocks"]!!.jsonArray.single().jsonObject["items"]!!.jsonArray.single()
            .jsonObject["habit"]!!.jsonObject["days"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(List(14) { "NONE" }, days())
        val today = d.store.world.value.habitDay(d.clock)
        d.postJson("/api/event", """{"type":"set","habitId":"plank","day":$today,"value":2}""")
        d.postJson("/api/event", """{"type":"set","habitId":"plank","day":${today - 2},"value":3}""")
        assertEquals(List(11) { "NONE" } + listOf("PART", "NONE", "DONE"), days())
    }

    @Test
    fun anIconIsTheLaptopsOwnElseTheServersCopyOfAnyDevicesAndNoneIsNotFound() {
        val block = Block(
            "yt", "YouTube", targetSites = setOf("youtube.com"), targetDesktopApps = setOf("steam"),
            trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS), mode = BlockMode.SCHEDULE,
        )
        val share = File(dir, "share").apply { File(this, "icons/hicolor/128x128/apps").mkdirs() }
        val steam = testPng(128, tint = 1).also { File(share, "icons/hicolor/128x128/apps/steam.png").writeBytes(it) }
        val site = testPng(180, tint = 2)
        val looked = ConcurrentHashMap.newKeySet<String>()
        val server = ServerIcons(File(dir, "server-icons"), "", null, kotlinx.coroutines.flow.MutableStateFlow(World()), { emptyMap() }, CoroutineScope(Dispatchers.Unconfined))
        val phonesApp = testPng(96, tint = 3).also { server.keep("app:com.example.chat", it) }
        val elsewhere = testPng(32, tint = 4).also { server.keep("site:elsewhere.example", it) }
        val d = Daemon(
            listOf(block),
            fetcher = { url, _ -> looked += URI(url).host; if (url == "https://youtube.com/apple-touch-icon.png") SiteIcons.Fetched(url, site) else null },
            laptopIcons = LaptopAppIcons({ if (it == "steam") "steam" else null }, listOf(share), rsvg = null, homeIcons = null),
            serverIcons = server,
        )

        // The phone's app, from the copy of the server's; asked as an <img> asks, with no X-Xrnrule.
        val (code, bytes, headers) = d.image("/api/icon?key=app%3Acom.example.chat")
        assertEquals(200, code)
        assertTrue(phonesApp.contentEquals(bytes))
        assertEquals(listOf("image/png"), headers["Content-Type"])
        assertEquals(listOf("same-origin"), headers["Cross-Origin-Resource-Policy"])
        assertEquals(listOf("nosniff"), headers["X-Content-Type-Options"])
        assertEquals(listOf("private, max-age=86400"), headers["Cache-Control"])
        // A laptop app's own.
        assertTrue(steam.contentEquals(d.image("/api/icon?key=desk%3Asteam").second))
        // A site a block names: its own, once fetched.
        assertEquals(404, d.image("/api/icon?key=site%3Ayoutube.com").first)
        await("the site's icon") { d.image("/api/icon?key=site%3Ayoutube.com").first == 200 }
        assertTrue(site.contentEquals(d.image("/api/icon?key=site%3Ayoutube.com").second))
        // A site no block names is never fetched here, but the server's copy (the phone's) is shown.
        assertTrue(elsewhere.contentEquals(d.image("/api/icon?key=site%3Aelsewhere.example").second))
        assertFalse(looked.toString(), "elsewhere.example" in looked)
        // What no one has, and what is no key.
        for (key in listOf("desk%3Amissing", "app%3Acom.example.none", "site%3Anowhere.example", "..%2F..%2Fworld.json", "site%3AYouTube.com", "steam", "")) {
            assertEquals(key, 404, d.image("/api/icon?key=$key").first)
        }
        assertEquals(404, d.image("/api/icon").first)
        assertFalse(looked.toString(), "nowhere.example" in looked)
    }

    @Test
    fun i49_aPagePollingTheRuleListIsNotTheExtension() {
        val d = Daemon(known = "zen\n")
        d.foreground.active = AppWindow("zen", "zen", 10)
        // The extension is off, and a web page in the browser asks for the rule list. It can't add
        // X-Xrnrule: that takes a preflight, which is never approved.
        repeat(13) {
            d.clock.mono += 10_000
            assertEquals(403, d.get("/ext/rules", xrnrule = false))
        }
        assertTrue(d.foreground.extensionMissing())
        assertEquals("zen", d.foreground.browsers.toClose(d.clock.mono))
        // The extension sends it with every call.
        assertEquals(200, d.get("/ext/rules?focused=1"))
        assertNull(d.foreground.browsers.toClose(d.clock.mono))
    }

    @Test
    fun i46_minutesCanBeBoughtForABlockOnAPath() {
        val shorts = Block(
            "shorts", "Shorts", targetSites = setOf("youtube.com/shorts"),
            trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS), mode = BlockMode.SCHEDULE,
        )
        val d = Daemon(listOf(shorts))
        // The block page for youtube.com/shorts/… offers to buy minutes; asking was cut to the bare
        // host, which no block covers, and the answer was that this can't be bought off.
        val begun = d.postJson("/api/override", """{"op":"begin","site":"https://www.youtube.com/shorts/abc"}""")
        assertEquals(JsonObject(emptyMap()), begun)
        assertEquals(setOf("shorts"), d.store.world.value.pendingOverride?.blockIds)
    }

    @Test
    fun aWaitNobodyConfirmsIsDroppedOnceItCantBeConfirmed() {
        val d = Daemon()
        // A break waits 60 s (§2.3, I25); the page that asked went before it could confirm or cancel.
        val stale = d.postJson("/api/event", """{"type":"pause"}""")["token"]!!.jsonPrimitive.content
        d.clock.mono += LocalServer.GUARD_MS + 5 * 60_000 + 1
        // The next wait started finds it past confirming, and drops it: it isn't kept for good.
        val next = d.postJson("/api/event", """{"type":"pause"}""")["token"]!!.jsonPrimitive.content
        assertEquals("That wait was cancelled. Start again.", d.postJson("/api/confirm", """{"token":"$stale"}""")["error"]!!.jsonPrimitive.content)
        // One that can still be confirmed stays.
        d.clock.mono += LocalServer.GUARD_MS
        assertEquals(JsonObject(emptyMap()), d.postJson("/api/confirm", """{"token":"$next"}"""))
    }

    /** A habit block on [site], its unlock a 60-minute timer; [lockedFor] from now, if locked (I39). */
    private fun habitOn(id: String, site: String, lockedFor: Long? = null, hardcore: Boolean = false) = Block(
        id, id.replaceFirstChar { it.uppercase() }, targetSites = setOf(site),
        trigger = Trigger(TriggerType.TIMER, 60 * 60_000, TriggerUnit.MS),
        enforcementTier = if (hardcore) EnforcementTier.HARDCORE else EnforcementTier.SOFT,
        lock = lockedFor?.let { BlockLock(untilWall = TestClock().nowWallMs() + it, setAtWall = TestClock().nowWallMs()) },
    )

    private fun JsonObject.error(): String? = this["error"]?.jsonPrimitive?.content

    @Test
    fun i06_aNewHabitBlockOnAnotherOnesSiteAsksThatOnesGuard() {
        val d = Daemon(listOf(habitOn("locked", "youtube.com", lockedFor = 86_400_000), habitOn("hard", "x.com", hardcore = true), habitOn("soft", "reddit.com")))
        fun make(site: String) = d.postJson("/api/block", """{"name":"Easy","sites":["$site"],"items":["Stretch"]}""")
        fun made() = d.store.world.value.blocks.count { it.name == "Easy" }
        // An easy habit block on a site a locked one holds: its unlock would open that one (I6), so the lock refuses it (I39).
        for (site in listOf("youtube.com", "m.youtube.com")) assertTrue(site, make(site).error().orEmpty().contains("Locked"))
        // On a hardcore one's: only the phone, which has the password.
        assertTrue(make("x.com").error().orEmpty().contains("phone"))
        assertEquals(0, made())
        // On a soft one's: its 60 s.
        val token = make("reddit.com")["token"]!!.jsonPrimitive.content
        assertEquals(0, made())
        d.clock.mono += LocalServer.GUARD_MS
        assertEquals(JsonObject(emptyMap()), d.postJson("/api/confirm", """{"token":"$token"}"""))
        assertEquals(1, made())
        // On no habit block's site, or not a habit block: made at once.
        assertEquals(JsonObject(emptyMap()), make("example.com"))
        assertEquals(JsonObject(emptyMap()), d.postJson("/api/block", """{"name":"Hours","mode":"SCHEDULE","sites":["youtube.com"]}"""))
        assertEquals(2, made())
    }

    @Test
    fun i06_givingAHabitBlockALockedOnesSiteIsRefused() {
        val d = Daemon(listOf(habitOn("locked", "youtube.com", lockedFor = 86_400_000), habitOn("mine", "example.com")))
        fun sites() = d.store.world.value.block("mine")!!.targetSites
        // More to block is no loosening of its own, but its unlock would open what the locked one blocks (I6).
        val form = d.postJson("/api/block", """{"id":"mine","name":"Mine","sites":["example.com","youtube.com"],"timerMin":60}""")
        assertTrue(form.toString(), form.error().orEmpty().contains("Locked"))
        assertEquals(setOf("example.com"), sites())
        // A site no other habit block holds: at once.
        assertEquals(JsonObject(emptyMap()), d.postJson("/api/block", """{"id":"mine","name":"Mine","sites":["example.com","example.org"],"timerMin":60}"""))
        assertEquals(setOf("example.com", "example.org"), sites())
    }

    @Test
    fun aWaitConfirmedGoesByTheBlockAsItIsThen() {
        val d = Daemon(listOf(habitOn("mine", "youtube.com").copy(targetSites = setOf("youtube.com", "x.com"))))
        fun sites() = d.store.world.value.block("mine")!!.targetSites
        // x.com taken off: a minute's wait. Meanwhile the phone makes the block hardcore: only the phone loosens it now.
        val token = d.postJson("/api/block", """{"id":"mine","name":"Mine","sites":["youtube.com"],"timerMin":60}""")["token"]!!.jsonPrimitive.content
        runBlocking { d.store.edit { w -> w.copy(blocks = w.blocks.map { if (it.id == "mine") it.copy(enforcementTier = EnforcementTier.HARDCORE) else it }) } }
        d.clock.mono += LocalServer.GUARD_MS
        val answer = d.postJson("/api/confirm", """{"token":"$token"}""")
        assertTrue(answer.toString(), answer.error().orEmpty().contains("hardcore"))
        assertEquals(setOf("youtube.com", "x.com"), sites())
    }

    @Test
    fun aFormSavedAfterItsWaitKeepsWhatThePhoneChangedMeanwhile() {
        // The page saves through /api/block, which put the whole form over the block at confirm:
        // a site the phone added during the minute's wait went with no wait of its own, and a
        // limit the phone lowered came back up. The contract (§2.3) has the confirm apply only what
        // the form changed, onto the block as it is then.
        val d = Daemon(listOf(habitOn("mine", "youtube.com").copy(targetSites = setOf("youtube.com", "reddit.com"), dailyAllowanceMs = 30 * 60_000L, habitFirst = true)))
        fun mine() = d.store.world.value.block("mine")!!
        val token = d.postJson(
            "/api/block",
            """{"id":"mine","name":"Mine","sites":["youtube.com"],"timerMin":60,"limitOn":true,"dailyOn":true,"allowanceMin":30,"habitFirst":true}""",
        )["token"]!!.jsonPrimitive.content
        runBlocking {
            d.store.edit { w -> w.copy(blocks = w.blocks.map { if (it.id == "mine") it.copy(targetSites = it.targetSites + "x.com", dailyAllowanceMs = 20 * 60_000L) else it }) }
        }
        d.clock.mono += LocalServer.GUARD_MS
        assertEquals(JsonObject(emptyMap()), d.postJson("/api/confirm", """{"token":"$token"}"""))
        assertEquals("reddit.com off, as the form said; x.com kept", setOf("youtube.com", "x.com"), mine().targetSites)
        assertEquals("the phone's lower limit kept: the form didn't touch it", 20 * 60_000L, mine().dailyAllowanceMs)
    }

    @Test
    fun settingsSavedAfterTheirWaitKeepWhatThePhoneChangedMeanwhile() {
        // The form went whole over the settings at confirm: "Close other browsers" turned on from
        // the phone during the minute was off again, with no wait of its own (§2.3).
        val d = Daemon(listOf(habitOn("mine", "youtube.com")))
        fun settings() = d.store.world.value.settings
        runBlocking { d.store.edit { w -> w.copy(settings = w.settings.copy(blockOtherBrowsers = false)) } }
        val token = d.postJson(
            "/api/settings",
            """{"phrase":"${settings().overridePhrase}","waitSec":45,"grantMin":10,"perDay":5,"showClock":true,"blockOtherBrowsers":false}""",
        )["token"]!!.jsonPrimitive.content
        runBlocking { d.store.edit { w -> w.copy(settings = w.settings.copy(blockOtherBrowsers = true, overrideGrantMs = 5 * 60_000L)) } }
        d.clock.mono += LocalServer.GUARD_MS
        assertEquals(JsonObject(emptyMap()), d.postJson("/api/confirm", """{"token":"$token"}"""))
        assertEquals(5, settings().overridesPerDay)
        assertTrue(settings().blockOtherBrowsers)
        assertEquals(5 * 60_000L, settings().overrideGrantMs)
    }

    @Test
    fun routesNoPageCallsAreGone() {
        // /api/laptop (a block's laptop apps and sites) and /api/sync were left from older pages:
        // nothing called them, and the one had a guard path of its own to keep right.
        val d = Daemon(listOf(habitOn("mine", "youtube.com")))
        assertEquals(404, d.post("/api/laptop", """{"blockId":"mine","desktopApps":[],"sites":["example.com"]}"""))
        assertEquals(404, d.post("/api/sync", "{}"))
        assertEquals(setOf("youtube.com"), d.store.world.value.block("mine")!!.targetSites)
    }

    @Test
    fun thePagesStateLeavesOutWhatThePageNeverReads() {
        // "today" read the whole event log again every 30 s for each open page, and the page
        // showed none of it; nor any of these block fields.
        File(dir, "telemetry.log").writeText("habit;mine;${TestClock().nowWallMs()}\n")
        val d = Daemon(listOf(habitOn("mine", "youtube.com")))
        val state = d.getJson("/api/state")
        assertFalse(state.keys.toString(), "today" in state)
        val block = state["blocks"]!!.jsonArray.single().jsonObject
        for (field in listOf("creditExpiresAtWall", "openUntilWall", "here", "useLeftMs", "overrideRemainingMs", "overridesLeft")) {
            assertFalse(field, field in block)
        }
    }

    @Test
    fun i16_theExtensionsBeatNamesNoApp() {
        // No extension sends an app with its heartbeat, but /ext/heartbeat took one: any program on
        // the laptop could name a habit app (I16) in front and run its timer without it ever opening.
        val d = Daemon()
        assertEquals(200, d.post("/ext/heartbeat", """{"app":"com.example.reader","host":"example.com","focused":true}"""))
        assertNotEquals("com.example.reader", d.foreground.sent?.first)
    }

    @Test
    fun i06_aTaskTakenFromABlockOnALockedOnesSiteIsRefused() {
        val mine = habitOn("mine", "youtube.com").copy(trigger = Trigger(TriggerType.CHECKLIST, Defaults.ALL_ITEMS, TriggerUnit.ITEMS))
        val tasks = listOf(ChecklistItem(id = "t1", blockId = "mine", text = "Stretch", order = 0), ChecklistItem(id = "t2", blockId = "mine", text = "Read", order = 1))
        val d = Daemon(listOf(habitOn("locked", "youtube.com", lockedFor = 86_400_000), mine), checklist = mapOf("mine" to tasks))
        // Easier to earn, its unlock opens youtube.com, which the locked block holds, the sooner (I6).
        val answer = d.postJson("/api/item", """{"blockId":"mine","op":"remove","itemId":"t1"}""")
        assertTrue(answer.toString(), answer.error().orEmpty().contains("Locked"))
        assertEquals(2, d.store.world.value.items("mine").size)
    }

    // ---- I56: only the extension speaks for the extension ---------------------------------

    @Test
    fun i56_aCallWithoutTheKeyIsNotTheExtensionAndGetsNoAnswer() {
        // With the extension turned off, any program here could send X-Xrnrule: asking for the
        // rule list every minute kept the browser counted as having it (I49), and a heartbeat
        // naming another site kept a limited one's minutes from counting.
        val d = Daemon(listOf(habitOn("mine", "youtube.com")), known = "zen\n")
        d.foreground.active = AppWindow("zen", "zen", 10)
        val madeUp = ExtensionPairing.Key(d.key!!.id, "f".repeat(64), 0)
        var waited = 0L
        while (waited <= BrowserWatch.SILENT_GRACE_MS) {
            d.clock.mono += 10_000
            waited += 10_000
            for (forged in listOf(null, madeUp)) {
                val (code, text) = d.getText("/ext/rules?focused=1", signWith = forged)
                assertEquals(401, code)
                assertFalse("no rule list for it: $text", "youtube.com" in text)
                assertEquals(401, d.post("/ext/heartbeat", """{"host":"example.org","focused":true}""", signWith = forged))
                assertEquals(401, d.getText("/ext/check?host=youtube.com", signWith = forged).first)
            }
        }
        assertNotEquals("no site in front from it", "example.org", d.foreground.sent?.second)
        assertTrue(d.foreground.extensionMissing())
        assertEquals("closed as a browser without the extension", "zen", d.foreground.browsers.toClose(d.clock.mono))
        assertTrue(d.getJson("/api/state")["extensionRefused"]!!.jsonPrimitive.content.toBoolean())
        // The extension itself, signing its calls: heard, and the browser stays.
        assertEquals(200, d.get("/ext/rules?focused=1"))
        assertEquals(200, d.post("/ext/heartbeat", """{"host":"example.org","focused":true}"""))
        assertEquals("example.org", d.foreground.sent?.second)
        assertNull(d.foreground.browsers.toClose(d.clock.mono))
    }

    @Test
    fun i56_pairingHandsTheKeyToTheBrowserAlone() {
        val d = Daemon(paired = false)
        assertEquals(0, d.getJson("/api/state")["extensionPaired"]!!.jsonPrimitive.int)
        // Any program here can press Pair: the answer has no key in it, only the browser gets one.
        val answer = d.postJson("/api/pair", "{}")
        assertEquals(JsonObject(emptyMap()), answer)
        val opened = d.opened.single()
        assertTrue(opened, opened.startsWith("http://127.0.0.1:${d.port}/pair#"))
        val handed = opened.substringAfter('#').split('.').let { (id, secret) -> ExtensionPairing.Key(id, secret, 0) }
        assertEquals(200, d.get("/pair", xrnrule = false))
        // The extension tries the key it found in that tab: taken, and it's paired.
        val tried = d.getJson("/ext/pair", signWith = handed)
        assertEquals("true", tried["paired"]!!.jsonPrimitive.content)
        assertEquals("/", tried["next"]!!.jsonPrimitive.content)
        assertEquals(1, d.getJson("/api/state")["extensionPaired"]!!.jsonPrimitive.int)
        // A key it didn't hand out, or none, isn't.
        assertEquals(401, d.get("/ext/pair", signWith = ExtensionPairing.Key(handed.id, "0".repeat(64), 0)))
        assertEquals(401, d.get("/ext/pair", signWith = null))
        // Unpaired, every browser pairs again.
        assertEquals(JsonObject(emptyMap()), d.postJson("/api/pair/forget", "{}"))
        assertEquals(401, d.get("/ext/rules?focused=1", signWith = handed))
    }

    @Test
    fun i56_untilTheGracesEndADaemonNeverPairedTakesTheExtensionAsBefore() {
        // Daemon, phone, then extension: an extension that can't sign yet (2.3.15) keeps working meanwhile.
        val d = Daemon(paired = false, wallBase = ExtensionPairing.GRACE_END_WALL - 86_400_000L)
        assertEquals(200, d.get("/ext/rules?focused=1", signWith = null))
        assertEquals(200, d.post("/ext/heartbeat", """{"host":"example.org","focused":true}""", signWith = null))
        // Still not a page's: X-Xrnrule is needed on every call to the door.
        assertEquals(403, d.get("/ext/check?host=example.org", xrnrule = false))
        // Once a browser has paired, never again.
        d.postJson("/api/pair", "{}")
        val handed = d.opened.single().substringAfter('#').split('.').let { (id, secret) -> ExtensionPairing.Key(id, secret, 0) }
        assertEquals(200, d.get("/ext/pair", signWith = handed))
        assertEquals(401, d.get("/ext/rules?focused=1", signWith = null))
    }

    @Test
    fun i39_aBlockLocksFromItsCardForADayAWeekOrAMonthAndOnlyLonger() {
        val week = 7 * 86_400_000L
        val d = Daemon(listOf(habitOn("mine", "youtube.com"), habitOn("weekly", "x.com", lockedFor = week)))
        fun lock(id: String) = d.store.world.value.block(id)!!.lock
        val now = d.clock.nowWallMs()
        // No wait: locking only tightens.
        assertEquals(JsonObject(emptyMap()), d.postJson("/api/lock", """{"blockId":"mine","days":7}"""))
        assertEquals(now + week, lock("mine")!!.untilWall)
        assertEquals(now, lock("mine")!!.setAtWall)
        assertEquals(5, d.getJson("/api/state")["emergencyLeft"]!!.jsonPrimitive.int)
        assertEquals(now + week, d.getJson("/api/state")["blocks"]!!.jsonArray.first { it.jsonObject["id"]!!.jsonPrimitive.content == "mine" }.jsonObject["lockedUntilWall"]!!.jsonPrimitive.content.toLong())

        // A day on a block locked for a week would shorten it: refused, the week stays.
        val weekly = lock("weekly")
        assertTrue(d.postJson("/api/lock", """{"blockId":"weekly","days":1}""").error().orEmpty().contains("longer"))
        assertEquals(weekly, lock("weekly"))
        d.clock.mono += 60_000
        assertEquals(JsonObject(emptyMap()), d.postJson("/api/lock", """{"blockId":"weekly","days":30}"""))
        assertEquals(d.clock.nowWallMs() + 30 * 86_400_000L, lock("weekly")!!.untilWall)

        // Only the card's lengths, and only blocks that are there.
        for (days in listOf("0", "-7", "2", "365", "null")) {
            assertTrue(days, d.postJson("/api/lock", """{"blockId":"mine","days":$days}""").error() != null)
        }
        assertTrue(d.postJson("/api/lock", """{"blockId":"gone","days":1}""").error().orEmpty().contains("gone"))
        assertEquals(now + week, lock("mine")!!.untilWall)
        // A page of another site can't send X-Xrnrule, so it locks nothing.
        assertEquals(403, d.postWithoutHeader("/api/lock", """{"blockId":"mine","days":30}"""))
        assertEquals(now + week, lock("mine")!!.untilWall)
    }

    @Test
    fun i09_anEarnedUnlockSaysWhatItSpendsOfTodayBesideItsButton() {
        val tasks = Trigger(TriggerType.CHECKLIST, -1, TriggerUnit.ITEMS)
        val blocks = listOf("a", "b").map { Block(it, it.uppercase(), targetSites = setOf("$it.example.com"), trigger = tasks, reward = Reward(20 * 60_000L)) }
        val d = Daemon(blocks, checklist = blocks.associate { b -> b.id to listOf(ChecklistItem("${b.id}-1", b.id, "Stretch", 0)) })
        fun cost(id: String) = d.getJson("/api/state")["blocks"]!!.jsonArray.first { it.jsonObject["id"]!!.jsonPrimitive.content == id }
            .jsonObject["unlockCost"]?.jsonPrimitive?.contentOrNull
        assertNull("not earned: nothing to spend", cost("a"))
        for (id in listOf("a", "b")) d.postJson("/api/event", """{"type":"toggle","itemId":"$id-1","done":true}""")
        assertEquals("Today 0 → 20 / 60 min", cost("a"))
        d.postJson("/api/event", """{"type":"redeem","blockId":"a"}""")
        assertEquals("an open unlock counts at its full length (I9)", "Today 20 → 40 / 60 min", cost("b"))
        assertNull("open now: nothing to take", cost("a"))
    }
}
