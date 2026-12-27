package com.xern.xrnrule.app.block

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.xern.xrnrule.app.R
import com.xern.xrnrule.app.XrnruleApp
import com.xern.xrnrule.app.data.AppLabels
import com.xern.xrnrule.app.ui.MainActivity
import com.xern.xrnrule.app.ui.formatClockTime
import com.xern.xrnrule.app.ui.formatRemaining
import com.xern.xrnrule.app.ui.freeAtWall
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.World
import java.util.concurrent.atomic.AtomicLong

/**
 * Home-screen widget: the block with the least limit time left today, and what opens next.
 * Plain RemoteViews (no Glance). Redraws when asked, and at most once a minute from the service.
 */
class HomeWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        HomeWidgets.update(context, ids)
    }
}

object HomeWidgets {
    private val lastAt = AtomicLong(0)

    /** From the blocker service: at most once a minute. */
    fun maybeUpdate(context: Context, nowMonotonic: Long = android.os.SystemClock.elapsedRealtime()) {
        val last = lastAt.get()
        if (nowMonotonic - last < 60_000L && last != 0L) return
        if (!lastAt.compareAndSet(last, nowMonotonic)) return
        update(context)
    }

    fun update(context: Context, ids: IntArray? = null) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val widgetIds = ids ?: manager.getAppWidgetIds(ComponentName(context, HomeWidget::class.java))
        if (widgetIds.isEmpty()) return
        val app = context.applicationContext as? XrnruleApp ?: return
        val store = app.container.store
        val world = store.world.value
        val content = HomeWidgetModel.of(world, store.engine, store.clock) { AppLabels.of(app, it) }
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        widgetIds.forEach { id ->
            val views = RemoteViews(context.packageName, R.layout.widget_home).apply {
                setTextViewText(R.id.widget_left, content.leftLine)
                setTextViewText(R.id.widget_next, content.nextLine)
                setOnClickPendingIntent(R.id.widget_root, open)
            }
            manager.updateAppWidget(id, views)
        }
    }
}

/** Pure figures for the home widget. */
data class HomeWidgetContent(val leftLine: String, val nextLine: String)

object HomeWidgetModel {
    fun of(world: World, engine: BlockEngine, clock: Clock, labels: (String) -> String): HomeWidgetContent {
        val left = leastLeft(world, engine, clock)
        val next = nextOpen(world, engine, clock, labels)
        return HomeWidgetContent(
            leftLine = left?.let { "${formatRemaining(it.second)} · ${it.first.name}" } ?: "—",
            nextLine = next ?: "—",
        )
    }

    /** The limit block in force today with the least minutes left today. */
    fun leastLeft(world: World, engine: BlockEngine, clock: Clock): Pair<Block, Long>? =
        world.blocks
            .filter { it.inForce && it.hasLimit && engine.scheduleActive(it, clock) && it.devices.include(world.deviceKind) }
            .mapNotNull { b ->
                val allowance = engine.limitTodayMs(world, b, clock)
                if (allowance <= 0) null else b to (allowance - engine.allowanceUsedMs(world, b, clock)).coerceAtLeast(0)
            }
            .minByOrNull { it.second }

    /** "YouTube · 18:00": soonest time a blocking block opens, named by its first target. */
    fun nextOpen(world: World, engine: BlockEngine, clock: Clock, labels: (String) -> String): String? {
        data class Row(val name: String, val at: Long)
        val rows = world.blocks.mapNotNull { b ->
            if (!b.inForce || !b.devices.include(world.deviceKind)) return@mapNotNull null
            if (!engine.isBlocking(world, b, clock)) return@mapNotNull null
            val at = freeAtWall(b, world, engine, clock) ?: return@mapNotNull null
            Row(blockName(b, labels), at)
        }
        val soon = rows.minByOrNull { it.at } ?: return null
        return "${soon.name} · ${formatClockTime(soon.at, clock.zone())}"
    }

    private fun blockName(block: Block, labels: (String) -> String): String {
        if (block.everything) return block.name.ifBlank { "Everything" }
        val first = block.targetPackages.firstOrNull()?.let(labels)
            ?: block.targetSites.firstOrNull()
            ?: block.name
        return first.ifBlank { block.name }
    }
}
