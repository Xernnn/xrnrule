package com.xern.xrnrule.app.block

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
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
 * counts when it's in front, says in its manifest that it makes calls ([role]), and runs a
 * foreground service begun for it ([serving]: what any app needs to keep the microphone).
 * While no such service is known, the first such app in front since the call began counts, unless
 * the app that was in front as it began runs one: then it's that app's call (a browser's, say,
 * which doesn't say it makes any). So a call in one app opens no other blocked one that could make
 * calls too, however soon it's opened. Forgotten when the call ends.
 */
internal class CallOwner(
    private val role: (String) -> CallRole?,
    /** The apps that began a foreground service in the last so many ms, and still run it. */
    private val serving: (Long) -> Set<String>,
) {
    private var since: Long? = null
    private var atStart: String? = null
    private val callers = HashSet<String>()

    /** The app ringing or in a call, if it's [front]. [mode]: `AudioManager.MODE_…`. */
    @Synchronized
    fun of(mode: Int, front: String?, nowMono: Long): String? {
        if (mode <= AudioManager.MODE_NORMAL) {
            since = null
            callers.clear()
            return null
        }
        val began = since ?: nowMono.also {
            since = it
            atStart = front
        }
        val pkg = front ?: return null
        val makes = role(pkg) ?: return null
        if (mode in PHONE_CALL_MODES) { // the phone's own call
            if (makes != CallRole.PHONE) return null
        } else if (pkg !in callers) {
            val inCalls = serving(nowMono - began + RINGING_MS).filter { role(it) != null || it == atStart }
            if (if (inCalls.isEmpty()) callers.isNotEmpty() else pkg !in inCalls) return null
        }
        callers += pkg
        return pkg
    }

    /** [pkg] is in the call under way, in front or not (a call shrunk to a small window). */
    @Synchronized
    fun holds(pkg: String): Boolean = pkg in callers

    companion object {
        /** How long before the sound of a call its app may have begun its service: while it rang. */
        const val RINGING_MS = 120_000L

        /** In a phone call, or one being screened or handed over by the phone. */
        private val PHONE_CALL_MODES = setOf(AudioManager.MODE_IN_CALL, 4, 5) // MODE_CALL_SCREENING, MODE_CALL_REDIRECT (API 30, 33)
    }
}

/** The apps that began a foreground service between [from] and [to] (wall ms) and still run it, as the usage events tell. */
internal fun servingApps(context: Context, from: Long, to: Long): Set<String> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptySet()
    val events = context.getSystemService(UsageStatsManager::class.java)?.queryEvents(from, to) ?: return emptySet()
    val event = UsageEvents.Event()
    val running = HashMap<String, MutableSet<String?>>()
    while (events.hasNextEvent()) {
        events.getNextEvent(event)
        when (event.eventType) {
            UsageEvents.Event.FOREGROUND_SERVICE_START -> running.getOrPut(event.packageName) { HashSet() } += event.className
            UsageEvents.Event.FOREGROUND_SERVICE_STOP -> running[event.packageName]?.remove(event.className)
        }
    }
    return running.filterValues { it.isNotEmpty() }.keys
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
