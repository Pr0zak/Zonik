package com.zonik.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RetryBackoffTest {
    @Test fun growsThenHolds() {
        val b = RetryBackoff()
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), List(7) { b.nextDelayMs(5_000L) })
    }

    @Test fun givesUpTenMinutesAfterTheFirstFailure() {
        val b = RetryBackoff()
        b.nextDelayMs(1_000L)
        assertEquals(2_000L, b.nextDelayMs(600_999L))
        assertNull(b.nextDelayMs(601_000L))
    }

    @Test fun resetStartsOver() {
        val b = RetryBackoff()
        b.nextDelayMs(0L)
        assertNull(b.nextDelayMs(700_000L))
        b.reset()
        assertEquals(1_000L, b.nextDelayMs(700_000L))
        assertEquals(2_000L, b.nextDelayMs(800_000L))
    }
}
