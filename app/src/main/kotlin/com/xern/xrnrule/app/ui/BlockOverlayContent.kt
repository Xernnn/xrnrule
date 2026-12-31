package com.xern.xrnrule.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.HourglassBottom
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Nfc
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xern.xrnrule.app.R
import com.xern.xrnrule.app.block.OverlayShieldPort
import com.xern.xrnrule.app.ui.theme.KindColors
import com.xern.xrnrule.app.ui.theme.LocalKinds
import com.xern.xrnrule.app.ui.theme.TABULAR
import com.xern.xrnrule.app.ui.theme.XrnruleTheme
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockMode
import com.xern.xrnrule.domain.BlockReason
import com.xern.xrnrule.domain.BlockState
import com.xern.xrnrule.domain.BlockTexts
import com.xern.xrnrule.domain.OverrideRejection
import com.xern.xrnrule.domain.RejectReason
import com.xern.xrnrule.domain.SiteIcons
import kotlinx.coroutines.delay

private const val HOLD_MS = 1200
private const val SETTLE_MS = 5_000L

/**
 * The block screen. Full-bleed, one job: it does not go away until the habit is done and the
 * unlock is redeemed (or the user leaves the app). The app's icon, one line saying what it
 * takes ("To unlock X, finish your habits first!"), what's left in plain words, and the habits
 * themselves. Tasks are hold-to-complete so the list can't be tapped through on autopilot, and
 * the Open button is inert for a few seconds after the habit is met.
 */
@Composable
fun BlockOverlayContent(
    ui: OverlayShieldPort.OverlayUi?,
    onToggleItem: (String, Boolean) -> Unit,
    onSetTimer: (String, Boolean) -> Unit,
    /** Logs an amount of a habit or sets a day's check (contract I35), and starts a habit's focus timer in the app (I37). */
    onLogHabit: (String, Long) -> Unit = { _, _ -> },
    onSetHabitEntry: (String, Long, Long) -> Unit = { _, _, _ -> },
    onFocus: (String) -> Unit = {},
    onRedeem: (String) -> Unit,
    onSaveCredit: (String) -> Unit = {},
    onOpenBank: (String) -> Unit = {},
    onOpenReview: () -> Unit = {},
    onOpenHabits: () -> Unit = {},
    onLeave: () -> Unit,
    onOpenApp: (String) -> Unit = {},
    /** Pairs the browser this screen is over (I56). */
    onPair: () -> Unit = {},
    /** Buying minutes (contract I34): start the wait for these blocks, type the sentence, or drop it. */
    onBeginOverride: (Set<String>) -> Unit = {},
    onClaimOverride: (String) -> Unit = {},
    onCancelOverride: () -> Unit = {},
) {
    XrnruleTheme {
        val block = ui?.block
        // Blocked by time, not by a habit (contract §2.2, I44): no habit to do, just say when it lets go.
        val strict = block != null && (block.mode != BlockMode.HABIT || (ui.reason != null && ui.reason != BlockReason.HABIT))
        val earned = !strict && block?.state == BlockState.EARNED
        val subject = ui?.subject ?: "This app"
        val parts = if (block != null && !strict) {
            habitParts(block, ui.items, ui.timerMs, ui.timerRunning, ui.habitAppLabel, ui.goals, ui.focusHabitId)
        } else {
            emptyList()
        }
        // Keeps the time to go live; four times a second while a wait's ring is running.
        val waiting = ui?.overrideReadyAtElapsed != null || ui?.reason == BlockReason.WAIT
        rememberTicker(if (waiting) 250 else 1_000)
        val back = ui?.back?.invoke()
        // A wait under way (buying minutes, I34; the pause before an open, I53): its ring leads the screen.
        val overrideLeft = ui?.overrideReadyAtElapsed?.let { (it - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0) }
        val openWaitLeft = if (ui?.reason == BlockReason.WAIT) ui.openWaitLeftMs?.invoke() else null

        // Surface, not a bare Column: it sets LocalContentColor so headline Text with no
        // explicit colour isn't left as the default black on our dark ground.
        Surface(
            Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    // The window covers the bars (OverlayShieldPort): stay above the gesture bar,
                    // and above the keyboard while the override sentence is typed.
                    .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                    .padding(start = 24.dp, end = 24.dp, top = 56.dp, bottom = 20.dp),
            ) {
                // Held by time, the screen is a few lines: they sit in the middle. Habits fill it from the top.
                // Typing the sentence, the keyboard leaves room for the sentence and its button only.
                val typing = overrideLeft != null && WindowInsets.ime.getBottom(LocalDensity.current) > 0
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = if (strict) Alignment.Center else Alignment.TopCenter) {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Gap(24)
                        when {
                            typing -> Unit
                            overrideLeft != null -> CountdownRing(overrideLeft, ui.overrideWaitMs, LocalKinds.current.limit.color, size = 150.dp)
                            openWaitLeft != null && block != null -> CountdownRing(openWaitLeft, block.openWaitS * 1000L, LocalKinds.current.limit.color, size = 150.dp, breathing = true)
                            else -> SubjectIcon(ui, block, strict)
                        }
                        Gap(24)
                        Text(
                            when {
                                ui?.useBrowser != null -> "$subject can't block sites"
                                ui?.unpaired == true -> "$subject isn't paired"
                                ui?.extensionOff == true -> "Sites aren't blocked in $subject"
                                earned && ui.redeemRejection == RejectReason.CAP_REACHED -> "Nice work, but no unlock time\nis left for $subject ${if (ui.unlocksFromMorning) "until ${BlockTexts.EVENING_ENDS}" else "today"}"
                                earned -> "Nice work!\n$subject is ready to open"
                                ui?.usedToday == true -> "$subject is done\nfor today"
                                ui?.noUnlockTimeLeft == true && !strict && ui.reason != BlockReason.WAIT -> "No unlock time is left\nfor $subject ${if (ui.unlocksFromMorning) "until ${BlockTexts.EVENING_ENDS}" else "today"}"
                                ui?.reason == BlockReason.WAIT -> "$subject is opening"
                                block == null || strict -> "$subject is blocked"
                                parts.none { it is HabitPart.Goal } -> "To unlock $subject,\nfinish this first!"
                                else -> "To unlock $subject,\nfinish your habits first!"
                            },
                            style = MaterialTheme.typography.headlineMedium,
                            textAlign = TextAlign.Center,
                        )
                        if (strict && back != null && openWaitLeft == null) {
                            Gap(14)
                            Text(
                                back.at,
                                style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = TABULAR),
                                textAlign = TextAlign.Center,
                            )
                        }
                        val sentence = when {
                            ui?.useBrowser != null -> "Your site blocks only work in ${ui.useBrowser.label}, so $subject stays closed while you have any."
                            block == null -> null
                            strict -> back?.why
                            earned || ui?.usedToday == true || ui?.noUnlockTimeLeft == true -> null
                            else -> whatsLeft(block, parts)
                        }
                        if (!sentence.isNullOrEmpty()) {
                            Gap(10)
                            Text(
                                sentence,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                        if (ui != null && ui.triesToday >= 2) {
                            Gap(10)
                            Text(
                                "${ordinal(ui.triesToday)} try today",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                        // While the sentence is typed or a wait runs, that's the page's one thing.
                        if (strict && overrideLeft == null && openWaitLeft == null) {
                            ui?.picture?.invoke()?.let {
                                Gap(26)
                                HeldCard(it)
                            }
                        }
                        Gap(28)
                        if (ui != null && strict) {
                            Column(Modifier.fillMaxWidth()) { OverrideSection(ui, overrideLeft, onClaimOverride, onCancelOverride) }
                        }
                        if (block != null && !strict && parts.isNotEmpty()) {
                            HFCard(Modifier.fillMaxWidth()) {
                                joinTag(block, parts)?.let { Tag(it); Gap(8) }
                                parts.forEach { part ->
                                    if (part is HabitPart.Goal) {
                                        GoalRow(
                                            part,
                                            onLog = onLogHabit,
                                            onSetEntry = onSetHabitEntry,
                                            onFocus = { id, _ -> onFocus(id) },
                                            onCount = null, // no dialogs over another app: "+" adds one
                                        )
                                    } else {
                                        OverlayPartRow(block, part, armed = block.state == BlockState.ARMED, onToggleItem, onSetTimer)
                                    }
                                }
                            }
                        }
                    }
                }
                if (ui != null && !typing && (ui.cardsLeft != null || ui.habitsLeft != null)) {
                    Gap(12)
                    TodayTiles(ui.cardsLeft, ui.habitsLeft, onOpenReview, onOpenHabits)
                    Gap(12)
                }
                if (earned) {
                    EarnedActions(block!!.id, ui.earnedMs ?: block.reward.unlockDurationMs, ui, onRedeem, onSaveCredit)
                    Gap(10)
                }
                if (ui != null && (ui.bankOpenMs > 0) && block != null && !earned) {
                    PillButton(
                        "Open saved · ${formatDuration(ui.bankOpenMs)}",
                        onClick = { onOpenBank(block.id) },
                        icon = Icons.Filled.LockOpen,
                    )
                    Gap(10)
                }
                ui?.useBrowser?.let { use ->
                    PillButton("Open ${use.label}", onClick = { onOpenApp(use.pkg) })
                    Gap(10)
                }
                if (ui?.unpaired == true) {
                    PillButton("Pair", onClick = onPair)
                    Gap(10)
                }
                if (!typing) PillButton(
                    if (ui?.isSite == true) "Leave this site" else "Close",
                    onClick = onLeave,
                    container = MaterialTheme.colorScheme.onSurface,
                    content = MaterialTheme.colorScheme.surface,
                )
                leaveHint(ui)?.let { hint ->
                    Gap(8)
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (ui != null && strict) OverrideOffer(ui, onBeginOverride)
            }
        }
    }
}

/**
 * Under Close on an app's block screen when HyperOS refuses the screens started from it (S4):
 * Close can't go home then, but the phone's own home gesture still can. A site's Close doesn't
 * open anything (the extension steps the tab back), so it says nothing there.
 */
internal fun leaveHint(ui: OverlayShieldPort.OverlayUi?): String? =
    if (ui?.popupsOff == true && !ui.isSite) "Pop-ups off · swipe home" else null

/** The way round, under the way out: quiet on purpose, and it still costs the wait and the sentence. */
@Composable
private fun OverrideOffer(ui: OverlayShieldPort.OverlayUi, onBegin: (Set<String>) -> Unit) {
    if (ui.overrideRejection != null || ui.overrideReadyAtElapsed != null) return
    TextButton(onClick = { onBegin(ui.blockerIds) }, modifier = Modifier.fillMaxWidth()) {
        Text(
            "Need it anyway? Take ${formatDuration(ui.overrideGrantMs)} more",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The blocked app's or site's icon, big; a rule with no app a lock. */
@Composable
private fun SubjectIcon(ui: OverlayShieldPort.OverlayUi?, block: Block?, strict: Boolean) {
    val pkg = ui?.pkg
    if (pkg != null) {
        AppIcon(pkg, size = 84.dp)
        return
    }
    if (ui?.isSite == true && SiteIcons.fetchable(ui.subject)) {
        SiteIcon(ui.subject, size = 84.dp, fallback = { KindIcon(ui, block, strict) })
        return
    }
    KindIcon(ui, block, strict)
}

/** A globe, an hourglass, a clock or a lock on the block's colour. */
@Composable
private fun KindIcon(ui: OverlayShieldPort.OverlayUi?, block: Block?, strict: Boolean) {
    val kinds = LocalKinds.current
    val kind = if (strict) kinds.strict else kinds.habit
    Box(
        Modifier.size(84.dp).clip(RoundedCornerShape(22.dp)).background(kind.fill),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            when {
                ui?.isSite == true -> Icons.Outlined.Language
                ui?.reason == BlockReason.LIMIT || ui?.reason == BlockReason.BREAK || ui?.reason == BlockReason.WAIT -> Icons.Outlined.HourglassBottom
                ui?.reason == BlockReason.HOURS -> Icons.Outlined.Schedule
                else -> Icons.Outlined.Lock
            },
            contentDescription = null,
            tint = kind.color,
            modifier = Modifier.size(40.dp),
        )
    }
}

/** One habit in the block screen's card. */
@Composable
private fun OverlayPartRow(
    block: Block,
    part: HabitPart,
    armed: Boolean,
    onToggleItem: (String, Boolean) -> Unit,
    onSetTimer: (String, Boolean) -> Unit,
) {
    val kinds = LocalKinds.current
    when (part) {
        is HabitPart.Goal -> Unit // drawn by GoalRow
        is HabitPart.Task -> HoldToCheck(
            text = part.item.text.ifBlank { "Task" },
            done = part.done,
            kind = kinds.habit,
            enabled = armed,
            onToggle = { onToggleItem(part.item.id, it) },
        )
        // I43: nothing to press; the tag read anywhere ticks it, and this screen moves on.
        is HabitPart.Tag -> HabitRow(
            icon = Icons.Outlined.Nfc,
            kind = kinds.blue,
            label = part.name.replaceFirstChar { it.uppercase() },
            dim = part.done,
            note = if (part.done) null else "Hold your phone to it: this screen opens up once it's read",
            action = if (part.done) ({ RowAction(Icons.Filled.Check, "Scanned", kinds.blue.color, filled = true, onClick = {}) }) else null,
        )
        is HabitPart.Timer -> {
            val kind = if (part.appLabel != null) kinds.appTime else kinds.timer
            HabitRow(
                icon = Icons.Outlined.Timer,
                kind = kind,
                label = part.appLabel?.let { "Time in $it" } ?: "Timer",
                value = "${formatDuration(part.doneMs.coerceAtMost(part.requiredMs))} / ${formatDuration(part.requiredMs)}",
                fraction = part.fraction,
                note = when {
                    part.done -> null
                    part.appLabel != null -> "Counts while you use ${part.appLabel}"
                    part.running -> "Counting while you wait here"
                    else -> "Start it and wait here"
                },
                action = if (armed && !part.done && part.appLabel == null) ({
                    RowAction(
                        if (part.running) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        if (part.running) "Pause timer" else "Start timer",
                        kind.color,
                        filled = true,
                        onClick = { onSetTimer(block.id, !part.running) },
                    )
                }) else null,
            )
        }
    }
}

/**
 * Buying a few minutes past a daily limit or a schedule (contract I34): start, wait out the
 * delay (the ring at the top counts it, [waitLeft]), type the sentence. The engine checks all of
 * it; this only shows it.
 */
@Composable
private fun OverrideSection(
    ui: OverlayShieldPort.OverlayUi,
    waitLeft: Long?,
    onClaim: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val minutes = formatDuration(ui.overrideGrantMs)
    when (ui.overrideRejection) {
        null -> Unit
        OverrideRejection.NONE_LEFT -> {
            Text(
                "Today's extra minutes are used up",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            return
        }
        else -> return
    }
    // Not started: the offer is under the Leave button (OverrideOffer).
    val readyAt = ui.overrideReadyAtElapsed ?: return
    var typed by remember(readyAt) { mutableStateOf("") }
    val waiting = (waitLeft ?: 0) > 0
    HFCard(Modifier.fillMaxWidth()) {
        Text("“${ui.overridePhrase}”", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold))
        Gap(10)
        SearchField(
            value = typed,
            onChange = { typed = it },
            placeholder = "Type it here",
            icon = Icons.Outlined.Lock,
            // A password field keeps keyboards like Laban Key from turning "oo" into "ô" as you type.
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            actions = KeyboardActions(onDone = { if (!waiting) onClaim(typed) }),
        )
        Gap(12)
        PillButton(if (waiting) "Open in ${((waitLeft ?: 0) + 999) / 1000} s" else "Open for $minutes", onClick = { onClaim(typed) }, enabled = !waiting)
        TextButton(onClick = onCancel, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Cancel") }
    }
}

@Composable
private fun EarnedActions(
    blockId: String,
    unlockMs: Long,
    ui: OverlayShieldPort.OverlayUi,
    onRedeem: (String) -> Unit,
    onSaveCredit: (String) -> Unit,
) {
    if (ui.redeemRejection == RejectReason.CAP_REACHED) {
        Text(
            capReachedText(ui.unlockUsedTodayMs, ui.dailyCapMs, unlockMs, ui.othersOpen, ui.unlocksFromMorning),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        return
    }
    val remainMs = rememberSettleLeft(blockId)
    val ready = remainMs <= 0L
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        PillButton(
            if (ready) "Open for ${formatDuration(unlockMs)}" else "Steady… ${remainMs / 1000 + 1}",
            onClick = { onRedeem(blockId) },
            enabled = ready,
            icon = Icons.Filled.LockOpen,
            modifier = Modifier.weight(1f),
        )
        if (ui.bankSaveMs > 0 && ready) {
            WGap(10)
            PillButton(
                "Save · ${formatDuration(ui.bankSaveMs)}",
                onClick = { onSaveCredit(blockId) },
                modifier = Modifier.weight(1f),
            )
        }
    }
    // I9: what it spends of today's unlock time, before it's taken.
    ui.unlockCost?.let { cost ->
        Gap(6)
        Text(
            cost,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * What's still to do today, just above the way out: xrnlrn's tile with its cards left, xrnloop's
 * with its habits left. Each opens its app, and wears a tick once nothing is left there.
 */
@Composable
internal fun TodayTiles(cards: Int?, habits: Int?, onOpenReview: () -> Unit, onOpenHabits: () -> Unit) {
    if (cards == null && habits == null) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)) {
        // One alone keeps its half, in the middle.
        val half = if (cards == null || habits == null) Modifier.fillMaxWidth(0.5f) else Modifier.weight(1f)
        cards?.let { TodayTile(R.drawable.tile_xrnlrn, it, "xrnlrn, $it cards left", onOpenReview, half) }
        habits?.let { TodayTile(R.drawable.tile_xrnloop, it, "xrnloop, $it habits left", onOpenHabits, half) }
    }
}

@Composable
private fun TodayTile(tile: Int, left: Int, says: String, onClick: () -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(22.dp)
    Row(
        modifier
            .height(68.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .clearAndSetSemantics { contentDescription = says },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(tile), contentDescription = null, modifier = Modifier.size(38.dp))
        WGap(14)
        if (left > 0) {
            Text("$left", style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = TABULAR), maxLines = 1)
        } else {
            Icon(Icons.Filled.Check, contentDescription = null, tint = LocalKinds.current.habit.color, modifier = Modifier.size(28.dp))
        }
    }
}

/** How much of the pause before an unlock opens is left, counted from when [key] came on screen. */
@Composable
fun rememberSettleLeft(key: String): Long {
    var shownAt by remember(key) { mutableLongStateOf(System.currentTimeMillis()) }
    var now by remember(key) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(key) {
        shownAt = System.currentTimeMillis()
        while (now - shownAt < SETTLE_MS) {
            now = System.currentTimeMillis()
            delay(200)
        }
    }
    return (SETTLE_MS - (now - shownAt)).coerceAtLeast(0L)
}

/**
 * A task that only toggles after a sustained press (~[HOLD_MS] ms). Releasing early springs the
 * ring back to empty. Prevents the "tap tap tap, done" speed-run.
 */
@Composable
private fun HoldToCheck(
    text: String,
    done: Boolean,
    kind: KindColors,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    var holding by remember { mutableStateOf(false) }
    val progress by animateFloatAsState(
        targetValue = if (holding) 1f else 0f,
        animationSpec = if (holding) tween(HOLD_MS, easing = LinearEasing) else tween(160),
        label = "hold",
    )
    LaunchedEffect(progress, holding) {
        if (holding && progress >= 0.999f) {
            holding = false
            onToggle(!done)
        }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (!enabled) Modifier
                else Modifier.pointerInput(done) {
                    detectTapGestures(onPress = {
                        holding = true
                        tryAwaitRelease()
                        holding = false
                    })
                },
            )
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.TaskAlt, contentDescription = null, tint = kind.color, modifier = Modifier.size(20.dp))
        WGap(14)
        Column(Modifier.weight(1f)) {
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
            if (!done && enabled) {
                Text("Hold to tick", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        WGap(10)
        Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                progress = { if (done) 1f else progress },
                modifier = Modifier.size(34.dp),
                strokeWidth = 3.dp,
                color = kind.color,
                trackColor = kind.fill,
            )
            if (done) Icon(Icons.Filled.Check, contentDescription = "Done", tint = kind.color, modifier = Modifier.size(18.dp))
        }
    }
}

/** "2nd", "3rd", "11th". */
private fun ordinal(n: Int): String = "$n" + when {
    n % 100 in 11..13 -> "th"
    n % 10 == 1 -> "st"
    n % 10 == 2 -> "nd"
    n % 10 == 3 -> "rd"
    else -> "th"
}
