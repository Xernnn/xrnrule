package com.xern.xrnrule.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xern.xrnrule.app.data.InstalledApps
import com.xern.xrnrule.app.data.WorldStore
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockDraft
import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.ChecklistItem
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Companions
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.Sites
import com.xern.xrnrule.domain.Suggestions
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.withCombined

/** New blocks that open with the form filled in: from a link, a suggested rule, or several blocks made one. */

/** `xrnrule://new?site=<host>&minutes=<n>`, read: the form it opens is never saved by the link. */
data class NewBlockLink(val site: String, val minutes: Long?) {
    companion object {
        const val HOST = "new"

        /** [site] and [minutes] as the link has them; null unless the site is one a block could name. */
        fun of(site: String?, minutes: String?): NewBlockLink? {
            val host = site?.trim()?.takeIf { it.length <= 253 }?.let(Sites::normalize)?.let(Sites::usageHost) ?: return null
            return NewBlockLink(host, minutes?.trim()?.toLongOrNull()?.takeIf { it in 1..MAX_MINUTES })
        }

        private const val MAX_MINUTES = 24 * 60L
    }
}

/** The form for a limit on [site]: [installed] apps of the same service come along, as the form offers. */
internal fun draftOf(link: NewBlockLink, world: World, installed: Set<String>, today: Long): BlockDraft =
    limitDraft(setOf(link.site), emptySet(), link.minutes, world, installed, today)

/** The form for a rule Insights suggests (a target as [Suggestions] names it). */
internal fun draftOf(suggestion: Suggestions.Suggestion, world: World, installed: Set<String>, today: Long): BlockDraft {
    val name = suggestion.target.substringAfter(':')
    val site = suggestion.target.startsWith("site:")
    return limitDraft(if (site) setOf(name) else emptySet(), if (site) emptySet() else setOf(name), suggestion.limitMinutes, world, installed, today)
}

private fun limitDraft(sites: Set<String>, apps: Set<String>, minutes: Long?, world: World, installed: Set<String>, today: Long): BlockDraft {
    val blank = BlockDraft.of(null, emptyList(), world.habits, today)
    return blank.copy(
        apps = apps + Companions.appsFor(sites, apps, installed),
        sites = sites + Companions.sitesFor(apps, sites),
        limitOn = true,
        dailyMinutes = minutes ?: blank.dailyMinutes,
    )
}

/**
 * I64: the guard in front of making [replaced] one block. The new one may hold less than they did
 * (another app off it, longer hours), so each of them counts as taken away, whatever the form
 * says: a locked one refuses it, a HARDCORE one asks the password, and one wait stands for them
 * all, as long as the most often loosened of them has it. Null when none needs a guard (they only
 * watch). [opened]: other blocks the new one's unlock would open (I6).
 */
internal fun combineRequest(store: WorldStore, replaced: Set<String>, opened: List<Block>, apply: () -> Unit): LoosenRequest? {
    val world = store.world.value
    val touched = (replaced.mapNotNull(world::block) + opened).distinctBy { it.id }
    if (touched.none { BlockEdits.guardNeeded(store.engine, world, it, store.clock) }) return null
    return LoosenRequest(
        "Make them one block?",
        "It takes the place of ${andList(touched.map { it.name })}.",
        hardcore = touched.any { it.enforcementTier == EnforcementTier.HARDCORE },
        blockIds = touched.map { it.id },
    ) { apply() }
}

/**
 * I64: [block] and its checklist in place of [replaced], or the world as it is when one of those was
 * locked since (the guard refuses that too, but a lock can arrive from another device after it).
 */
internal fun World.madeOne(engine: BlockEngine, block: Block, items: List<ChecklistItem>, replaced: Set<String>, clock: Clock): World {
    if (BlockEdits.lockedBy(this, replaced, clock.nowWallMs()) != null) return this
    val made = withCombined(engine, block, replaced, clock)
    return if (items.isEmpty()) made else made.copy(checklist = made.checklist + (block.id to items))
}

/** What a block's square shows, by [tileItems]. */
internal data class TileItems(val packages: List<String>, val sites: List<String>)

/**
 * Of a block's [packages] and [sites], what its square shows: the apps on this phone ([labels]),
 * and the sites whose app isn't among those. A block keeps an app that was uninstalled, and left
 * out for that app, a site had neither logo.
 */
internal fun tileItems(packages: Collection<String>, sites: Collection<String>, labels: Map<String, String>): TileItems {
    val here = InstalledApps.onThisPhone(packages, labels)
    return TileItems(here, Companions.withoutPaired(sites.sorted(), here))
}

/** Which blocks to make one: two or more of those that can be ([BlockDraft.combinable]). */
@Composable
internal fun CombineDialog(blocks: List<Block>, appLabels: Map<String, String>, onDismiss: () -> Unit, onPick: (List<Block>) -> Unit) {
    var picked by remember { mutableStateOf(emptySet<String>()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("Combine") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                blocks.forEach { block ->
                    val on = block.id in picked
                    Row(
                        Modifier.fillMaxWidth().clickable { picked = if (on) picked - block.id else picked + block.id }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val tile = tileItems(block.targetPackages, block.targetSites, appLabels)
                        AppTile(
                            packages = tile.packages,
                            fallback = Icons.Filled.Shield,
                            sites = tile.sites,
                            size = 34.dp,
                        )
                        WGap(12)
                        Text(block.name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Icon(
                            if (on) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                            contentDescription = if (on) "Picked" else null,
                            tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = picked.size >= 2, onClick = { onPick(blocks.filter { it.id in picked }) }) { Text("Next") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
