package com.xern.xrnrule.app.web

import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.Channels
import com.xern.xrnrule.domain.VideoNow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.abs

/** I72: the video a page in front says is playing: [key] names it, [leftMs] is what's left of it. */
data class PageVideo(val key: String, val leftMs: Long)

/** I72: [PageVideo] as heard at [atElapsed] from the page on [host], ending at [endsAtElapsed] (`elapsedRealtime`). */
data class VideoSeen(val host: String, val key: String, val endsAtElapsed: Long, val atElapsed: Long)

/**
 * What a focused page's heartbeat says besides its site: the channels it belongs to (I71) and the
 * video playing in it (I72). An extension from before them sends neither. Read leniently: a field
 * that makes no sense is left out, never the heartbeat.
 */
object PageFacts {
    const val MAX_CHANNELS = 8
    const val MAX_CHANNEL_CHARS = 64
    const val MAX_KEY_CHARS = 300
    const val MAX_LEFT_MS = 12L * 60 * 60 * 1000

    /** The channels as the engine keys them ([Channels.key]); none from a list longer than the extension ever sends. */
    fun channels(raw: JsonElement?): Set<String> {
        val list = raw as? JsonArray ?: return emptySet()
        if (list.size > MAX_CHANNELS) return emptySet()
        return list.mapNotNullTo(LinkedHashSet()) { e ->
            (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length <= MAX_CHANNEL_CHARS }?.let(Channels::key)
        }
    }

    /** The video, or null for none and for one whose key or time left can't be right. */
    fun video(raw: JsonElement?): PageVideo? {
        val o = raw as? JsonObject ?: return null
        val key = (o["key"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() && it.length <= MAX_KEY_CHARS } ?: return null
        val left = (o["leftMs"] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull ?: return null
        if (!left.isFinite() || left < 0 || left > MAX_LEFT_MS) return null
        return PageVideo(key, left.toLong())
    }
}

/**
 * I72: what the engine hears of the video in front, after the [BlockEvent.ForegroundChanged] for
 * the same front: again only when it's another video, its end moved more than [MOVE_MS], or it went
 * (no word of it for [freshMs], or the site in front isn't the one it plays on). A heartbeat every
 * few seconds with the same video says nothing new. Pure, so it can be tested without a phone.
 */
class VideoFollow(private val freshMs: Long = SiteSightings.FRESH_MS) {
    private var told: VideoNow? = null
    private var toldSite: String? = null

    /** What to tell the engine with [seen] the last report and [site] in front at [nowElapsed]; null for nothing. */
    fun next(seen: VideoSeen?, site: String?, nowElapsed: Long): BlockEvent.VideoChanged? {
        // The engine drops the video itself when the site in front changes.
        if (site != toldSite) {
            toldSite = site
            told = null
        }
        val now = seen?.takeIf { site != null && it.host == site && nowElapsed - it.atElapsed <= freshMs }?.let { VideoNow(it.key, it.endsAtElapsed) }
        val last = told
        if (now == null) {
            if (last == null) return null
            told = null
            return BlockEvent.VideoChanged(null)
        }
        if (last != null && last.key == now.key && abs(last.endsAtMonotonic - now.endsAtMonotonic) <= MOVE_MS) return null
        told = now
        return BlockEvent.VideoChanged(now)
    }

    companion object {
        const val MOVE_MS = 5_000L
    }
}
