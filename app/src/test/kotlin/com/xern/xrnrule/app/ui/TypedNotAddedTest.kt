package com.xern.xrnrule.app.ui

import com.xern.xrnrule.domain.Habit
import com.xern.xrnrule.domain.HabitKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What was typed and not added before Done or Save, and what a sheet can't show. */
class TypedNotAddedTest {
    @Test
    fun aSiteTypedIsTakenByDone_andAMistypedOneSaysSo() {
        val field = SiteText()
        assertNull(field.take())
        assertFalse("nothing typed is no mistake", field.error)
        field.type("https://www.video.example/shorts")
        assertEquals("video.example/shorts", field.take())
        assertEquals("", field.text)
        field.type("video,example")
        assertNull(field.take())
        assertTrue(field.error)
        assertEquals("still there to put right", "video,example", field.text)
        field.type("video.example")
        assertFalse(field.error)
    }

    @Test
    fun aChannelTypedIsSaved_andWhatIsNoneStopsTheSave() {
        val form = BlockFormState(null, emptyList())
        form.sites = setOf("video.example")
        form.limitOn = true
        val fine = form.hint(60)
        form.channelText = "@maker"
        assertEquals(setOf("@maker"), form.draft().freeChannels)
        assertEquals(fine, form.hint(60))
        form.channelText = "not a channel"
        assertEquals("“not a channel” isn't a channel", form.hint(60))
    }

    // "5 times in 14 days" from Loop was saved as 3 times a week by a change of name.
    @Test
    fun aRepeatTheSheetCantShowIsKeptUnlessTouched() {
        val habit = Habit("h", "Run", HabitKind.CHECK, freqNum = 5, freqDen = 14)
        assertEquals(5 to 14, repeatKept(habit, HabitKind.CHECK, opened = 3 to 7, shown = 3 to 7))
        assertEquals(4 to 7, repeatKept(habit, HabitKind.CHECK, opened = 3 to 7, shown = 4 to 7))
        assertEquals("another kind has its own", 1 to 1, repeatKept(habit, HabitKind.TIMER, opened = 1 to 1, shown = 1 to 1))
        assertEquals(1 to 1, repeatKept(null, HabitKind.CHECK, opened = 1 to 1, shown = 1 to 1))
    }
}
