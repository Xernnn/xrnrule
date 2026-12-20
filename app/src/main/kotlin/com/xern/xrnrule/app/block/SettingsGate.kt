package com.xern.xrnrule.app.block

import com.xern.xrnrule.app.ui.LOOSEN_WAIT_MS
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.appliesHere

/**
 * The way past every block through the phone's own Settings: Force stop on xrnrule's app page,
 * Usage access switched off. Either stops the shield, a locked block's too (I39: a lock refuses
 * every loosening, and has no way round, I50). So while a block held here is locked, Settings and
 * the OEM apps that can do the same open only after the 60 s wait a loosening asks for
 * ([SettingsWait]), never not at all: a lock lasts weeks, and Settings is the phone's.
 */
object SettingsGate {
    /**
     * System Settings, plus the OEM "security" apps that can also force-stop xrnrule or switch off
     * its permissions (MIUI's Security app is the one on the test phone).
     */
    val GUARDED_PACKAGES = setOf(
        "com.android.settings",
        "com.miui.securitycenter",
        "com.coloros.safecenter",
        "com.oplus.safecenter",
        "com.huawei.systemmanager",
        "com.iqoo.secure",
        "com.vivo.permissionmanager",
        "com.oneplus.security",
        "com.samsung.android.lool",
        "com.samsung.android.sm.devicesecurity",
    )

    /**
     * The blocks that make [pkg] wait before it opens: it's Settings or such an app, and they are
     * held here and locked at [nowWall]. One that's off or only watching too: it can come back by
     * itself (I58) while its lock still runs.
     */
    fun lockedBy(pkg: String?, world: World, nowWall: Long): List<Block> =
        if (pkg !in GUARDED_PACKAGES) emptyList()
        else world.blocks.filter { world.appliesHere(it) && BlockEdits.locked(it, nowWall) }
}

/**
 * The wait in front of Settings while a block is locked ([SettingsGate]): [waitMs] from when it
 * comes up, then Go ahead opens Settings for [graceMs]. Leaving Settings starts the wait over,
 * as leaving a loosening's wait cancels it.
 */
class SettingsWait(private val waitMs: Long = LOOSEN_WAIT_MS, private val graceMs: Long = 5 * 60_000L) {
    private var startedAt: Long? = null
    private var openUntil = 0L

    /** Whether the wait stands in front at [nowMono]; [guarded]: Settings is in front and a block is locked. */
    @Synchronized
    fun shows(guarded: Boolean, nowMono: Long): Boolean {
        if (!guarded || nowMono < openUntil) {
            startedAt = null
            return false
        }
        if (startedAt == null) startedAt = nowMono
        return true
    }

    @Synchronized
    fun leftMs(nowMono: Long): Long = startedAt?.let { (waitMs - (nowMono - it)).coerceAtLeast(0) } ?: waitMs

    /** Go ahead, taken only once the wait is over: Settings is open for [graceMs]. */
    @Synchronized
    fun goAhead(nowMono: Long): Boolean {
        if (startedAt == null || leftMs(nowMono) > 0) return false
        open(nowMono)
        return true
    }

    /** Settings open for [graceMs] from [nowMono] without the wait: the hardcore password was given. */
    @Synchronized
    fun open(nowMono: Long) {
        openUntil = nowMono + graceMs
        startedAt = null
    }
}
