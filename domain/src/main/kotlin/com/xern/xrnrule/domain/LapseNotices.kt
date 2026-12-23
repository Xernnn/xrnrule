package com.xern.xrnrule.domain

/** An earned unlock nobody has opened, about to be lost at [atWall]: [amountMs] of [blockId]. */
data class Lapse(val blockId: String, val name: String, val amountMs: Long, val atWall: Long) {
    /** "Games: 20 min earned". */
    val title: String get() = "$name: ${BlockTexts.duration(amountMs)} earned"

    /** "Lost at 17:20". */
    fun text(clock: Clock): String = "Lost at ${BlockTexts.clockTime(atWall, clock)}"
}

/**
 * I1: says once that an earned unlock is about to be lost, [Defaults.LAPSE_NOTICE_MS] before it is.
 * Only for one that would open something here now, or that could still be saved for the weekend
 * (I74). It changes nothing: the unlock is lost when it always was.
 */
class LapseNotices(private val engine: BlockEngine) {

    /** The last one said of each block, by when it was earned. */
    private val said = HashMap<String, Long>()

    /** The unlocks to say it of now, each once. */
    fun due(world: World, clock: Clock): List<Lapse> {
        val now = clock.nowWallMs()
        return waiting(world, clock).filter { lapse ->
            val earned = world.credits.getValue(lapse.blockId).earnedAtWall
            lapse.atWall - now <= Defaults.LAPSE_NOTICE_MS && said.put(lapse.blockId, earned) != earned
        }
    }

    /** When [due] will next have something it hasn't said, for whoever can't look every second. */
    fun nextAtWall(world: World, clock: Clock): Long? =
        waiting(world, clock)
            .filter { said[it.blockId] != world.credits.getValue(it.blockId).earnedAtWall }
            .minOfOrNull { it.atWall - Defaults.LAPSE_NOTICE_MS }

    private fun waiting(world: World, clock: Clock): List<Lapse> = world.blocks.mapNotNull { block ->
        val at = engine.lapseAtWall(world, block, clock) ?: return@mapNotNull null
        if (at <= clock.nowWallMs() || !world.appliesHere(block)) return@mapNotNull null
        val opens = engine.isBlockingAny(world, block, clock) && engine.redeemRejection(world, block.id, clock) == null
        if (!opens && engine.bankSaveMs(world, block.id, clock) == 0L) return@mapNotNull null
        Lapse(block.id, block.name, world.credits.getValue(block.id).amountMs, at)
    }
}
