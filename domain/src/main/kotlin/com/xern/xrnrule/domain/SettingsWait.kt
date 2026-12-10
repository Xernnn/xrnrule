package com.xern.xrnrule.domain

import kotlinx.serialization.Serializable

/**
 * I57: the shared settings as this device first saw them, at [atMonotonic] on its own clock. Only
 * the monotonic stamp is kept: the wall clock can be set by hand, and after a reboot the uptime
 * alone says enough ([settingsDue]). Never shared.
 */
@Serializable
data class SeenSettings(val settings: Settings, val atMonotonic: Long)

/**
 * §2.4, I57: the settings every device shares, a loosening still waiting here included. What this
 * device goes by is [World.settings]. Sent as they came: sent as they hold here, a loosening made
 * elsewhere would read as tightened here, and be undone on the device that made it.
 */
val World.sharedSettings: Settings get() = seenSettings.lastOrNull()?.settings ?: settings

/**
 * I57: [next], the shared settings after a merge, taken in. What makes buying minutes easier or
 * lets other browsers in ([BlockEdits.settingsLoosen]) holds from [Defaults.LOOSEN_WAIT_MS] after
 * this device first saw it; everything else at once. Settings already seen change nothing, so a
 * round that brings them again doesn't start the wait over.
 */
fun World.withSharedSettings(next: Settings, nowMonotonic: Long): World {
    if (next == sharedSettings) return settingsDue(nowMonotonic)
    val before = seenSettings.ifEmpty { listOf(SeenSettings(settings, nowMonotonic)) }
    return copy(seenSettings = before + SeenSettings(next, nowMonotonic)).settingsDue(nowMonotonic)
}

/**
 * I57: what holds now: each setting as strict as it was at any moment of the last
 * [Defaults.LOOSEN_WAIT_MS]. So a second loosening neither holds up the first nor goes through on
 * the first one's wait, a tightening holds at once, and one in between makes the next wait in full.
 *
 * A stamp from before a reboot: at least this boot's uptime has passed since, and the difference
 * of the two never says more than really passed either, so no reboot shortens a wait, and none
 * makes it longer than the first minute of the new boot.
 */
fun World.settingsDue(nowMonotonic: Long): World {
    if (seenSettings.isEmpty()) return this
    val seen = seenSettings.map { if (it.atMonotonic > nowMonotonic) it.copy(atMonotonic = 0) else it }
    val from = seen.indexOfLast { nowMonotonic - it.atMonotonic >= Defaults.LOOSEN_WAIT_MS }.coerceAtLeast(0)
    val within = seen.drop(from)
    val inForce = within.drop(1).fold(within.first().settings) { strict, next ->
        // The daily unlock limit (I9) isn't one of these: only the phone raises it (§2.4).
        BlockEdits.settingsNoLooserThan(strict, next.settings).copy(dailyCapMs = next.settings.dailyCapMs)
    }
    return copy(settings = inForce, seenSettings = if (inForce == within.last().settings) emptyList() else within)
}

/**
 * I57: this world after an edit made on this device, which went through its own wait (§2.3): what
 * it changed holds here at once and is shared, in place of anything waiting for the same setting;
 * a loosening of another setting goes on waiting.
 */
internal fun World.withSettingsMadeHere(before: World): World {
    if (seenSettings.isEmpty() || settings == before.settings) return this
    val seen = seenSettings.map { it.copy(settings = BlockEdits.settingsRebased(before.settings, settings, it.settings)) }
    return copy(seenSettings = if (seen.last().settings == settings) emptyList() else seen)
}

/**
 * I57 at the laptop's start: the settings and their waits as the base of the shared state has them
 * ([agreed], [seen]), whatever this world says. The world is a file that can be written by hand
 * while the daemon is stopped: a looser setting there, or a wait taken out or made older, is as if
 * never written; a stricter one stands.
 */
internal fun World.heldTo(agreed: Settings, seen: List<SeenSettings>, nowMonotonic: Long): World =
    copy(settings = agreed, seenSettings = seen).settingsDue(nowMonotonic)
        .withSharedSettings(BlockEdits.settingsNoLooserThan(agreed, sharedSettings), nowMonotonic)
