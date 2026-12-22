package com.zonik.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualizerMoodsTest {

    @Test
    fun `a mood is recognised until something in it changes, and leaves the rest alone`() {
        val own = JourneyOptions(lyrics = 2, rings = false, only = true)
        for (m in VisualizerMood.entries) {
            val o = m.applyTo(own)
            assertEquals(m, VisualizerMood.of(o))
            assertEquals(2, o.lyrics)
            assertFalse(o.rings)
            assertTrue(o.only)
            assertNull(VisualizerMood.of(o.copy(glow = 0)))
        }
        assertNull(VisualizerMood.of(JourneyOptions()))
    }

    @Test
    fun `options survive storage, and an older string keeps the new defaults`() {
        val o = VisualizerMood.PARTY.applyTo(JourneyOptions(noFlash = true, portal = 2))
        assertEquals(o, JourneyOptions.decode(o.encode()))
        val old = JourneyOptions().encode().split(",").take(23).joinToString(",")
        assertEquals(JourneyOptions(), JourneyOptions.decode(old))
    }

    @Test
    fun `votes stop at two each way and clear at nought`() {
        val e = DemoEffect.COVERTUNNEL
        var v = emptyMap<String, Int>()
        repeat(4) { v = EffectVotes.vote(v, e, 1) }
        assertEquals(2, v[e.name])
        assertEquals(v, EffectVotes.parse(EffectVotes.encode(v)))
        repeat(2) { v = EffectVotes.vote(v, e, -1) }
        assertTrue(v.isEmpty())
        assertTrue(EffectVotes.parse(listOf("junk", "A:x", ":2")).isEmpty())
    }

    @Test
    fun `a world voted up comes round more often and one voted down on fewer tracks`() {
        val order = JOURNEY_WORLDS
        val up = DemoEffect.BLACKHOLE
        val down = DemoEffect.GYROID
        val votes = mapOf(up.name to 2, down.name to -1)
        val with = (0 until 300).count { down in EffectVotes.route(order, votes, it) }
        assertTrue("on $with of 300 tracks", with in 80..120)
        for (seed in 0 until 20) {
            val r = EffectVotes.route(order, votes, seed)
            assertEquals(3, r.count { it == up })
            assertTrue(r.zipWithNext().none { (a, b) -> a == b })
        }
        assertTrue(EffectVotes.route(order.take(2), order.associate { it.name to -2 }, 5).isNotEmpty())
    }

    /** Runs the Journey without a tempo and lists the worlds it goes through. */
    private fun fly(seq: JourneySequencer, worlds: List<DemoEffect>, seconds: Int): List<DemoEffect> {
        val seen = mutableListOf(worlds.first())
        for (t in 0..seconds * 1000L step 50) {
            seq.update(seen.last(), worlds, JourneySequencer.FIXED_ORDER, null, t, 1f, 1f, false)
            if (seq.world != seen.last()) seen += seq.world!!
        }
        return seen
    }

    @Test
    fun `the journey visits every world though one repeats`() {
        val worlds = JOURNEY_WORLDS.take(6)
        val seq = JourneySequencer()
        seq.votes = mapOf(worlds[1].name to 2)
        val seen = fly(seq, worlds, 24 * 17)
        assertTrue(seen.toSet().containsAll(worlds))
        assertTrue(seen.count { it == worlds[1] } >= 4)
    }

    @Test
    fun `moving on leaves at once, and stays when there is nowhere to go`() {
        val worlds = JOURNEY_WORLDS.take(3)
        val seq = JourneySequencer()
        seq.update(worlds[0], worlds, JourneySequencer.FIXED_ORDER, null, 0, 0f, 1f, false)
        seq.moveOn()
        seq.update(worlds[0], worlds, JourneySequencer.FIXED_ORDER, null, 16, 0f, 1f, false)
        assertEquals(worlds[1], seq.world)
        seq.update(worlds[1], worlds, JourneySequencer.FIXED_ORDER, null, 32, 0f, 1f, false)
        assertEquals(worlds[1], seq.world)
    }

    @Test
    fun `the shatter freezes before the grid's drop and breaks on it`() {
        val clock = BeatClock(120f, BeatGrid(120f, 0f, 4, drops = listOf(4))) // 8 s
        clock.syncPosition(0, 0)
        val s = DropShatter()
        var caught = -1L
        var broke = -1L
        for (t in 0L..12_000L step 16) {
            if (s.update(0.016f, clock, t, on = true, dropNow = t in 8_000L..8_020L)) {
                assertEquals("caught once", -1L, caught)
                caught = t
            }
            if (s.progress > 0f && broke < 0) broke = t
        }
        assertEquals(7_750.0, caught.toDouble(), 30.0)
        assertEquals(8_000.0, broke.toDouble(), 40.0)
        assertFalse(s.active)
    }

    @Test
    fun `without a grid it breaks on the drop, and never when switched off`() {
        val s = DropShatter()
        assertTrue(s.update(0.016f, null, 0, on = true, dropNow = true) || s.update(5f, null, 0, on = true, dropNow = true))
        assertTrue(s.progress > 0f)
        assertFalse(DropShatter().update(0.016f, null, 0, on = false, dropNow = true))
    }

    @Test
    fun `no flashing keeps the flashing moments and lyric styles out`() {
        val m = Moments(3)
        repeat(60_000) {
            m.update(0.033f, null, it * 33L, 0.5f, if (it % 15 == 0) 1f else 0f, true, 3, 2, true, false, noFlash = true)
        }
        assertTrue(m.started.sum() > 20)
        assertTrue(Moments.FLASHING.all { m.started[it] == 0 })
    }

    @Test
    fun `the rollercoaster's hills only ever rise and join up`() {
        val p = JourneyPath()
        repeat(60) { p.easeHills(true, 0.016f) }
        assertEquals(1f, p.hills, 0f)
        var z = 0.0
        while (z < JourneyPath.PERIOD) {
            assertTrue(p.yAt(z) >= JourneyPath.baseY(z) - 1e-4)
            assertTrue(p.yAt(z) < JourneyPath.RANGE)
            z += 0.05
        }
        assertEquals(p.yAt(0.0), p.yAt(JourneyPath.PERIOD), 1e-3f)
    }

    @Test
    fun `the rollercoaster rolls both ways and in every kind, always ending upright`() {
        val c = CoasterTrack()
        val seen = mutableSetOf<Triple<Int, Float, Float>>()
        var before = 0f
        var travel = 0.0
        while (travel < 2_000.0) {
            c.update(travel)
            seen += Triple(c.kind, c.turns, c.half)
            val r = c.rollAt(travel)
            // Smooth but for whole turns, which look the same.
            val step = Math.IEEEremainder((r - before).toDouble(), 2 * Math.PI)
            assertTrue("jump of $step at $travel", Math.abs(step) < 0.35)
            before = r
            travel += 0.05
        }
        assertEquals(8, seen.size)
    }

    @Test
    fun `the rollercoaster creeps over a crest as a drop lands, then launches`() {
        assertEquals(2, CoasterDrop.CRESTS.size)
        for (start in listOf(0.0, 3.0, 8.0, 14.0, 18.0)) for (normal in listOf(2f, 3f)) {
            val c = CoasterDrop()
            var travel = 0.0
            var ms = 12_000f
            var v = 0f
            val dt = 1f / 50f
            while (ms > 0f) {
                v = c.update(dt, travel, start + travel, normal, ms.takeIf { it <= CoasterDrop.WINDOW_MS }, false)
                travel += v * dt
                ms -= dt * 1000f
            }
            val z = (start + travel) % JourneyPath.PERIOD
            assertTrue("start $start at $normal: off the crest at $z", CoasterDrop.CRESTS.any { Math.abs(it - z) < 0.3 })
            assertTrue("start $start at $normal: too fast over the top, $v", v < normal * 0.5f)
            val after = c.update(dt, travel, start + travel, normal, null, true)
            assertTrue("no launch: $after", after > normal * 2f)
        }
    }

    @Test
    fun `a seek away from a drop gives the speed back`() {
        val c = CoasterDrop()
        c.update(0.02f, 0.0, 0.0, 3f, 8_000f, false)
        assertTrue(c.climbing)
        assertEquals(3f, c.update(0.02f, 0.1, 0.1, 3f, null, false), 0.01f)
        assertFalse(c.climbing)
    }
}
