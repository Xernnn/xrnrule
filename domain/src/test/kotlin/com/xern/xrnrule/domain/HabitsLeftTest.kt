package com.xern.xrnrule.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/** The block screen's number beside xrnloop's tile is the one xrnloop shows. */
class HabitsLeftTest {
    private val engine = BlockEngine()

    /** `day-count-cases.json` is xrnloop's own (`web/test/`), which its phone app and page are held to: copy it again when it changes there. */
    @Test
    fun countsAsXrnloopDoes() {
        val cases = Json.parseToJsonElement(javaClass.getResource("/day-count-cases.json")!!.readText()).jsonArray.map { it.jsonObject }
        assertEquals(11, cases.size)
        for (c in cases) {
            val left = (c.int("due") - c.int("done")).takeIf { c["habits"]!!.jsonArray.isNotEmpty() }
            assertEquals(c["name"]!!.jsonPrimitive.content, left, engine.habitsLeft(world(c), FakeClock(wall = LocalDateTime.parse(c["now"]!!.jsonPrimitive.content).toInstant(ZoneOffset.UTC).toEpochMilli())))
        }
    }

    @Test
    fun aRunningFocusTimerCounts() {
        val clock = FakeClock()
        val read = Habit("read", "Read", HabitKind.TIMER, goal = 10_000)
        val w = engine.reduce(World(habits = listOf(read)), BlockEvent.StartFocus("read"), clock).world
        assertEquals(1, engine.habitsLeft(w, clock))
        clock.advance(10 * 60_000)
        assertEquals(0, engine.habitsLeft(w, clock))
    }

    @Test
    fun onlyArchivedHabitsIsNoNumberAtAll() {
        assertEquals(null, engine.habitsLeft(World(habits = listOf(Habit("old", "Old", archived = true))), FakeClock()))
    }

    private fun world(c: JsonObject): World {
        val habits = c["habits"]!!.jsonArray.map { it.jsonObject }
        return World(
            habitDayStartHour = c.int("dayStart"),
            habits = habits.map { h ->
                HabitRecords.habit(
                    HabitRecord(
                        h["name"]!!.jsonPrimitive.content,
                        HabitData(
                            name = h["name"]!!.jsonPrimitive.content, type = h.int("type"), freqNum = h.int("freqNum"), freqDen = h.int("freqDen"),
                            targetType = h.int("targetType"), targetValue = h["targetValue"]!!.jsonPrimitive.double, archived = h["archived"]!!.jsonPrimitive.boolean,
                        ),
                    ),
                )
            },
            habitEntries = habits.flatMap { h ->
                h["days"]!!.jsonObject.map { (day, value: JsonElement) ->
                    HabitEntry.key(h["name"]!!.jsonPrimitive.content, LocalDate.parse(day).toEpochDay()) to HabitEntry(value.jsonPrimitive.long)
                }
            }.toMap(),
        )
    }

    private fun JsonObject.int(name: String): Int = getValue(name).jsonPrimitive.int
}
