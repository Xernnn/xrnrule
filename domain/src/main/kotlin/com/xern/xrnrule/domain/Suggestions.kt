package com.xern.xrnrule.domain

import java.time.LocalDate

/**
 * Apps and sites that take a good part of the day and have no rule, for Insights to offer a limit
 * on. A target is named as [TargetCap.keys] names it: "app:<package>", "desk:<laptop app>",
 * "site:<host>".
 */
object Suggestions {
    /** How many of the last whole days count, and how many of those have to have any use in them at all. */
    const val DAYS = 14
    const val KNOWN_DAYS = 10
    const val AT_LEAST_MS = 15 * 60_000L

    /**
     * An hour in one of the last [SPREE_DAYS] days counts too, however little it comes to a day: what
     * time goes to instead, once the usual places are blocked, is new, and an average hides it.
     */
    const val SPREE_MS = 60 * 60_000L
    const val SPREE_DAYS = 7
    const val MOST = 3

    /**
     * [target] took [averageMs] a day, or, when that's little, [mostMs] on one day; [limitMinutes] a
     * day is what the form starts with.
     */
    data class Suggestion(val target: String, val averageMs: Long, val limitMinutes: Long, val mostMs: Long = 0)

    /**
     * The [MOST] biggest, by their use in [days] ([DAYS] before [today], which isn't over), leaving
     * out what any of [blocks] covers (also one that's off: it has a rule, just not now), what was
     * [dismissed], and [never] (the home screen, the phone app, this app).
     */
    fun of(
        days: Map<LocalDate, Map<String, Long>>,
        blocks: List<Block>,
        today: LocalDate,
        dismissed: Set<String> = emptySet(),
        never: Set<String> = emptySet(),
        categoryApps: Map<String, Set<String>> = emptyMap(),
    ): List<Suggestion> {
        val first = today.minusDays(DAYS.toLong())
        val counted = days.filterKeys { !it.isBefore(first) && it.isBefore(today) }
        if (counted.count { (_, use) -> use.values.any { it > 0 } } < KNOWN_DAYS) return emptyList()
        val total = HashMap<String, Long>()
        val most = HashMap<String, Long>()
        val lately = today.minusDays(SPREE_DAYS.toLong())
        for ((day, use) in counted) {
            val ofDay = HashMap<String, Long>()
            for ((key, ms) in use) {
                val target = if (key.startsWith("site:")) "site:" + (Sites.normalize(key.removePrefix("site:")) ?: continue) else key
                ofDay.merge(target, ms, Long::plus)
            }
            for ((target, ms) in ofDay) {
                total.merge(target, ms, Long::plus)
                if (!day.isBefore(lately)) most.merge(target, ms, ::maxOf)
            }
        }
        fun ruled(key: String): Boolean {
            val name = key.substringAfter(':')
            return blocks.any { b ->
                when (key.substringBefore(':')) {
                    "site" -> b.targetSites.any { Sites.matches(name, it) } // one it leaves alone was looked at too (I31)
                    "desk" -> name in b.targetDesktopApps
                    else -> name in b.targetPackages || b.targetCategories.any { name in categoryApps[it].orEmpty() }
                }
            }
        }
        return total.map { (key, ms) ->
            val average = ms / DAYS
            if (average >= AT_LEAST_MS) Suggestion(key, average, half(average)) else Suggestion(key, average, SPREE_LIMIT, most[key] ?: 0)
        }
            .filter { s -> (s.averageMs >= AT_LEAST_MS || s.mostMs >= SPREE_MS) && s.target !in dismissed && s.target !in never && !ruled(s.target) }
            // An hour in one day stands among them as twenty minutes a day would.
            .sortedWith(compareByDescending<Suggestion> { maxOf(it.averageMs, it.mostMs / 3) }.thenBy { it.target })
            .take(MOST)
    }

    /** What a limit on a [SPREE_MS] one starts with. */
    private const val SPREE_LIMIT = 15L

    /** Half of it, to the next five minutes: less than now, and still worth opening for. */
    private fun half(ms: Long): Long = ((ms / 2 + 5 * 60_000 - 1) / (5 * 60_000) * 5).coerceAtLeast(10)
}

/** I67: the kinds of app a block can name, as the phone's apps name themselves; [label] in both forms. */
enum class AppKind(val id: String, val label: String) {
    GAME("game", "Games"),
    SOCIAL("social", "Social"),
    VIDEO("video", "Video"),
    AUDIO("audio", "Music & audio"),
    NEWS("news", "News"),
    ;

    companion object {
        fun of(id: String): AppKind? = entries.firstOrNull { it.id == id }
    }
}
