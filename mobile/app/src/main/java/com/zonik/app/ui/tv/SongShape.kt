package com.zonik.app.ui.tv

import kotlin.math.exp

/**
 * How the Journey follows a song's verses and choruses, once a frame on the CPU: slower and
 * slightly greyer in a verse, holding its breath over the last [TENSION_BARS] bars before a chorus
 * (slower still, darker, the view closing in), then faster, wider and in full colour as it hits.
 * Everything is neutral when the song's choruses are not known (BeatClock.knowsChoruses).
 */
class SongShape {
    /** -1 in a verse, 1 in a chorus, 0 when not known. */
    var lift = 0f
        private set
    /** 0..1 over the bars before a chorus. */
    var tension = 0f
        private set
    var inChorus = false
        private set
    /** A chorus began this frame. */
    var hit = false
        private set
    /** Seconds since one did. */
    var sinceHit = 99f
        private set

    fun update(dt: Float, clock: BeatClock?, nowMs: Long, on: Boolean) {
        val c = clock?.takeIf { on && it.knowsChoruses }
        val was = inChorus
        inChorus = c != null && c.chorusAt(nowMs) >= 0
        val toNext = if (c == null || inChorus) null else c.msToChorus(nowMs, 0f, c.beatMs * c.beatsPerBar * TENSION_BARS)
        // Only one that was seen coming: a seek into the middle of a chorus is not a hit.
        hit = inChorus && !was && tension > 0.5f
        sinceHit = if (hit) 0f else sinceHit + dt
        val target = if (c == null) 0f else if (inChorus) 1f else -1f
        lift += (target - lift) * (1f - exp(-dt * (if (target > lift && sinceHit < 2f) RISE else FALL)))
        val held = if (toNext == null || c == null) 0f else (1f - toNext / (c.beatMs * c.beatsPerBar * TENSION_BARS)).coerceIn(0f, 1f)
        tension = if (held > tension) held else (tension - dt * RELEASE).coerceAtLeast(held)
    }

    private val burst: Float get() = exp(-sinceHit / 0.9f)

    /** Multiplies the flying speed. */
    val speed: Float get() = (1f + (if (lift > 0f) 0.2f else 0.18f) * lift) * (1f - 0.35f * tension) * (1f + 0.5f * burst)
    /** Multiplies the lens: above 1 is a longer one, so a narrower view. */
    val lens: Float get() = (1f - 0.06f * lift.coerceAtLeast(0f) + 0.14f * tension * tension) * (1f - 0.16f * burst)
    /** Toward grey, or past full colour below 0. */
    val grey: Float get() = if (lift < 0f) -0.12f * lift + 0.16f * tension else -0.16f * lift
    /** Added brightness. */
    val light: Float get() = (if (lift < 0f) 0.05f else 0.12f) * lift - 0.16f * tension

    companion object {
        const val TENSION_BARS = 2
        private const val RISE = 6f
        private const val FALL = 0.8f
        private const val RELEASE = 4f
    }
}
