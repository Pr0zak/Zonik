package com.zonik.app.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Generated music with hits at known times, heard as the TV hears it: 8 bits, 1024 samples a look. */
class DrumHitsTest {
    private val rate = 48_000
    private val seconds = 12

    private class Song(val sound: FloatArray, val snares: List<Double>, val hats: List<Double>)

    /** 120 BPM: kicks on every beat, and when asked for snares on 2 and 4, hats between the beats, chords. */
    private fun song(snares: Boolean, hats: Boolean, chords: Boolean = true, loud: Float = 0.8f): Song {
        val r = Random(5)
        val x = FloatArray(rate * seconds)
        fun add(at: Double, len: Double, f: (Double) -> Double) {
            val from = (at * rate).toInt()
            for (i in 0 until (len * rate).toInt()) if (from + i < x.size) x[from + i] += f(i / rate.toDouble()).toFloat()
        }
        val s = ArrayList<Double>()
        val h = ArrayList<Double>()
        for (beat in 0 until seconds * 2) {
            val t = beat * 0.5
            add(t, 0.3) { 0.8 * sin(2 * PI * 55 * it) * exp(-it / 0.09) }
            if (snares && beat % 2 == 1) {
                s += t
                add(t, 0.3) { 0.35 * sin(2 * PI * 190 * it) * exp(-it / 0.05) + 0.5 * (r.nextDouble() * 2 - 1) * exp(-it / 0.07) }
            }
            if (hats) {
                h += t + 0.25
                // The difference of white noise from its neighbours leaves mostly the very top.
                var a = 0.0
                var b = 0.0
                add(t + 0.25, 0.15) { val n = r.nextDouble() * 2 - 1; val y = n - 2 * a + b; b = a; a = n; 0.06 * y * exp(-it / 0.03) }
            }
            if (chords) for (f in listOf(220.0, 277.2, 329.6)) for (k in 1..12) {
                val hz = f * k * if (beat % 4 < 2) 1.0 else 1.122
                add(t, 0.5) { 0.05 / k * sin(2 * PI * hz * it) * minOf(it / 0.005, 1.0) }
            }
        }
        val top = x.maxOf { abs(it) }
        for (i in x.indices) x[i] = x[i] / top * loud
        return Song(x, s, h)
    }

    /** What is found, by time in seconds, after the first two seconds. */
    private fun listen(sound: FloatArray, everyMs: Double): Pair<List<Double>, List<Double>> {
        val hits = DrumHits(rate)
        val snares = ArrayList<Double>()
        val hats = ArrayList<Double>()
        val wave = ByteArray(DrumHits.SIZE)
        var end = DrumHits.SIZE.toDouble()
        while (end < sound.size) {
            for (i in wave.indices) wave[i] = (128 + (sound[end.toInt() - wave.size + i] * 127).roundToInt()).toByte()
            val t = end / rate
            when (hits.feed(wave, (t * 1000).toLong())) {
                DrumHits.SNARE -> if (t > 2) snares += t
                DrumHits.HAT -> if (t > 2) hats += t
            }
            end += everyMs / 1000 * rate
        }
        return snares to hats
    }

    private fun found(truth: List<Double>, got: List<Double>) =
        truth.filter { it > 2 }.let { real -> real.count { t -> got.any { it - t in -0.01..0.08 } } to real.size }

    @Test
    fun `finds the snares and hats in a full mix, loud or quiet`() {
        for (loud in listOf(0.8f, 0.3f)) {
            val song = song(snares = true, hats = true, loud = loud)
            val (snares, hats) = listen(song.sound, 16.7)
            val (s, sAll) = found(song.snares, snares)
            val (h, hAll) = found(song.hats, hats)
            assertTrue("$s of $sAll snares at $loud", s >= sAll - 1)
            assertTrue("$h of $hAll hats at $loud", h >= hAll - 1)
            assertTrue("${snares.size - s} false snares at $loud", snares.size - s <= 1)
        }
    }

    @Test
    fun `still finds the snares when the device is slow to give sound`() {
        val song = song(snares = true, hats = false)
        val (s, all) = found(song.snares, listen(song.sound, 50.0).first)
        assertTrue("$s of $all", s >= all - 2)
    }

    @Test
    fun `kicks and chords are neither`() {
        val (snares, hats) = listen(song(snares = false, hats = false).sound, 16.7)
        assertEquals(0, snares.size)
        assertTrue("${hats.size} hats", hats.size <= 1)
    }

    @Test
    fun `silence is nothing`() {
        val (snares, hats) = listen(FloatArray(rate * 4), 16.7)
        assertEquals(0, snares.size + hats.size)
    }
}
