package com.xern.xrnrule.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xern.xrnrule.app.data.WorldStore
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.Hours
import com.xern.xrnrule.domain.Schedule
import com.xern.xrnrule.domain.TimeWindow
import com.xern.xrnrule.domain.World

/** Hours around the clock would be a lock with no end but an emergency unlock: not one to set here. */
internal fun lockHoursOk(hours: Schedule): Boolean = Hours.week(hours).let { it.isNotEmpty() && it.size < WEEK_MINUTES }

private const val WEEK_MINUTES = 7 * 24 * 60

/** When hours that are on now would lock a block until (I60); null when they are still to come. */
internal fun locksUntil(hours: Schedule, clock: Clock): Long? = Hours.around(hours, clock)?.second

internal fun World.withLockHours(blockId: String, hours: Schedule?): World =
    copy(blocks = blocks.map { if (it.id == blockId) it.copy(lockHours = hours) else it })

/**
 * I60: sets [hours] [block] locks itself in (null = none). More hours only tighten, and are saved at
 * once; fewer of them are a loosening like any other, whose request this returns: the wait, the
 * password, or a refusal while it is locked.
 */
internal fun setLockHours(store: WorldStore, block: Block, hours: Schedule?): LoosenRequest? {
    val world = store.world.value
    val current = world.block(block.id) ?: return null
    if (!BlockEdits.loosens(current, current.copy(lockHours = hours)) || !BlockEdits.guardNeeded(store.engine, world, current, store.clock)) {
        store.edit { it.withLockHours(block.id, hours) }
        return null
    }
    return LoosenRequest(
        if (hours == null) "Take ${current.name}'s lock hours off?" else "Change ${current.name}'s lock hours?",
        "It locks itself for less of the week.",
        hardcore = current.enforcementTier == EnforcementTier.HARDCORE,
        blockIds = listOf(current.id),
    ) { store.editGuarded { it.withLockHours(current.id, hours) } }
}

/** The hours a block locks itself in, with the same editor as any other hours. */
@Composable
internal fun LockHoursDialog(block: Block, store: WorldStore, onLoosen: (LoosenRequest) -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        LockHoursContent(
            block.lockHours,
            store.clock,
            onSave = { hours ->
                onDismiss()
                setLockHours(store, block, hours)?.let(onLoosen)
            },
            onCancel = onDismiss,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }
}

@Composable
internal fun LockHoursContent(existing: Schedule?, clock: Clock, onSave: (Schedule?) -> Unit, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val window = existing?.activeWindow ?: TimeWindow(22 * 60, 7 * 60)
    var days by remember { mutableStateOf(existing?.activeDays ?: (1..7).toSet()) }
    var timeOn by remember { mutableStateOf(existing == null || existing.activeWindow != null) }
    var start by remember { mutableStateOf(window.startMinuteOfDay) }
    var end by remember { mutableStateOf(window.endMinuteOfDay) }
    var more by remember { mutableStateOf(existing?.moreWindows.orEmpty()) }
    val hours = Schedule(days, if (timeOn) TimeWindow(start, end) else null, more)
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState())
            .padding(22.dp),
    ) {
        Text("Lock hours", style = MaterialTheme.typography.titleLarge)
        Gap(18)
        TimesEditor(
            days = days, onDays = { days = it },
            timeOn = timeOn, onTimeOn = { timeOn = it },
            start = start, end = end, onStart = { start = it }, onEnd = { end = it },
            more = more, onMore = { more = it },
        )
        // On now: it locks at once, and only an emergency unlock would end that.
        if (hours != existing) locksUntil(hours, clock)?.let { until ->
            Gap(14)
            Text("Locks now, until ${formatLockEnd(until, clock.nowWallMs(), clock.zone())}", style = MaterialTheme.typography.bodyMedium)
        }
        Gap(14)
        Row(Modifier.fillMaxWidth()) {
            if (existing != null) TextButton(onClick = { onSave(null) }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onCancel) { Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            TextButton(enabled = lockHoursOk(hours) && hours != existing, onClick = { onSave(hours) }) { Text("Lock") }
        }
    }
}
