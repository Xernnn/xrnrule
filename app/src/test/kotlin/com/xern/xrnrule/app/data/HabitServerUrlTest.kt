package com.xern.xrnrule.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class HabitServerUrlTest {

    @Test
    fun theHabitServerIsXrnloopBesideXrnrule() {
        // The phone is given xrnrule-sync's URL only; the habit server is xrnloop-sync beside it.
        assertEquals("https://home.example.org/xrnloop", HabitSync.habitServerUrl("https://home.example.org/xrnrule"))
        assertEquals("https://home.example.org/xrnloop", HabitSync.habitServerUrl(" https://home.example.org/xrnrule/ "))
        assertEquals("https://home.example.org/apps/xrnloop", HabitSync.habitServerUrl("https://home.example.org/apps/xrnrule"))
        assertEquals("http://127.0.0.1:5235/xrnloop", HabitSync.habitServerUrl("http://127.0.0.1:5235"))
    }
}
