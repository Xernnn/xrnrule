package com.xern.xrnrule.app.data

import com.xern.xrnrule.domain.RuleChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TelemetryLinesTest {
    private fun log() = LocalTelemetry(File.createTempFile("telemetry", ".jsonl").also { it.deleteOnExit() })

    @Test
    fun everyEventReadsBackAsWritten() {
        val log = log()
        log.onBlockedImpression("com.app", 1)
        log.onSiteBlocked("reddit.com", 2)
        log.onHabitCompleted("b1", 3)
        log.onUnlockConsumed("b1", 60_000, 4, 3)
        log.onMinutesBought(setOf("b1", "b2"), 240_000, 5)
        log.onBreakTaken(900_000, 6)
        assertEquals(
            listOf(
                TelemetryEvent.Blocked("com.app", 1),
                TelemetryEvent.SiteBlocked("reddit.com", 2),
                TelemetryEvent.HabitDone("b1", 3),
                TelemetryEvent.UnlockUsed("b1", 60_000, 4, 3),
                TelemetryEvent.MinutesBought(240_000, 5, "b1,b2"),
                TelemetryEvent.BreakTaken(900_000, 6),
            ),
            log.events(),
        )
    }

    @Test
    fun theLaptopsBlocksAndShortcutsComeIn() {
        val body = """{"events": [
            {"d": "laptop", "t": "blocked", "at": 1, "target": "reddit.com", "name": "reddit.com"},
            {"d": "laptop", "t": "bought", "at": 2, "block": "b1", "ms": 240000},
            {"d": "laptop", "t": "break", "at": 3, "ms": 900000}
        ]}"""
        assertEquals(
            listOf(
                TelemetryEvent.Blocked("reddit.com", 1, "reddit.com"),
                TelemetryEvent.MinutesBought(240_000, 2, "b1"),
                TelemetryEvent.BreakTaken(900_000, 3),
            ),
            eventsFromElsewhere(body, "phone"),
        )
    }

    /** I59, I63. The name goes last in its line: it can hold anything, the line's own separator too. */
    @Test
    fun ruleChangesAndTriesLetThroughReadBack() {
        val log = log()
        log.onRuleChanged(RuleChange("b1", "News; mornings\nonly", RuleChange.OFF, 3_600_000), 7)
        log.onRuleChanged(RuleChange("b2", "", RuleChange.DELETE), 8)
        log.onWouldBlock("b1", "com.app", 9)
        assertEquals(
            listOf(
                TelemetryEvent.RuleChanged(RuleChange("b1", "News; mornings only", RuleChange.OFF, 3_600_000), 7),
                TelemetryEvent.RuleChanged(RuleChange("b2", "", RuleChange.DELETE), 8),
                TelemetryEvent.WouldBlock("b1", "com.app", 9),
            ),
            log.events(),
        )
    }

    @Test
    fun theLaptopsRuleChangesComeInAndKindsFromANewerVersionDont() {
        val body = """{"events": [
            {"d": "laptop", "t": "rule", "at": 1, "block": "b1", "name": "News", "what": "lock", "ms": 86400000},
            {"d": "laptop", "t": "rule", "at": 2, "block": "b1", "name": "News"},
            {"d": "laptop", "t": "would", "at": 3, "block": "b1", "target": "news.example.com"},
            {"d": "laptop", "t": "dream", "at": 4, "block": "b1"}
        ]}"""
        assertEquals(
            listOf(
                TelemetryEvent.RuleChanged(RuleChange("b1", "News", RuleChange.LOCK, 86_400_000), 1),
                TelemetryEvent.WouldBlock("b1", "news.example.com", 3, "news.example.com"),
            ),
            eventsFromElsewhere(body, "phone"),
        )
    }

    @Test
    fun thisDevicesOwnLinesStayOut() {
        val body = """{"events": [
            {"d": "phone", "t": "blocked", "at": 1, "target": "com.app"},
            {"d": "phone", "t": "habit", "at": 2, "block": "b1"}
        ]}"""
        assertTrue(eventsFromElsewhere(body, "phone").isEmpty())
    }

    /** Insights shows where a habit was done and an unlock used; it counts a shared one once (InsightsModel.merge). */
    @Test
    fun theLaptopsHabitsAndUnlocksComeInWithTheirSession() {
        val body = """{"events": [
            {"d": "laptop", "t": "habit", "at": 2, "block": "b1"},
            {"d": "laptop", "t": "unlock", "at": 3, "block": "b1", "ms": 60000, "start": 2},
            {"d": "laptop", "t": "unlock", "at": 4, "block": "b1", "ms": 60000},
            {"d": "laptop", "t": "habit", "at": 5}
        ]}"""
        assertEquals(
            listOf(
                TelemetryEvent.HabitDone("b1", 2),
                TelemetryEvent.UnlockUsed("b1", 60_000, 3, 2),
                TelemetryEvent.UnlockUsed("b1", 60_000, 4, 0),
            ),
            eventsFromElsewhere(body, "phone"),
        )
    }

    /** It runs on the app's process, where an uncaught exception would take every block down. */
    @Test
    fun aBadAnswerIsNoEventsNotACrash() {
        for (body in listOf("", "not json", "[]", "{}", """{"events": 3}""", """{"events": [3, null]}""")) {
            assertTrue(body, eventsFromElsewhere(body, "phone").isEmpty())
        }
        val odd = """{"events": [
            {"d": {"x": 1}, "t": "blocked", "at": 1, "target": ["a"]},
            {"d": "laptop", "t": ["blocked"], "at": 2},
            {"d": "laptop", "t": "bought", "at": {"x": 1}, "ms": 1},
            {"d": "laptop", "t": "bought", "at": 3, "ms": "soon"}
        ]}"""
        assertTrue(eventsFromElsewhere(odd, "phone").isEmpty())
    }

    /** Insights sets a limit's use a day against the limit from the server's record of each day. */
    @Test
    fun theServersLimitRecordReadsBackByBlockDeviceAndDay() {
        val body = """{"limits": {
            "b1": {"phone-1a2b": {"1763470800000": 1200000, "1763557200000": 600000}, "laptop-9f8e": {"1763470800000": 300000}},
            "b2": {"phone-1a2b": {"bad": 5, "1763470800000": -1, "1763557200000": "60000", "1763643600000": 60000.5}},
            "b3": [],
            "b4": {"phone-1a2b": []}
        }}"""
        assertEquals(
            mapOf(
                "b1" to mapOf(
                    "phone-1a2b" to mapOf(1763470800000L to 1_200_000L, 1763557200000L to 600_000L),
                    "laptop-9f8e" to mapOf(1763470800000L to 300_000L),
                ),
            ),
            limitsFrom(body),
        )
        assertTrue(limitsFrom("not json").isEmpty())
        assertTrue(limitsFrom("""{"limits": 3}""").isEmpty())
    }

    @Test
    fun theLaptopsScreenTimeReadsBackByDayItsOwnDevicesAddedUp() {
        val body = """{"usage": {
            "laptop": {"2026-11-25": {"apps": {"zen": 600000, "steam": 60000}, "sites": {"example.org": 300000}, "day": {"first": 1, "last": 2}},
                       "2026-11-24": {"apps": {"zen": 1000, "bad": -5, "odd": "60000"}, "sites": []},
                       "not-a-day": {"apps": {"zen": 1}}},
            "laptop-2": {"2026-11-25": {"apps": {"zen": 5000}}},
            "phone": {"2026-11-25": {"apps": {"com.example.reader": 99}, "day": {"pickups": 12, "first": 5, "last": 9}}}
          }, "names": {"zen": "Zen Browser", "steam": 3}}"""
        val got = usageFrom(body, "phone")
        assertEquals(
            mapOf(
                java.time.LocalDate.of(2026, 11, 25) to UsageDay(mapOf("zen" to 605_000L, "steam" to 60_000L), mapOf("example.org" to 300_000L)),
                java.time.LocalDate.of(2026, 11, 24) to UsageDay(mapOf("zen" to 1_000L)),
            ),
            got.days,
        )
        assertEquals(mapOf("zen" to "Zen Browser"), got.names)
        // This phone's own copy is kept apart, for the days it has forgotten: never added to the rest.
        assertEquals(mapOf(java.time.LocalDate.of(2026, 11, 25) to UsageDay(mapOf("com.example.reader" to 99L), marks = DayMarks(12, 5, 9))), got.own)
        assertEquals(665_000L, got.days.getValue(java.time.LocalDate.of(2026, 11, 25)).totalMs)
        assertTrue(usageFrom("not json", "phone").days.isEmpty())
        assertTrue(usageFrom("""{"usage": []}""", "phone").days.isEmpty())
    }
}
