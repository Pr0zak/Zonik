package com.zonik.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Choruses at bars 16-32 and 48-64 of a 120 BPM song: 2 s a bar, so 32-64 s and 96-128 s. */
class SongShapeTest {
    private fun clock(vararg choruses: IntRange) =
        BeatClock(120f, BeatGrid(120f, 0f, 4, emptyList(), emptyList(), choruses.toList())).also { it.syncPosition(0, 0) }

    private val song get() = clock(16 until 32, 48 until 64)

    @Test
    fun `the clock knows which chorus is playing and when the next one comes`() {
        val c = song
        assertEquals(-1, c.chorusAt(31_900))
        assertEquals(0, c.chorusAt(32_000))
        assertEquals(0, c.chorusAt(63_900))
        assertEquals(-1, c.chorusAt(64_000))
        assertEquals(12_000f, c.msToChorus(20_000, 0f, 60_000f)!!, 1f)
        assertEquals(null, c.msToChorus(20_000, 0f, 5_000f))
        assertEquals(24_000f, c.msToChorusEnd(40_000)!!, 1f)
        assertEquals(null, c.msToChorusEnd(70_000))
    }

    @Test
    fun `it holds back before a chorus and lets go on it`() {
        val c = song
        val s = SongShape()
        var hits = 0
        val at = mutableMapOf<Long, List<Float>>()
        for (t in 0L until 90_000L step 20) {
            s.update(0.02f, c, t, on = true)
            if (s.hit) { hits++; assertTrue("hit at $t", t in 31_900..32_100) }
            if (t % 1000 == 0L) at[t] = listOf(s.speed, s.lens, s.grey, s.light)
        }
        assertEquals(1, hits)
        val verse = at[20_000L]!!; val before = at[31_000L]!!; val chorus = at[50_000L]!!; val after = at[80_000L]!!
        assertTrue(before[0] < verse[0] && verse[0] < 1f && chorus[0] > 1.1f)
        assertTrue("the view closes in, then opens", before[1] > verse[1] && chorus[1] < verse[1])
        assertTrue(verse[2] > 0f && chorus[2] < 0f && chorus[3] > verse[3])
        assertEquals(verse[0], after[0], 0.02f)
    }

    @Test
    fun `nothing changes for a song without known choruses, or switched off`() {
        for ((c, on) in listOf(clock() to true, song to false, null to true)) {
            val s = SongShape()
            for (t in 0L until 60_000L step 20) s.update(0.02f, c, t, on)
            assertEquals(1f, s.speed, 1e-3f)
            assertEquals(1f, s.lens, 1e-3f)
            assertEquals(0f, s.grey, 1e-3f)
            assertEquals(0f, s.light, 1e-3f)
        }
    }

    @Test
    fun `starting in the middle of a chorus is not a hit`() {
        val s = SongShape()
        for (t in 40_000L until 45_000L step 20) { s.update(0.02f, song, t, true); assertTrue(!s.hit) }
        assertTrue(s.inChorus && s.lift > 0.9f)
    }

    /** The worlds a song goes through, with when each began. */
    private fun fly(length: Float = 1f, interludes: List<DemoEffect> = emptyList(), follow: Boolean = true, seed: Int = 5): List<Pair<Long, DemoEffect>> {
        val c = song
        val seq = JourneySequencer()
        seq.lengthScale = length
        seq.interludes = interludes
        seq.showsInGate = { true }
        seq.followSong = follow
        seq.voteSeed = seed
        val worlds = JOURNEY_WORLDS.take(12)
        var current = worlds.first()
        val out = mutableListOf(0L to current)
        for (t in 0L until 180_000L step 20) {
            seq.update(current, worlds, seed, c, t, 0f, 1f, false)
            val w = seq.world!!
            if (w != current) { current = w; out += t to w }
        }
        return out
    }

    @Test
    fun `every chorus is arrived in on its first beat, in the same world, and left at its end`() {
        for (length in listOf(0.5f, 1f, 2f)) for (scenes in listOf(emptyList(), listOf(DemoEffect.WORMHOLE, DemoEffect.JULIA))) {
            val r = fly(length, scenes)
            val first = r.single { it.first in 31_950..32_050 }
            val second = r.single { it.first in 95_950..96_050 }
            assertEquals("$r", first.second, second.second)
            assertTrue(first.second.world)
            assertTrue("$length $r", r.any { it.first in 63_950..64_050 })
            assertTrue("$r", r.none { it.first in 32_100..63_900 })
            if (scenes.isNotEmpty()) assertTrue("$r", r.any { !it.second.world })
        }
    }

    @Test
    fun `the route goes on after a chorus instead of starting over from it`() {
        val r = fly(0.5f).filter { it.second.world }.map { it.second }
        val chorus = fly(0.5f).single { it.first in 31_950..32_050 }.second
        val rest = r.filter { it != chorus }
        assertEquals("$r", rest.distinct(), rest)
    }

    @Test
    fun `switched off, the choruses do not set the changes`() {
        assertTrue(fly(follow = false).zipWithNext().none { (a, b) -> a.second == b.second })
        assertTrue(fly(follow = false) != fly(follow = true))
    }
}
