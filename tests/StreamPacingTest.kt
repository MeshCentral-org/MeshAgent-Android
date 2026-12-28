package com.meshcentral.agent

import org.junit.Assert.*
import org.junit.Test

// Picture timing and quality.
class StreamPacingTest {
    @Test
    fun screenshotsStayInsideAndroidsLimit() {
        assertTrue(screenshotIntervalMs(30) > 1000)
        assertTrue(screenshotIntervalMs(31) in 334..400)
        assertTrue(screenshotIntervalMs(36) in 334..400)
    }

    @Test
    fun timeSpentOnAPictureCountsTowardsTheWait() {
        assertEquals(345L, nextPictureDelay(1000, 1000, 345))
        assertEquals(145L, nextPictureDelay(1000, 1200, 345))
        assertEquals(0L, nextPictureDelay(1000, 5000, 345))
    }

    @Test
    fun draftsNeverExceedTheChosenQuality() {
        assertEquals(24, draftQuality(40))
        assertEquals(10, draftQuality(12))
        assertEquals(5, draftQuality(5))
        for (quality in 1..100) assertTrue(draftQuality(quality) in 1..quality)
    }
}
