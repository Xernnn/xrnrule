package com.xern.xrnrule.app.web

import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.VideoNow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Heartbeat extras for free channels (I71) and finishing a video (I72). */
class PageFactsTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun el(text: String) = json.parseToJsonElement(text)

    @Test
    fun channelsPassThroughTheEngineKey() {
        assertEquals(setOf("@calm", "UCabcdefghijklmnopqrstuv"), PageFacts.channels(el("""["@Calm", "UCabcdefghijklmnopqrstuv"]""")))
        assertEquals(emptySet<String>(), PageFacts.channels(el("""["not a channel"]""")))
        assertEquals(emptySet<String>(), PageFacts.channels(null))
        assertEquals(emptySet<String>(), PageFacts.channels(JsonNull))
        assertEquals(emptySet<String>(), PageFacts.channels(el("""["@a", "@b", "@c", "@d", "@e", "@f", "@g", "@h", "@i"]""")))
        assertEquals(emptySet<String>(), PageFacts.channels(el("""["${"x".repeat(PageFacts.MAX_CHANNEL_CHARS + 1)}"]""")))
    }

    @Test
    fun videoNeedsAKeyAndASaneTimeLeft() {
        assertEquals(PageVideo("v1", 90_000), PageFacts.video(el("""{"key":"v1","leftMs":90000}""")))
        assertNull(PageFacts.video(null))
        assertNull(PageFacts.video(el("""{"key":"","leftMs":1000}""")))
        assertNull(PageFacts.video(el("""{"key":"v","leftMs":-1}""")))
        assertNull(PageFacts.video(el("""{"key":"v","leftMs":${PageFacts.MAX_LEFT_MS + 1}}""")))
        assertNull(PageFacts.video(el("""{"key":"v","leftMs":"90000"}""")))
        assertNull(PageFacts.video(el("""{"key":"${"k".repeat(PageFacts.MAX_KEY_CHARS + 1)}","leftMs":1000}""")))
    }
}

/** I72: only a change of video, a moved end, or its going is worth telling the engine. */
class VideoFollowTest {

    @Test
    fun sameVideoIsQuietUntilItMovesOrGoes() {
        val follow = VideoFollow(freshMs = 10_000)
        val seen = VideoSeen("youtube.com", "v1", endsAtElapsed = 60_000, atElapsed = 0)
        assertEquals(VideoNow("v1", 60_000), follow.next(seen, "youtube.com", 0)?.video)
        assertNull(follow.next(seen.copy(endsAtElapsed = 62_000), "youtube.com", 1_000))
        assertEquals(VideoNow("v1", 70_000), follow.next(seen.copy(endsAtElapsed = 70_000), "youtube.com", 2_000)?.video)
        assertEquals(VideoNow("v2", 80_000), follow.next(seen.copy(key = "v2", endsAtElapsed = 80_000, atElapsed = 20_000), "youtube.com", 20_000)?.video)
        assertEquals(BlockEvent.VideoChanged(null), follow.next(null, "youtube.com", 21_000))
        assertNull(follow.next(null, "youtube.com", 22_000))
    }

    @Test
    fun aStaleOrForeignReportIsNoVideo() {
        val follow = VideoFollow(freshMs = 5_000)
        val seen = VideoSeen("youtube.com", "v1", endsAtElapsed = 60_000, atElapsed = 0)
        assertTrue(follow.next(seen, "youtube.com", 0) != null)
        assertEquals(BlockEvent.VideoChanged(null), follow.next(seen, "youtube.com", 6_000))
        assertNull(follow.next(seen.copy(host = "other.com", atElapsed = 7_000), "youtube.com", 7_000))
    }

    @Test
    fun aSiteChangeDropsWhatWasTold() {
        val follow = VideoFollow()
        val seen = VideoSeen("youtube.com", "v1", endsAtElapsed = 60_000, atElapsed = 0)
        follow.next(seen, "youtube.com", 0)
        assertNull(follow.next(seen, "reddit.com", 1_000))
        assertEquals(VideoNow("v1", 60_000), follow.next(seen, "youtube.com", 2_000)?.video)
    }
}
