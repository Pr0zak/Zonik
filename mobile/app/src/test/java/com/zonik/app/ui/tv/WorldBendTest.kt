package com.zonik.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldBendTest {
    private val all = listOf(WorldBend.LENS, WorldBend.KALEIDO, WorldBend.FRACTAL, WorldBend.WARP)
    private fun bend() = WorldBend(kotlin.random.Random(5))

    @Test
    fun `a drop bends the world for two bars, then it eases back`() {
        val b = bend()
        assertFalse(b.update(0.02f, 0.5f, false, all, false))
        assertTrue(b.update(0.02f, 0.5f, true, all, false))
        assertEquals(1f, b.amount, 0f)
        var sec = 0f
        var before = 1f
        while (b.kind != WorldBend.NONE) {
            b.update(0.02f, 0.5f, false, all, false)
            sec += 0.02f
            assertTrue(b.amount <= before + 1e-4f)
            if (sec < 3.2f) assertEquals(1f, b.amount, 0f)
            before = b.amount
        }
        assertTrue("$sec", sec in 3.9f..4.1f)
        assertFalse(b.busy)
    }

    @Test
    fun `on a portal it waits for the new world, and gives up when that takes long`() {
        val b = bend()
        assertFalse(b.update(0.02f, 0.5f, true, all, true))
        assertTrue(b.busy)
        repeat(40) { assertFalse(b.update(0.02f, 0.5f, false, all, true)) }
        assertTrue(b.update(0.02f, 0.5f, false, all, false))
        val c = bend()
        c.update(0.02f, 0.5f, true, all, true)
        repeat(200) { c.update(0.02f, 0.5f, false, all, true) }
        assertFalse(c.update(0.02f, 0.5f, false, all, false))
        assertFalse(c.busy)
    }

    @Test
    fun `a portal coming ends it quickly`() {
        val b = bend()
        b.update(0.02f, 0.5f, true, all, false)
        repeat(20) { b.update(0.02f, 0.5f, false, all, true) }
        assertEquals(WorldBend.NONE, b.kind)
    }

    @Test
    fun `never the same bend twice running, and only those whose effect is on`() {
        val b = bend()
        var last = WorldBend.NONE
        repeat(20) {
            b.update(0.02f, 0.5f, true, all, false)
            assertTrue(b.kind != last)
            last = b.kind
            while (b.kind != WorldBend.NONE) b.update(0.05f, 0.5f, false, all, false)
        }
        assertEquals(listOf(WorldBend.LENS), WorldBend.kindsFor(listOf(DemoEffect.BASSLENS, DemoEffect.MAZE)))
        assertEquals(all, WorldBend.kindsFor(JOURNEY_INTERLUDES))
        assertFalse(b.update(0.02f, 0.5f, true, emptyList(), false))
        assertFalse(b.busy)
    }
}
