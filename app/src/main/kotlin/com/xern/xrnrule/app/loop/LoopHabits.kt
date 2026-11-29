package com.xern.xrnrule.app.loop

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import com.xern.xrnrule.app.data.HabitSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Copy of `org.isoron.uhabits.xrnrule.XrnruleContract` in xrnloop, our Loop fork (`../xrnloop`).
 * The two apps only share these strings; change both together.
 */
object LoopContract {
    const val LOOP_PACKAGE = "com.xern.xrnloop"
    const val AUTHORITY = "$LOOP_PACKAGE.provider"

    /**
     * Transitional: xrnloop's id before it was renamed (2026-11-30). The renamed app installs as a
     * new one beside it, and the old one goes once its first sync has brought the habits back; till
     * then a tick can be made in either. Remove this and [APPS]' second entry once no phone has it.
     */
    const val OLD_LOOP_PACKAGE = "com.xern.xrnloops"

    /** Signature permission both apps declare: only apps signed with the same key can talk. */
    const val PERMISSION = "com.xern.xrnrule.permission.HABITS"
    const val ACTION_HABITS_CHANGED = "com.xern.xrnrule.action.HABITS_CHANGED"

    /** `call(AUTHORITY, METHOD_SYNC)`: xrnloop syncs with the home server (a few seconds at most). */
    const val METHOD_SYNC = "sync"

    /** In [METHOD_SYNC]'s result: sync is set up in xrnloop, and this attempt worked. */
    const val KEY_CONFIGURED = "configured"
    const val KEY_SYNCED = "synced"

    /**
     * The habit app under each id it may have, the current one first. Its fork names its provider
     * and its links action after the id, so the old app has the old ones.
     */
    val APPS = listOf(
        LoopApp(LOOP_PACKAGE, AUTHORITY, LinksContract.ACTION_LINKS_CHANGED),
        LoopApp(OLD_LOOP_PACKAGE, "$OLD_LOOP_PACKAGE.provider", "$OLD_LOOP_PACKAGE.action.LINKS_CHANGED"),
    )
}

/** One id the habit app may have, with the provider asked to sync it and the action it hears links change by. */
data class LoopApp(val packageName: String, val authority: String, val linksChanged: String)

enum class LoopStatus { NOT_INSTALLED, NO_ACCESS, READY }

/**
 * xrnloop, the habit tracker (our Loop fork, `../xrnloop`), next to xrnrule the blocker. Both
 * read and write the same habit server (contract §2.5), so xrnrule never reads xrnloop itself:
 * when xrnloop says a habit changed ([LoopChangedReceiver]), it is asked to send that to the
 * server, and then [HabitSync] reads it back from there. Every [CHECK_MS] it is also asked to
 * sync ([check]), so an xrnloop that has gone quiet is noticed (an alert) even when nothing is
 * ticked: MIUI turns a reinstalled app's autostart off, and then xrnloop neither syncs in the
 * background nor answers.
 *
 * Nothing here unlocks anything: a block only counts ticks it reads from the habit server, so the
 * habit app missing, renamed or under its old id ([LoopContract.APPS]) changes what Settings and
 * the alerts say, never a limit.
 */
class LoopHabits(
    private val context: Context,
    private val habits: HabitSync,
    private val scope: CoroutineScope,
) {
    /** When xrnloop's own sync with the home server started failing, for an alert; null while it works. */
    private val _serverFailingSince = MutableStateFlow<Long?>(null)
    val serverFailingSince: StateFlow<Long?> = _serverFailingSince.asStateFlow()

    /** xrnloop is installed but didn't answer the last time it was asked to sync (MIUI's autostart, most likely). */
    private val _unreachable = MutableStateFlow(false)
    val unreachable: StateFlow<Boolean> = _unreachable.asStateFlow()

    @Volatile
    private var lastCheck = 0L

    fun status(): LoopStatus = when {
        installed().isEmpty() -> LoopStatus.NOT_INSTALLED
        !hasAccess() -> LoopStatus.NO_ACCESS
        else -> LoopStatus.READY
    }

    /** The habit app's own screen: the renamed app's, or the old one's while only that is here. */
    fun launchIntent(): Intent? =
        LoopContract.APPS.firstNotNullOfOrNull { context.packageManager.getLaunchIntentForPackage(it.packageName) }
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** A tick made in xrnloop: it goes to the habit server, and from there here. */
    fun changed(onDone: () -> Unit = {}) {
        val round = scope.launch(Dispatchers.IO) {
            pushFromLoop()
            habits.request(0)?.join()
        }
        scope.finishWithin(BROADCAST_MS, round, onDone)
    }

    /**
     * Asks xrnloop to sync with the home server now (it waits up to ~5 s), instead of whenever
     * it would have. Older builds, or one with sync off, answer null or `synced = false`. While the
     * old id is installed too, both are asked: a tick made in either has to reach the server.
     */
    private fun pushFromLoop() {
        val apps = if (hasAccess()) installed() else emptyList()
        val health = LoopHealth.of(apps.map(::askToSync))
        _unreachable.value = health.unreachable
        _serverFailingSince.value = if (health.fine) null else _serverFailingSince.value ?: System.currentTimeMillis()
    }

    private fun askToSync(app: LoopApp): SyncAnswer? {
        val uri = Uri.Builder().scheme("content").authority(app.authority).build()
        val result = runCatching { context.contentResolver.call(uri, LoopContract.METHOD_SYNC, null, null) }.getOrNull()
        return result?.let { SyncAnswer(configured = it.getBoolean(LoopContract.KEY_CONFIGURED), synced = it.getBoolean(LoopContract.KEY_SYNCED)) }
    }

    /** From the service's health check: asks xrnloop to sync at most every [CHECK_MS]. */
    fun check() {
        val now = SystemClock.elapsedRealtime()
        if (lastCheck != 0L && now - lastCheck < CHECK_MS) return
        lastCheck = now
        scope.launch(Dispatchers.IO) { pushFromLoop() }
    }

    private fun hasAccess(): Boolean =
        context.checkSelfPermission(LoopContract.PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** The habit app's ids this phone has: the renamed app, the old one, both for a while, or none. */
    private fun installed(): List<LoopApp> = LoopContract.APPS.filter { app ->
        runCatching { context.packageManager.getPackageInfo(app.packageName, 0) }.isSuccess
    }

    private companion object {
        const val CHECK_MS = 30 * 60 * 1000L

        /** Under the 10 s Android gives a broadcast receiver that went async. */
        const val BROADCAST_MS = 8_000L
    }
}

/** What a habit app answered when asked to sync ([LoopContract.METHOD_SYNC]). */
internal data class SyncAnswer(val configured: Boolean, val synced: Boolean)

/**
 * What the installed habit apps' answers to a sync add up to (null: that one didn't answer). With
 * one installed it is that one's answer, as before the rename; with both ids installed, either one
 * going quiet or failing is said, as it would be on its own. None installed is fine and reachable:
 * there is nothing to ask.
 */
internal data class LoopHealth(val unreachable: Boolean, val fine: Boolean) {
    companion object {
        fun of(answers: List<SyncAnswer?>) = LoopHealth(
            // No answer at all counts as failing: our builds always answer, unless they can't be started.
            unreachable = answers.any { it == null },
            fine = answers.all { it != null && (!it.configured || it.synced) },
        )
    }
}

/**
 * Calls [onDone] once [work] is over, or after [withinMs] if it isn't by then; [work] goes on
 * either way. A receiver that went async ([android.content.BroadcastReceiver.goAsync]) must be
 * finished in time, or Android takes the app for hung, and a habit server that takes the
 * connection but never answers holds a round a quarter of a minute per call.
 */
internal fun CoroutineScope.finishWithin(withinMs: Long, work: Job, onDone: () -> Unit) {
    launch {
        try {
            withTimeoutOrNull(withinMs) { work.join() }
        } finally {
            onDone()
        }
    }
}
