package com.xern.xrnrule.app.block

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.xern.xrnrule.app.data.OemAutostart
import com.xern.xrnrule.app.hardcore.HardcoreGuard
import com.xern.xrnrule.app.hardcore.PasswordTries
import com.xern.xrnrule.app.ui.PasswordGateContent
import com.xern.xrnrule.app.ui.SettingsWaitContent
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.World

/**
 * Anti-bypass: while a HARDCORE block is ARMED/EARNED, intercept the
 * system Settings app itself (and OEM security apps such as MIUI's, which can force-stop apps
 * and revoke permissions) with a password prompt, so the user can't navigate to
 * Settings > Apps > xrnrule > Device admin apps and deactivate protection mid-urge.
 * While a block is locked (I39), the same apps open only after a 60 s wait ([SettingsGate]): a
 * force-stop or Usage access off would stop the locked block too.
 *
 * Coarser than per-screen targeting — this only sees "Settings is in the
 * foreground", not which screen inside it, because the baseline detector is UsageStats-only
 * (usage access, no Accessibility: see ForegroundAppDetector). Same honesty tradeoff as the rest of the app:
 * gate the whole app rather than claim precision we don't have. [NoopHardcoreGuard] makes
 * [HardcoreGuard.shouldIntercept] always false, so this is a no-op in the `play` flavor and
 * when no password/device-admin is configured.
 */
class SettingsGuardOverlay(
    private val context: Context,
    private val guard: HardcoreGuard,
    private val unlockGraceMs: Long = 5 * 60_000L,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val showError = mutableStateOf<String?>(null)

    /** The locked blocks the wait is for (I39), or null while the password is asked for instead. */
    private val waitFor = mutableStateOf<List<Block>?>(null)
    private val wait = SettingsWait()

    private class Gate(val view: ComposeView, val owner: OverlayWindowOwner)

    private val gate = OverlayWindow(
        make = ::makeGate,
        add = { g ->
            wm.addView(g.view, params())
            g.owner.onStart()
        },
        remove = { g -> wm.removeView(g.view) },
        release = { g -> g.owner.onDestroy() },
    )

    @Volatile
    private var unlockedUntilMono = 0L

    /** What [render] last heard. With nothing counting down no redraw comes, so the grace asks again when it ends. */
    private var last: Triple<String?, World, Long>? = null
    private val main = Handler(Looper.getMainLooper())
    private val graceOver = Runnable { last?.let { (pkg, world, wall) -> render(pkg, world, wall + unlockGraceMs) } }

    private fun graceBegan() {
        main.removeCallbacks(graceOver)
        main.postDelayed(graceOver, unlockGraceMs + 100)
    }

    /**
     * Without "Display over other apps" (an update can take it away) the prompt can't be drawn,
     * and Settings stays reachable: it's the only way to give the permission back, and the shield
     * can't block anything until then either, which the service's alert says. Sending Settings
     * home instead would leave it out of reach for as long as a hardcore block is armed.
     */
    fun render(foregroundPkg: String?, world: World, nowWall: Long) {
        last = Triple(foregroundPkg, world, nowWall)
        val now = SystemClock.elapsedRealtime()
        val password = guard.shouldIntercept(foregroundPkg, world) && now >= unlockedUntilMono
        val locked = SettingsGate.lockedBy(foregroundPkg, world, nowWall)
        val waiting = wait.shows(!password && locked.isNotEmpty(), now)
        if (!(password || waiting) || !Settings.canDrawOverlays(context)) {
            hide()
            return
        }
        waitFor.value = locked.takeIf { waiting }
        gate.show()
    }

    private fun params() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        overlayType(),
        0, // no keep-screen-on but while the wait counts (SettingsWaitContent): it mustn't hold the phone awake if left up
        PixelFormat.OPAQUE,
    ).apply {
        gravity = Gravity.CENTER
        screenOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    private fun makeGate(): Gate {
        val owner = OverlayWindowOwner().also { it.onCreate() }
        val composeView = ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                val blocks = waitFor.value
                if (blocks != null) {
                    SettingsWaitContent(
                        blocks = blocks,
                        leftMs = { wait.leftMs(SystemClock.elapsedRealtime()) },
                        onGoAhead = { if (wait.goAhead(SystemClock.elapsedRealtime())) { graceBegan(); hide() } },
                        onCancel = { goHome() },
                    )
                } else {
                    PasswordGateContent(
                        error = showError.value,
                        onSubmit = { input ->
                            val tooSoon = guard.waitMs()
                            if (tooSoon > 0) {
                                showError.value = PasswordTries.waitText(tooSoon)
                            } else if (guard.verifyPassword(input)) {
                                unlockedUntilMono = SystemClock.elapsedRealtime() + unlockGraceMs
                                wait.open(SystemClock.elapsedRealtime()) // the password is more than the wait
                                graceBegan()
                                hide()
                            } else {
                                showError.value = "Wrong password." + guard.waitMs().takeIf { it > 0 }?.let { " " + PasswordTries.waitText(it) }.orEmpty()
                            }
                        },
                        onCancel = { goHome() },
                    )
                }
            }
        }
        return Gate(composeView, owner)
    }

    private fun hide() {
        showError.value = null // the next time asks afresh
        gate.hide()
    }

    private fun goHome() {
        val homeIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(homeIntent)
        // Refused by HyperOS's switch, Settings is still behind: the prompt goes once it isn't in front.
        if (OemAutostart.backgroundPopups(context) != false) hide()
    }

    private fun overlayType(): Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
}
