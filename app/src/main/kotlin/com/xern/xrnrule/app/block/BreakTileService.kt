package com.xern.xrnrule.app.block

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.xern.xrnrule.app.XrnruleApp
import com.xern.xrnrule.app.ui.AppLinks
import com.xern.xrnrule.app.ui.formatDuration
import com.xern.xrnrule.app.ui.formatRemaining
import com.xern.xrnrule.domain.BlockEngine
import com.xern.xrnrule.domain.Clock
import com.xern.xrnrule.domain.Defaults
import com.xern.xrnrule.domain.World

/**
 * Quick Settings: the day's break (I25). A tap opens the app at the break's own wait, the same as
 * the Blocks tab's button: the tile is a shorter way there, never one around it.
 */
class BreakTileService : TileService() {

    private val container get() = (application as XrnruleApp).container

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val look = look(container.store.world.value, container.engine, container.clock)
        tile.label = "Take a break"
        tile.state = if (look.on) Tile.STATE_ACTIVE else if (look.offered) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = look.text
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val look = look(container.store.world.value, container.engine, container.clock)
        if (!look.offered && !look.on) return
        val intent = AppLinks.breakIntent(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            // The Intent overload only fails on Android 14+, which takes the branch above.
            @Suppress("DEPRECATION")
            @SuppressLint("StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    /** What the tile says: [on] a break now, or one is [offered]. */
    internal data class Look(val on: Boolean, val offered: Boolean, val text: String)

    internal companion object {
        fun look(world: World, engine: BlockEngine, clock: Clock): Look {
            val left = engine.pauseRemainingMs(world, clock)
            return when {
                left > 0 -> Look(on = true, offered = false, "${formatRemaining(left)} left")
                // Soft blocks that aren't locked are all a break lifts (I25, I50).
                world.blocks.none { engine.pausable(it, clock) } -> Look(on = false, offered = false, "Nothing to pause")
                !engine.canPause(world, clock) -> Look(on = false, offered = false, "Used today")
                else -> Look(on = false, offered = true, formatDuration(Defaults.PAUSE_MS))
            }
        }
    }
}
