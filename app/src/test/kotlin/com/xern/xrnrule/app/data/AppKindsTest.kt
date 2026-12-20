package com.xern.xrnrule.app.data

import android.content.pm.ApplicationInfo
import com.xern.xrnrule.domain.AppKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** I67: the kinds a block can name, from what the apps say they are. */
class AppKindsTest {
    @Test
    fun everyKindComesFromItsCategory() {
        assertEquals(AppKind.GAME, AppKinds.of(ApplicationInfo.CATEGORY_GAME))
        assertEquals(AppKind.SOCIAL, AppKinds.of(ApplicationInfo.CATEGORY_SOCIAL))
        assertEquals(AppKind.VIDEO, AppKinds.of(ApplicationInfo.CATEGORY_VIDEO))
        assertEquals(AppKind.AUDIO, AppKinds.of(ApplicationInfo.CATEGORY_AUDIO))
        assertEquals(AppKind.NEWS, AppKinds.of(ApplicationInfo.CATEGORY_NEWS))
        assertNull("maps, tools and the like are never blocked whole", AppKinds.of(ApplicationInfo.CATEGORY_PRODUCTIVITY))
        assertNull("nor what says nothing", AppKinds.of(ApplicationInfo.CATEGORY_UNDEFINED))
    }

    @Test
    fun whatThePhoneNeedsIsNeverAmongThem() {
        val apps = listOf(
            InstalledApp("com.example.chess", "Chess", ApplicationInfo.CATEGORY_GAME),
            InstalledApp("com.example.dialer", "Phone", ApplicationInfo.CATEGORY_SOCIAL),
            InstalledApp("com.example.chat", "Chat", ApplicationInfo.CATEGORY_SOCIAL),
            InstalledApp("com.example.notes", "Notes", ApplicationInfo.CATEGORY_PRODUCTIVITY),
        )
        assertEquals(
            mapOf("game" to setOf("com.example.chess"), "social" to setOf("com.example.chat"), "video" to emptySet(), "audio" to emptySet(), "news" to emptySet()),
            AppKinds.byKind(apps, never = setOf("com.example.dialer")),
        )
    }
}
