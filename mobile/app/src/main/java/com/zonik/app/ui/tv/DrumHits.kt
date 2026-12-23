package com.zonik.app.ui.tv

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds snares (and claps) and hi-hats in the player's waveform.
 *
 * Both are bursts of noise: sound that arrives all at once, spread evenly over its range, where
 * a chord, a voice or a guitar puts it in narrow peaks. So each look at the sound is compared
 * with the one before, and what is new is measured for how much there is and how even it is
 * (its flatness): from 1.5 to 5 kHz for a snare, above 7 kHz for a hat. A snare must also stand
 * out from the last second and a half, and be at least half as strong as the strongest lately.
 *
 * It works from the waveform rather than the device's own FFT, whose coarse steps lose quiet
 * hats, and wants a look about every 16 ms ([DrumListener]): the usual 20 a second hear less
 * than half of the sound. Settings tuned on generated drums and a dozen real songs.
 */
class DrumHits(sampleRate: Int) {
    private val binHz = sampleRate.toFloat() / SIZE
    private val window = FloatArray(SIZE) { (0.5 - 0.5 * cos(2 * PI * it / (SIZE - 1))).toFloat() }
    private val cosT = FloatArray(SIZE / 2) { cos(2 * PI * it / SIZE).toFloat() }
    private val sinT = FloatArray(SIZE / 2) { sin(2 * PI * it / SIZE).toFloat() }
    private val re = FloatArray(SIZE)
    private val im = FloatArray(SIZE)
    private var now = FloatArray(SIZE / 2)
    private var last = FloatArray(SIZE / 2)
    private var before = FloatArray(SIZE / 2)
    private var looks = 0
    private var lastMs = 0L
    private var snarePeak = 1e-3f
    private var hatPeak = 1e-3f
    private var hatPeakWas = 1e-3f   // a look ago, before a snare's first instant
    private var snareAt = -1000L
    private var hatAt = -1000L

    // The square roots of the snare band's recent arrivals, with their times.
    private val recent = FloatArray(RECENT)
    private val recentAt = LongArray(RECENT)
    private var recentNext = 0

    /** How hard the hit found by the last [feed] was, 0..1. */
    var strength = 0f
        private set

    private class Band(var level: Float = 0f, var was: Float = 0f, var fresh: Float = 0f, var flat: Float = 0f)
    private val mids = Band()
    private val highs = Band()

    /** One look: [SIZE] unsigned 8-bit samples ending at [ms]. Returns [NONE], [SNARE] or [HAT]. */
    fun feed(wave: ByteArray, ms: Long): Int {
        if (wave.size < SIZE) return NONE
        spectrum(wave)
        val dt = (ms - lastMs).coerceIn(1, 1000)
        lastMs = ms
        looks++
        var found = NONE
        if (looks > 2) {
            // Looks closer together than they are long share sound: a hit builds up over two.
            val two = dt < 20
            measure(mids, 1500f, 5000f, two)
            measure(highs, 7000f, 15000f, two)
            val fade = 0.5f.pow(dt / 4000f)
            snarePeak = maxOf(snarePeak * fade, if (mids.flat > SNARE_FLAT) mids.fresh else 0f)
            val hatBefore = hatPeak * fade
            hatPeak = maxOf(hatBefore, if (highs.flat > HAT_FLAT) highs.fresh else 0f)
            val line = usual(ms)
            if (mids.fresh > SNARE_SHARE * snarePeak && mids.fresh > line * line && mids.fresh > 0.4f &&
                mids.level > 2.5f * mids.was + 0.3f && mids.flat > SNARE_FLAT
            ) {
                if (ms - snareAt > 110) { found = SNARE; strength = (mids.fresh / snarePeak).coerceIn(0f, 1f); snareAt = ms }
                // A snare is bright too, and would set the bar too high for the hats after it.
                hatPeak = minOf(hatBefore, hatPeakWas)
            } else if (ms - snareAt < 100) {
                hatPeak = hatBefore
            } else if (highs.fresh > HAT_SHARE * hatPeak && highs.fresh > 0.12f &&
                highs.level > 1.8f * highs.was + 0.02f && highs.flat > HAT_FLAT && ms - hatAt > 55
            ) {
                found = HAT; strength = sqrt((highs.fresh / hatPeak).coerceIn(0f, 1f)); hatAt = ms
            }
            hatPeakWas = hatBefore
            recent[recentNext] = sqrt(mids.fresh)
            recentAt[recentNext] = ms
            recentNext = (recentNext + 1) % RECENT
        }
        val t = before; before = last; last = now; now = t
        return found
    }

    /** The mean of the last second and a half's arrivals plus one and a half deviations. */
    private fun usual(ms: Long): Float {
        var n = 0
        var sum = 0f
        var sq = 0f
        for (i in 0 until RECENT) if (recentAt[i] > 0 && ms - recentAt[i] <= 1500) { n++; sum += recent[i]; sq += recent[i] * recent[i] }
        if (n < 5) return 0f
        val mean = sum / n
        return mean + 1.5f * sqrt((sq / n - mean * mean).coerceAtLeast(0f))
    }

    private fun measure(b: Band, from: Float, to: Float, two: Boolean) {
        val first = (from / binHz).toInt() + 1
        val groups = ((to / binHz).toInt().coerceAtMost(SIZE / 2 - 1) - first) / 4
        var level = 0f; var was = 0f; var fresh = 0f; var logs = 0f; var means = 0f
        for (g in 0 until groups) {
            var sum = 0f
            for (i in first + g * 4 until first + g * 4 + 4) {
                val old = if (two) minOf(last[i], before[i]) else last[i]
                level += now[i]
                was += old
                sum += (now[i] - old).coerceAtLeast(0f)
            }
            fresh += sum
            // In fours, as single bins of plain noise are uneven too.
            val m = sum / 4 + 1e-3f
            logs += ln(m)
            means += m
        }
        val n = groups * 4f
        b.level = level / n; b.was = was / n; b.fresh = fresh / n
        b.flat = exp(logs / groups) / (means / groups)
    }

    /** The power in each bin of [wave], into [now]. */
    private fun spectrum(wave: ByteArray) {
        var j = 0
        for (i in 0 until SIZE) {
            re[j] = ((wave[i].toInt() and 0xFF) - 128) * window[i]
            im[j] = 0f
            var bit = SIZE shr 1
            while (bit in 1..j) { j -= bit; bit = bit shr 1 }
            j += bit
        }
        var len = 2
        while (len <= SIZE) {
            val half = len / 2
            val step = SIZE / len
            var i = 0
            while (i < SIZE) {
                for (k in 0 until half) {
                    val c = cosT[k * step]
                    val s = sinT[k * step]
                    val a = i + k
                    val b = a + half
                    val x = re[b] * c + im[b] * s
                    val y = im[b] * c - re[b] * s
                    re[b] = re[a] - x; im[b] = im[a] - y
                    re[a] += x; im[a] += y
                }
                i += len
            }
            len *= 2
        }
        for (i in 0 until SIZE / 2) now[i] = (re[i] * re[i] + im[i] * im[i]) / SIZE
    }

    companion object {
        const val SIZE = 1024
        const val NONE = 0
        const val SNARE = 1
        const val HAT = 2
        private const val RECENT = 128
        private const val SNARE_SHARE = 0.5f
        private const val SNARE_FLAT = 0.45f
        private const val HAT_SHARE = 0.08f
        private const val HAT_FLAT = 0.55f
    }
}

/**
 * The hits heard so far, for the renderer: it compares the counts with those of its last frame.
 * Written by [DrumListener] alone.
 */
object DrumFeed {
    @Volatile var snares = 0
    @Volatile var snareStrength = 0f
    @Volatile var hats = 0
    @Volatile var hatStrength = 0f
    /** Fresh looks at the sound, for the log: about 60 a second when the device keeps up. */
    @Volatile var looks = 0
}

/**
 * Reads the waveform from [viz] about 60 times a second on its own thread, three times as often
 * as the Visualizer's own callback, and passes what [DrumHits] finds to [DrumFeed]. It ends when
 * [stop] is called or the Visualizer is released.
 */
class DrumListener(private val viz: android.media.audiofx.Visualizer) {
    @Volatile private var on = true

    private val thread = Thread({
        try {
            val hits = DrumHits(viz.samplingRate / 1000)
            var wave = ByteArray(viz.captureSize)
            var heard = ByteArray(wave.size)
            while (on) {
                val ok = viz.getWaveForm(wave) == android.media.audiofx.Visualizer.SUCCESS
                // The same sound again (or silence) says nothing new.
                if (ok && !wave.contentEquals(heard)) {
                    DrumFeed.looks++
                    when (hits.feed(wave, System.nanoTime() / 1_000_000)) {
                        DrumHits.SNARE -> { DrumFeed.snareStrength = hits.strength; DrumFeed.snares++ }
                        DrumHits.HAT -> { DrumFeed.hatStrength = hits.strength; DrumFeed.hats++ }
                    }
                    val t = heard; heard = wave; wave = t
                }
                Thread.sleep(LOOK_MS)
            }
        } catch (_: IllegalStateException) {
            // Released while we were asking.
        } catch (_: InterruptedException) {
        }
    }, "TvDrums").apply { isDaemon = true }

    fun start() = apply { thread.start() }

    fun stop() {
        on = false
        thread.interrupt()
    }

    private companion object {
        const val LOOK_MS = 16L
    }
}
