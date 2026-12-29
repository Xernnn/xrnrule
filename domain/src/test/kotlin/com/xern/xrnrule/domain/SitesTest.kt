package com.xern.xrnrule.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SitesTest {

    @Test
    fun normalizesWhatUsersTypeAndBrowsersShow() {
        assertEquals("youtube.com", Sites.normalize("https://www.YouTube.com/watch?v=x"))
        assertEquals("youtube.com", Sites.normalize("youtube.com"))
        assertEquals("m.youtube.com", Sites.normalize("m.youtube.com/feed"))
        assertEquals("reddit.com", Sites.normalize("  reddit.com/  "))
        assertEquals("news.ycombinator.com", Sites.normalize("http://news.ycombinator.com:443/item?id=1"))
        assertEquals("bbc.co.uk", Sites.normalize("bbc.co.uk#top"))
        assertEquals("192.168.1.1", Sites.normalize("192.168.1.1/admin"))
        assertEquals("xn--80ak6aa92e.xn--p1ai", Sites.normalize("xn--80ak6aa92e.xn--p1ai"))
    }

    @Test
    fun anAddressMadeOfSchemesIsRefusedNotACrash() {
        // As long as a request to the engine may be. It overflowed the stack, an error the servers
        // on 127.0.0.1 don't catch as they do a bad request.
        assertNull(Sites.normalize("a:".repeat(32_000) + "//video.example"))
        assertNull(Sites.normalizeTarget("a:".repeat(32_000)))
        assertEquals("video.example/watch", Sites.normalizeTarget("view-source:https://video.example/watch"))
    }

    @Test
    fun localhostIsASiteLike127001() {
        // The extension counts and blocks pages on other local ports; 127.0.0.1 could be a
        // target, but "localhost", one word, was refused like a search.
        assertEquals("127.0.0.1", Sites.normalize("http://127.0.0.1:8000/"))
        assertEquals("localhost", Sites.normalize("http://localhost:3000/app"))
        assertEquals("localhost", Sites.normalize("LOCALHOST"))
        assertEquals("localhost/admin", Sites.normalizeTarget("localhost:8080/admin/"))
        assertEquals("dev.localhost", Sites.normalize("dev.localhost:5173"))
        assertTrue(Sites.matches("dev.localhost", "localhost"))
        assertNull("still one word is a search", Sites.normalize("localhosts"))
    }

    @Test
    fun rejectsSearchQueriesAndJunk() {
        assertNull(Sites.normalize(""))
        assertNull(Sites.normalize("how to cook rice"))
        assertNull(Sites.normalize("youtube"))
        assertNull(Sites.normalize("Search or type URL"))
        assertNull(Sites.normalize("about:blank"))
        assertNull(Sites.normalize("file.txt1"))
        assertNull(Sites.normalize("-bad.com"))
        // Four labels of digits, one too long for an Int: no address, and no exception either.
        assertNull(Sites.normalize("1.1.1.99999999999"))
        assertNull(Sites.normalize("1.1.1.256"))
    }

    @Test
    fun timePerSiteGoesByTheSiteAPersonWouldName() {
        assertEquals("youtube.com", Sites.usageHost("m.youtube.com"))
        assertEquals("youtube.com", Sites.usageHost("www.youtube.com/shorts/abc"))
        assertEquals("facebook.com", Sites.usageHost("mobile.facebook.com"))
        assertEquals("music.youtube.com", Sites.usageHost("music.youtube.com/watch"))
        // A prefix with no site after it is the site itself.
        assertEquals("m.com", Sites.usageHost("m.com"))
        assertEquals("example.org", Sites.usageHost("Example.ORG"))
    }

    @Test
    fun matchesSubdomainsOnly() {
        assertTrue(Sites.matches("youtube.com", "youtube.com"))
        assertTrue(Sites.matches("m.youtube.com", "youtube.com"))
        assertFalse(Sites.matches("notyoutube.com", "youtube.com"))
        assertFalse(Sites.matches("youtube.com", "m.youtube.com"))
    }

    @Test
    fun aSiteIsShownOnceUnderItsMainName() {
        assertEquals(listOf("reddit.com"), Sites.shown(listOf("redd.it", "reddit.com")))
        assertEquals(listOf("x.com", "youtube.com"), Sites.shown(listOf("twitter.com", "x.com", "youtube.com")))
        assertEquals("an alias alone stays", listOf("redd.it"), Sites.shown(listOf("redd.it")))
    }

    @Test
    fun onlyALeadingSchemeIsTakenOff() {
        // "://" further in is part of the path or the query: the page is still the first host's.
        assertEquals("limited.com", Sites.normalize("limited.com/x/https://other.com"))
        assertEquals("limited.com", Sites.normalize("limited.com?to=http://other.com"))
        assertEquals("limited.com", Sites.normalize("LIMITED.com:8080/x#https://other.com"))
        assertEquals("limited.com/x/https://other.com", Sites.normalizeTarget("limited.com/x/https://other.com"))
        assertEquals("limited.com", Sites.normalizeTarget("limited.com?to=http://other.com/path"))
        assertEquals("limited.com/go", Sites.normalizeTarget("HTTPS://limited.com/go?to=https://other.com/path"))
        // A scheme in front of the scheme is still in front.
        assertEquals("youtube.com", Sites.normalize("view-source:https://youtube.com/watch"))
        assertEquals("youtube.com/watch", Sites.normalizeTarget("view-source:https://youtube.com/watch"))
    }

    @Test
    fun normalizeTargetKeepsThePath() {
        assertEquals("youtube.com/shorts", Sites.normalizeTarget("https://www.YouTube.com/Shorts/?x=1#y"))
        assertEquals("youtube.com/shorts", Sites.normalizeTarget("youtube.com/shorts"))
        assertEquals("reddit.com", Sites.normalizeTarget("https://reddit.com/"))
        assertEquals("reddit.com", Sites.normalizeTarget("reddit.com?x=1"))
        assertEquals("m.youtube.com/watch", Sites.normalizeTarget("m.youtube.com/watch?v=1"))
        assertEquals(null, Sites.normalizeTarget("not a site"))
    }

    @Test
    fun aPathTargetCoversThatPartOfTheSiteOnly() {
        assertTrue(Sites.matches("youtube.com/shorts", "youtube.com/shorts"))
        assertTrue(Sites.matches("m.youtube.com/shorts/abc", "youtube.com/shorts"))
        assertFalse(Sites.matches("youtube.com/shortsfoo", "youtube.com/shorts"))
        assertFalse(Sites.matches("youtube.com/watch", "youtube.com/shorts"))
        assertFalse(Sites.matches("youtube.com", "youtube.com/shorts"))
        assertFalse(Sites.matches("notyoutube.com/shorts", "youtube.com/shorts"))
        assertTrue("a host covers its paths", Sites.matches("youtube.com/watch", "youtube.com"))
        assertEquals("youtube.com", Sites.hostOf("youtube.com/shorts"))
    }
}
