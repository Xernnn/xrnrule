package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** What Insights offers a limit on ([Suggested]), from this laptop's screen time. */
class SuggestedTest {
    private val dir = Files.createTempDirectory("suggested").toFile()
    private val today = LocalDate.of(2026, 12, 20)
    private val clock = object : Clock {
        override fun nowMonotonicMs() = 1_000L
        override fun nowWallMs() = today.atTime(12, 0).atZone(zone()).toInstant().toEpochMilli()
        override fun zone(): ZoneId = ZoneId.of("Australia/Sydney")
    }

    @After
    fun clean() {
        dir.deleteRecursively()
    }

    /** [days] whole days of the same use before today. */
    private fun usage(days: Int): UsageLog {
        val use = UsageLog.Day(
            apps = mapOf("zen" to 5 * HOUR, "terminal" to 6 * HOUR, "browser" to HOUR, "steam" to 2 * HOUR, "editor" to 5 * 60_000L),
            sites = mapOf("video.example.com" to 90 * 60_000L, "forum.example.com" to 40 * 60_000L),
        )
        val file = File(dir, "usage.json")
        file.writeText(
            buildJsonObject {
                put("days", buildJsonObject { for (back in 1..days) put(today.minusDays(back.toLong()).toEpochDay().toString(), json.encodeToJsonElement(UsageLog.Day.serializer(), use)) })
            }.toString(),
        )
        return UsageLog(file, clock)
    }

    private fun suggested(days: Int = 14) = Suggested(File(dir, Suggested.FILE), usage(days), clock, isBrowser = { it == "zen" }, isTool = { it == "terminal" })

    @Test
    fun theAppsAndSitesWithNoRuleButNeverABrowser() {
        assertEquals(listOf("desk:steam", "site:video.example.com", "site:forum.example.com"), suggested().of(World()).map { it.target })
        assertEquals(listOf(60L, 45L, 20L), suggested().of(World()).map { it.limitMinutes })
        val ruled = Block("b", "B", targetSites = setOf("example.com"), mode = BlockMode.ALLOWANCE, trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS))
        assertEquals(listOf("desk:steam"), suggested().of(World(blocks = listOf(ruled))).map { it.target })
        assertEquals("a week says too little", emptyList<String>(), suggested(days = 7).of(World()).map { it.target })
    }

    @Test
    fun oneTurnedDownStaysAwayAfterARestart() {
        suggested().apply {
            dismiss("desk:steam")
            dismiss("../../etc/passwd")
            assertEquals(listOf("site:video.example.com", "site:forum.example.com"), of(World()).map { it.target })
        }
        assertEquals(listOf("site:video.example.com", "site:forum.example.com"), suggested().of(World()).map { it.target })
        assertEquals("""["desk:steam"]""", File(dir, Suggested.FILE).readText())
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
