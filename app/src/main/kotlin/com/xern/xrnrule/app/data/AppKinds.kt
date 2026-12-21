package com.xern.xrnrule.app.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.provider.Settings
import android.telecom.TelecomManager
import android.view.inputmethod.InputMethodManager
import com.xern.xrnrule.app.block.SettingsGate
import com.xern.xrnrule.domain.AppKind
import com.xern.xrnrule.domain.Defaults

/** I67: this phone's apps by the kind they name themselves as ([ApplicationInfo.category]). */
object AppKinds {
    fun of(category: Int): AppKind? = when (category) {
        ApplicationInfo.CATEGORY_GAME -> AppKind.GAME
        ApplicationInfo.CATEGORY_SOCIAL -> AppKind.SOCIAL
        ApplicationInfo.CATEGORY_VIDEO -> AppKind.VIDEO
        ApplicationInfo.CATEGORY_AUDIO -> AppKind.AUDIO
        ApplicationInfo.CATEGORY_NEWS -> AppKind.NEWS
        else -> null
    }

    /**
     * Kind id -> packages, every kind in it, without [never] ([SystemApps.never]); and under
     * [Defaults.ALL_APPS] every one of [apps] but those, what a block on everything covers (I70).
     */
    fun byKind(apps: List<InstalledApp>, never: Set<String>): Map<String, Set<String>> =
        AppKind.entries.associate { kind ->
            kind.id to apps.filter { of(it.category) == kind && it.packageName !in never }.mapTo(sortedSetOf()) { it.packageName }
        } + (Defaults.ALL_APPS to apps.filter { it.packageName !in never }.mapTo(sortedSetOf()) { it.packageName })

    /** As it is on this phone now. Blocking: call off the main thread. */
    fun onThisPhone(context: Context): Map<String, Set<String>> = byKind(InstalledApps.launchable(context), SystemApps.never(context))
}

/** The apps nothing here picks by itself, as a kind of app or as a rule to suggest: the phone needs them. */
object SystemApps {
    /** The home screen, the phone app, the keyboards, Settings (the phone's and the maker's) and this app. */
    fun never(context: Context): Set<String> = buildSet {
        add(context.packageName)
        add("com.android.systemui")
        addAll(SettingsGate.GUARDED_PACKAGES)
        addAll(ScreenTime.homePackages(context))
        runCatching { context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage }.getOrNull()?.let(::add)
        addAll(runCatching { context.getSystemService(InputMethodManager::class.java)?.enabledInputMethodList }.getOrNull().orEmpty().map { it.packageName })
        runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) }.getOrNull()
            ?.substringBefore('/')?.takeIf { it.isNotEmpty() }?.let(::add)
    }
}
