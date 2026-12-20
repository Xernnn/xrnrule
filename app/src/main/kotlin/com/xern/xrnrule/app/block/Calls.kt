package com.xern.xrnrule.app.block

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.telecom.TelecomManager
import java.util.concurrent.ConcurrentHashMap

/** How an app makes calls: the phone's own calls ([PHONE], the dialer and its call screen), or its own ([APP]). */
enum class CallRole { PHONE, APP }

/**
 * I68: which app a call belongs to, out of the phone's audio mode and the app in front, so it gets
 * through its block. Android doesn't say whose call it is, only that there is one, so an app
 * counts when it's in front, says in its manifest that it makes calls ([role]), and was there
 * within [SETTLE_MS] of the call starting (or is the first such app since): a call held in the
 * background opens no other blocked app that could make calls too. Forgotten when the call ends.
 */
internal class CallOwner(private val role: (String) -> CallRole?) {
    private var since: Long? = null
    private val callers = HashSet<String>()

    /** The app ringing or in a call, if it's [front]. [mode]: `AudioManager.MODE_…`. */
    @Synchronized
    fun of(mode: Int, front: String?, nowMono: Long): String? {
        if (mode <= AudioManager.MODE_NORMAL) {
            since = null
            callers.clear()
            return null
        }
        val began = since ?: nowMono.also { since = it }
        val pkg = front ?: return null
        val makes = role(pkg) ?: return null
        if (mode in PHONE_CALL_MODES && makes != CallRole.PHONE) return null // the phone's own call
        if (pkg !in callers && callers.isNotEmpty() && nowMono - began > SETTLE_MS) return null
        callers += pkg
        return pkg
    }

    /** [pkg] is in the call under way, in front or not (a call shrunk to a small window). */
    @Synchronized
    fun holds(pkg: String): Boolean = pkg in callers

    companion object {
        const val SETTLE_MS = 60_000L

        /** In a phone call, or one being screened or handed over by the phone. */
        private val PHONE_CALL_MODES = setOf(AudioManager.MODE_IN_CALL, 4, 5) // MODE_CALL_SCREENING, MODE_CALL_REDIRECT (API 30, 33)
    }
}

/** What an app's manifest says about calls. Cached; [forget] when it's updated. */
internal object CallApps {
    private val roles = ConcurrentHashMap<String, CallRole>()
    private val none = ConcurrentHashMap.newKeySet<String>()

    fun role(context: Context, pkg: String): CallRole? {
        roles[pkg]?.let { return it }
        if (pkg in none) return null
        val role = runCatching { read(context, pkg) }.getOrNull()
        if (role == null) none += pkg else roles[pkg] = role
        return role
    }

    fun forget(pkg: String) {
        roles -= pkg
        none -= pkg
    }

    private fun read(context: Context, pkg: String): CallRole? {
        if (pkg == context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage) return CallRole.PHONE
        val what = PackageManager.GET_SERVICES or PackageManager.GET_PERMISSIONS
        val info = context.packageManager.getPackageInfo(pkg, what)
        val services = info.services.orEmpty()
        return roleOf(
            asks = info.requestedPermissions.orEmpty().toSet(),
            guardedBy = services.mapNotNullTo(HashSet()) { it.permission },
            phoneCallService = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                services.any { it.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL != 0 },
        )
    }

    /** [asks]: the permissions the app asks for; [guardedBy]: those its own services are behind. */
    fun roleOf(asks: Set<String>, guardedBy: Set<String>, phoneCallService: Boolean): CallRole? = when {
        "android.permission.BIND_INCALL_SERVICE" in guardedBy -> CallRole.PHONE
        "android.permission.BIND_TELECOM_CONNECTION_SERVICE" in guardedBy ||
            "android.permission.MANAGE_OWN_CALLS" in asks ||
            "android.permission.FOREGROUND_SERVICE_PHONE_CALL" in asks || phoneCallService -> CallRole.APP
        else -> null
    }
}
