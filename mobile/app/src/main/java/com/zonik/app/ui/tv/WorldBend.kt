package com.zonik.app.ui.tv

/**
 * On a drop the Journey's world itself bends for two bars, the way a flat effect would bend a
 * picture, and then settles back:
 *
 * - [LENS] (Bass lens): the middle swells towards the viewer on every kick, ripples running out.
 * - [KALEIDO] (Kaleidoscope): the world folded into turning wedges.
 * - [FRACTAL] (Kaleido fractal): folded over and over, each fold turning.
 * - [WARP] (Milkdrop warp): twisted and rolling like liquid.
 *
 * The world's shader bends the rays it looks along (`uBend`, jBend), so the picture stays as
 * sharp as ever and costs about the same. Each bend is there only while its effect is switched
 * on. Pure logic, no GL.
 */
internal class WorldBend(private val random: kotlin.random.Random = kotlin.random.Random.Default) {
    var kind = NONE
        private set
    /** 0..1: how bent. Snaps on with the drop and eases out. */
    var amount = 0f
        private set
    /** Seconds since it began, for the shader's motion. */
    var age = 0f
        private set
    /** A value per bend, 0..1: which way it turns, how many wedges. */
    var param = 0f
        private set
    private var hold = 0f
    private var release = 0.5f
    private var pending = 0f
    private var last = NONE

    /** A bend is on, or waiting for a portal to finish: nothing else should play with the picture. */
    val busy: Boolean get() = kind != NONE || pending > 0f

    /**
     * One frame. [dropNow]: a drop was heard this frame. [kinds]: the bends that may be used
     * (none switches it off). [portal]: the flight is changing worlds, which a bend waits for or
     * makes way for. True on the frame a bend starts.
     */
    fun update(dt: Float, beatSec: Float, dropNow: Boolean, kinds: List<Int>, portal: Boolean): Boolean {
        if (kinds.isEmpty()) pending = 0f
        if (dropNow && kind == NONE && kinds.isNotEmpty()) pending = WAIT_SEC
        if (kind != NONE) {
            age += dt
            // A portal coming or the switch turned off: out of it quickly.
            if ((portal || kinds.isEmpty()) && age < hold) {
                hold = age
                release = QUICK_SEC
            }
            val x = ((age - hold) / release).coerceIn(0f, 1f)
            amount = 1f - x * x * (3f - 2f * x)
            if (x >= 1f) {
                last = kind
                kind = NONE
                amount = 0f
            }
            return false
        }
        if (pending <= 0f) return false
        if (portal) {
            pending -= dt
            return false
        }
        pending = 0f
        kind = (kinds - last).ifEmpty { kinds }.random(random)
        param = random.nextFloat()
        age = 0f
        amount = 1f
        hold = beatSec * HOLD_BEATS
        release = beatSec * RELEASE_BEATS
        return true
    }

    companion object {
        const val NONE = 0
        const val LENS = 1
        const val KALEIDO = 2
        const val FRACTAL = 3
        const val WARP = 4
        /** Two bars with the release: the picture breaking (DropShatter) covers the first beats. */
        const val HOLD_BEATS = 6.5f
        const val RELEASE_BEATS = 1.5f
        const val QUICK_SEC = 0.25f
        /** How long after the drop a bend may still start, once the portal it landed on is through. */
        const val WAIT_SEC = 2.5f

        /** The bends whose own effect is among [enabled]. */
        fun kindsFor(enabled: Collection<DemoEffect>): List<Int> = buildList {
            if (DemoEffect.BASSLENS in enabled) add(LENS)
            if (DemoEffect.KALEIDOSCOPE in enabled || DemoEffect.KALEIDOZOOM in enabled) add(KALEIDO)
            if (DemoEffect.KIFS in enabled) add(FRACTAL)
            if (DemoEffect.MILKDROP in enabled) add(WARP)
        }
    }
}
