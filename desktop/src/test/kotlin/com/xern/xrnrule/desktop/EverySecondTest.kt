package com.xern.xrnrule.desktop

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EverySecondTest {
    @Test
    fun aSecondThatFailsDoesNotEndTheCounting() {
        val ran = mutableListOf<Int>()
        val ended = runCatching {
            runBlocking {
                everySecond(pauseMs = 1) { n ->
                    ran += n
                    if (n == 1) error("a file that can't be written")
                    if (n == 3) throw OutOfMemoryError("for real") // what nothing can go on from ends the daemon
                }
            }
        }.exceptionOrNull()
        assertEquals(listOf(0, 1, 2, 3), ran)
        assertTrue("$ended", ended is OutOfMemoryError)
    }
}
