package com.xern.xrnrule.app.ui

import android.content.Intent
import com.xern.xrnrule.app.nfc.tagIn
import com.xern.xrnrule.domain.Habit
import com.xern.xrnrule.domain.HabitKind
import com.xern.xrnrule.domain.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What other apps hand this one: the blocker runs in the same process, so none of it may throw. */
class OutsideIntentsTest {
    private val world = World(
        habits = listOf(
            Habit("read", "Read", HabitKind.TIMER, goal = 10_000),
            Habit("early/late", "Walk", HabitKind.TIMER, goal = 10_000),
            Habit("floss", "Floss"),
        ),
    )

    @Test
    fun aFocusLinkOpensOnlyATimerThatIsHere() {
        assertEquals("focus/read", focusRoute(world, "read"))
        // Put in the route as they came, these fit no route, and the navigator throws.
        for (id in listOf("a/b", "", "/", "read/", "read?x=1", "../settings", "nothing", "floss")) assertNull(id, focusRoute(world, id))
        assertEquals("an id is one part of the route", "focus/early%2Flate", focusRoute(world, "early/late"))
    }

    @Test
    fun aRoutePartHoldsAnything() {
        assertEquals("a%2Fb%20c%3Fd%23e%25%2B", routePart("a/b c?d#e%+"))
        assertEquals("6f1c2b1e-0d3a-4b7e", routePart("6f1c2b1e-0d3a-4b7e"))
    }

    /** Here every read of an [Intent] throws, as one does on the phone over a class this app doesn't have. */
    @Test
    fun anIntentThatCantBeReadIsLeftAlone() {
        AppLinks.handle(Intent())
        assertNull(AppLinks.focus.value)
        assertNull(tagIn(Intent()))
        assertNull(tagIn(null))
    }
}
