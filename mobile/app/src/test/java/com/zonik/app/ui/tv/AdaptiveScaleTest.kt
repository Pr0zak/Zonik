package com.zonik.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveScaleTest {
    /** Runs [seconds] of frames on a box whose frame time goes with the area drawn. */
    private fun AdaptiveScale.run(seconds: Float, fpsWhole: Float) {
        var t = 0f
        while (t < seconds) {
            val dt = maxOf(1f / 60f, value * value / fpsWhole)
            frame(dt)
            t += dt
        }
    }

    @Test
    fun `a slow effect settles at full speed within seconds`() {
        val s = AdaptiveScale(max = 1f, min = 0.4f)
        s.run(10f, fpsWhole = 14f)
        assertTrue("scale ${s.value}", s.value in 0.4f..0.5f)
    }

    @Test
    fun `a fast one is left whole`() {
        val s = AdaptiveScale(max = 1f, min = 0.4f)
        s.run(60f, fpsWhole = 90f)
        assertEquals(1f, s.value, 0f)
    }

    @Test
    fun `it never goes below its smallest`() {
        val s = AdaptiveScale(max = 0.5f, min = 0.27f)
        s.run(30f, fpsWhole = 1f)
        assertEquals(0.27f, s.value, 0f)
    }

    @Test
    fun `it comes back when there is room, and a step that failed is not tried again soon`() {
        val s = AdaptiveScale(max = 1f, min = 0.4f, stepUp = 0.1f)
        s.run(10f, fpsWhole = 30f)
        val settled = s.value
        assertTrue("settled $settled", settled < 0.75f)
        s.run(40f, fpsWhole = 200f)
        assertTrue("back ${s.value}", s.value > settled + 0.15f)
        // Slow again: down, a failed try, then steady.
        s.run(60f, fpsWhole = 30f)
        val steady = s.value
        s.run(60f, fpsWhole = 30f)
        assertEquals(steady, s.value, 0.001f)
    }

    @Test
    fun `worlds, feedback effects and ones drawn to the pixel have none of their own`() {
        assertNull(AdaptiveScale.forEffect(DemoEffect.TESSERACT))
        assertNull(AdaptiveScale.forEffect(DemoEffect.LISSAJOUS))
        assertNull(AdaptiveScale.forEffect(DemoEffect.ROTOZOOM))
        assertNotNull(AdaptiveScale.forEffect(DemoEffect.BUBBLES))
        assertNotNull(AdaptiveScale.forEffect(DemoEffect.COPPER))
        assertEquals(0.5f, AdaptiveScale.forEffect(DemoEffect.HYPERCUBE)!!.value, 0f)
    }
}
