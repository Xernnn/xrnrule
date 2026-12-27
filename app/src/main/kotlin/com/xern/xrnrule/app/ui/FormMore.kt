package com.xern.xrnrule.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xern.xrnrule.app.ui.theme.KindColors
import com.xern.xrnrule.app.ui.theme.LocalKinds
import com.xern.xrnrule.app.ui.theme.TABULAR
import com.xern.xrnrule.domain.AppKind
import com.xern.xrnrule.domain.CapDraft
import com.xern.xrnrule.domain.Channels
import com.xern.xrnrule.domain.Companions
import com.xern.xrnrule.domain.Sites
import java.util.UUID

/** The form's rarer settings: kinds of app (I67), and the limit's rows behind "More" (I64, I65, I66). */

/** The names of the [kinds] (ids) a block has, in their own order. */
internal fun kindNames(kinds: Set<String>): List<String> = AppKind.entries.filter { it.id in kinds }.map { it.label }

/** I67: whole kinds of app, with how many of each this phone has ([apps]), under a tap. */
@Composable
internal fun KindsRow(picked: Set<String>, apps: Map<String, Set<String>>, onChange: (Set<String>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RowShape)
                .clickable { open = true }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Category, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            WGap(16)
            Text("Kinds of app", style = MaterialTheme.typography.bodyMedium)
            WGap(12)
            Text(
                kindNames(picked).joinToString(", "),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            WGap(4)
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            AppKind.entries.forEach { kind ->
                val on = kind.id in picked
                val count = apps[kind.id].orEmpty().size
                DropdownMenuItem(
                    text = { Text(if (count > 0) "${kind.label} · $count" else kind.label) },
                    onClick = { onChange(if (on) picked - kind.id else picked + kind.id) }, // stays open: there may be more to pick
                    trailingIcon = if (on) ({ Icon(Icons.Filled.Check, contentDescription = "Picked", modifier = Modifier.size(18.dp)) }) else null,
                )
            }
        }
    }
}

/** I66: free minutes in the first hour of blocked hours, for a block that has any. */
@Composable
internal fun WindDownLine(form: BlockFormState) {
    if (!form.draft().windDownMatters) return
    Gap(8)
    ToggleLine("Wind down first", form.windDownMinutes > 0) { form.windDownMinutes = if (it) WIND_DOWN_CHOICES[1] else 0 }
    if (form.windDownMinutes > 0) {
        Gap(4)
        MinuteChips(WIND_DOWN_CHOICES, form.windDownMinutes, LocalKinds.current.strict, format = ::shortMinutes, max = 60) { form.windDownMinutes = it }
    }
}

private val WIND_DOWN_CHOICES = listOf(5L, 10L, 15L, 20L)

/**
 * The rest of a daily limit, a row each, folded until asked for or in use: minutes of its own for
 * one app or site (I64), other minutes on some weekdays, less each week, and half of what's left
 * carried over (I65).
 */
@Composable
internal fun LimitMore(form: BlockFormState, kind: KindColors, labels: Map<String, String>) {
    var open by remember {
        mutableStateOf(
            form.caps.isNotEmpty() || form.byDay.isNotEmpty() || form.stepOn || form.carryHalf ||
                form.freeChannels.isNotEmpty() || form.finishMinutes > 0,
        )
    }
    Gap(6)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { open = !open }.padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("More", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Icon(
            if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    AnimatedVisibility(open) {
        Column(Modifier.fillMaxWidth()) {
            CapRows(form, kind, labels)
            if (form.dailyOn) {
                WeekdayRows(form, kind)
                ToggleLine("Less each week", form.stepOn) { form.stepOn = it }
                if (form.stepOn) {
                    MinuteChips(listOf(2, 5, 10, 15), form.stepBy, kind, format = { "−${shortMinutes(it)}" }) { form.stepBy = it }
                    Gap(8)
                    Text("Down to", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Gap(4)
                    MinuteChips(listOf(5, 10, 15, 30), form.stepTo, kind, format = ::shortMinutes) { form.stepTo = it }
                    Gap(6)
                }
                // What one device left over isn't the other's to carry.
                if (!form.perDevice) ToggleLine("Carry half of the rest over", form.carryHalf) { form.carryHalf = it }
            }
            FreeChannelsRow(form)
            FinishVideoRow(form, kind)
        }
    }
}

/** I71: channels typed in; each entry must be a channel key. */
@Composable
private fun FreeChannelsRow(form: BlockFormState) {
    var bad by remember { mutableStateOf(false) }
    Gap(8)
    Text("Free channels", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Gap(4)
    form.freeChannels.sorted().forEach { channel ->
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(channel, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(
                Icons.Filled.Close,
                contentDescription = "Take $channel off",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp).clickable { form.freeChannels = form.freeChannels - channel },
            )
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        FieldBox(
            form.channelText,
            onChange = { form.channelText = it; bad = false },
            placeholder = "@handle",
            modifier = Modifier.weight(1f),
            container = Color.Black.copy(alpha = 0.18f),
        )
        WGap(8)
        Text(
            "Add",
            style = MaterialTheme.typography.labelLarge,
            color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable {
                    val key = Channels.key(form.channelText)
                    if (key == null) {
                        bad = form.channelText.isNotBlank()
                    } else {
                        form.freeChannels = form.freeChannels + key
                        form.channelText = ""
                        bad = false
                    }
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

/** I72: once the minutes are gone, a short video may finish. */
@Composable
private fun FinishVideoRow(form: BlockFormState, kind: KindColors) {
    Gap(8)
    ToggleLine("Finish a video", form.finishMinutes > 0) { form.finishMinutes = if (it) 5 else 0 }
    if (form.finishMinutes > 0) {
        Gap(4)
        MinuteChips(listOf(3L, 5L, 10L, 15L), form.finishMinutes, kind, format = ::shortMinutes) { form.finishMinutes = it }
    }
}

/** Something a cap can be on: an app, a site, or a service that is both ([Companions]). */
internal data class CapTarget(val label: String, val apps: Set<String>, val sites: Set<String>)

/** The block's apps ([labels]: those on this phone) and sites, a service's app and site as one, a site's other names with it. */
internal fun capTargets(apps: Set<String>, sites: Set<String>, labels: Map<String, String>): List<CapTarget> {
    val shown = Sites.shown(sites.sorted())
    fun names(site: String) = sites.filterTo(linkedSetOf()) { it == site || (it !in shown && Sites.shown(listOf(it, site)) == listOf(site)) }
    val left = shown.toMutableList()
    val ofApps = apps.sortedBy { (labels[it] ?: it).lowercase() }.map { pkg ->
        val paired = left.filter { it !in Companions.withoutPaired(left, setOf(pkg)) }
        left -= paired.toSet()
        CapTarget(labels[pkg] ?: pkg, setOf(pkg), paired.flatMapTo(linkedSetOf()) { names(it) })
    }
    return ofApps + left.map { CapTarget(it, emptySet(), names(it)) }
}

/** What a cap is on, by name. */
internal fun capName(cap: CapDraft, labels: Map<String, String>): String =
    capName(cap.apps, cap.desktopApps, cap.sites, labels)

internal fun capName(apps: Set<String>, desktopApps: Set<String>, sites: Set<String>, labels: Map<String, String>): String {
    val shown = Sites.shown(sites.sorted())
    // An app no longer here goes by its site, where the cap has it, not by its package.
    val named = apps.filter { it in labels || Companions.withoutPaired(shown, setOf(it)) == shown }
    return summarizeNames(
        named.map { labels[it] ?: it }.sortedBy { it.lowercase() } + Companions.withoutPaired(shown, named) + desktopApps.sorted(),
        empty = "",
    )
}

@Composable
private fun CapRows(form: BlockFormState, kind: KindColors, labels: Map<String, String>) {
    var picking by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<CapDraft?>(null) }
    // Only what the block still has (a cap goes with its last target, as a save does).
    val caps = form.caps.filter { c ->
        c.desktopApps.isNotEmpty() || c.apps.any { it in form.apps } || c.sites.any { it in form.sites }
    }
    caps.forEach { cap ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            val app = cap.apps.firstOrNull()
            val site = cap.sites.firstOrNull()
            if (app != null) AppIcon(app, size = 24.dp) else if (site != null) SiteIcon(site, size = 24.dp)
            WGap(12)
            Text(capName(cap, labels), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(
                shortMinutes(cap.minutes),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = TABULAR),
                color = kind.color,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.18f))
                    .clickable { editing = cap }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
            Icon(
                Icons.Filled.Close,
                contentDescription = "Take ${capName(cap, labels)}'s minutes off",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 12.dp).size(20.dp).clickable { form.caps = form.caps - cap },
            )
        }
    }
    val free = capTargets(form.apps.filterTo(linkedSetOf()) { it in labels }, form.sites, labels)
        .filter { t -> caps.none { c -> c.apps.any { it in t.apps } || c.sites.any { it in t.sites } } }
    if (free.isNotEmpty()) {
        Box(Modifier.padding(vertical = 4.dp)) {
            DashedButton("Minutes for one app or site", kind) { picking = true }
            DropdownMenu(expanded = picking, onDismissRequest = { picking = false }) {
                free.forEach { target ->
                    DropdownMenuItem(
                        text = { Text(target.label) },
                        leadingIcon = {
                            target.apps.firstOrNull()?.let { AppIcon(it, size = 22.dp) } ?: target.sites.firstOrNull()?.let { SiteIcon(it, size = 22.dp) }
                        },
                        onClick = {
                            picking = false
                            val cap = CapDraft(UUID.randomUUID().toString(), NEW_CAP_MINUTES, target.apps, sites = target.sites)
                            form.caps = form.caps + cap
                            editing = cap
                        },
                    )
                }
            }
        }
    }
    editing?.let { cap ->
        MinutesDialog(
            initial = cap.minutes, max = 24 * 60,
            onDismiss = { editing = null },
            onConfirm = { m -> form.caps = form.caps.map { if (it.key == cap.key) it.copy(minutes = m) else it }; editing = null },
        )
    }
}

private const val NEW_CAP_MINUTES = 10L

/** I65: each weekday's minutes, in the kind's colour where they differ from the rest. */
@Composable
private fun WeekdayRows(form: BlockFormState, kind: KindColors) {
    var open by remember { mutableStateOf(form.byDay.isNotEmpty()) }
    var editing by remember { mutableStateOf<Int?>(null) }
    ToggleLine("By weekday", open) { on ->
        open = on
        if (!on) form.byDay = emptyMap()
    }
    if (open) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            (1..7).forEach { day ->
                val minutes = form.byDay[day] ?: form.dailyMinutes
                val own = minutes != form.dailyMinutes
                val name = describeDays(setOf(day))
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black.copy(alpha = if (own) 0.24f else 0.12f))
                        .clickable { editing = day }
                        .semantics { contentDescription = "$name, $minutes minutes" }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(name.take(1), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Gap(2)
                    Text(
                        minutes.toString(),
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = if (own) FontWeight.Bold else FontWeight.Medium, fontFeatureSettings = TABULAR),
                        color = if (own) kind.color else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
    editing?.let { day ->
        MinutesDialog(
            initial = form.byDay[day] ?: form.dailyMinutes, max = 24 * 60,
            onDismiss = { editing = null },
            onConfirm = { m ->
                form.byDay = if (m == form.dailyMinutes) form.byDay - day else form.byDay + (day to m)
                editing = null
            },
        )
    }
}
