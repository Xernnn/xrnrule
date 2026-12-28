package com.xern.xrnrule.app.data

import androidx.core.util.AtomicFile
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Sites
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.util.concurrent.Executor

/**
 * Time spent on each website, per local day. Android keeps no per-site history we can read,
 * so this is the only record: it starts the day website tracking is switched on.
 *
 * Fed by the blocker service with the effective foreground site (null when the browser isn't in
 * front or the screen is off). Durations come from the monotonic clock and are attributed to
 * days by wall time, split at local midnight. Statistics only — not part of the engine's World.
 *
 * The file goes out when the browser leaves the front and every 30 s before that ([flush]), on
 * [writer]: written where a site was heard of, on the main thread and before the engine heard of
 * it, each page of another site held its block screen up for as long as the phone's storage took.
 */
class SiteUsageLog(private val file: File, private val clock: Clock, private val writer: Executor) {

    @Serializable
    private data class Stored(val days: Map<Long, Map<String, Long>> = emptyMap())

    private val json = Json { ignoreUnknownKeys = true }
    private val _days = MutableStateFlow(load())

    /** Epoch day -> host -> foreground ms. */
    val days: StateFlow<Map<Long, Map<String, Long>>> = _days.asStateFlow()

    private var openHost: String? = null
    private var openSinceMono = 0L

    /** Booked since the file was last written. */
    private var unsaved = false

    @Synchronized
    fun onSite(host: String?) {
        close()
        openHost = host?.let(Sites::usageHost)
        openSinceMono = clock.nowMonotonicMs()
        if (host == null) write()
    }

    /** Book the running interval so far, so Insights stays current and process death loses little. */
    @Synchronized
    fun flush() {
        openHost?.let { host ->
            close()
            openHost = host
            openSinceMono = clock.nowMonotonicMs()
        }
        write()
    }

    private fun write() {
        if (!unsaved) return
        unsaved = false
        writer.execute { save(_days.value) }
    }

    private fun close() {
        val host = openHost ?: return
        openHost = null
        val duration = clock.nowMonotonicMs() - openSinceMono
        if (duration <= 0) return
        val end = clock.nowWallMs()
        var cursor = end - duration
        val days = _days.value.toMutableMap()
        while (cursor < end) {
            val date = Instant.ofEpochMilli(cursor).atZone(clock.zone()).toLocalDate()
            val nextMidnight = date.plusDays(1).atStartOfDay(clock.zone()).toInstant().toEpochMilli()
            val sliceEnd = minOf(end, nextMidnight)
            val day = days[date.toEpochDay()].orEmpty()
            days[date.toEpochDay()] = day + (host to (day[host] ?: 0) + sliceEnd - cursor)
            cursor = sliceEnd
        }
        val oldest = Instant.ofEpochMilli(end).atZone(clock.zone()).toLocalDate().toEpochDay() - KEEP_DAYS
        _days.value = days.filterKeys { it > oldest }
        unsaved = true
    }

    private fun load(): Map<Long, Map<String, Long>> = runCatching {
        json.decodeFromString(Stored.serializer(), AtomicFile(file).readFully().decodeToString()).days
    }.getOrDefault(emptyMap())

    private fun save(days: Map<Long, Map<String, Long>>) {
        val atomic = AtomicFile(file)
        val out = runCatching { atomic.startWrite() }.getOrNull() ?: return
        runCatching {
            out.write(json.encodeToString(Stored.serializer(), Stored(days)).encodeToByteArray())
            atomic.finishWrite(out)
        }.onFailure { atomic.failWrite(out) }
    }

    private companion object {
        const val KEEP_DAYS = 31 // Insights goes back 30 days
    }
}
