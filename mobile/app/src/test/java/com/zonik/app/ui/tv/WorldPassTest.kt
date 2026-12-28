package com.zonik.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class WorldPassTest {
    private fun pass(seed: Int = 3) = WorldPass(kotlin.random.Random(seed))
    private val dt = 0.02f
    private fun place(kind: Int) = WorldPass.KINDS.indexOf(kind) + 1

    /** Runs one blend of 4 s, calling [each] every frame, and returns its kind. */
    private fun fly(p: WorldPass, choice: Int = 0, flat: Boolean = false, each: () -> Unit = {}): Int {
        p.start(choice, flat, 4f)
        val kind = p.kind
        var sec = 0f
        while (!p.update(dt)) { sec += dt; each() }
        assertEquals(4f, sec, 0.1f)
        p.end()
        assertFalse(p.active)
        return kind
    }

    @Test
    fun `the change comes steadily nearer, from past the sky to the lens`() {
        val p = pass()
        p.start(1, false, 4f)
        val sky = kotlin.math.log2(20f)
        assertTrue("nothing has changed at first", p.front - 1f >= sky)
        var before = p.front
        while (!p.update(dt)) { assertTrue(p.front < before); before = p.front }
        // One octave past the nearest a wall can be (MIX_FRAGMENT makes sure of closer ones).
        assertTrue("$before", before + 1f < kotlin.math.log2(0.42f))
    }

    @Test
    fun `every touch swells and is gone at both ends, without a jump`() {
        for (k in WorldPass.KINDS) {
            val p = pass()
            var amount = 0f; var speed = 1f; var lens = 1f; var roll = 0f; var most = 0f
            fly(p, place(k)) {
                assertTrue(abs(p.amount - amount) < 0.02f && abs(p.speed - speed) < 0.03f && abs(p.lens - lens) < 0.01f && abs(p.roll - roll) < 0.02f)
                amount = p.amount; speed = p.speed; lens = p.lens; roll = p.roll
                most = maxOf(most, amount)
            }
            assertEquals(WorldPass.PEAK[k], most, 0.01f)
            assertTrue("subtle: $most", most <= 0.5f)
            assertTrue(amount < 0.01f && abs(speed - 1f) < 0.01f && abs(roll) < 0.01f)
        }
    }

    @Test
    fun `mixed is plain every other time and never the same touch twice running`() {
        val p = pass()
        val seen = List(240) { fly(p) }
        assertEquals(WorldPass.KINDS.toSet(), seen.toSet())
        assertEquals(120, seen.count { it == WorldPass.BLEND })
        assertTrue(seen.filter { it != WorldPass.BLEND }.zipWithNext().all { (a, b) -> a != b })
    }

    @Test
    fun `a flat effect has no camera to lean`() {
        val p = pass()
        assertTrue(List(60) { fly(p, flat = true) }.none { it == WorldPass.DIVE })
        assertEquals(WorldPass.BLEND, fly(p, place(WorldPass.DIVE), flat = true))
    }

    @Test
    fun `a dive leans the camera a little and stays inside the clear tube`() {
        for (seed in 0 until 8) {
            val p = pass(seed)
            p.start(place(WorldPass.DIVE), false, 4f)
            repeat(100) { p.update(dt) }
            val c = JourneyCamera()
            c.update(dt, 5.0, JourneyPath())
            val y = c.pos[1]
            val up = c.fw[1]
            p.tilt(c)
            val f = c.fw
            assertEquals(1f, kotlin.math.sqrt(f[0] * f[0] + f[1] * f[1] + f[2] * f[2]), 1e-3f)
            assertTrue(abs(f[1] - up) in 0.1f..0.3f)
            assertTrue(abs(c.pos[1] - y) < 0.1f)
        }
    }

    @Test
    fun `both worlds are drawn smaller only while they blend`() {
        val p = pass()
        p.start(1, false, 4f)
        assertEquals(1f, p.sharpness, 0f)
        repeat(100) { p.update(dt) }
        assertEquals(1f - WorldPass.SOFTER, p.sharpness, 1e-4f)
    }

    @Test
    fun `the shader draws every touch, and every kind has a label`() {
        assertEquals(WorldPass.KINDS.size - 1, Regex("gl_FragColor = w").findAll(WAY_FRAGMENT).count())
        assertEquals(JourneyOptions.PORTAL_LABELS.size, WorldPass.KINDS.size + 1)
    }
}
