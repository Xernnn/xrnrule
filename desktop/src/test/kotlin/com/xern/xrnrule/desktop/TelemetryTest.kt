package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.PersistPort
import com.xern.xrnrule.domain.RuleChange
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class TelemetryTest {
    private fun log() = FileTelemetry(File.createTempFile("telemetry", ".log").also { it.deleteOnExit() })

    private fun FileTelemetry.types(since: Long = 0) = eventsAfter(since).map {
        listOf("t", "target", "block", "ms", "at").mapNotNull { key -> it[key]?.jsonPrimitive?.content }
    }

    @Test
    fun everyLineGoesUpAsTheServerTakesIt() {
        val log = log()
        log.onSiteBlocked("reddit.com", 1_000)
        log.onMinutesBought(setOf("b1", "b2"), 240_000, 2_000)
        log.onBreakTaken(900_000, 3_000)
        assertEquals(
            listOf(
                listOf("blocked", "reddit.com", "1000"),
                listOf("bought", "b1,b2", "240000", "2000"),
                listOf("break", "900000", "3000"),
            ),
            log.types(),
        )
    }

    @Test
    fun onlyNewLinesGoUp() {
        val log = log()
        log.onBreakTaken(900_000, 3_000)
        log.onMinutesBought(setOf("b1"), 240_000, 4_000)
        assertEquals(1, log.eventsAfter(3_000).size)
    }

    /** A line read at the wrong place would look undated, and stay for ever. */
    @Test
    fun oldLinesOfEveryKindArePruned() {
        val log = log()
        val day = 86_400_000L
        val now = 200 * day
        log.onSiteBlocked("reddit.com", day)
        log.onMinutesBought(setOf("b1"), 240_000, day)
        log.onBreakTaken(900_000, day)
        log.onSiteBlocked("x.com", now)
        log.prune(now)
        assertEquals(listOf(listOf("blocked", "x.com", "$now")), log.types())
    }

    /** I59, I63: the name may have a ";" in it, so it goes last; and no line break gets in. */
    @Test
    fun aRuleChangedAndABlockOnlyWatchingGoUp() {
        val log = log()
        log.onRuleChanged(RuleChange("b1", "Games; and\nvideo", RuleChange.OFF, 86_400_000), 5_000)
        log.onRuleChanged(RuleChange("b2", "News", RuleChange.EDIT), 6_000)
        log.onWouldBlock("b1", "youtube.com", 7_000)
        assertEquals(
            listOf(
                """{"t":"rule","at":5000,"block":"b1","name":"Games; and video","what":"off","ms":86400000}""",
                """{"t":"rule","at":6000,"block":"b2","name":"News","what":"edit"}""",
                """{"t":"would","at":7000,"block":"b1","target":"youtube.com"}""",
            ),
            log.eventsAfter(4_999).map { it.toString() },
        )
        val day = 86_400_000L
        log.prune(200 * day)
        assertEquals("pruned by their own time", emptyList<List<String>>(), log.types())
    }

    /** I59: an edit made here is logged, once; nothing that comes by sync, or that the engine does itself. */
    @Test
    fun anEditLogsWhatItDidToTheRules() {
        val log = log()
        val clock = object : Clock {
            override fun nowMonotonicMs() = 1_000_000L
            override fun nowWallMs() = 1_800_000_000_000L
            override fun zone(): ZoneId = ZoneId.of("UTC")
        }
        val store = Store(BlockEngine(), object : PersistPort {
            override fun loadWorld() = World(deviceId = "laptop-1")
            override fun save(world: World) = Unit
        }, clock, CoroutineScope(Dispatchers.Unconfined), telemetry = log)
        val block = Block("b1", "Video", targetSites = setOf("youtube.com"), mode = BlockMode.ALLOWANCE, dailyAllowanceMs = 1_800_000, trigger = Trigger(TriggerType.TIMER, 0, TriggerUnit.MS))
        fun edit(change: (Block) -> Block) = runBlocking { store.edit { w -> w.copy(blocks = w.blocks.map(change)) } }
        runBlocking { store.edit { it.copy(blocks = listOf(block)) } }
        edit { it.copy(dailyAllowanceMs = 600_000) }
        edit { it.copy(dailyAllowanceMs = 1_200_000) }
        edit { it } // nothing changed
        runBlocking { store.edit { it.copy(settings = it.settings.copy(showClock = false)) } }
        runBlocking { store.edit { it.copy(blocks = emptyList()) } }
        assertEquals(listOf("add", "edit", "ease", "delete"), log.eventsAfter(0).map { it["what"]!!.jsonPrimitive.content })
    }
}
