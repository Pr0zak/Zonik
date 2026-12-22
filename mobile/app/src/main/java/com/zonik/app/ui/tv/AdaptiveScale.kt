package com.zonik.app.ui.tv

import kotlin.math.sqrt

/**
 * How sharp something is drawn, as a fraction of the screen's size: lowered while frames run slow
 * (under [DOWN_FPS] over two seconds) and raised again after [UP_AFTER_SEC] at full rate, so each
 * box shows it as sharp as it can hold 60 fps. A step up that drops the rate straight away is
 * taken back and not tried again for [CEILING_SEC].
 *
 * The Journey worlds share one; every other effect that can be drawn smaller has its own, so a
 * slow one coming round again starts at the sharpness it settled on.
 */
internal class AdaptiveScale(private val max: Float, private val min: Float, private val stepUp: Float = 0.03f) {
    var value = max
        private set

    private var clock = 0.0
    private var frames = 0
    private var seconds = 0f
    private var steadySeconds = 0f
    private var sinceUp = 99f
    private var ceiling = max
    private var ceilingUntil = 0.0

    /** Counts a frame [dt] seconds after the last. Returns the fps when that lowered [value], or 0. */
    fun frame(dt: Float): Float {
        clock += dt
        frames++
        seconds += dt
        sinceUp += dt
        if (seconds < WINDOW_SEC) return 0f
        val fps = frames / seconds
        val window = seconds
        frames = 0
        seconds = 0f
        when {
            fps < DOWN_FPS && value > min -> {
                if (sinceUp < 4f) {
                    // The last step up cost the frame rate: stay below it for a while rather than
                    // trying it again every few seconds.
                    value = (value - stepUp).coerceAtLeast(min)
                    ceiling = value
                    ceilingUntil = clock + CEILING_SEC
                } else {
                    // The work goes with the area, so far too slow goes straight to about the
                    // size that would do; close to full rate takes one small step.
                    val fit = value * sqrt(fps / 60f).coerceAtLeast(0.6f)
                    value = minOf(value - STEP_DOWN, fit).coerceAtLeast(min)
                }
                steadySeconds = 0f
                return fps
            }
            fps >= UP_FPS -> {
                steadySeconds += window
                val top = if (clock < ceilingUntil) ceiling else max
                if (steadySeconds >= UP_AFTER_SEC && value < top) {
                    value = (value + stepUp).coerceAtMost(top)
                    steadySeconds = 0f
                    sinceUp = 0f
                }
            }
            else -> steadySeconds = 0f
        }
        return 0f
    }

    companion object {
        const val WINDOW_SEC = 2f
        /** Below this things are drawn smaller: 60 fps is the aim, not "fast enough". */
        const val DOWN_FPS = 56f
        const val UP_FPS = 58.5f
        const val UP_AFTER_SEC = 12f
        const val STEP_DOWN = 0.06f
        /** How long a failed step up stays off limits. */
        const val CEILING_SEC = 300.0

        /** The Journey worlds: half size at most, however fast the box. */
        fun forWorlds() = AdaptiveScale(max = 0.5f, min = 0.27f)

        /** For an effect that is not a world, or null for one that must be drawn at full size. */
        fun forEffect(e: DemoEffect): AdaptiveScale? = when {
            e.world || !e.scalable -> null
            e.halfRes -> AdaptiveScale(max = 0.5f, min = 0.27f)
            else -> AdaptiveScale(max = 1f, min = 0.4f, stepUp = 0.06f)
        }
    }
}
