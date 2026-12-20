package com.xern.xrnrule.app.tools

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.xern.xrnrule.app.XrnruleApp
import com.xern.xrnrule.app.data.AppContainer
import com.xern.xrnrule.app.data.WorldStore
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEvent
import com.xern.xrnrule.domain.Habit
import com.xern.xrnrule.domain.HabitKind
import com.xern.xrnrule.domain.TargetType
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.appliesHere
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What xrntool, the clock app, may ask for: holding blocks until a time (at bedtime, through a
 * focus round) and counting a focus round towards a habit.
 *
 * It can only ever make xrnrule stricter about a block. There is no call to let go of one, shorten
 * a hold, or say which are running, and none to turn a block on or off; everything goes through
 * [BlockEvent]s, so the engine's own rules (I69, I35, I37) have the last word.
 */
class Tools(
    private val store: WorldStore,
    private val prefs: SharedPreferences,
    /** The caller's clock: the phone's, while the store's has hand-set changes taken back out. */
    private val wall: () -> Long = System::currentTimeMillis,
) {
    /** The blocks that can be held on this phone. */
    fun blocks(world: World = store.world.value): List<Block> = world.blocks.filter { it.inForce && world.appliesHere(it) }

    /** The habits a focus round can count towards: minutes for a timer, a tick for a check. */
    fun habits(world: World = store.world.value): List<Habit> = world.habits
        .filter { !it.archived && it.kind != HabitKind.COUNT && (it.kind == HabitKind.CHECK || it.targetType == TargetType.AT_LEAST) }
        .sortedBy { it.position }

    /** Holds the blocks [ids] until [until] on the caller's clock; returns those that are held that long now. */
    suspend fun blockUntil(ids: List<String>, until: Long): List<String> {
        val length = until - wall()
        if (length <= 0) return emptyList()
        return ids.distinct().take(MOST).filter { id ->
            if (blocks().none { it.id == id }) return@filter false
            val end = store.clock.nowWallMs() + length
            val after = store.dispatchAndGet(BlockEvent.StartLockdown(id, end))
            store.engine.lockdownRemainingMs(after, id, store.clock) >= end - store.clock.nowWallMs() - SLACK_MS
        }
    }

    /**
     * Counts one focus round of [ms] towards the habit [id], today: false when it can't be. [round]
     * names the round, so one that is told again (the answer was lost on the way) counts once.
     */
    suspend fun logHabit(id: String, ms: Long, round: String): Boolean = logging.withLock {
        if (round.isEmpty() || ms !in 0..DAY_MS) return false
        val seen = prefs.getString(ROUNDS, "").orEmpty().split('\n').filter { it.isNotEmpty() }
        if (round in seen) return true
        val world = store.world.value
        val habit = habits(world).firstOrNull { it.id == id } ?: return false
        // The habit's own focus timer is counting this same time already (I37).
        if (world.focus?.habitId == id) return false
        val amount = if (habit.kind == HabitKind.TIMER) ms / MS_PER_THOUSANDTH else 1
        if (amount <= 0) return false
        val _ = store.dispatchAndGet(BlockEvent.LogHabit(id, amount))
        prefs.edit().putString(ROUNDS, (seen + round).takeLast(ROUNDS_KEPT).joinToString("\n")).commit()
        true
    }

    companion object {
        private val logging = Mutex()
        private const val ROUNDS = "rounds"
        private const val ROUNDS_KEPT = 60
        private const val MOST = 50
        private const val SLACK_MS = 1_000L
        private const val DAY_MS = 24 * 60 * 60_000L

        /** A timer habit counts thousandths of a minute. */
        private const val MS_PER_THOUSANDTH = 60L
    }
}

/**
 * [Tools] for xrntool, which is signed with the same key: `call` on
 * `content://com.xern.xrnrule.tools`, with the same names on its side
 * (`com.xern.xrntool.data.Rule`); change both together.
 *
 * - `blocks` → `ids`, `names`
 * - `habits` → `ids`, `names`, `kinds` ("timer" or "check")
 * - `blockUntil` (`ids`, `until`: wall-clock ms) → `taken`: the ids held at least that long
 * - `logHabit` (`id`, `ms`, `round`) → `taken`: whether it counts
 *
 * Null when xrnrule isn't up yet, which says nothing about the question.
 */
class ToolsProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val context = context ?: return null
        if (context.checkCallingOrSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) throw SecurityException("needs $PERMISSION")
        val tools = Tools(container(context)?.store ?: return null, context.getSharedPreferences("tools", Context.MODE_PRIVATE))
        return when (method) {
            "blocks" -> {
                val all = tools.blocks()
                Bundle().apply {
                    putStringArray("ids", all.map { it.id }.toTypedArray())
                    putStringArray("names", all.map { it.name }.toTypedArray())
                }
            }
            "habits" -> {
                val all = tools.habits()
                Bundle().apply {
                    putStringArray("ids", all.map { it.id }.toTypedArray())
                    putStringArray("names", all.map { it.name }.toTypedArray())
                    putStringArray("kinds", all.map { if (it.kind == HabitKind.TIMER) "timer" else "check" }.toTypedArray())
                }
            }
            "blockUntil" -> {
                val ids = extras?.getStringArray("ids").orEmpty().filterNotNull()
                val taken = runBlocking { tools.blockUntil(ids, extras?.getLong("until") ?: 0) }
                Bundle().apply { putStringArray("taken", taken.toTypedArray()) }
            }
            "logHabit" -> {
                val taken = runBlocking { tools.logHabit(extras?.getString("id").orEmpty(), extras?.getLong("ms") ?: 0, extras?.getString("round").orEmpty()) }
                Bundle().apply { putBoolean("taken", taken) }
            }
            else -> null
        }
    }

    /** Providers start before Application.onCreate, and a call can be what started the app: it waits a little for it. */
    private fun container(context: Context): AppContainer? {
        val app = context.applicationContext as? XrnruleApp ?: return null
        repeat(50) {
            runCatching { app.container }.getOrNull()?.let { return it }
            Thread.sleep(100)
        }
        return null
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val PERMISSION = "com.xern.xrnrule.permission.TOOLS"
    }
}
