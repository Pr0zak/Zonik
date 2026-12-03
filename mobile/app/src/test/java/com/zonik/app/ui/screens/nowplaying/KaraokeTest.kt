package com.zonik.app.ui.screens.nowplaying

import org.junit.Assert.assertEquals
import org.junit.Test

class KaraokeTest {
    private val plain = Karaoke.parse("Running down the signal") // 23 chars

    @Test fun nothingBeforeTheLineStarts() = assertEquals(0, Karaoke.filled(plain, 10_000, 14_000, 9_999))

    @Test fun fillsAcrossTheLineAndHoldsDuringALongGap() {
        // 23 chars * 90 ms + 500 ms = 2.57 s of singing, though the next line is 10 s away.
        assertEquals(11, Karaoke.filled(plain, 10_000, 20_000, 11_240))
        assertEquals(23, Karaoke.filled(plain, 10_000, 20_000, 13_000))
        assertEquals(23, Karaoke.filled(plain, 10_000, 20_000, 19_000))
    }

    @Test fun aCloseNextLineSetsThePace() {
        // Next line 1.15 s later: sung by 1.0 s (150 ms gap before it).
        assertEquals(11, Karaoke.filled(plain, 0, 1_150, 500))
        assertEquals(23, Karaoke.filled(plain, 0, 1_150, 1_000))
    }

    @Test fun lastLineUsesTheEstimate() = assertEquals(23, Karaoke.filled(plain, 0, -1, 5_000))

    @Test fun wordStampsAreStrippedAndFollowed() {
        val l = Karaoke.parse("<00:10.00>Static <00:11.00>on <00:12.00>the <00:12.50>line")
        assertEquals("Static on the line", l.text)
        assertEquals(0, Karaoke.filled(l, 10_000, 15_000, 9_000))
        assertEquals(3, Karaoke.filled(l, 10_000, 15_000, 10_500))   // half of "Static "
        assertEquals(7, Karaoke.filled(l, 10_000, 15_000, 11_000))   // "Static " done
        assertEquals(18, Karaoke.filled(l, 10_000, 15_000, 20_000))
    }
}
