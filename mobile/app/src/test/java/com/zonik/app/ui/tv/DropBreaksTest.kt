package com.zonik.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DropBreaksTest {
    private fun kinds(noFlash: Boolean, n: Int = 140): List<Int> {
        val s = DropShatter()
        val out = mutableListOf<Int>()
        repeat(n) {
            assertTrue(s.update(0.02f, null, 0, on = true, dropNow = true, noFlash = noFlash))
            out += s.kind
            repeat(300) { s.update(0.02f, null, 0, on = true, dropNow = false, noFlash = noFlash) }
            assertTrue(!s.active)
        }
        return out
    }

    @Test
    fun `every way of breaking comes up, and none twice in a row`() {
        val k = kinds(false)
        assertEquals(DropShatter.SECONDS.indices.toSet(), k.take(DropShatter.SECONDS.size).toSet())
        assertTrue(k.zipWithNext().all { (a, b) -> a != b })
    }

    @Test
    fun `no flash when flashing is off`() {
        val k = kinds(true)
        assertTrue(DropShatter.FLASH !in k)
        assertTrue(k.zipWithNext().all { (a, b) -> a != b })
        assertEquals(DropShatter.SECONDS.size - 1, k.toSet().size)
    }

    @Test
    fun `the shader has a break for every kind`() {
        val branches = Regex("""o = \w+\(p, t""").findAll(SHATTER_FRAGMENT).count()
        assertEquals(DropShatter.SECONDS.size, branches)
    }
}
