package com.zonik.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeanShaderTest {
    @Test fun `keys go there and back, one for each world and set of parts`() {
        val keys = HashSet<Int>()
        for (e in DemoEffect.entries.filter { it.world }) for (keep in 0..7) {
            val k = LeanShader.key(e, keep)
            assertTrue(keys.add(k))
            assertEquals(e, LeanShader.effectOf(k))
            assertEquals(keep, LeanShader.keepOf(k))
        }
    }

    @Test fun `what a visit uses stays in, the rest is left out`() {
        val s = LeanShader.source(DemoEffect.CANYON, LeanShader.keep(weather = true, style = false, live = true))
        assertTrue(s.startsWith("#define NO_EXTRAS\n"))
        assertTrue("#define NO_STYLE\n" in s)
        assertFalse("#define NO_WEATHER\n" in s)
        assertFalse("#define NO_LIVE\n" in s)
        assertTrue(s.endsWith(DemoEffect.CANYON.fragmentShader))
    }

    @Test fun `every switch is read by the shader`() {
        val s = DemoEffect.CANYON.fragmentShader
        for (n in listOf("NO_EXTRAS", "NO_WEATHER", "NO_STYLE", "NO_LIVE")) assertTrue(n, "#ifdef $n\n" in s)
        for (n in listOf("WIPE_OFF", "BOARD_OFF", "GATE_OFF", "MIST_OFF", "BEND_OFF", "WEATHER_OFF", "STYLE_OFF", "LIVE_OFF")) {
            assertTrue(n, s.lines().any { n in it && "#define" !in it })
        }
    }
}
