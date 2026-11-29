package com.xern.xrnrule.app.loop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LoopHabitsTest {

    @Test
    fun theBroadcastIsFinishedInTimeWhateverTheServerDoes() {
        // xrnloop's "habits changed" waits on a habit round; a server that takes the connection and
        // never answers held the receiver past its window, and Android took the app for hung.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hung = scope.launch { delay(60_000) }
            val finished = CountDownLatch(1)
            scope.finishWithin(200, hung, finished::countDown)
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertTrue("the round itself goes on", hung.isActive)

            val quick = scope.launch { }
            val alsoFinished = CountDownLatch(1)
            scope.finishWithin(60_000, quick, alsoFinished::countDown)
            assertTrue("and a quick one finishes it at once", alsoFinished.await(5, TimeUnit.SECONDS))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun theRenamedHabitAppComesFirstAndTheOldIdIsStillTalkedTo() {
        // xrnloop was com.xern.xrnloops until 2026-11-30 and installs beside it as a new app; each
        // build names its provider and its links action after its own id (the fork's manifest and
        // XrnruleLinksContract), and the old one must keep hearing from us until it is uninstalled.
        assertEquals(
            listOf(
                LoopApp("com.xern.xrnloop", "com.xern.xrnloop.provider", "com.xern.xrnloop.action.LINKS_CHANGED"),
                LoopApp("com.xern.xrnloops", "com.xern.xrnloops.provider", "com.xern.xrnloops.action.LINKS_CHANGED"),
            ),
            LoopContract.APPS,
        )
        assertEquals(LoopContract.AUTHORITY, LoopContract.APPS.first().authority)
    }

    @Test
    fun withBothIdsInstalledEitherOneGoingQuietOrFailingIsSaid() {
        val synced = SyncAnswer(configured = true, synced = true)
        val failing = SyncAnswer(configured = true, synced = false)
        val notSetUp = SyncAnswer(configured = false, synced = false)

        // None installed, or no access: nothing to ask, nothing to warn about.
        assertEquals(LoopHealth(unreachable = false, fine = true), LoopHealth.of(emptyList()))
        // One installed: that one's answer, exactly as before the rename.
        assertEquals(LoopHealth(unreachable = false, fine = true), LoopHealth.of(listOf(synced)))
        assertEquals(LoopHealth(unreachable = false, fine = true), LoopHealth.of(listOf(notSetUp)))
        assertEquals(LoopHealth(unreachable = false, fine = false), LoopHealth.of(listOf(failing)))
        assertEquals(LoopHealth(unreachable = true, fine = false), LoopHealth.of(listOf(null)))
        // Both: the new one not signed in yet is fine; either failing or silent is not.
        assertEquals(LoopHealth(unreachable = false, fine = true), LoopHealth.of(listOf(notSetUp, synced)))
        assertEquals(LoopHealth(unreachable = false, fine = false), LoopHealth.of(listOf(synced, failing)))
        assertEquals(LoopHealth(unreachable = true, fine = false), LoopHealth.of(listOf(null, synced)))
        assertEquals(LoopHealth(unreachable = true, fine = false), LoopHealth.of(listOf(synced, null)))
    }
}
