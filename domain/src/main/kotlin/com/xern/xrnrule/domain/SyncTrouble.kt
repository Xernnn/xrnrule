package com.xern.xrnrule.domain

/**
 * When to say that nothing has synced for a while: [AFTER_MS] after the rounds began failing, and
 * once they have failed for [AWAKE_MS] of the time the device was awake to try. By the clock alone,
 * one round failing as the phone or the laptop was put away for the night was "over an hour" by the
 * morning, and said so, with a sound, in the seconds before the first round of the day. Pure, one
 * per server asked.
 */
class SyncTrouble {
    private var since: Long? = null
    private var lastLookAt = 0L
    private var awakeMs = 0L

    /**
     * A look, every half minute or more often while awake. [failingSince]: the wall time rounds began
     * failing, null while they work. Whether to say so.
     */
    fun look(failingSince: Long?, nowWall: Long, nowMonotonic: Long): Boolean {
        // A gap longer than a look or two is a sleep, or the screen off.
        if (failingSince != since) awakeMs = 0 else awakeMs += (nowMonotonic - lastLookAt).coerceIn(0, MAX_STEP_MS)
        since = failingSince
        lastLookAt = nowMonotonic
        return failingSince != null && nowWall - failingSince >= AFTER_MS && awakeMs >= AWAKE_MS
    }

    companion object {
        const val AFTER_MS = 60 * 60_000L
        const val AWAKE_MS = 10 * 60_000L
        const val MAX_STEP_MS = 60_000L
    }
}
