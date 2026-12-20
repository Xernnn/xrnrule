package com.xern.xrnrule.app.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.WbTwilight
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xern.xrnrule.app.data.WorldStore
import com.xern.xrnrule.app.hardcore.HardcoreGuard
import com.xern.xrnrule.app.hardcore.PasswordTries
import com.xern.xrnrule.app.ui.theme.DataColor
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.BlockTexts
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Defaults
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.deleteBlock

/**
 * A change that makes a block easier to get past, held until [LoosenGuardDialog] lets it through
 * (contract §2.3).
 */
data class LoosenRequest(
    val title: String,
    val detail: String,
    /** A HARDCORE block is affected: the hardcore password is asked for instead of a wait. */
    val hardcore: Boolean,
    /** The blocks whose own settings this changes: while one is locked (I39), nothing goes through. */
    val blockIds: List<String> = emptyList(),
    /** It makes a shared setting easier: its wait grows with the settings loosened lately (I62). */
    val settings: Boolean = false,
    /** An edit the next-morning switch can put off (I61): [apply] is a [WorldStore.editGuarded]. Not a break, not a habit. */
    val postpones: Boolean = true,
    /** How long to turn it off for, to pick from in days (I58, [BlockEdits.OFF_DAYS]); [apply] gets the one picked. */
    val offDays: List<Int> = emptyList(),
    val apply: (offDays: Int) -> Unit,
) {
    /** What [BlockEdits.loosenWaitMs] looks up. */
    val waitsFor: List<String> get() = if (settings) blockIds + BlockEdits.SETTINGS else blockIds
}

/** I58: the switch of [block] turned off, which asks for how long first. */
fun turnOffRequest(store: WorldStore, block: Block): LoosenRequest = LoosenRequest(
    "Turn ${block.name} off?",
    "It stops blocking until it's back on.",
    hardcore = block.enforcementTier == EnforcementTier.HARDCORE,
    blockIds = listOf(block.id),
    offDays = BlockEdits.OFF_DAYS,
) { days ->
    store.editGuarded { w ->
        // Off from the morning (I61), the days count from there.
        val from = if (w.settings.loosenNextDay) BlockEdits.nextMorning(store.clock) else store.clock.nowWallMs()
        w.turnedOff(block.id, days, from, store.clock)
    }
}

/** I58: [blockId] off from [fromWall] for [days] days, the first one part of a day; 0 = until it's turned on again. */
internal fun World.turnedOff(blockId: String, days: Int, fromWall: Long, clock: Clock): World {
    val until = if (days > 0) BlockEdits.offUntil(fromWall, days, clock) else 0
    return copy(blocks = blocks.map { if (it.id == blockId) it.copy(enabled = false, offUntilWall = until) else it })
}

/** [BlockTexts.offFor], for one that begins tomorrow when [nextDay]. */
internal fun offForText(days: Int, nextDay: Boolean): String = if (days == 1 && nextDay) "Tomorrow" else BlockTexts.offFor(days)

/**
 * I6, §2.3: a change whose block's unlock would open other blocks ([BlockEdits.opens]) goes
 * through their guard: the request for those of [opened] that need it now, or null if none does.
 */
fun openingRequest(store: WorldStore, opened: List<Block>, title: String, apply: () -> Unit): LoosenRequest? {
    val guarded = opened.filter { BlockEdits.guardNeeded(store.engine, store.world.value, it, store.clock) }
    if (guarded.isEmpty()) return null
    val names = andList(guarded.map { it.name })
    return LoosenRequest(
        title,
        "Its unlock would open what $names block${if (guarded.size == 1) "s" else ""} too.",
        hardcore = guarded.any { it.enforcementTier == EnforcementTier.HARDCORE },
        blockIds = guarded.map { it.id },
    ) { apply() }
}

/**
 * §2.3: [blockId] deleted, confirmed now: at once while it needs no guard (a lockdown that isn't
 * running), going by the block as it is at the confirm, not when the page asked; otherwise the
 * guard's request (a lock refuses it), which the caller puts up.
 */
fun deleteNowOrGuard(store: WorldStore, blockId: String, hardcore: Boolean, onDone: () -> Unit): LoosenRequest? {
    val block = store.world.value.block(blockId) ?: return null.also { onDone() }
    val request = LoosenRequest("Delete ${block.name}?", "It stops blocking for good.", hardcore, listOf(blockId)) {
        store.editGuarded { it.deleteBlock(blockId) }
        onDone()
    }
    if (BlockEdits.guardNeeded(store.engine, store.world.value, block, store.clock)) return request
    request.apply(0)
    return null
}

/** The wait in front of Settings (and of a loosening that isn't a block's or a setting's). */
const val LOOSEN_WAIT_MS = Defaults.LOOSEN_WAIT_MS

/**
 * Friction for loosening a block, the moment you're most likely to regret it: a wait, longer each
 * time the same block was loosened lately (I62; leaving the screen starts it over, so the screen
 * stays on), or the hardcore password for a HARDCORE block. A locked block (I39) refuses instead,
 * offering an emergency unlock ([LockedGuard]). With the next-morning switch on (I61) there is
 * nothing to sit through: the change waits until 06:00, and its card says so.
 */
@Composable
fun LoosenGuardDialog(request: LoosenRequest, guard: HardcoreGuard, store: WorldStore, onDismiss: () -> Unit) {
    val world by store.world.collectAsStateWithLifecycle()
    val locked = BlockEdits.lockedBy(world, request.blockIds, store.clock.nowWallMs())
    // As the blocks are now: one made hardcore on the laptop during the wait asks the password.
    val hardcore = request.hardcore || request.blockIds.any { world.block(it)?.enforcementTier == EnforcementTier.HARDCORE }
    val usePassword = hardcore && guard.hasPassword()
    var password by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf<String?>(null) }
    val nextDay = request.postpones && world.settings.loosenNextDay
    var offDays by remember { mutableStateOf(request.offDays.firstOrNull() ?: 0) }
    // The wait starts when there is one to sit through: after an emergency unlock, from then.
    val startedAt = remember(locked == null) { SystemClock.elapsedRealtime() }
    // As long as it is when it starts: what goes through meanwhile doesn't stretch it.
    val waitMs = remember(locked == null) { BlockEdits.loosenWaitMs(world, request.waitsFor, store.clock.nowWallMs()) }
    rememberTicker(250)
    val leftMs = if (nextDay) 0 else (waitMs - (SystemClock.elapsedRealtime() - startedAt)).coerceAtLeast(0)

    // Waiting it out means staying here: going to another app or the home screen cancels.
    val lifecycleOwner = LocalLifecycleOwner.current
    val dismiss by rememberUpdatedState(onDismiss)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) dismiss() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    if (locked != null) {
        LockedGuard(locked, store, onDismiss)
        return
    }
    if (nextDay && !usePassword && request.offDays.isEmpty()) {
        LaunchedEffect(Unit) {
            request.apply(0)
            onDismiss()
        }
        return
    }

    val blocks = request.blockIds.mapNotNull { id -> world.block(id) }
    val chips = blocks.map { it.name to blockColor(world.blocks, it.id) }
    Dialog(onDismissRequest = onDismiss) {
        val view = LocalView.current
        val counting = leftMs > 0 && !usePassword
        DisposableEffect(view, counting) {
            view.keepScreenOn = counting
            onDispose { view.keepScreenOn = false }
        }
        LoosenWait(
            title = request.title,
            detail = request.detail,
            chips = chips,
            color = DataColor,
            leftMs = leftMs,
            totalMs = waitMs,
            startsAt = if (nextDay) BlockTexts.dayTime(BlockEdits.nextMorning(store.clock), store.clock) else null,
            choices = request.offDays.map { offForText(it, nextDay) },
            chosen = request.offDays.indexOf(offDays),
            onChoose = { offDays = request.offDays[it] },
            usePassword = usePassword,
            password = password,
            onPassword = { password = it; wrong = null },
            wrong = wrong,
            onGoAhead = {
                val wait = if (usePassword) guard.waitMs() else 0
                if (wait > 0) {
                    wrong = PasswordTries.waitText(wait)
                } else if (usePassword && !guard.verifyPassword(password)) {
                    wrong = "Wrong password." + guard.waitMs().takeIf { it > 0 }?.let { " " + PasswordTries.waitText(it) }.orEmpty()
                } else {
                    request.apply(offDays)
                    onDismiss()
                }
            },
            onCancel = onDismiss,
        )
    }
}

/**
 * What the guard shows: the wait as a big ring counting down [totalMs] (in [color], the data
 * orange), the change in one line ([title]; [detail] is for screen readers), the blocks it touches
 * as their dots and names, and one Cancel. Go ahead comes up only once the wait is over. A HARDCORE
 * change asks for the password instead of the wait; one put off until the morning says when it
 * begins ([startsAt]). Turning a block off shows for how long, [choices] under a tap.
 */
@Composable
internal fun LoosenWait(
    title: String,
    detail: String,
    chips: List<Pair<String, Color>>,
    color: Color,
    leftMs: Long,
    usePassword: Boolean,
    totalMs: Long = LOOSEN_WAIT_MS,
    startsAt: String? = null,
    choices: List<String> = emptyList(),
    chosen: Int = 0,
    onChoose: (Int) -> Unit = {},
    password: String = "",
    onPassword: (String) -> Unit = {},
    wrong: String? = null,
    onGoAhead: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 22.dp, vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (usePassword || startsAt != null) {
            Box(Modifier.size(64.dp).clip(RoundedCornerShape(20.dp)).background(color.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(if (usePassword) Icons.Outlined.Password else Icons.Outlined.WbTwilight, contentDescription = null, tint = color, modifier = Modifier.size(30.dp))
            }
        } else {
            CountdownRing(leftMs, totalMs, color, size = 176.dp)
        }
        Gap(20)
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { contentDescription = "$title $detail" },
        )
        if (startsAt != null) {
            Gap(4)
            Text(startsAt.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (chips.size > 1 || chips.any { it.first !in title }) { // one block the title names already isn't named twice
            Gap(10)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), modifier = Modifier.fillMaxWidth()) {
                chips.take(3).forEach { (name, c) -> BlockChip(name, c, onClick = null, small = true, modifier = Modifier.widthIn(max = 140.dp)) }
                if (chips.size > 3) Text("+${chips.size - 3}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (choices.isNotEmpty()) {
            Gap(14)
            ChoicePick(choices, chosen, onChoose)
        }
        if (usePassword) {
            Gap(16)
            OutlinedTextField(
                value = password,
                onValueChange = onPassword,
                label = { Text("Hardcore password") },
                singleLine = true,
                isError = wrong != null,
                supportingText = wrong?.let { ({ Text(it) }) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Gap(22)
        val ready = if (usePassword) password.isNotEmpty() else leftMs == 0L
        if (usePassword || ready) {
            PillButton(if (choices.isNotEmpty()) "Turn off" else "Go ahead", onClick = onGoAhead, enabled = ready)
            Gap(4)
            TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        } else {
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = CircleShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
            ) { Text("Cancel", style = MaterialTheme.typography.labelLarge) }
        }
    }
}

/** What's picked, with the others under a tap: a small pill, so the wait stays the one thing on the page. */
@Composable
internal fun ChoicePick(choices: List<String>, chosen: Int, onChoose: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable { open = true }
                .padding(start = 18.dp, end = 12.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(choices.getOrElse(chosen) { "" }, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            WGap(4)
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEachIndexed { i, label ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = { open = false; onChoose(i) },
                    trailingIcon = if (i == chosen) ({ Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }) else null,
                )
            }
        }
    }
}
