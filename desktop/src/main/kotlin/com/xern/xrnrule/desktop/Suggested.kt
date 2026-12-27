package com.xern.xrnrule.desktop

import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Suggestions
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.localDate
import java.io.File
import java.time.LocalDate
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer

/**
 * The laptop apps and sites Insights offers a limit on ([Suggestions]), from this laptop's own
 * screen time ([UsageLog]), and the ones turned down, in a file of the daemon's own. A browser is
 * never one: its time is its sites'. Nor is a tool ([DesktopApps.isTool]): most of a day in a
 * terminal is most of a day's work, and it stood in the way of what a limit would help with.
 */
class Suggested(
    private val file: File,
    private val usage: UsageLog?,
    private val clock: Clock,
    private val isBrowser: (String) -> Boolean = { Foreground.isBrowser(it) },
    private val isTool: (String) -> Boolean = { DesktopApps.isTool(it) },
) {
    private var dismissed: Set<String> = runCatching { json.decodeFromString(SERIALIZER, file.readText()) }.getOrDefault(emptySet())

    fun of(world: World): List<Suggestions.Suggestion> {
        val days = usage?.snapshot().orEmpty().map { (day, use) ->
            LocalDate.ofEpochDay(day) to use.apps.mapKeys { "desk:${it.key}" } + use.sites.mapKeys { "site:${it.key}" }
        }.toMap()
        val never = days.values.flatMap { it.keys }.filterTo(mutableSetOf()) {
            it.startsWith("desk:") && it.removePrefix("desk:").let { app -> app == UNKNOWN_BROWSER || isBrowser(app) || isTool(app) }
        }
        return Suggestions.of(days, world.blocks, clock.localDate(), synchronized(this) { dismissed }, never)
    }

    /** Not again, for [target] as a suggestion names it. */
    @Synchronized
    fun dismiss(target: String) {
        if (target in dismissed || target.length > MAX_LENGTH || !(target.startsWith("desk:") || target.startsWith("site:"))) return
        dismissed = dismissed + target
        writeAtomically(file, json.encodeToString(SERIALIZER, dismissed.toSortedSet()))
    }

    companion object {
        const val FILE = "suggestions-dismissed.json"
        private const val MAX_LENGTH = 300

        /** What [Foreground] calls the browser when no window says which it is. */
        private const val UNKNOWN_BROWSER = "browser"
        private val SERIALIZER = SetSerializer(String.serializer())
    }
}
