package com.xern.xrnrule.app.data

import android.content.pm.ApplicationInfo
import com.xern.xrnrule.domain.AppKind
import com.xern.xrnrule.domain.Block
import com.xern.xrnrule.domain.Defaults
import com.xern.xrnrule.domain.Trigger
import com.xern.xrnrule.domain.TriggerType
import com.xern.xrnrule.domain.TriggerUnit
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.appTargets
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
            mapOf(
                "game" to setOf("com.example.chess"), "social" to setOf("com.example.chat"), "video" to emptySet(), "audio" to emptySet(), "news" to emptySet(),
                Defaults.ALL_APPS to setOf("com.example.chess", "com.example.chat", "com.example.notes"),
            ),
            AppKinds.byKind(apps, never = setOf("com.example.dialer")),
        )
    }

    @Test
    fun i70_everythingIsEveryAppButWhatThePhoneNeeds() {
        // A block on everything covered only the apps named in it: none, so it blocked nothing.
        val apps = listOf(
            InstalledApp("com.example.notes", "Notes", ApplicationInfo.CATEGORY_PRODUCTIVITY),
            InstalledApp("com.example.tool", "Tool", ApplicationInfo.CATEGORY_UNDEFINED),
            InstalledApp("com.example.home", "Home", ApplicationInfo.CATEGORY_UNDEFINED),
            InstalledApp("com.example.keyboard", "Keyboard", ApplicationInfo.CATEGORY_UNDEFINED),
        )
        val all = AppKinds.byKind(apps, never = setOf("com.example.home", "com.example.keyboard"))[Defaults.ALL_APPS]
        assertEquals(setOf("com.example.notes", "com.example.tool"), all)
        val everything = Block("e", "E", everything = true, exceptApps = setOf("com.example.tool"), trigger = Trigger(TriggerType.CHECKLIST, 1, TriggerUnit.ITEMS))
        val world = World(blocks = listOf(everything), categoryApps = AppKinds.byKind(apps, never = setOf("com.example.home", "com.example.keyboard")))
        assertEquals(setOf("com.example.notes"), world.appTargets(everything))
    }

    @Test
    fun i70_anAppInstalledOrRemovedChangesWhatEverythingCovers() {
        val notes = InstalledApp("com.example.notes", "Notes", ApplicationInfo.CATEGORY_PRODUCTIVITY)
        val game = InstalledApp("com.example.new", "New", ApplicationInfo.CATEGORY_GAME)
        assertEquals(setOf("com.example.notes"), AppKinds.byKind(listOf(notes), emptySet())[Defaults.ALL_APPS])
        assertEquals(setOf("com.example.new", "com.example.notes"), AppKinds.byKind(listOf(notes, game), emptySet())[Defaults.ALL_APPS])
    }
}
