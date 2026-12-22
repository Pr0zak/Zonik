package com.zonik.app.ui.tv

import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.StateFlow

/**
 * A [DemoEffect] running full-screen on its own GL thread.
 *
 * The surface is fixed at 960x540 and the display hardware scales it up to the panel, so the
 * GPU shades a quarter of a 1080p frame's pixels — which is what lets the Chromecast's small
 * Mali hold 60 fps — and the slight softness is the look the old demos had anyway.
 *
 * [pulse] is collected here and handed straight to the renderer rather than read in
 * composition, so the music moves the picture without recomposing anything.
 */
@Composable
fun DemoVisualizer(
    effect: DemoEffect,
    pulse: StateFlow<AmbientPulse>,
    beatClock: BeatClock,
    cover: Bitmap?,
    palette: List<Color>,
    modifier: Modifier = Modifier,
    /** A fixed wipe from [DEMO_TRANSITIONS], or -1 to vary them. */
    transition: Int = -1,
    /** How long a switch between effects takes. */
    transitionMs: Int = 1600,
    /** "ALBUM", "RANDOM" or "CYCLE": where the effects' colours come from. */
    colors: String = "ALBUM",
    /** Shown by the sine scroller. */
    title: String = "",
    /** Motion trails on every effect. */
    trails: Boolean = false,
    /** The worlds the Journey effect flies through. */
    journeyWorlds: List<DemoEffect> = JOURNEY_WORLDS,
    journeyInterludes: List<DemoEffect> = JOURNEY_INTERLUDES,
    /** This track's colours, density, speed and world order for the Journey worlds. */
    journeyLook: JourneyLook = JourneyLook(),
    /** The viewer's Journey options: time per world, speed, rings, fish, order. */
    journeyOptions: JourneyOptions = JourneyOptions(),
    /** The track's lyrics for the flying words, or null. */
    lyrics: TrackLyrics? = null,
    /** The playback position (ms) and whether it is playing, asked twice a second. */
    playback: (() -> Pair<Long, Boolean>)? = null,
    /** More and less votes for effects and worlds (EffectVotes). */
    votes: Map<String, Int> = emptyMap(),
    /** Covers for the Cover tunnel's walls. */
    coverWall: CoverWall? = null,
    /** Counts up to make the Journey leave its current world on the next beat. */
    moveOn: Int = 0,
    /** Told which effect or world is on screen, asked twice a second. */
    onShown: ((DemoEffect) -> Unit)? = null,
) {
    // One renderer for the life of the screen: changing [effect] fades between effects on the
    // same surface instead of tearing the GL context down.
    val renderer = remember { DemoRenderer(effect) }
    LaunchedEffect(renderer, effect) { renderer.effect = effect }
    LaunchedEffect(renderer, transition) { renderer.transitionStyle = transition }
    LaunchedEffect(renderer, transitionMs) { renderer.transitionSec = transitionMs / 1000f }
    LaunchedEffect(renderer, colors) { renderer.colorMode = colors }
    LaunchedEffect(renderer, title) { renderer.setTitle(title) }
    LaunchedEffect(renderer, trails) { renderer.trails = trails }
    LaunchedEffect(renderer, journeyWorlds) { renderer.journeyWorlds = journeyWorlds }
    LaunchedEffect(renderer, journeyInterludes) { renderer.journeyInterludes = journeyInterludes }
    LaunchedEffect(renderer, journeyLook) { renderer.journeyLook = journeyLook }
    LaunchedEffect(renderer, journeyOptions) { renderer.journeyOptions = journeyOptions }
    LaunchedEffect(renderer, lyrics) { renderer.lyrics = lyrics }
    LaunchedEffect(renderer, votes) { renderer.votes = votes }
    LaunchedEffect(renderer, coverWall) { renderer.setCoverWall(coverWall?.bitmap, coverWall?.count ?: 0) }
    val firstMoveOn = remember { moveOn }
    LaunchedEffect(renderer, moveOn) { if (moveOn != firstMoveOn) renderer.moveOn() }
    val currentOnShown = androidx.compose.runtime.rememberUpdatedState(onShown)
    LaunchedEffect(renderer) {
        while (true) {
            currentOnShown.value?.invoke(renderer.shown)
            kotlinx.coroutines.delay(250L)
        }
    }
    // The latest lambda, without restarting the loop each time the caller recomposes.
    val currentPlayback = androidx.compose.runtime.rememberUpdatedState(playback)
    LaunchedEffect(renderer) {
        while (true) {
            val p = currentPlayback.value
            if (p == null) { kotlinx.coroutines.delay(500L); continue }
            val (pos, playing) = p()
            renderer.setPlayback(pos, System.currentTimeMillis(), playing)
            kotlinx.coroutines.delay(500L)
        }
    }

    LaunchedEffect(renderer, pulse, beatClock) {
        var lastOnset = 0f
        pulse.collect { p ->
            renderer.pulse = p
            // The server knows the tempo but not where the downbeat falls, so detected onsets
            // pull the grid's phase into place.
            if (p.onset > 0.9f && lastOnset <= 0.9f) beatClock.onOnset(System.currentTimeMillis())
            lastOnset = p.onset
        }
    }
    LaunchedEffect(renderer, beatClock) { renderer.beatClock = beatClock }
    LaunchedEffect(renderer, palette) { renderer.setPalette(palette) }
    LaunchedEffect(renderer, cover) { renderer.setCover(cover) }

    // The GL view must hear pause/resume, or its render thread keeps drawing to a stopped window.
    val view = remember { arrayOfNulls<GLSurfaceView>(1) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> view[0]?.onPause()
                Lifecycle.Event.ON_RESUME -> view[0]?.onResume()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(renderer) { onDispose { renderer.release() } }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            GLSurfaceView(context).apply {
                setEGLContextClientVersion(2)
                preserveEGLContextOnPause = true
                holder.setFixedSize(SURFACE_WIDTH, SURFACE_HEIGHT)
                setRenderer(renderer)
                renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            }.also { view[0] = it }
        },
    )
}

private const val SURFACE_WIDTH = 960
private const val SURFACE_HEIGHT = 540
