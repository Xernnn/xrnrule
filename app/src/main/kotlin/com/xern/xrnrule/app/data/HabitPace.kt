package com.xern.xrnrule.app.data

import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.appliesHere

/**
 * When the habit server is asked again while the screen is on, besides the rounds something starts
 * by itself ([HabitSync]). Every [PERIOD_MS] while the app in front has been there since the last
 * round and no tick could open anything in it. Every [FRESH_MS], as it was for everything, once a
 * tick made elsewhere may be about to matter:
 *
 * - a block that waits on a habit covers what's in front ([habitNear]): its screen is up, or the
 *   unlock, the free minutes or the hours it is open by may end any moment;
 * - another app or site came to the front since the last round and there is such a block here: the
 *   next one may be one it covers. A round over [FRESH_MS] old is then renewed at once, which from
 *   the home screen is before the app is opened;
 * - the last round failed.
 *
 * So a block screen that a tick has already lifted comes up no more than it did, but for an app
 * opened straight from another that was long in front, and that one asks as it comes up.
 */
internal class HabitPace {
    private var askedAt: Long? = null
    private var front: Any? = null
    private var moved = false

    /** A round starts. */
    @Synchronized
    fun asked(now: Long) {
        askedAt = now
        moved = false
    }

    /** Whether to ask now, with [front] in front; looked at each second and whenever that changes. */
    @Synchronized
    fun due(now: Long, front: Any?, failing: Boolean, waits: () -> Boolean, near: () -> Boolean): Boolean {
        if (front != this.front) {
            this.front = front
            moved = true
        }
        val age = now - (askedAt ?: now.also { askedAt = it })
        return age >= PERIOD_MS || age >= FRESH_MS && (failing || moved && waits() || near())
    }

    companion object {
        const val FRESH_MS = 60_000L
        const val PERIOD_MS = 120_000L
    }
}

/** Whether a tick on the habit server can open [block] on this phone. */
private fun World.waitsOnHabit(block: Block): Boolean =
    block.mode == BlockMode.HABIT && block.inForce && appliesHere(block) && items(block.id).any { it.derived }

/** Whether any block here waits on a habit. */
internal fun World.habitWaits(): Boolean = blocks.any(::waitsOnHabit)

/** Whether a block that waits on a habit covers [pkg] or [site], blocking it now or not. */
internal fun World.habitNear(engine: BlockEngine, pkg: String?, site: String?): Boolean =
    blocks.any { waitsOnHabit(it) && engine.covers(this, it, pkg, site) }
