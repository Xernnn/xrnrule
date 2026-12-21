package com.xern.xrnrule.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** I71: a channel typed in a form, or marked on a page, comes to the key xrntube marks it by. */
class ChannelsTest {

    private val id = "UCabcdefghijklmnopqrstuv"

    @Test
    fun aHandleInAnyCaseOrAddress() {
        assertEquals("@some.one", Channels.key("@Some.One"))
        assertEquals("@some.one", Channels.key(" https://www.youtube.com/@Some.One/videos?view=0 "))
        assertEquals("@some_one-2", Channels.key("youtube.com/@some_one-2"))
    }

    @Test
    fun anIdAsItIs() {
        assertEquals(id, Channels.key(id))
        assertEquals(id, Channels.key("https://www.youtube.com/channel/$id/featured"))
    }

    @Test
    fun outsideAsciiEncodedAsInTheAddress() {
        assertEquals("@caf%c3%a9", Channels.key("@Café"))
        assertEquals("@caf%c3%a9", Channels.key("youtube.com/@caf%C3%A9"))
        assertEquals("@%f0%9f%8e%b5x", Channels.key("@\uD83C\uDFB5x"))
    }

    @Test
    fun theSameKeyAgain() {
        for (key in listOf("@some.one", id, "@caf%c3%a9")) assertEquals(key, Channels.key(key))
    }

    @Test
    fun nothingThatNamesNoChannel() {
        for (input in listOf("", "   ", "calm", "@", "@a b", "@a!b", "youtube.com/watch?v=x", "UCshort", id.lowercase()))
            assertNull(input, Channels.key(input))
    }
}
