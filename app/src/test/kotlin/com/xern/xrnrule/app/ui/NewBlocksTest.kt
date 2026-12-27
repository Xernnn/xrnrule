package com.xern.xrnrule.app.ui

import com.xern.xrnrule.domain.BlockDraft
import com.xern.xrnrule.domain.BlockEdits
import com.xern.xrnrule.domain.BlockLock
import com.xern.xrnrule.domain.CapDraft
import com.xern.xrnrule.domain.EnforcementTier
import com.xern.xrnrule.domain.HabitProgress
import com.xern.xrnrule.domain.Settings
import com.xern.xrnrule.domain.Suggestions
import com.xern.xrnrule.domain.World
import com.xern.xrnrule.domain.epochDay
import com.xern.xrnrule.domain.startOfLocalDayMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Forms that open filled in: a link's, a suggested rule's, and several blocks made one (I64). */
class NewBlocksTest {
    @Test
    fun aLinkNamesASiteAndMinutesAndNothingElse() {
        assertEquals(NewBlockLink("example.org", 20), NewBlockLink.of("example.org", "20"))
        assertEquals("a page is its site's", NewBlockLink("example.org", null), NewBlockLink.of("https://www.Example.org/a/b?c=d", null))
        assertEquals(NewBlockLink("example.org", null), NewBlockLink.of("m.example.org", "a lot"))
        assertEquals("not a day and more, nor less than nothing", listOf(null, null), listOf("1441", "-5").map { NewBlockLink.of("example.org", it)!!.minutes })
        for (bad in listOf(null, "", "cats", "two words.com", "javascript:alert(1)", "example.org\nnew", "x".repeat(400) + ".org")) {
            assertNull("$bad", NewBlockLink.of(bad, "20"))
        }
    }

    @Test
    fun aLinksFormHasTheLimitAndTheServicesApp() {
        val draft = draftOf(NewBlockLink("reddit.com", 20), World(), installed = setOf("com.reddit.frontpage", "com.example.chess"), today = 20_000)
        assertEquals(setOf("reddit.com"), draft.sites)
        assertEquals(setOf("com.reddit.frontpage"), draft.apps)
        assertTrue(draft.limitOn && draft.dailyOn)
        assertEquals(20L, draft.dailyMinutes)
        assertNull("it can be saved as it is", draft.hint(60))
        assertNull("and nothing was", draft.existing)
    }

    @Test
    fun aSuggestionsFormIsOnTheAppOrTheSite() {
        val app = draftOf(Suggestions.Suggestion("app:com.example.feed", 80 * 60_000, 40), World(), emptySet(), 20_000)
        assertEquals(setOf("com.example.feed") to 40L, app.apps to app.dailyMinutes)
        val site = draftOf(Suggestions.Suggestion("site:example.org", 80 * 60_000, 40), World(), emptySet(), 20_000)
        assertEquals(setOf("example.org") to emptySet<String>(), site.sites to site.apps)
    }

    // ---- Blocks made one ----------------------------------------------------------------------------

    private val whole = limited("all", apps = setOf("com.example.a", "com.example.b"), minutes = 50)
    private val part = limited("part", apps = setOf("com.example.a"), minutes = 8)

    private fun TestStore.combine(ids: Set<String>, change: (BlockDraft) -> BlockDraft = { it }): Pair<LoosenRequest?, () -> Unit> {
        val draft = change(BlockDraft.combining(world.blocks.filter { it.id in ids }, world.habits, clock.epochDay()))
        val block = draft.toBlock("new", "One")
        val apply = { store.editGuarded { it.madeOne(store.engine, block, emptyList(), draft.replaces, store.clock) } }
        return combineRequest(store, draft.replaces, emptyList()) { apply() } to apply
    }

    @Test
    fun theyBecomeOneAfterOneWaitForAllOfThem() {
        val t = TestStore(World(blocks = listOf(limited("x"), whole, part)))
        val (request, _) = t.combine(setOf("all", "part"))
        assertNotNull("each could hold less afterwards", request)
        assertEquals(listOf("all", "part"), request!!.blockIds)
        assertEquals(listOf("x", "all", "part"), t.world.blocks.map { it.id })
        request.apply(0)
        assertEquals(listOf("x", "new"), t.world.blocks.map { it.id })
        val new = t.world.block("new")!!
        assertEquals(50 * 60_000L, new.dailyAllowanceMs)
        assertEquals(listOf(8 * 60_000L), new.caps.map { it.ms })
        assertEquals(listOf("delete all", "delete part", "add new"), t.logged)
    }

    /** One loosened twice this week has its wait, whatever the others have. */
    @Test
    fun theWaitIsTheLongestOfTheirs() {
        val t = TestStore(World(blocks = listOf(whole, part)))
        for (minutes in listOf(9L, 10L)) t.store.edit { w -> w.copy(blocks = w.blocks.map { if (it.id == "part") it.copy(dailyAllowanceMs = minutes * 60_000) else it }) }
        val request = t.combine(setOf("all", "part")).first!!
        assertEquals(BlockEdits.loosenWaitMs(t.world, listOf("part"), t.now), BlockEdits.loosenWaitMs(t.world, request.waitsFor, t.now))
        assertTrue(BlockEdits.loosenWaitMs(t.world, request.waitsFor, t.now) > 60_000)
    }

    @Test
    fun aLockedOneRefusesAndAHardcoreOneAsksItsPassword() {
        val lock = BlockLock(1_900_000_000_000L, 1)
        val t = TestStore(World(blocks = listOf(whole, part.copy(lock = lock))))
        val (request, apply) = t.combine(setOf("all", "part"))
        assertEquals("part", BlockEdits.lockedBy(t.world, request!!.blockIds, t.now)?.id)
        // A lock that arrived from the laptop between the dialog and the edit holds too.
        apply()
        assertEquals(listOf("all", "part"), t.world.blocks.map { it.id })

        val hard = TestStore(World(blocks = listOf(whole, part.copy(enforcementTier = EnforcementTier.HARDCORE))))
        assertTrue(hard.combine(setOf("all", "part")).first!!.hardcore)
        assertTrue("and the new one is hardcore too", BlockDraft.combining(hard.world.blocks, emptyList()).toBlock("n", "n").enforcementTier == EnforcementTier.HARDCORE)
    }

    @Test
    fun makingThemOneGivesNoneOfTheDayBack() {
        val start = TestStore(World()).clock.startOfLocalDayMs()
        val t = TestStore(World(blocks = listOf(whole, part), progress = mapOf("all" to HabitProgress("all", 30 * 60_000, start, 0), "part" to HabitProgress("part", 8 * 60_000, start, 0))))
        t.combine(setOf("all", "part")).first!!.apply(0)
        val new = t.world.block("new")!!
        assertEquals(30 * 60_000L, t.store.engine.allowanceUsedMs(t.world, new, t.clock))
        assertEquals(8 * 60_000L, t.store.engine.capUsedMs(t.world, new, new.caps.single(), t.clock))
    }

    /** With the next-morning switch the old ones hold until then, beside the new one. */
    @Test
    fun withTheNextMorningTheOldOnesStayUntilThen() {
        val t = TestStore(World(blocks = listOf(whole, part), settings = Settings(loosenNextDay = true)))
        t.combine(setOf("all", "part")).first!!.apply(0)
        assertEquals(setOf("all", "part", "new"), t.world.blocks.mapTo(HashSet()) { it.id })
        assertEquals(setOf("all", "part"), t.world.pendingEdits.keys)
        assertTrue(t.world.pendingEdits.values.all { it.after == null })
    }

    @Test
    fun onesThatOnlyWatchNeedNoWait() {
        val t = TestStore(World(blocks = listOf(whole.copy(watchSinceWall = 1), part.copy(watchSinceWall = 1))))
        assertNull(t.combine(setOf("all", "part")).first)
    }

    // ---- The form's caps ------------------------------------------------------------------------------

    @Test
    fun aServicesAppAndSiteAreOneThingToLimit() {
        val targets = capTargets(
            apps = setOf("com.reddit.frontpage", "com.example.feed"), sites = setOf("reddit.com", "redd.it", "example.org"),
            labels = mapOf("com.reddit.frontpage" to "Reddit", "com.example.feed" to "Feed"),
        )
        assertEquals(listOf("Feed", "Reddit", "example.org"), targets.map { it.label })
        assertEquals("its short name too", setOf("reddit.com", "redd.it"), targets[1].sites)
        assertEquals("Reddit", capName(CapDraft("k", 8, setOf("com.reddit.frontpage"), sites = setOf("reddit.com", "redd.it")), mapOf("com.reddit.frontpage" to "Reddit")))
    }

    @Test
    fun aSiteWhoseAppIsGoneShowsItsOwnLogo() {
        // A block on YouTube names its app too; on a phone without it the square was empty.
        val apps = setOf("com.google.android.youtube", "com.reddit.frontpage")
        val sites = setOf("youtube.com", "reddit.com", "example.org")
        val reddit = mapOf("com.reddit.frontpage" to "Reddit")
        assertEquals(TileItems(listOf("com.reddit.frontpage"), listOf("example.org", "youtube.com")), tileItems(apps, sites, reddit))
        assertEquals(TileItems(emptyList(), listOf("example.org", "reddit.com", "youtube.com")), tileItems(apps, sites, emptyMap()))
        assertEquals("youtube.com", capName(setOf("com.google.android.youtube"), emptySet(), setOf("youtube.com"), reddit))
        assertEquals("com.example.gone", capName(setOf("com.example.gone"), emptySet(), emptySet(), reddit))
    }

    /** What the form shows goes into the block and comes out of it again. */
    @Test
    fun everySettingOfTheFormIsSavedAndReadBack() {
        val form = BlockFormState(BlockDraft.of(null, emptyList(), emptyList(), 20_000))
        form.apps = setOf("com.example.a")
        form.categories = setOf("game")
        form.limitOn = true
        form.dailyMinutes = 40
        form.byDay = mapOf(6 to 60)
        form.stepOn = true
        form.stepBy = 5
        form.stepTo = 20
        form.carryHalf = true
        form.caps = listOf(CapDraft("k", 8, setOf("com.example.a")))
        form.hoursOn = true
        form.windDownMinutes = 15
        form.watchSinceWall = 7
        val block = form.toBlock("id", "Name")
        assertEquals(setOf("game"), block.targetCategories)
        assertEquals(listOf(8 * 60_000L), block.caps.map { it.ms })
        assertEquals(15 * 60_000L, block.windDownMs)
        assertEquals(7L, block.watchSinceWall)
        val again = BlockFormState(BlockDraft.of(block, emptyList(), emptyList(), 20_000))
        assertEquals(listOf<Any>(form.categories, form.byDay, form.stepOn, form.stepBy, form.stepTo, form.carryHalf, form.windDownMinutes, form.watchSinceWall),
            listOf<Any>(again.categories, again.byDay, again.stepOn, again.stepBy, again.stepTo, again.carryHalf, again.windDownMinutes, again.watchSinceWall))
        assertEquals(block, again.toBlock("id", "Name"))
    }

    @Test
    fun aKindOfAppIsEnoughToBlock() {
        val form = BlockFormState(null, emptyList(), emptyList())
        form.limitOn = true
        assertNotNull("nothing to block yet", form.hint(60))
        form.categories = setOf("game")
        assertNull(form.hint(60))
        assertEquals("Games", targetSummary(form.toBlock("id", "Name"), emptyMap()))
    }

    @Test
    fun aNewBlocksFormStartsWithNoneOfThem() {
        val form = BlockFormState(null, emptyList(), emptyList())
        form.apps = setOf("com.example.a")
        form.limitOn = true
        val block = form.toBlock("id", "Name")
        assertEquals(limited("id", apps = setOf("com.example.a")).caps, block.caps)
        assertTrue(block.limitByDay.isEmpty() && block.stepDown == null && !block.carryHalf && block.windDownMs == 0L && block.watchSinceWall == 0L && block.targetCategories.isEmpty())
    }
}
