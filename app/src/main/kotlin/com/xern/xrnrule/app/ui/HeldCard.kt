package com.xern.xrnrule.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FreeBreakfast
import androidx.compose.material.icons.outlined.HourglassBottom
import androidx.compose.material.icons.outlined.Laptop
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xern.xrnrule.app.ui.theme.LocalKinds
import com.xern.xrnrule.app.ui.theme.TABULAR
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Hours
import com.xern.xrnrule.domain.Target
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.localDate
import java.time.Instant

/** A block held by time, as [HeldCard] draws it: its hours today, its time in a row, its limit. Pure. */
data class HeldPicture(
    val name: String,
    /** The hours it blocks outright today, as minutes of the day; null when it has no such hours. */
    val hours: List<Pair<Int, Int>>? = null,
    val nowMinute: Int = 0,
    /** The weekdays (ISO) those hours are set for, and today's. */
    val days: Set<Int> = emptySet(),
    val today: Int = 1,
    /** So much in a row, then a break; [breakLeftMs] while one runs. */
    val row: Meter? = null,
    val breakMs: Long = 0,
    val breakLeftMs: Long = 0,
    /** Today's minutes, and those of this app or site alone where it has its own (I64). */
    val limits: List<Meter> = emptyList(),
    val opens: Meter? = null,
    val lockdown: Meter? = null,
    /** Each device counts its own, or they share; null when nothing is counted. */
    val perDevice: Boolean? = null,
) {
    data class Meter(val used: Long, val of: Long) {
        val fraction: Float get() = if (of <= 0) 1f else (used.toFloat() / of).coerceIn(0f, 1f)
    }

    /**
     * The times to write under the day: where its hours begin and end, the next to come first, and
     * none so near another that the two would touch.
     */
    val marks: List<Int>
        get() = hours.orEmpty().flatMap { listOf(it.first, it.second) }.filter { it in 1 until DAY }.distinct()
            .sortedBy { (it - nowMinute - 1).mod(DAY) }
            .fold(emptyList()) { kept, m -> if (kept.all { kotlin.math.abs(it - m) >= APART }) kept + m else kept }

    companion object {
        const val DAY = 24 * 60
        private const val APART = 150

        /** Null when there is nothing to draw: a focus event or a night holds it, not hours or minutes of its own. */
        fun of(engine: BlockEngine, world: World, block: Block, clock: Clock, target: Target? = null): HeldPicture? {
            val schedule = block.blockedHours ?: block.schedule.takeIf { block.mode == BlockMode.SCHEDULE }
            val today = clock.localDate().dayOfWeek.value
            val limit = if (block.hasLimit) engine.limitTodayMs(world, block, clock) else 0
            val counted = block.hasLimit && (limit > 0 || block.caps.isNotEmpty() || block.hasRowRule || block.opensPerDay > 0)
            val locked = engine.lockdownRemainingMs(world, block.id, clock)
            if (schedule == null && !counted && locked <= 0) return null
            val at = Instant.ofEpochMilli(clock.nowWallMs()).atZone(clock.zone())
            return HeldPicture(
                name = block.name,
                hours = schedule?.let { Hours.day(it, today) },
                nowMinute = at.hour * 60 + at.minute,
                days = schedule?.let { s -> s.activeDays + s.moreWindows.flatMap { it.days } }.orEmpty(),
                today = today,
                row = if (block.hasRowRule) Meter(engine.rowUsedMs(world, block, clock), block.sessionMs) else null,
                breakMs = block.sessionBreakMs,
                breakLeftMs = engine.rowBreakRemainingMs(world, block, clock),
                limits = listOfNotNull(
                    limit.takeIf { it > 0 }?.let { Meter(engine.allowanceUsedMs(world, block, clock), it) },
                    target?.let { t -> block.caps.firstOrNull { it.covers(t, world.deviceKind) } }?.let { Meter(engine.capUsedMs(world, block, it, clock), it.ms) },
                ),
                opens = if (block.hasLimit && block.opensPerDay > 0) Meter(engine.opensUsed(world, block, clock).toLong(), block.opensPerDay.toLong()) else null,
                lockdown = if (locked > 0) (world.lockdowns[block.id]?.durationMs ?: block.lockdownMs).coerceAtLeast(locked).let { Meter(it - locked, it) } else null,
                perDevice = block.perDevice.takeIf { counted },
            )
        }
    }
}

private const val LETTERS = "MTWTFSS"

/** What holds this app or site, drawn: the day with its blocked hours and now, then what is counted. */
@Composable
internal fun HeldCard(p: HeldPicture, modifier: Modifier = Modifier) {
    HFCard(modifier.fillMaxWidth(), padding = PaddingValues(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(p.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            // Every day alike says nothing: only a week with free days shows them.
            if (p.days.size in 1..6) WeekLetters(p.days, p.today) else if (p.perDevice != null && p.hours == null) Devices(p.perDevice)
        }
        p.hours?.let {
            Gap(12)
            DayBar(p, it)
        }
        val bars = p.limits.isNotEmpty() || p.row != null || p.opens != null || p.lockdown != null
        if (bars) Gap(if (p.marks.isEmpty()) 12 else 10)
        p.lockdown?.let { Bar(it, Icons.Outlined.Lock, "${formatRemaining(it.of - it.used)} left", MaterialTheme.colorScheme.error) }
        p.limits.forEachIndexed { i, it ->
            if (i > 0) Gap(8)
            Bar(it, Icons.Outlined.HourglassBottom, amount(it), limitColor(it.fraction))
        }
        p.row?.let {
            if (p.limits.isNotEmpty()) Gap(8)
            RowThenBreak(it, p)
        }
        p.opens?.let {
            if (p.limits.isNotEmpty() || p.row != null) Gap(10)
            Opens(it)
        }
        // The week's letters have the corner, so the devices go under what they count.
        if (p.perDevice != null && p.hours != null) {
            Gap(12)
            Devices(p.perDevice, Modifier.align(Alignment.CenterHorizontally))
        }
    }
}

@Composable
private fun limitColor(fraction: Float): Color = if (fraction >= 1f) MaterialTheme.colorScheme.error else LocalKinds.current.limit.color

/** M T W T F S S: the days it has hours on bright, today underlined. */
@Composable
private fun WeekLetters(days: Set<Int>, today: Int) {
    val on = MaterialTheme.colorScheme.onSurface
    Row(
        Modifier.clearAndSetSemantics { contentDescription = days.sorted().joinToString(", ") { java.time.DayOfWeek.of(it).getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) } },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        LETTERS.forEachIndexed { i, letter ->
            Text(
                "$letter",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = if (i + 1 in days) FontWeight.Bold else FontWeight.Normal),
                color = if (i + 1 in days) on else MaterialTheme.colorScheme.outline,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(17.dp).drawBehind {
                    if (i + 1 == today) drawRoundRect(on, Offset(size.width / 2 - 4.dp.toPx(), size.height + 1.dp.toPx()), Size(8.dp.toPx(), 2.dp.toPx()), CornerRadius(1.dp.toPx()))
                },
            )
        }
    }
}

/** Today's 24 hours: open green, blocked grey, the stretch that holds it now red, and a mark at now. */
@Composable
private fun DayBar(p: HeldPicture, hours: List<Pair<Int, Int>>) {
    val scheme = MaterialTheme.colorScheme
    val open = LocalKinds.current.habit.color.copy(alpha = 0.42f)
    val shut = scheme.outline
    val now = p.nowMinute.toFloat() / HeldPicture.DAY
    Canvas(
        Modifier.fillMaxWidth().height(30.dp).clearAndSetSemantics {
            contentDescription = "Blocked today " + hours.joinToString(", ") { (a, b) -> "${clockText(a)} to ${clockText(b)}" }.ifEmpty { "at no hour" }
        },
    ) {
        val top = 4.dp.toPx()
        val tall = size.height - 2 * top
        val gap = 1.5.dp.toPx()
        // Each stretch, open or shut, is a piece of its own with a hair between them.
        val edges = (listOf(0, HeldPicture.DAY) + hours.flatMap { listOf(it.first, it.second) }).distinct().sorted()
        edges.zipWithNext().forEach { (from, to) ->
            val held = hours.any { from >= it.first && to <= it.second }
            val left = size.width * from / HeldPicture.DAY + if (from == 0) 0f else gap
            val right = size.width * to / HeldPicture.DAY - if (to == HeldPicture.DAY) 0f else gap
            val color = if (!held) open else if (p.nowMinute in from until to) scheme.error else shut
            drawRoundRect(color, Offset(left, top), Size((right - left).coerceAtLeast(1f), tall), CornerRadius(5.dp.toPx()))
        }
        val x = (size.width * now).coerceIn(2.dp.toPx(), size.width - 2.dp.toPx())
        // A ground-coloured edge keeps the mark clear of what it crosses.
        drawRoundRect(scheme.surface, Offset(x - 3.5.dp.toPx(), 0f), Size(7.dp.toPx(), size.height), CornerRadius(3.5.dp.toPx()))
        drawRoundRect(scheme.onSurface, Offset(x - 1.5.dp.toPx(), 0f), Size(3.dp.toPx(), size.height), CornerRadius(1.5.dp.toPx()))
    }
    if (p.marks.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxWidth().height(18.dp).clearAndSetSemantics {}) {
        val wide = 44.dp
        p.marks.forEachIndexed { i, minute ->
            Text(
                clockText(minute),
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = TABULAR, fontWeight = if (i == 0) FontWeight.Bold else FontWeight.Normal),
                color = if (i == 0) scheme.onSurface else scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.width(wide).offset(x = (maxWidth * (minute.toFloat() / HeldPicture.DAY) - wide / 2).coerceIn(0.dp, maxWidth - wide)),
            )
        }
    }
}

/** So much in a row, then so long off: the longer piece is the wider, both with room for their words; the break's fills as it passes. */
@Composable
private fun RowThenBreak(row: HeldPicture.Meter, p: HeldPicture) {
    val resting = p.breakLeftMs > 0
    val share = (row.of.toFloat() / (row.of + p.breakMs).coerceAtLeast(1)).coerceIn(0.42f, 0.58f)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val used = if (resting) row.copy(used = row.of) else row
        Piece(share, used.fraction, limitColor(used.fraction), Icons.Outlined.Timer, if (resting || row.used < 60_000) formatDuration(row.of) else amount(row))
        Piece(
            1 - share, if (resting) 1 - p.breakLeftMs.toFloat() / p.breakMs.coerceAtLeast(1) else 0f, LocalKinds.current.habit.color, Icons.Outlined.FreeBreakfast,
            if (resting) "${formatRemaining(p.breakLeftMs)} left" else "${formatDuration(p.breakMs)} off", hatched = true,
        )
    }
}

@Composable
private fun Bar(meter: HeldPicture.Meter, icon: ImageVector, label: String, color: Color) = Row { Piece(1f, meter.fraction, color, icon, label) }

/** A piece of a bar: filled as far as it has gone, its glyph and its figure on it. */
@Composable
private fun RowScope.Piece(weight: Float, fraction: Float, color: Color, icon: ImageVector, label: String, hatched: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val line = scheme.outline.copy(alpha = 0.55f)
    Box(
        Modifier.weight(weight).height(36.dp).clip(RoundedCornerShape(11.dp)).background(scheme.surfaceVariant).drawBehind {
            if (hatched) {
                val step = 9.dp.toPx()
                var x = -size.height
                while (x < size.width) {
                    drawLine(line, Offset(x, size.height), Offset(x + size.height, 0f), 1.5.dp.toPx())
                    x += step
                }
            }
        },
        contentAlignment = Alignment.CenterStart,
    ) {
        if (fraction > 0f) Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).fillMaxHeight().background(color.copy(alpha = 0.45f)))
        Row(Modifier.fillMaxSize().padding(horizontal = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = scheme.onSurface, modifier = Modifier.size(17.dp))
            WGap(7)
            Text(label, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = TABULAR), color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A day's opens as dots, the used ones filled; past ten they're a figure. */
@Composable
private fun Opens(opens: HeldPicture.Meter) {
    val color = limitColor(opens.fraction)
    if (opens.of > 10) {
        Bar(opens, Icons.Outlined.Timer, "${opens.used} / ${opens.of}", color)
        return
    }
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = "${opens.used} of ${opens.of} opens used" }, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        repeat(opens.of.toInt()) { i -> Box(Modifier.size(12.dp).clip(CircleShape).background(if (i < opens.used) color else MaterialTheme.colorScheme.surfaceVariant)) }
    }
}

/** Phone and laptop: a line between them when they count together, apart (and the laptop faint) when each has its own. */
@Composable
private fun Devices(own: Boolean, modifier: Modifier = Modifier) {
    val on = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier.clearAndSetSemantics { contentDescription = if (own) "Each device has its own" else "Phone and laptop share it" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Smartphone, contentDescription = null, tint = on, modifier = Modifier.size(17.dp))
        if (own) WGap(12) else Box(Modifier.padding(horizontal = 3.dp).width(12.dp).height(2.dp).background(on, CircleShape))
        Icon(Icons.Outlined.Laptop, contentDescription = null, tint = if (own) MaterialTheme.colorScheme.outline else on, modifier = Modifier.size(19.dp))
    }
}

/** "5 / 15 min". */
private fun amount(m: HeldPicture.Meter): String {
    val used = m.used.coerceAtMost(m.of)
    return if (used < 3_600_000) "${used / 60_000} / ${formatDuration(m.of)}" else "${formatDuration(used)} / ${formatDuration(m.of)}"
}

private fun clockText(minute: Int) = "%02d:%02d".format(minute / 60 % 24, minute % 60)
