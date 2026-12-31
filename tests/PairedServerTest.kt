package com.meshcentral.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Push messages are only accepted from the paired server.
class PairedServerTest {
    private val link = "mc://example.com,abcdefghijklmnop$@,group"

    @Test
    fun acceptsThePairedServer() {
        assertTrue(isPairedServer(link, "abcdefghijklmnop$@"))
        assertTrue(isPairedServer(link, "abcdefghijkl"))
    }

    @Test
    fun rejectsOtherServersAndBadMessages() {
        assertFalse(isPairedServer(link, "zbcdefghijklmnop"))
        assertFalse(isPairedServer(link, "abcdef"))
        assertFalse(isPairedServer(link, ""))
        assertFalse(isPairedServer(link, null))
        assertFalse(isPairedServer(null, "abcdefghijkl"))
        assertFalse(isPairedServer("mc://example.com", "abcdefghijkl"))
    }
}
