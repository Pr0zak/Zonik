package com.zonik.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSceneTest {
    private val skies = listOf(DemoEffect.NEBULA, DemoEffect.JULIA)

    private fun LiveScene.at(world: DemoEffect, coming: DemoEffect?, left: Float, gateUp: Boolean = false, ready: Boolean = true) =
        update(0.1f, world, coming, left, gateUp, skies) { ready }

    @Test
    fun `the scene coming up shows at the end first, then in the ring`() {
        val s = LiveScene()
        s.at(DemoEffect.ICETUNNEL, DemoEffect.WORMHOLE, 20_000f)
        assertNull(s.effect)
        s.at(DemoEffect.ICETUNNEL, DemoEffect.WORMHOLE, 5_000f)
        assertEquals(DemoEffect.WORMHOLE, s.effect)
        assertTrue(s.end > 0f && s.gate == 0f)
        s.at(DemoEffect.ICETUNNEL, DemoEffect.WORMHOLE, 1_000f, gateUp = true)
        assertEquals(1f, s.gate, 0f)
        assertEquals(1f, s.end, 0f)
    }

    @Test
    fun `an open world shows it only once the ring is up, and keeps its sky until then`() {
        val s = LiveScene(kotlin.random.Random(1))
        fun at(left: Float) = s.update(0.1f, DemoEffect.ASTEROIDS, DemoEffect.WORMHOLE, left, left < 2_000f, skies, ringMs = 2_000f) { true }
        at(5_000f)
        assertTrue(s.effect != DemoEffect.WORMHOLE)
        at(1_900f)
        assertEquals(DemoEffect.WORMHOLE, s.effect)
        assertEquals(1f, s.gate, 0f)
        assertEquals(0f, s.end, 0f)
    }

    @Test
    fun `one that is not compiled yet does not show`() {
        val s = LiveScene()
        s.at(DemoEffect.ICETUNNEL, DemoEffect.WORMHOLE, 1_000f, gateUp = true, ready = false)
        assertNull(s.effect)
        assertEquals(0f, s.gate, 0f)
    }

    @Test
    fun `a sky fades in, and is gone before the coming scene takes its place`() {
        var seen = 0
        for (seed in 0 until 40) {
            val s = LiveScene(kotlin.random.Random(seed))
            repeat(60) { s.at(DemoEffect.ASTEROIDS, DemoEffect.WORMHOLE, 30_000f) }
            if (s.effect == null) continue
            seen++
            assertTrue(s.effect in skies)
            assertEquals(1f, s.sky, 0f)
            s.at(DemoEffect.ASTEROIDS, DemoEffect.WORMHOLE, LiveScene.LEAD_MS + 1f)
            assertTrue("sky ${s.sky}", s.sky < 0.01f)
            // Another world without a sky of its own to give up.
            s.at(DemoEffect.GYROID, null, 30_000f)
            assertNull(s.effect)
        }
        assertTrue("$seen of 40", seen in 15..36)
    }

    @Test
    fun `a world has a sky or a skin, never both, and the skin goes before the ring comes`() {
        val skins = listOf(DemoEffect.MAZE)
        var sky = 0
        var skin = 0
        for (seed in 0 until 60) {
            val s = LiveScene(kotlin.random.Random(seed))
            fun at(world: DemoEffect, left: Float) = s.update(5f, world, DemoEffect.WORMHOLE, left, false, skies, skins, ringMs = 2_000f) { true }
            at(DemoEffect.CANYON, 30_000f)
            assertTrue(s.sky == 0f || s.skin == 0f)
            if (s.sky > 0f) sky++
            if (s.skin > 0f) {
                skin++
                assertEquals(DemoEffect.MAZE, s.effect)
                at(DemoEffect.CANYON, 2_001f)
                assertTrue("skin ${s.skin}", s.skin < 0.01f)
            }
            // A tunnel has no sky, only a skin.
            at(DemoEffect.ICETUNNEL, 30_000f)
            assertEquals(0f, s.sky, 0f)
        }
        assertTrue("$sky skies, $skin skins", sky > 5 && skin > 5)
        assertTrue(LiveScene.SKIN_WORLDS.all { it.world } && LiveScene.SKIN_SCENES.all { it.live })
    }

    @Test
    fun `only effects that can be drawn small are live`() {
        assertTrue(DemoEffect.WORMHOLE.live && DemoEffect.HYPERCUBE.live)
        assertFalse(DemoEffect.MILKDROP.live || DemoEffect.GYROID.live || DemoEffect.JOURNEY.live)
        assertTrue(LiveScene.SKY_WORLDS.all { it.world } && LiveScene.SKY_SCENES.none { it.world })
    }

    @Test
    fun `the pattern landscape always has a pattern, smooth some visits and rough others`() {
        val lands = listOf(DemoEffect.PLASMA)
        var rough = 0
        for (seed in 0 until 40) {
            val s = LiveScene(kotlin.random.Random(seed))
            s.update(5f, DemoEffect.LANDSCAPE, DemoEffect.WORMHOLE, 30_000f, false, skies, emptyList(), lands, 2_000f) { true }
            assertEquals(DemoEffect.PLASMA, s.effect)
            assertEquals(1f, s.skin, 0f)
            assertEquals(0f, s.sky, 0f)
            if (s.rough) rough++
        }
        assertTrue("$rough rough", rough in 10..30)
        assertTrue(LiveScene.LAND_SCENES.all { it.live } && LiveScene.LAND_SCENES.containsAll(LiveScene.LAND_CLOSE))
    }
}
