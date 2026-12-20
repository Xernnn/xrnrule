package com.xern.xrnrule.app.ui

import android.content.SharedPreferences
import com.xern.xrnrule.app.data.SharedSync
import com.xern.xrnrule.app.data.TelemetryEvent
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockTexts
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.PendingEdit
import com.xern.xrnrule.domain.PendingSettings
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.appliesHere

/** What the Blocks tab works out before it draws: the cards' order, and the notes on them. */

private const val DAY_MS = 24 * 60 * 60_000L

/** [block]'s world as its card reads it: one for the laptop only shows how it stands there (I42). */
internal fun World.forCard(block: Block): World = if (appliesHere(block)) this else copy(deviceKind = null)

/** The blocks with what blocks now first, otherwise in their own order; only this list's, nothing is moved. */
internal fun blockingFirst(world: World, engine: BlockEngine, clock: Clock): List<Block> =
    world.blocks.sortedByDescending { engine.isBlockingAny(world.forCard(it), it, clock) }

/** I61: what waits for the morning on a block's card. */
internal fun pendingText(edit: PendingEdit, clock: Clock): String {
    val at = BlockTexts.dayTime(edit.dueWall, clock)
    val before = edit.before
    val after = edit.after
    return when {
        after == null -> "Deleted $at"
        before == null -> "Starts $at"
        before.enabled && !after.enabled -> "Off $at"
        else -> "Changes $at"
    }
}

/** I60: the hours a block locks itself in, for its card: "Locks 22:00–07:00", "Locks weekdays 09:00–17:00". */
internal fun lockHoursText(hours: Schedule): String {
    val text = BlockTexts.schedule(hours).removePrefix("Every day ")
    return "Locks " + if (text.startsWith("Every") || text.startsWith("Week")) text.replaceFirstChar(Char::lowercase) else text
}

internal fun pendingText(edit: PendingSettings, clock: Clock): String = "Changes ${BlockTexts.dayTime(edit.dueWall, clock)}"

/**
 * Blocks turned off and forgotten: once one has been off for [AFTER_MS] with no day it comes back
 * (I58), the tab asks about it once a week. When it was turned off is [Block.offAtWall]; one off
 * since before that was kept counts from when this first saw it off ([note]), in this phone's own
 * [prefs] as the answers are: neither is a rule.
 */
internal class OffBlocks(private val prefs: SharedPreferences) {

    /** Remembers when a block with no time of its own was first seen off; forgets the ones that aren't any more. */
    fun note(blocks: List<Block>, nowWall: Long) {
        val off = blocks.filter(::counts).mapTo(HashSet()) { it.id }
        val edit = prefs.edit()
        var changed = false
        for (key in prefs.all.keys) if (key.substringAfter(':') !in off) {
            edit.remove(key)
            changed = true
        }
        for (b in blocks) if (b.id in off && b.offAtWall <= 0 && !prefs.contains(SEEN + b.id)) {
            edit.putLong(SEEN + b.id, nowWall)
            changed = true
        }
        if (changed) edit.apply()
    }

    /** How long [block] has been off, for one that counts here; null for any other. */
    fun offForMs(block: Block, nowWall: Long): Long? {
        if (!counts(block)) return null
        val since = block.offAtWall.takeIf { it > 0 } ?: prefs.getLong(SEEN + block.id, 0).takeIf { it > 0 } ?: return null
        return (nowWall - since).coerceAtLeast(0)
    }

    /** The one to ask about now: off longest of those off [AFTER_MS] that weren't kept off within it. */
    fun due(blocks: List<Block>, nowWall: Long): Block? = blocks
        .filter { b -> (offForMs(b, nowWall) ?: 0) >= AFTER_MS && nowWall - prefs.getLong(KEPT + b.id, 0) >= AFTER_MS }
        .maxByOrNull { offForMs(it, nowWall) ?: 0 }

    /** "Keep off": nothing more about [blockId] for a week. */
    fun keepOff(blockId: String, nowWall: Long) = prefs.edit().putLong(KEPT + blockId, nowWall).apply()

    private fun counts(b: Block) = !b.enabled && b.offUntilWall <= 0

    companion object {
        const val AFTER_MS = 7 * DAY_MS
        private const val SEEN = "seen:"
        private const val KEPT = "kept:"
    }
}

/** I63: the blocks that have only watched for a week by now, which is when their cards say what that came to. */
internal fun watchedAWhile(blocks: List<Block>, nowWall: Long): List<Block> =
    blocks.filter { it.enabled && it.watchSinceWall > 0 && nowWall - it.watchSinceWall >= 7 * DAY_MS }

/** How often each of [blocks] would have blocked since it began to watch, by its id. */
internal fun wouldCounts(events: List<TelemetryEvent>, blocks: List<Block>): Map<String, Int> = blocks.associate { b ->
    b.id to events.count { it is TelemetryEvent.WouldBlock && it.blockId == b.id && it.atWallMs >= b.watchSinceWall }
}

/** [wouldCounts] over this phone's log and what the server has of the laptop's. Blocking. */
internal fun wouldCounts(here: List<TelemetryEvent>, shared: SharedSync, blocks: List<Block>): Map<String, Int> {
    if (blocks.isEmpty()) return emptyMap()
    return wouldCounts(here + shared.eventsElsewhere(blocks.minOf { it.watchSinceWall }).orEmpty(), blocks)
}
