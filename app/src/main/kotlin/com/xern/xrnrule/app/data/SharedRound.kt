package com.xern.xrnrule.app.data

import com.xern.xrnrule.domain.SharedState
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream

/** The server's copy as it came: read with [SharedState.fromServer]. */
internal class Remote(val etag: String, val text: String)

/**
 * One round of [SharedSync], apart from the phone and the network: the server's copy is read,
 * merged with what is here, and what came of it written back (contract §2.4).
 */
internal class SharedRound(
    /** The server's copy, or null while it is still the one this version names. */
    private val get: (ifNoneMatch: String?) -> Remote?,
    /** Writes over the version named; the new one, or null when the copy had moved on. */
    private val put: (SharedState, ifMatch: String) -> String?,
    /** The version and the copy this phone last agreed on with the server. */
    private val base: () -> Pair<String, SharedState>?,
    private val agreed: (etag: String, SharedState) -> Unit,
    private val local: () -> SharedState,
    /** Takes the copy in against the base, through the engine; what is here after it. */
    private val merge: suspend (against: SharedState?, state: SharedState) -> SharedState,
    private val json: Json,
) {
    suspend fun run(): String {
        repeat(MAX_TRIES) {
            val (etag, state) = base() ?: (null to null)
            val here = local()
            // Asked for only if it changed, whether or not there is something to send: while a
            // limit is being used up there is, every minute, and the copy is mostly the one agreed on.
            val got = get(etag?.ifEmpty { null })
            if (got == null && state == here) return "Up to date"
            // Still the copy agreed on: taken in all the same, as one in which nothing changed. The
            // engine then undoes a locked block loosened here by hand (I39), as with a copy that came.
            val version = got?.etag ?: etag ?: throw IOException("the server answered 304 to no version")
            val against = if (got == null) state else SharedState.baseFor(state, etag, got.etag) // I45
            // What a device on an older xrnrule left out of the copy, it didn't change (§2.4).
            val copy = if (got == null) checkNotNull(state) else SharedState.fromServer(got.text, against, here, json)
            val merged = merge(against, copy)
            agreed(version, copy)
            // Compared with the copy as it came, so the server gets back what such a device left out.
            val there = if (got == null) copy else json.decodeFromString(SharedState.serializer(), got.text)
            if (merged == there) return "Up to date"
            val now = put(merged, version) ?: return@repeat // 412: someone wrote first
            agreed(now, merged)
            return "Sent"
        }
        throw IOException("the server kept changing; will try again")
    }

    private companion object {
        const val MAX_TRIES = 4
    }
}

internal fun gzipped(bytes: ByteArray): ByteArray =
    ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
