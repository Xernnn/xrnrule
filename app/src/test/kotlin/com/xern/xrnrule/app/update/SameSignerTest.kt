package com.xern.xrnrule.app.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whose build a download is, before Android is asked to install it. */
class SameSignerTest {
    @Test
    fun aDownloadNobodySignedIsNotOurs() {
        assertFalse(sameSigner(emptySet(), setOf("ours")))
        assertFalse(sameSigner(emptySet(), emptySet()))
        assertFalse(sameSigner(setOf("theirs"), setOf("ours")))
        assertFalse(sameSigner(setOf("theirs", "ours"), setOf("ours")))
        assertTrue(sameSigner(setOf("ours"), setOf("ours")))
    }
}
