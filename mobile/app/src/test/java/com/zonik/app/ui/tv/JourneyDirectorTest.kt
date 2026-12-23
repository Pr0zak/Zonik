package com.zonik.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class JourneyDirectorTest {

    private class Run(val room: Boolean, val crane: Boolean, val clock: BeatClock? = null) {
        val d = JourneyDirector()
        var t = 0L
        val shots = mutableMapOf<Int, Int>()
        var drops = 0
        var mirrors = 0

        fun go(ms: Long, busy: Boolean = false, low: Float = 0.5f, kick: (Long) -> Float = { 0f }) {
            val end = t + ms
            var was = d.shot
            var mirror = d.mirror
            while (t < end) {
                val before = d.dropAge
                d.update(0.016f, clock, t, room, crane, shots = true, drops = true, mirrors = true, busy = busy,
                    low = low, kick = kick(t), energy = 0.5f)
                if (d.dropAge < before) drops++
                if (d.shot != was) { shots[d.shot] = (shots[d.shot] ?: 0) + 1; was = d.shot }
                if (d.mirror != 0 && mirror == 0) mirrors++
                mirror = d.mirror
                t += 16
            }
        }
    }

    private fun grid(drops: List<Int> = emptyList()): BeatClock =
        BeatClock(120f, BeatGrid(120f, 0f, 4, drops = drops)).also { it.syncPosition(0, 0) }

    @Test
    fun `open worlds get every shot, each back to the chase camera`() {
        val r = Run(room = true, crane = true, clock = grid())
        r.go(600_000)
        for (s in listOf(JourneyDirector.BACK, JourneyDirector.CRANE, JourneyDirector.SIDE)) {
            assertTrue("shot $s in ${r.shots}", (r.shots[s] ?: 0) >= 3)
        }
        // Mostly the chase camera, cutting back after every other shot.
        val others = r.shots.filterKeys { it != JourneyDirector.CHASE }.values.sum()
        assertEquals(others, r.shots[JourneyDirector.CHASE] ?: 0, 1f)
    }

    private fun assertEquals(a: Int, b: Int, slack: Float) = assertTrue("$a vs $b", abs(a - b) <= slack)

    @Test
    fun `the enclosed worlds only look back, and a portal keeps the chase camera`() {
        val r = Run(room = false, crane = false, clock = grid())
        r.go(300_000)
        assertTrue(r.shots.keys.all { it == JourneyDirector.BACK || it == JourneyDirector.CHASE })
        assertTrue((r.shots[JourneyDirector.BACK] ?: 0) > 0)
        val b = Run(room = true, crane = true, clock = grid())
        b.go(120_000, busy = true)
        assertEquals(JourneyDirector.CHASE, b.d.shot)
        assertTrue(b.shots.isEmpty())
    }

    @Test
    fun `a drop on the grid fires once, cuts to the crane and flashes`() {
        // Drop at bar 10: beat 40, 20 s in at 120 BPM.
        val r = Run(room = true, crane = true, clock = grid(drops = listOf(10)))
        r.go(19_000)
        assertEquals(0, r.drops)
        r.go(1_400)
        assertEquals(1, r.drops)
        assertEquals(JourneyDirector.CRANE, r.d.shot)
        assertTrue(r.d.invert > 0.9f)
        r.go(5_000)
        assertEquals(1, r.drops)
        assertEquals(0f, r.d.invert, 0f)
        assertTrue(r.d.flash < 0.01f)
    }

    @Test
    fun `without a grid a big bass entry after a quiet stretch is the drop`() {
        val r = Run(room = true, crane = true)
        r.go(10_000, low = 0.1f)
        assertEquals(0, r.drops)
        r.go(500, low = 0.8f, kick = { 1f })
        assertEquals(1, r.drops)
    }

    @Test
    fun `mirror bars come now and then and last a block`() {
        val r = Run(room = true, crane = true, clock = grid())
        r.go(600_000)
        assertTrue("${r.mirrors} mirror bars", r.mirrors in 3..40)
    }

    @Test
    fun `shots stay at z 0, the crane rises above the path and looking back turns round`() {
        val path = JourneyPath()
        val cam = JourneyCamera()
        cam.update(0.016f, 5.0, path)
        val out = JourneyCamera()
        val r = Run(room = true, crane = true, clock = grid())
        var seen = 0
        while (seen != 0b111 && r.t < 900_000) {
            r.go(200)
            r.d.apply(cam, out, path, 5.0)
            assertEquals(0f, out.pos[2], 0f)
            when (r.d.shot) {
                JourneyDirector.BACK -> { assertTrue(out.fw[2] < -0.5f); seen = seen or 1 }
                JourneyDirector.CRANE -> { assertTrue(out.pos[1] > cam.pos[1] + 0.2f); assertTrue(out.fw[1] < 0f); seen = seen or 2 }
                JourneyDirector.SIDE -> { assertTrue(abs(out.pos[0] - cam.pos[0]) > 0.25f); seen = seen or 4 }
            }
        }
        assertEquals(0b111, seen)
    }

    @Test
    fun `weather only where it makes sense`() {
        assertEquals(0, JourneyDirector.weatherIn(DemoEffect.ABYSS, JourneyDirector.RAIN))
        assertEquals(0, JourneyDirector.weatherIn(DemoEffect.GYROID, JourneyDirector.SNOW))
        assertEquals(JourneyDirector.SNOW, JourneyDirector.weatherIn(DemoEffect.TUNDRA, JourneyDirector.RAIN))
        assertEquals(JourneyDirector.RAIN, JourneyDirector.weatherIn(DemoEffect.CYBER, JourneyDirector.SNOW))
        assertEquals(JourneyDirector.FOG, JourneyDirector.weatherIn(DemoEffect.CANYON, JourneyDirector.FOG))
    }
}

class JourneyBoardTest {
    @Test
    fun `a new track puts its title up first, then covers now and then`() {
        val b = JourneyBoard()
        val path = JourneyPath()
        var travel = 0.0
        val kinds = mutableListOf<Int>()
        var up = false
        val out = FloatArray(8)
        for (i in 0 until 60 * 180) {
            b.update(1f / 60f, travel, 13.0, room = true, on = true, title = "Song")
            val a = b.ahead(travel)
            if (a != null && !up) kinds += b.kind
            up = a != null
            b.pack(out, travel, travel % JourneyPath.PERIOD, path)
            if (a != null && a > 0.05) assertTrue(out[3] > 0f && abs(out[1]) > 1f)
            travel += 1.2 / 60.0
        }
        assertEquals(JourneyBoard.TITLE, kinds.first())
        assertTrue("$kinds", kinds.drop(1).all { it == JourneyBoard.COVER } && kinds.size in 3..8)
        val off = JourneyBoard()
        repeat(600) { off.update(0.1f, 0.0, 13.0, room = false, on = true, title = "Song") }
        assertEquals(null, off.ahead(0.0))
    }
}

class JourneyInterludeTest {
    /** How long each interlude stayed, over ten minutes at 128 BPM. */
    private fun stays(sceneLength: Int, lengthScale: Float): List<Long> {
        val seq = JourneySequencer()
        seq.interludes = listOf(DemoEffect.WORMHOLE, DemoEffect.JULIA)
        seq.showsInGate = { true }
        seq.sceneLength = sceneLength
        seq.lengthScale = lengthScale
        val clock = BeatClock(128f, BeatGrid(128f, 0f, 4, emptyList())).also { it.syncPosition(0, 0) }
        val worlds = JOURNEY_WORLDS.take(4)
        var current = worlds.first()
        var since = 0L
        val out = mutableListOf<Long>()
        for (t in 0L until 600_000L step 50) {
            seq.update(current, worlds, JourneySequencer.FIXED_ORDER, clock, t, 0f, 1f, false)
            val w = seq.world!!
            if (w != current) {
                if (!current.world) out += t - since
                current = w
                since = t
            }
        }
        return out
    }

    @Test
    fun `interludes last as long as their own setting says, however short the worlds are`() {
        for (scale in listOf(0.5f, 1f, 2f)) {
            val least = listOf(6_000L, 16_000L, 30_000L)
            val most = listOf(14_000L, 32_000L, 46_000L)
            for (n in 0..2) {
                val s = stays(n, scale)
                assertTrue("length $n, worlds x$scale: $s", s.size >= 3 && s.all { it in least[n] - 100..most[n] })
            }
        }
    }

    @Test
    fun `every other change stops in an interlude, then goes on to the next world without a gate`() {
        val seq = JourneySequencer()
        seq.interludes = listOf(DemoEffect.TINYPLANET, DemoEffect.STORMSEA)
        val worlds = JOURNEY_WORLDS.take(4)
        var current = worlds.first()
        val seen = mutableListOf<DemoEffect>()
        var gateBeforeInterlude = 0f
        var t = 0L
        repeat(10 * 60 * 10) {
            seq.update(current, worlds, JourneySequencer.FIXED_ORDER, null, t, 1f, 1f, false)
            val w = seq.world!!
            if (w != current) {
                current = w
                seen += w
                if (!w.world) gateBeforeInterlude = maxOf(gateBeforeInterlude, lastGate)
            }
            lastGate = seq.gate
            t += 100
        }
        val scenes = seen.filter { !it.world }
        assertTrue("$seen", scenes.size >= 4)
        assertEquals(listOf(DemoEffect.TINYPLANET, DemoEffect.STORMSEA), scenes.take(2))
        // The worlds still come in order, the interludes slotted between them.
        val ws = seen.filter { it.world }
        for (i in 1 until ws.size) assertEquals(worlds[(worlds.indexOf(ws[i - 1]) + 1) % 4], ws[i])
        for (i in seen.indices) if (!seen[i].world && i + 1 < seen.size) assertTrue(seen[i + 1].world)
        assertEquals(0f, gateBeforeInterlude, 0f)
        val plain = seen.size - scenes.size
        assertTrue("$plain worlds, ${scenes.size} interludes", scenes.size in plain / 2 - 1..plain / 2 + 1)
    }

    @Test
    fun `a scene that can show in the gate has one, is known ahead, and stays a while`() {
        val seq = JourneySequencer()
        seq.interludes = listOf(DemoEffect.WORMHOLE, DemoEffect.JULIA)
        seq.showsInGate = { true }
        val worlds = JOURNEY_WORLDS.take(4)
        var current = worlds.first()
        var gate = 0f
        var told: DemoEffect? = null
        var since = 0L
        var scenes = 0
        var t = 0L
        repeat(10 * 60 * 10) {
            seq.update(current, worlds, JourneySequencer.FIXED_ORDER, null, t, 1f, 1f, false)
            val w = seq.world!!
            if (w != current) {
                if (!w.world) {
                    scenes++
                    assertTrue("gate $gate", gate > 0f)
                    assertEquals(told, w)
                } else if (!current.world) {
                    assertTrue("stayed ${t - since}", t - since in 16_000..32_000)
                }
                current = w
                since = t
            }
            gate = seq.gate
            told = seq.nextScene
            t += 100
        }
        assertTrue("$scenes", scenes >= 5)
    }

    private var lastGate = 0f
}
