package com.zonik.app.ui.tv

import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import androidx.compose.ui.graphics.Color
import com.zonik.app.data.DebugLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Draws the [DemoEffect]s on the GL thread.
 *
 * The effects are compiled in the background ([ShaderCompiler]), the one asked for first; a
 * switch to one that is not ready yet waits for it. Setting [effect] wipes from the current one to
 * it, each pixel one effect's, because blending two would double the GPU's work. The Journey never
 * wipes: one scene turns into the next by distance ([WorldPass]), both drawn a little smaller.
 *
 * Everything the UI hands over — the latest audio pulse, the beat clock, the cover and its
 * colours — goes through volatile fields and is picked up at the start of the next frame, so
 * the music never causes a recomposition and the GL thread never waits on the main thread.
 *
 * The audio arrives about 20 times a second. Drawing it as it lands makes the visuals step;
 * instead each frame eases toward the latest capture, which is what makes the motion glide.
 */
class DemoRenderer(initial: DemoEffect) : GLSurfaceView.Renderer {

    @Volatile var effect: DemoEffect = initial
    /** The worlds the Journey flies through (the switched-on ones, or all). */
    @Volatile var journeyWorlds: List<DemoEffect> = JOURNEY_WORLDS
    /** The interlude scenes that are switched on (JourneySequencer.interludes). */
    @Volatile var journeyInterludes: List<DemoEffect> = JOURNEY_INTERLUDES
    /** This track's colours, density, speed and world order for the Journey worlds. */
    @Volatile var journeyLook: JourneyLook = JourneyLook()
    /** The track's lyrics, for the flying words (LyricsShow); picked up on the GL thread. */
    @Volatile var lyrics: TrackLyrics? = null
        set(v) { field = v; lyricsChanged = true }
    @Volatile private var lyricsChanged = true
    @Volatile private var playPos = 0L
    @Volatile private var playAt = 0L
    @Volatile private var playing = false

    /** The playback position [positionMs] as heard at wall-clock [atMs]. */
    fun setPlayback(positionMs: Long, atMs: Long, isPlaying: Boolean) {
        playPos = positionMs
        playAt = atMs
        playing = isPlaying
    }

    /** Hex flip world: turns made (mod 2), the current turn's progress, and when the next is due. */
    private var hexTurns = 0
    private var hexProgress = 0.999f
    private var hexLastBlock = Long.MIN_VALUE
    private var hexKicksAtTurn = 0
    private val lyricsShow = LyricsShow()
    private var lyricProgram: Program? = null
    private var lyricTexture = 0
    private var lyricAspect = 4f
    private var lyricX = 0f
    private var lyricY = 0f
    private var lyricSize = 0.2f

    /** The viewer's Journey options (time per world, speed, rings, fish, world order). */
    @Volatile var journeyOptions: JourneyOptions = JourneyOptions()
    /** The viewer's more and less votes, and the track's own number for who sits a track out. */
    @Volatile var votes: Map<String, Int> = emptyMap()
    @Volatile private var moveOnDue = false
    /** The effect or world on screen (the one arriving, during a switch). */
    @Volatile var shown: DemoEffect = initial
        private set

    /** Leaves the Journey's current world on the next beat. */
    fun moveOn() { moveOnDue = true }

    /** Album covers four to a row for the Cover tunnel, and how many of the sixteen are filled. */
    fun setCoverWall(bitmap: Bitmap?, count: Int) {
        wall = bitmap
        wallCount = if (bitmap == null) 0 else count
        wallDue = true
    }
    @Volatile private var wall: Bitmap? = null
    @Volatile private var wallCount = 0
    @Volatile private var wallDue = false
    private var wallTexture = 0
    /** How many covers the uploaded texture holds; 0 until there is one. */
    private var wallShown = 0

    /** Motion trails on every effect: each frame is laid over a faded copy of the last. */
    @Volatile var trails: Boolean = false
    @Volatile private var pendingTitle: android.graphics.Bitmap? = null
    /** Kept so a recreated GL context can draw the title again. */
    @Volatile private var titleText = ""
    /** A fixed wipe kind, or -1 to move through them. */
    @Volatile var transitionStyle: Int = -1
    /** How long a switch between effects takes; set from the TV Visualizer page. */
    @Volatile var transitionSec: Float = 1.6f
    /**
     * Where the effects' colours come from: "ALBUM" (the cover's palette), "RANDOM" (a fresh
     * vivid palette at every effect change), "CYCLE" (a vivid palette turning slowly round the
     * colour wheel) or "MIXED" (one of those three, picked at random for each effect). The
     * setting's own value, so the view passes it straight through.
     */
    @Volatile var colorMode: String = "ALBUM"
    private val cyclePalette = FloatArray(9)

    /** The colours one effect on screen is wearing: its resolved mode and, for RANDOM, its palette. */
    private class Look(val mode: String, val random: FloatArray, val journey: JourneyLook = JourneyLook())
    private var lookCurrent = Look("ALBUM", randomVividPalette())
    private var lookNext = lookCurrent
    /** Set while drawing the incoming effect of a transition, so it gets [lookNext]. */
    private var drawingIncoming = false

    /** The look for the world coming up: a chorus's is drawn from the song alone, so it returns the same. */
    private fun newLook(): Look {
        // Mixed never picks the mode on screen again, so every change visibly changes colour.
        val mode = if (colorMode == "MIXED") {
            LOOK_MODES.filter { it != lookCurrent.mode }.random()
        } else {
            colorMode
        }
        // The track's Journey look rides with the effect's look, so a track change takes it up
        // at the next portal instead of popping the walls mid-flight. Each world also gets a
        // fresh style and its own turn round the palette (a hue offset), so even with the
        // album's colours every world change brings a new colour theme.
        val r = if (song.inChorus) kotlin.random.Random(journeyLook.order) else kotlin.random.Random
        return Look(
            mode, randomVividPalette(),
            journeyLook.copy(
                style = journeyOptions.pickStyle(r), hue = (journeyLook.hue + 0.2f + r.nextFloat() * 0.6f) % 1f,
                sky = journeyOptions.pickSky(r), weather = journeyOptions.pickWeather(r),
            ),
        )
    }
    @Volatile var pulse: AmbientPulse = AmbientPulse()
    @Volatile var beatClock: BeatClock? = null
    @Volatile private var pendingCover: Bitmap? = null
    @Volatile private var palette: FloatArray = paletteOf(DEFAULT_PALETTE)
    /** How much rainbow colorAt() mixes in: none for a colourful cover, some for a grey one. */
    @Volatile private var rainbow: Float = rainbowFor(paletteOf(DEFAULT_PALETTE))

    /** What the walls are made of, kept so a recreated GL context can upload it again. */
    @Volatile private var cover: Bitmap? = null
    @Volatile private var paletteColors: List<Color> = DEFAULT_PALETTE

    fun setCover(bitmap: Bitmap?) {
        cover = bitmap
        pendingCover = bitmap ?: fallbackTexture(paletteColors)
    }

    /**
     * The track title, drawn white on transparent into a texture for the sine scroller. Built
     * here on the caller's thread (a one-line Canvas draw) and uploaded on the GL thread.
     */
    fun setTitle(text: String) {
        titleText = text
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = TITLE_TEXT_PX
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val label = text.ifBlank { "Zonik" }.take(80)
        val width = (paint.measureText(label) + TITLE_TEXT_PX).toInt().coerceIn(64, 4096)
        val height = (TITLE_TEXT_PX * 1.5f).toInt()
        val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(bitmap).drawText(label, TITLE_TEXT_PX / 2f, TITLE_TEXT_PX * 1.1f, paint)
        pendingTitle = bitmap
    }

    fun setPalette(colors: List<Color>) {
        paletteColors = colors
        palette = paletteOf(colors)
        rainbow = rainbowFor(palette)
        // Without a cover the walls are drawn from the palette, so keep them in step.
        if (cover == null) pendingCover = fallbackTexture(colors)
    }

    private class Program(val id: Int, val uniforms: Map<String, Int>, val aPos: Int)

    /** An offscreen colour buffer: a texture and the framebuffer that draws into it. */
    private class Target(val fbo: Int, val tex: Int)

    /**
     * Feedback for one effect on screen: the frame it drew last, and the one it is drawing.
     * Two of these, so a feedback effect sliding in during a transition does not scribble over
     * the one sliding out.
     */
    private class Slot(var prev: Target, var next: Target) {
        fun swap() { val t = prev; prev = next; next = t }
    }

    /**
     * The glow of one effect on screen: its bright parts now and a frame ago (light trails grow
     * out of the last ones), and two buffers to blur them in. Two sets, as for [Slot].
     */
    private class Glow(var prev: Target, var next: Target, val across: Target, val down: Target) {
        fun swap() { val t = prev; prev = next; next = t }
        fun all() = listOf(prev, next, across, down)
    }
    /** The flat effect a Journey world is showing, and the small buffer it is drawn into. */
    private val live = LiveScene()
    private var liveTarget: Target? = null
    private var liveSmall: Target? = null
    private var liveLand: Target? = null
    private var liveFrame = 0
    /** The scene in the ring just now: flying through it cuts straight to it. */
    private var gateScene: DemoEffect? = null
    /** The bend a drop puts in the world. */
    private val bend = WorldBend()
    private var glowProgram: Program? = null
    private var glowCurrent: Glow? = null
    private var glowNext: Glow? = null
    /** Set for the glow's own passes: which step, and this effect's glow is ready for the blit. */
    private var glowStep = 0f
    private var glowReady = false

    /** A drop's freeze and shatter, and the frame it holds. */
    private val shatter = DropShatter()
    /** Verses and choruses. */
    private val song = SongShape()
    private var shatterProgram: Program? = null
    private var frozen: Target? = null
    /** The pieces in flight are drawn at half size: at full size some breaks took the G31 to 12 fps. */
    private var pieces: Target? = null
    private var copyProgram: Program? = null
    /** The kick as drawn: scaled by the intensity, and with no flashing eased into a swell. */
    private var kickSwell = 0f

    private var blit: Program? = null
    private var trailsProgram: Program? = null
    private var groundProgram: Program? = null
    private var scratch: Target? = null
    /** The same for the next world while one turns into the other, and what the last one left. */
    private var scratchNext: Target? = null
    private var mixTarget: Target? = null
    private var wayTarget: Target? = null
    private var mixProgram: Program? = null
    private var blendTex = 0
    private var blendFrom = 0f
    private var blendGlows = false
    private var glowWeight = 1f
    private var slotCurrent: Slot? = null
    private var slotNext: Slot? = null
    /** Scale the blit samples its source at: 0.5 when a halfRes effect filled a quarter of it. */
    private var blitScale = 1f
    private var surfaceWidth = 1
    private var surfaceHeight = 1

    private var waveTexture = 0
    private val waveBytes = ByteBuffer.allocateDirect(WAVEFORM_POINTS)
    private var titleTexture = 0
    private var titleAspect = 4f

    /**
     * The effects compiled so far; filled by [compiler]'s thread. A new map for each surface, so
     * one still compiling for the last surface cannot leave its dead program in this one's.
     */
    @Volatile private var programs = java.util.concurrent.ConcurrentHashMap<DemoEffect, Program>()
    private var compiler: ShaderCompiler? = null
    /** No second GL context to compile in: compile here, as each effect is needed. */
    private var compileHere = false
    /** An effect something is waiting for, compiled before the rest. */
    @Volatile private var wanted: DemoEffect? = null

    /**
     * Worlds without the parts they are not using (LeanShader), by [LeanShader.key], each made
     * when a visit first needs it; and when each was last drawn, so the oldest can go.
     */
    @Volatile private var lean = java.util.concurrent.ConcurrentHashMap<Int, Program>()
    private val leanUsed = HashMap<Int, Long>()
    @Volatile private var leanWanted = -1
    private var blitLean: Program? = null
    private var frameNumber = 0L

    /** Whether [e] can be drawn now; asks for it if not. */
    private fun ready(e: DemoEffect): Boolean {
        if (programs.containsKey(e)) return true
        wanted = e
        compiler?.wake()
        if (compileHere) compileEffect(e, programs)
        return programs.containsKey(e)
    }

    private fun compileEffect(e: DemoEffect, into: MutableMap<DemoEffect, Program>) {
        into[e] = compiled(e, e.fragmentShader)
    }

    private fun compiled(e: DemoEffect, source: String): Program {
        val id = buildProgram(DEMO_VERTEX, source, e)
        // A uniform an effect does not use is compiled out and reports -1; skipped when drawing.
        val locations = UNIFORM_NAMES.associateWith { GLES20.glGetUniformLocation(id, it) }
        val attribute = GLES20.glGetAttribLocation(id, "aPos")
        // Made in one context and used in another: it must be complete before it is handed over.
        GLES20.glFinish()
        return Program(id, locations, attribute)
    }

    /**
     * What the compiler should do next: what is waited for, the small shader of the world on
     * screen, the Journey's worlds, the rest.
     */
    private fun nextToCompile(done: MutableMap<DemoEffect, Program>, small: MutableMap<Int, Program>): (() -> Unit)? {
        wanted?.let { if (!done.containsKey(it)) return { compileEffect(it, done) } }
        val first = current
        if (!done.containsKey(first)) return { compileEffect(first, done) }
        val key = leanWanted
        if (key >= 0 && !small.containsKey(key)) {
            return {
                val e = LeanShader.effectOf(key)
                small[key] = compiled(e, LeanShader.source(e, LeanShader.keepOf(key)))
            }
        }
        return (journeyWorlds.asSequence() + journeyInterludes + DemoEffect.entries)
            .firstOrNull { it != DemoEffect.JOURNEY && !done.containsKey(it) }
            ?.let { e -> { compileEffect(e, done) } }
    }

    /**
     * The world [e]'s shader without what it is not using, or null while something that is only
     * in the full one shows (or until it is compiled). See LeanShader.
     */
    private fun leanFor(e: DemoEffect, wipe: Float, incomingSide: Boolean): Program? {
        if (!e.world || compileHere || wipe >= 0f || pass.mist > 0f) return null
        if (bend.kind != WorldBend.NONE || (!incomingSide && live.gate > 0f && journey.gate > 0f)) return null
        if (JourneyDirector.roomIn(e) && board.showing(travel)) return null
        val look = (if (incomingSide) lookNext else lookCurrent).journey
        val keep = LeanShader.keep(
            weather = JourneyDirector.weatherIn(e, look.weather) != JourneyDirector.WEATHER_NONE,
            style = look.style != 0,
            live = !incomingSide && live.effect != null && (live.sky > 0f || live.end > 0f || live.skin > 0f),
        )
        val key = LeanShader.key(e, keep)
        val small = lean[key]
        if (small == null) {
            if (leanWanted != key) {
                leanWanted = key
                compiler?.wake()
            }
            return null
        }
        leanUsed[key] = frameNumber
        if (lean.size > LEAN_KEPT) {
            lean.keys.minByOrNull { leanUsed[it] ?: Long.MAX_VALUE }?.let { old ->
                lean.remove(old)?.let { GLES20.glDeleteProgram(it.id) }
                leanUsed.remove(old)
                // Asked for again when it is next needed, even if it was the last one asked for.
                if (leanWanted == old) leanWanted = -1
            }
        }
        return small
    }

    /** The pass that puts [e] on the screen: the small one unless a moment or a wipe needs more. */
    private fun scalerFor(e: DemoEffect, wipe: Float): Program? =
        if (wipe < 0f && moments.postKind == 0 && !(e.world && journeyOptions.kickFx)) blitLean ?: blit else blit

    /** The screen is going away: stop compiling. */
    fun release() { compiler?.stop() }

    @Volatile private var current = if (initial == DemoEffect.JOURNEY) JOURNEY_WORLDS.first() else initial

    /** The Journey: which world it is flying to, when the next portal opens, the gate. */
    private val journey = JourneySequencer()
    /** How the Journey hides a change of scene, and its fog's colour and light. */
    private val pass = WorldPass()
    private val passTint = FloatArray(6)
    private var wayProgram: Program? = null
    /** Seconds since the last change of world, for its speed burst. */
    private var sincePortal = 99f
    /** The camera's cruising speed (no kicks, no portal surge), in world units per second. */
    private var cruiseUnits = 0f

    /** How sharp the Journey worlds are drawn; they share one, being much alike in cost. */
    private val worldScale = AdaptiveScale.forWorlds()
    /** The same for every other effect that can be drawn smaller, made when it first shows. */
    private val effectScales = HashMap<DemoEffect, AdaptiveScale?>()
    private var pathTexture = 0
    /** The flight path, turns included; uploaded again whenever it changes. */
    private val path = JourneyPath(PATH_SIZE)
    private var pathUploaded = -1
    private val pathBytes = ByteBuffer.allocateDirect(PATH_SIZE * 4)
    /** Turns, colour steps, look fades, bar energy and banking for the worlds. */
    private val motion = JourneyMotion()
    /** Objects and structures placed along the route. */
    private val landmarks = JourneyLandmarks()
    private val marks = FloatArray(JourneyLandmarks.SLOTS * 8)
    /** How far the camera has flown, in world units; never wraps (landmarks are placed on it). */
    private var travel = 0.0
    /** The worlds' camera, smoothed on the CPU, and its right/up and landmark circles per draw. */
    private val camera = JourneyCamera()
    private val camBasis = FloatArray(6)
    private val markScreen = FloatArray(JourneyLandmarks.SLOTS * 4)
    /** The camera's occasional rolls and barrel rolls. */
    private val roll = JourneyRoll()
    /** The Rollercoaster's rolls. */
    private val coaster = CoasterTrack()
    private val trackData = FloatArray(4)
    /** The Rollercoaster's climb to a drop and its launch. */
    private val coasterDrop = CoasterDrop()
    /** Runs of rings to fly through, on the beat, in every world. */
    private val hoops = JourneyHoops()
    private val hoopData = FloatArray(JourneyHoops.SLOTS * 8)
    /** Fish schools in the worlds that have them, the world they swim in, and their dashes. */
    /** The director's shots, drops and mirror bars, and the camera it films with. */
    private val director = JourneyDirector()
    private val shotCam = JourneyCamera()
    /** The album cover and title billboards, and their uniforms. */
    private val board = JourneyBoard()
    private val boardData = FloatArray(8)
    /** The rain and snow's fall, 0..1, kept on the CPU in full precision. */
    private var rainFall = 0.0
    private var snowFall = 0.0
    /** Short looks over every effect, and the world a glimpse or ghost shows. */
    private val moments = Moments()
    private var momentKind = Moments.NONE
    private var glimpseWorld: DemoEffect? = null
    private val momentRandom = kotlin.random.Random(7)
    private val flock = JourneyFlock()
    private var flockWorld: DemoEffect? = null
    private val flockVerts = FloatArray(JourneyFlock.MAX_VERTICES * JourneyFlock.FLOATS)
    private val flockBuffer: FloatBuffer = ByteBuffer.allocateDirect(flockVerts.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var flockProgram: Program? = null
    private var flockShape = -1
    private var flockFish = -1
    /** Set while a world draws into the offscreen buffer, so it leaves its depth in alpha. */
    private var depthOut = false
    /** The worlds' forward speed, eased so it glides instead of lurching on every kick. */
    private var worldSpeedNow = CRUISE
    /** Fade-in from black when the surface first appears. */
    private var fade = 0f

    // The effect being transitioned to, how far along (0..1), which wipe shape, and how long
    // the switch has been waiting for a kick to land on.
    private var next: DemoEffect? = null
    private var transition = 0f
    private var wipeKind = 0
    private var waitedForBeat = 0f
    private var texture = 0
    private lateinit var quad: FloatBuffer
    private var aspect = 16f / 9f

    // Smoothed audio, eased toward [pulse] every frame.
    private var low = 0f
    private var mid = 0f
    private var high = 0f
    private var kick = 0f
    // The light the latest snare and hat left, the hits already seen, and a value per hit.
    private var snare = 0f
    private var hat = 0f
    private var snareSeed = 0f
    private var hatSeed = 0f
    private var snaresSeen = 0
    private var hatsSeen = 0
    private var snaresLogged = 0
    private var hatsLogged = 0
    private var looksLogged = 0
    private var lastOnset = 0f

    // Motion integrators. Wrapped into 0..2 (the mirrored texture's period) so precision holds
    // however long the screen is up.
    private var phase = 0f
    private var spin = 0f
    private var time = 0f
    private var clock = 0.0

    // The Mandelbrot dive: the target, how far it has dived (e-folds of magnification, which
    // grows without end), and the view that works out to once looped — see [advanceDive].
    private var zoomTarget: MandelTarget = MandelbrotTargets.random()
    private var zoomDepth = 0.0
    private var zoomScale = MANDEL_START_SCALE
    private var zoomTurn = 0.0
    private var zoomOnScreen = false
    private var zoomSinceTarget = 0f
    private var zoomFlash = 0f
    private var zoomFlashRising = false
    // Series skip for this frame (see [computeSkip]).
    private var skipCount = 0
    private var skipAr = 0.0
    private var skipAi = 0.0
    private var skipZr = 0.0
    private var skipZi = 0.0

    // The spectrum as drawn: eased toward each capture every frame, uploaded as a 64x1 texture.
    // Alpha carries each band's peak, which holds for a moment and then falls, for the
    // peak caps of the LED bars.
    private val spectrum = FloatArray(SPECTRUM_BANDS)
    private val peaks = FloatArray(SPECTRUM_BANDS)
    private val peakHold = FloatArray(SPECTRUM_BANDS)
    private val spectrumBytes = ByteBuffer.allocateDirect(SPECTRUM_BANDS * 2)
    private var spectrumTexture = 0
    /** The voxel flight's heightmap (unit 1), and the spectrum's recent past that shares the unit. */
    private var heightTexture = 0
    private var historyTexture = 0
    private val historyBytes = ByteBuffer.allocateDirect(SPECTRUM_BANDS)
    private var historyHead = 0
    private var historySec = 0f
    private var historyDue = false

    // Shockwave rings: seconds since each was launched by a kick, or -1 when idle.
    private val ringAges = floatArrayOf(-1f, -1f, -1f, -1f)
    private var sinceKick = 0f

    // Where each shockwave ring's kick dropped into the water ripples (x, y per ring, in the
    // same units as `p`).
    private val dropPos = FloatArray(8)

    // The dot tunnel's rings — centre x, y and depth z each — the same for every pixel, so
    // worked out here once a frame rather than per pixel in the shader.
    private val tunnelRings = FloatArray(27)

    // Kicks counted so the kaleidoscope can change its wedge count every few bars.
    private var kickCount = 0
    /** Kicks since the last fps line, so a log shows whether the music is actually landing. */
    private var kicksLogged = 0
    /** The effect last counted as shown in [TvEffectStats]. */
    private var statsShown: DemoEffect? = null
    private val balls = FloatArray(15)

    private var lastFrameNs = 0L
    private var fpsWindowStartNs = 0L
    private var fpsFrames = 0

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        compiler?.stop()
        val mine = java.util.concurrent.ConcurrentHashMap<DemoEffect, Program>()
        programs = mine
        val small = java.util.concurrent.ConcurrentHashMap<Int, Program>()
        lean = small
        leanUsed.clear()
        leanWanted = -1
        val c = ShaderCompiler { nextToCompile(mine, small) }
        compileHere = !c.start()
        compiler = c.takeIf { !compileHere }
        blit = buildPass(BLIT_FRAGMENT)
        blitLean = buildPass(LeanShader.blit)
        trailsProgram = buildPass(TRAILS_FRAGMENT)
        groundProgram = buildPass(GROUND_FRAGMENT)
        lyricProgram = buildPass(LYRIC_FRAGMENT)
        glowProgram = buildPass(GLOW_FRAGMENT)
        shatterProgram = buildPass(SHATTER_FRAGMENT)
        copyProgram = buildPass(COPY_FRAGMENT)
        wayProgram = buildPass(WAY_FRAGMENT)
        mixProgram = buildPass(MIX_FRAGMENT)
        flockProgram = buildPass(FLOCK_FRAGMENT, FLOCK_VERTEX).also {
            flockShape = GLES20.glGetAttribLocation(it.id, "aShape")
            flockFish = GLES20.glGetAttribLocation(it.id, "aFish")
        }
        // Buffers belonged to the old context; onSurfaceChanged makes new ones.
        scratch = null
        scratchNext = null
        mixTarget = null
        wayTarget = null
        slotCurrent = null
        slotNext = null
        glowCurrent = null
        glowNext = null
        frozen = null
        pieces = null
        liveTarget = null
        liveSmall = null
        liveLand = null
        wallTexture = 0
        wallShown = 0
        wallDue = wall != null

        fade = 0f
        next = null

        quad = ByteBuffer.allocateDirect(QUAD.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(QUAD); position(0) }

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        // Mirrored, so the cover's left edge meets its own left edge on the tunnel wall rather
        // than a hard seam where it wraps. No mipmaps: at the vanishing point they would jump a
        // level along the atan seam and draw a line, and the fog hides the shimmer anyway.
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_MIRRORED_REPEAT)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_MIRRORED_REPEAT)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        uploadHeightmap()
        uploadPath()

        waveTexture = makeTexture(GLES20.GL_NEAREST)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, WAVEFORM_POINTS, 1, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null
        )
        titleTexture = makeTexture(GLES20.GL_LINEAR)
        lyricTexture = makeTexture(GLES20.GL_LINEAR)
        lyricsChanged = true
        setTitle(titleText)

        GLES20.glGenTextures(1, ids, 0)
        spectrumTexture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, spectrumTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA, SPECTRUM_BANDS, 1, 0,
            GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, null
        )

        // The spectrum's recent past: one row of bands every HISTORY_STEP_SEC, a ring of rows.
        GLES20.glGenTextures(1, ids, 0)
        historyTexture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, historyTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, SPECTRUM_BANDS, HISTORY_ROWS, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.allocateDirect(SPECTRUM_BANDS * HISTORY_ROWS)
        )
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        // A new EGL context has lost any texture uploaded to the old one.
        pendingCover = cover ?: fallbackTexture(paletteColors)

        lastFrameNs = 0L
        fpsWindowStartNs = 0L
        fpsFrames = 0
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        aspect = width.toFloat() / height.coerceAtLeast(1)
        surfaceWidth = width.coerceAtLeast(1)
        surfaceHeight = height.coerceAtLeast(1)
        listOfNotNull(scratch, scratchNext, mixTarget, wayTarget, slotCurrent?.prev, slotCurrent?.next, slotNext?.prev, slotNext?.next)
            .forEach { deleteTarget(it) }
        (glowCurrent?.all().orEmpty() + glowNext?.all().orEmpty() + listOfNotNull(frozen, liveTarget, liveSmall, liveLand)).forEach { deleteTarget(it) }
        // RGBA: a Journey world leaves its depth in alpha there for the fish (FLOCK_FRAGMENT).
        scratch = makeTarget(alpha = true)
        scratchNext = makeTarget(alpha = true)
        mixTarget = makeTarget()
        wayTarget = makeTarget(alpha = true, width = surfaceWidth / WAY_SMALLER, height = surfaceHeight / WAY_SMALLER)
        slotCurrent = Slot(makeTarget(), makeTarget())
        slotNext = Slot(makeTarget(), makeTarget())
        glowCurrent = makeGlowSet()
        glowNext = makeGlowSet()
        frozen = makeTarget()
        pieces?.let { deleteTarget(it) }
        pieces = makeTarget(alpha = true, width = surfaceWidth / 2, height = surfaceHeight / 2)
        liveTarget = makeTarget(width = LiveScene.WIDTH, height = LiveScene.HEIGHT)
        liveSmall = makeTarget(width = LiveScene.SMALL_WIDTH, height = LiveScene.SMALL_HEIGHT)
        liveLand = makeTarget(alpha = true, width = LiveScene.LAND_WIDTH, height = LiveScene.LAND_HEIGHT)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    /** A CLAMP texture bound on the current unit, left bound for the caller to fill. */
    private fun makeTexture(filter: Int): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        return ids[0]
    }

    private fun glowTarget() = makeTarget(width = GLOW_W, height = GLOW_H)
    private fun makeGlowSet() = Glow(glowTarget(), glowTarget(), glowTarget(), glowTarget())

    /** An offscreen buffer, the surface's size unless told, cleared to black. */
    private fun makeTarget(alpha: Boolean = false, width: Int = surfaceWidth, height: Int = surfaceHeight): Target {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE7)
        val tex = makeTexture(GLES20.GL_LINEAR)
        val format = if (alpha) GLES20.GL_RGBA else GLES20.GL_RGB
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, format, width, height, 0,
            format, GLES20.GL_UNSIGNED_BYTE, null
        )
        val ids = IntArray(1)
        GLES20.glGenFramebuffers(1, ids, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ids[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0
        )
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            DebugLog.w("DemoRenderer", "Offscreen buffer incomplete; feedback effects will not draw")
        }
        clearTarget(Target(ids[0], tex))
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        return Target(ids[0], tex)
    }

    private fun clearTarget(t: Target) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, t.fbo)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    private fun deleteTarget(t: Target) {
        GLES20.glDeleteFramebuffers(1, intArrayOf(t.fbo), 0)
        GLES20.glDeleteTextures(1, intArrayOf(t.tex), 0)
    }

    private fun buildPass(fragment: String, vertex: String = DEMO_VERTEX): Program {
        val id = buildProgram(vertex, fragment, DemoEffect.TUNNEL)
        return Program(
            id,
            (UNIFORM_NAMES + listOf("uBlit", "uCur", "uGlow", "uGlowStep", "uShatter", "uGroundZoom", "uGroundRough")).associateWith { GLES20.glGetUniformLocation(id, it) },
            GLES20.glGetAttribLocation(id, "aPos")
        )
    }

    override fun onDrawFrame(gl: GL10?) {
        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 1f / 60f else ((now - lastFrameNs) / 1e9f).coerceIn(0f, 0.1f)
        lastFrameNs = now
        frameNumber++
        logFps(now)

        if (!ready(current)) {
            // The very first effect is still compiling: black, and no time passes.
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            return
        }
        pendingCover?.let { uploadCover(it) }
        advance(dt)
        uploadSpectrum()
        uploadHistory()
        uploadWave()
        pendingTitle?.let { uploadTitle(it) }
        if (wallDue) uploadWall()

        // Only fades in from black when the surface first appears; switching effects uses a
        // transition instead.
        fade = (fade + dt * FADE_RATE).coerceAtMost(1f)
        if (current.world || next?.world == true) {
            val now = System.currentTimeMillis()
            val camZ = phase * 3.0 * Math.PI
            path.easeHills((next ?: current) == DemoEffect.COASTER, dt)
            coaster.update(travel)
            motion.update(beatClock, now, dt, camZ, cruiseUnits, path, chorus = song.inChorus)
            camera.update(dt, camZ, path)
            landmarks.update(JourneyWorld.of(next ?: current), travel, camZ, cruiseUnits, beatClock, now, dt, path)
            roll.update(dt, beatClock, now)
            val shownNow = next ?: current
            val o = journeyOptions
            director.update(
                dt, beatClock, now, JourneyDirector.roomIn(shownNow), JourneyDirector.craneIn(shownNow),
                shots = o.camera, drops = o.drops, mirrors = o.mirror,
                // The last bar before a change too, so no camera shot is cut short by it.
                busy = journey.gate > 0f || next != null || sincePortal < 1.5f ||
                    (effect == DemoEffect.JOURNEY && journey.msLeft(now) in 0f..JourneySequencer.gateLeadMs(beatClock)),
                low = low, kick = kick, energy = motion.energy, back = JourneyDirector.backIn(shownNow),
            )
            val bent = bend.update(
                dt, (beatClock?.takeIf { it.hasTempo }?.beatMs ?: 500f) / 1000f, dropNow = director.dropAge == 0f,
                kinds = if (o.bends && o.drops && effect == DemoEffect.JOURNEY) WorldBend.kindsFor(journeyInterludes) else emptyList(),
                portal = journey.gate > 0f || next != null || !current.world,
            )
            if (bent) DebugLog.d("DemoRenderer", "${current.name} bends, kind ${bend.kind}")
            if (bend.kind != WorldBend.NONE) director.straight()
            director.apply(camera, shotCam, path, camZ)
            pass.tilt(shotCam)
            board.update(dt, travel, JourneyWorld.of(shownNow).spawn, JourneyDirector.roomIn(shownNow), o.boards, titleText)
            rainFall = (rainFall + dt * 0.55) % 1.0
            snowFall = (snowFall + dt * 0.06) % 1.0
            hoops.forced = journeyOptions.ringPattern
            hoops.update(JourneyWorld.of(next ?: current), travel, camZ, cruiseUnits, beatClock, now, dt, path)
            // Halfway through a blend the last world's fish are gone and the next one's come.
            val shown = if (pass.active && pass.progress < 0.5f) current else next ?: current
            val world = JourneyWorld.of(shown)
            if (world.flock && journeyOptions.fish) {
                if (flockWorld != shown) {
                    flock.reset()
                    flock.jelly = world.jelly
                    flockWorld = shown
                }
                flock.update(dt, travel, camZ, camera.pos[0], camera.pos[1], cruiseUnits, world.far, low, kick, path)
            } else {
                flockWorld = null
            }
            if (path.version != pathUploaded) uploadPathData()
        }
        advanceJourney()
        updateTransition(dt)
        updateLive(dt)
        val o = journeyOptions
        shown = next ?: current
        val caught = shatter.update(
            dt, beatClock, System.currentTimeMillis(), o.shatter && o.drops && fade >= 1f,
            dropNow = shown.world && director.dropAge == 0f, noFlash = o.noFlash,
            // One thing at a time.
            blocked = pass.active,
        )
        // The frame already on screen is gone by now, so the one caught is this one, drawn below.
        advanceLyrics(dt)
        advanceHexFlip(dt)
        moments.update(
            dt, beatClock, System.currentTimeMillis(), low, kick, world = current.world && next == null,
            mode = o.moments, rate = o.momentRate, glimpses = o.glimpses && effect != DemoEffect.JOURNEY, length = o.momentLength,
            noFlash = o.noFlash,
            busy = next != null || journey.gate > 0f || sincePortal < 1.5f,
            avoid = if (bend.busy && current.world) Moments.ALL else Moments.spoiling(next ?: current),
        )
        if (moments.kind != momentKind) {
            momentKind = moments.kind
            // A glimpse or ghost shows another world that is switched on.
            glimpseWorld = if (momentKind == Moments.GLIMPSE || momentKind == Moments.GHOST) {
                journeyWorlds.filter { it != current }.let { if (it.isEmpty()) null else it[(moments.param * it.size).toInt().coerceIn(0, it.size - 1)] }
            } else null
        }

        drawLive()
        val incoming = next
        if (current != statsShown) {
            statsShown = current
            TvEffectStats.shown(current)
        }
        val other = glimpseWorld
        val reveal = moments.reveal
        if (incoming == null && other != null && current.world && reveal > 0.01f && ready(other)) {
            // A glimpse of another world through an iris that opens and closes again, or a
            // ghost of it dissolved in: drawn the way a transition is, each pixel one world's.
            // The resolution is left alone meanwhile; the second world can cost more.
            TvEffectStats.frame(current, dt)
            val kindBefore = wipeKind
            wipeKind = if (moments.kind == Moments.GHOST) GHOST_WIPE else WIPE_IRIS
            draw(current, wipe = reveal, incomingSide = false)
            draw(other, wipe = reveal, incomingSide = true)
            wipeKind = kindBefore
        } else if (incoming == null) {
            TvEffectStats.frame(current, dt)
            scaleOf(current)?.let { sharpness ->
                val slow = sharpness.frame(dt)
                if (slow > 0f) DebugLog.d("DemoRenderer", "${current.name} %.1f fps: scale -> %.2f".format(slow, sharpness.value))
            }
            draw(current, wipe = -1f, incomingSide = false)
        } else if (pass.active) {
            // Both whole, mixed by distance (blendSide).
            // Each is drawn a little smaller meanwhile, or this would halve the frame rate.
            draw(current, wipe = -1f, incomingSide = false)
            draw(incoming, wipe = -1f, incomingSide = true)
        } else {
            // Each pixel belongs to exactly one of the two effects, so a transition costs the
            // same as a single effect — a crossfade would draw both everywhere and halve the
            // frame rate on the Chromecast for its whole length.
            draw(current, wipe = transition, incomingSide = false)
            draw(incoming, wipe = transition, incomingSide = true)
        }
        if (pass.visible) drawPass()
        if (caught) {
            catchFrame()
            DebugLog.d("DemoRenderer", "Drop break ${shatter.kind}")
        }
        if (shatter.active) drawShatter()
        // The flying words over everything.
        drawLyrics()
    }

    /**
     * Starts a transition when [effect] changes, and runs it. The start waits for the next kick
     * (up to [BEAT_WAIT_SEC]) so the change lands on the music rather than at an arbitrary
     * moment.
     */
    private fun updateTransition(dt: Float) {
        val incoming = next
        if (incoming != null) {
            val done = if (pass.active) pass.update(dt) else {
                transition += dt / transitionSec.coerceAtLeast(0.1f)
                transition >= 1f
            }
            if (done) {
                pass.end()
                current = incoming
                lookCurrent = lookNext
                next = null
                // The incoming effect's feedback becomes the current one's.
                val slotDone = slotNext
                slotNext = slotCurrent
                slotCurrent = slotDone
                val glowDone = glowNext
                glowNext = glowCurrent
                glowCurrent = glowDone
                DebugLog.d("DemoRenderer", "Effect -> ${current.name}")
            }
            return
        }
        val requested = if (effect == DemoEffect.JOURNEY) journey.world ?: current else effect
        // In the Journey, and between two worlds anywhere, one turns into the other (WorldPass).
        val inJourney = effect == DemoEffect.JOURNEY
        val flown = requested != current && requested != gateScene &&
            (inJourney || (current.world && requested.world))
        if (flown) {
            if (!ready(requested)) return
            if (shatter.active && kotlin.random.Random.nextBoolean()) {
                // A drop the picture breaks on: the next world is behind the pieces.
                current = requested
                lookCurrent = newLook()
                lookNext = lookCurrent
                arrive()
                DebugLog.d("DemoRenderer", "Effect -> ${current.name}, behind the break")
            } else {
                startBlend(requested)
            }
            return
        }
        if (requested == current) {
            waitedForBeat = 0f
            return
        }
        if (!ready(requested)) return
        if (requested == gateScene) {
            // Through the ring: the scene already fills the screen, in these colours.
            gateScene = null
            current = requested
            arrive()
            DebugLog.d("DemoRenderer", "Effect -> ${current.name}, through the ring")
            return
        }
        waitedForBeat += dt
        if (kick > 0.9f || waitedForBeat >= BEAT_WAIT_SEC || fade < 1f) {
            next = requested
            transition = 0f
            lookNext = newLook()
            waitedForBeat = 0f
            // A feedback effect coming in starts from black, not from the last one's leftovers.
            slotNext?.let { clearTarget(it.prev); clearTarget(it.next) }
            glowNext?.let { clearTarget(it.prev) }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            val style = transitionStyle
            // "Mixed" picks at random, never the same wipe twice running.
            wipeKind = when {
                style in 0 until WIPE_KINDS -> style
                else -> (wipeKind + 1 + kotlin.random.Random.nextInt(WIPE_KINDS - 1)) % WIPE_KINDS
            }
        }
    }

    /** A new scene is on screen, without a wipe: nothing of the last one's glow or trails stays. */
    private fun arrive() {
        sincePortal = 0f
        waitedForBeat = 0f
        glowCurrent?.let { clearTarget(it.prev) }
        slotCurrent?.let { clearTarget(it.prev); clearTarget(it.next) }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
    }

    /** Starts turning the scene on screen into [requested] (WorldPass), over about two bars. */
    private fun startBlend(requested: DemoEffect) {
        next = requested
        transition = 0f
        lookNext = newLook()
        waitedForBeat = 0f
        slotNext?.let { clearTarget(it.prev); clearTarget(it.next) }
        glowNext?.let { clearTarget(it.prev) }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val beat = beatClock?.takeIf { it.hasTempo }?.beatMs ?: 450f
        pass.start(
            journeyOptions.portal, flat = !current.world || !requested.world,
            seconds = (beat * WorldPass.BEATS / 1000f).coerceIn(WorldPass.MIN_SEC, WorldPass.MAX_SEC),
        )
        // The cover's second colour, dark, lit from inside by its first.
        val c = if (lookNext.mode == "RANDOM") lookNext.random else palette
        for (k in 0..1) {
            val from = if (k == 0) 3 else 0
            val top = maxOf(c[from], c[from + 1], c[from + 2]).coerceAtLeast(0.15f)
            for (i in 0..2) passTint[k * 3 + i] = (if (k == 0) 0.3f else 0.75f) * (0.85f * c[from + i] / top + 0.15f)
        }
        DebugLog.d("DemoRenderer", "${current.name} blends into ${requested.name}, kind ${pass.kind}")
    }

    /** The pass's touch over the scene just drawn, at a third of the size: all of it is soft. */
    private fun drawPass() {
        val prog = wayProgram ?: return
        val small = wayTarget ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, small.fbo)
        GLES20.glViewport(0, 0, surfaceWidth / WAY_SMALLER, surfaceHeight / WAY_SMALLER)
        drawWith(prog, current, -1f, false, 1f, prevTex = 0, srcTex = 0)
        layPieces(small)
    }

    private fun draw(e: DemoEffect, wipe: Float, incomingSide: Boolean) {
        drawingIncoming = incomingSide
        val prog = programs[e] ?: return
        val slot = if (incomingSide) slotNext else slotCurrent
        // Both sides of a blend are kept until they are mixed (blendSide), so each has a buffer.
        val blending = pass.active && next != null
        val buffer = if (blending && incomingSide) scratchNext else scratch
        val scaler = scalerFor(e, wipe)
        val trailsPass = trailsProgram
        val trailed = trails || e.trails
        val own = scaleOf(e)?.value ?: if (e.halfRes) 0.5f else 1f
        val scale = when {
            !blending -> own
            !e.world -> minOf(own, pass.flatSharpness)
            else -> {
                // Two worlds are drawn at one size.
                val other = (if (incomingSide) current else next)?.takeIf { it.world }?.let { scaleOf(it)?.value }
                minOf(own, other ?: own) * pass.sharpness
            }
        }
        if ((e.halfRes || scale < 1f) && !e.feedback && !trailed && buffer != null && scaler != null) {
            // Into the lower-left corner of the scratch buffer, then scaled up by the blit:
            // a quarter of the pixels, or whatever this box can draw in time.
            val w = (surfaceWidth * scale).roundToInt().coerceAtLeast(1)
            val h = (surfaceHeight * w / surfaceWidth.toFloat()).roundToInt().coerceAtLeast(1)
            // An iris depends only on where a pixel is, not on the buffer's size, so the small
            // pass can skip the pixels the other side of the wipe owns, drawn a little past the
            // edge so the upscale never reaches stale ones. The other wipes use the pixel grid,
            // so their small pass draws everything.
            // Melting is placed the same way, with more room for the bent edge (BLIT_FRAGMENT).
            val margin = if (wipeKind == WIPE_LIQUID) LIQUID_MARGIN else IRIS_MARGIN
            val passWipe = when {
                wipe < 0f || (wipeKind != WIPE_IRIS && wipeKind != WIPE_LIQUID) -> -1f
                incomingSide -> wipe + margin
                else -> wipe - margin
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buffer.fbo)
            GLES20.glViewport(0, 0, w, h)
            depthOut = e.world && (blending || JourneyWorld.of(e).flock)
            drawWith(leanFor(e, passWipe, incomingSide) ?: prog, e, passWipe, incomingSide, 1f, prevTex = 0, srcTex = 0)
            depthOut = false
            blitScale = w / surfaceWidth.toFloat()
            if (blending) {
                blendSide(e, incomingSide, buffer.tex, blitScale, glows = e.halfRes)
                return
            }
            // An effect that is only small because the box is slow looks as it does whole: no glow.
            val glow = if (e.halfRes) makeGlow(e, incomingSide, buffer.tex) else 0
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
            drawWith(scaler, e, wipe, incomingSide, fade, prevTex = glow, srcTex = buffer.tex)
            glowReady = false
            // The fish over the world, before the other side of a transition reuses the buffer.
            // The fish are placed by the straight camera: they are gone while the world is bent.
            if (e.world && e == flockWorld && bend.kind == WorldBend.NONE) drawFlock(e, wipe, incomingSide, buffer.tex)
            blitScale = 1f
            return
        }
        if (!(e.feedback || trailed) || slot == null || buffer == null || scaler == null || trailsPass == null) {
            if ((moments.postKind != 0 || blending) && buffer != null && scaler != null) {
                // A moment's look is drawn by the blit: the frame goes through the scratch
                // buffer at full size while it lasts.
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buffer.fbo)
                drawWith(prog, e, -1f, false, 1f, prevTex = 0, srcTex = 0)
                if (blending) {
                    blendSide(e, incomingSide, buffer.tex, 1f, glows = false)
                    return
                }
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                blitScale = 1f
                // No glow: these have none without the moment either.
                drawWith(scaler, e, wipe, incomingSide, fade, prevTex = 0, srcTex = buffer.tex)
                return
            }
            drawWith(prog, e, wipe, incomingSide, fade, prevTex = 0, srcTex = 0)
            return
        }
        // Offscreen first, whole and unwiped; the blit to the screen applies the wipe and fade.
        if (e.feedback) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, slot.next.fbo)
            drawWith(prog, e, -1f, false, 1f, prevTex = slot.prev.tex, srcTex = 0)
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buffer.fbo)
            // One drawn small still is (lower-left corner); the trails pass scales it up as it
            // lays it over the last frame.
            if (scale < 1f) {
                val w = (surfaceWidth * scale).roundToInt().coerceAtLeast(1)
                val h = (surfaceHeight * w / surfaceWidth.toFloat()).roundToInt().coerceAtLeast(1)
                GLES20.glViewport(0, 0, w, h)
                drawWith(prog, e, -1f, false, 1f, prevTex = 0, srcTex = 0)
                GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
                blitScale = w / surfaceWidth.toFloat()
            } else {
                drawWith(prog, e, -1f, false, 1f, prevTex = 0, srcTex = 0)
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, slot.next.fbo)
            drawWith(trailsPass, e, -1f, false, 1f, prevTex = slot.prev.tex, srcTex = buffer.tex)
            blitScale = 1f
        }
        if (blending) {
            blendSide(e, incomingSide, slot.next.tex, 1f, glows = true)
            slot.swap()
            return
        }
        val glow = makeGlow(e, incomingSide, slot.next.tex)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        drawWith(scaler, e, wipe, incomingSide, fade, prevTex = glow, srcTex = slot.next.tex)
        glowReady = false
        slot.swap()
    }

    /**
     * One side of a blend, drawn whole into [tex] at [scale]. The last scene is only noted; when
     * the next one is there too, the two are mixed by distance (MIX_FRAGMENT) while still small,
     * and go to the screen as one picture with one glow.
     */
    private fun blendSide(e: DemoEffect, incomingSide: Boolean, tex: Int, scale: Float, glows: Boolean) {
        if (!incomingSide) {
            blendTex = tex
            blendFrom = scale
            blendGlows = glows
            blitScale = 1f
            // The next scene may be one drawn whole.
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
            return
        }
        val into = mixTarget ?: return
        val mix = mixProgram ?: return
        val scaler = scalerFor(e, -1f) ?: return
        val size = if (current.world && e.world) scale else pass.flatSharpness
        val w = (surfaceWidth * size).roundToInt().coerceAtLeast(1)
        val h = (surfaceHeight * w / surfaceWidth.toFloat()).roundToInt().coerceAtLeast(1)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, into.fbo)
        GLES20.glViewport(0, 0, w, h)
        blitScale = scale
        drawWith(mix, e, -1f, true, 1f, prevTex = 0, srcTex = tex)
        blitScale = w / surfaceWidth.toFloat()
        // Some flat effects have no glow: it comes and goes with the scene that has.
        glowWeight = (if (blendGlows) 1f - pass.eased else 0f) + (if (glows) pass.eased else 0f)
        val glow = if (glowWeight > 0.01f) makeGlow(e, true, into.tex) else 0
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        drawWith(scaler, e, -1f, true, fade, prevTex = glow, srcTex = into.tex)
        glowReady = false
        glowWeight = 1f
        if (bend.kind == WorldBend.NONE) {
            if (e.world && e == flockWorld) {
                blitScale = scale
                drawFlock(e, -1f, true, tex)
            } else if (current.world && current == flockWorld) {
                blitScale = blendFrom
                drawFlock(current, -1f, false, blendTex)
            }
        }
        blitScale = 1f
    }

    /**
     * Makes the glow of the frame in [sceneTex] (drawn at [blitScale]): its bright parts at
     * [GLOW_W] across, blurred both ways. Returns the texture for the blit, or 0 with the glow off.
     */
    private fun makeGlow(e: DemoEffect, incomingSide: Boolean, sceneTex: Int): Int {
        glowReady = false
        val o = journeyOptions
        val prog = glowProgram ?: return 0
        val g = (if (incomingSide) glowNext else glowCurrent) ?: return 0
        if (o.glow == 0) return 0
        GLES20.glViewport(0, 0, GLOW_W, GLOW_H)
        glowStep = 0f
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, g.next.fbo)
        drawWith(prog, e, -1f, false, 1f, prevTex = g.prev.tex, srcTex = sceneTex)
        glowStep = 1f
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, g.across.fbo)
        drawWith(prog, e, -1f, false, 1f, prevTex = 0, srcTex = g.next.tex)
        glowStep = 2f
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, g.down.fbo)
        drawWith(prog, e, -1f, false, 1f, prevTex = 0, srcTex = g.across.tex)
        g.swap()
        glowReady = true
        return g.down.tex
    }

    /** Copies the finished frame, for the shatter to hold and break. */
    private fun catchFrame() {
        val t = frozen ?: return
        GLES20.glActiveTexture(GLES20.GL_TEXTURE5)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t.tex)
        GLES20.glCopyTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 0, 0, surfaceWidth, surfaceHeight)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /** The caught frame over the live one: whole, then in flying pieces. */
    private fun drawShatter() {
        val prog = shatterProgram ?: return
        val t = frozen ?: return
        if (shatter.progress <= 0f) {
            // Held: the whole picture, sharp.
            drawWith(prog, current, -1f, false, 1f, prevTex = t.tex, srcTex = 0)
            return
        }
        val small = pieces ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, small.fbo)
        GLES20.glViewport(0, 0, surfaceWidth / 2, surfaceHeight / 2)
        drawWith(prog, current, -1f, false, 1f, prevTex = t.tex, srcTex = 0)
        layPieces(small)
    }

    /** Lays what was drawn small over the screen. */
    private fun layPieces(small: Target) {
        val copy = copyProgram ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES20.glUseProgram(copy.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, small.tex)
        copy.uniforms["uCur"]?.let { if (it >= 0) GLES20.glUniform1i(it, 0) }
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glEnableVertexAttribArray(copy.aPos)
        GLES20.glVertexAttribPointer(copy.aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(copy.aPos)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    /** The Cover tunnel's covers, on their own texture; without them it uses the playing cover. */
    private fun uploadWall() {
        wallDue = false
        val b = wall
        if (b == null) { wallShown = 0; return }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE5)
        if (wallTexture == 0) wallTexture = makeTexture(GLES20.GL_LINEAR)
        else GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wallTexture)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        wallShown = wallCount
    }

    /**
     * The fish (JourneyFlock) over world [e], just blitted to the screen from [sceneTex], whose
     * alpha holds the world's depth: additive dashes, with the world's wipe and fade.
     */
    private fun drawFlock(e: DemoEffect, wipe: Float, incomingSide: Boolean, sceneTex: Int) {
        val prog = flockProgram ?: return
        if (flockShape < 0 || flockFish < 0) return
        shotCam.basis(shotRoll(e), camBasis)
        // The world is drawn shifted by uCenter (see drawWith), so the fish are too.
        val drift = clock * 0.1
        val cx = (sin(drift * 3.7) * 0.12).toFloat()
        val cy = (sin(drift * 2.9 + 1.3) * 0.08).toFloat()
        val n = flock.build(flockVerts, travel, shotCam.pos, shotCam.fw, camBasis, aspect, cx, cy, JourneyWorld.of(e).far, 1f, 1.3f * lensNow())
        if (n == 0) return
        flockBuffer.position(0)
        flockBuffer.put(flockVerts, 0, n * JourneyFlock.FLOATS)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
        GLES20.glUseProgram(prog.id)
        prog.uniforms["uFlockStyle"]?.let { if (it >= 0) GLES20.glUniform1f(it, if (flock.jelly) 1f else 0f) }
        // They are light laid over the picture: out in the first half of a blend, in in the second.
        val there = if (pass.active) kotlin.math.abs(2f * pass.progress - 1f) else 1f
        drawWith(prog, e, wipe, incomingSide, fade * there, prevTex = 0, srcTex = sceneTex, flockCount = n)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    /** Hex flip world: a turn every two bars (every eight kicks without a tempo), over 1.3 s. */
    private fun advanceHexFlip(dt: Float) {
        // Held just short of 1, so the shader's last whole turn reads as finished.
        if (hexProgress < 0.999f) hexProgress = (hexProgress + dt / 1.3f).coerceAtMost(0.999f)
        val tempo = beatClock?.takeIf { it.hasTempo }
        val due = if (tempo != null) {
            val block = kotlin.math.floor(tempo.beatAt(System.currentTimeMillis()) / (tempo.beatsPerBar * 2)).toLong()
            (block != hexLastBlock).also { hexLastBlock = block }
        } else {
            kickCount - hexKicksAtTurn >= 8
        }
        if (due && hexProgress >= 0.999f) {
            hexTurns = (hexTurns + 1) % 2
            hexProgress = 0f
            hexKicksAtTurn = kickCount
        }
    }

    /** Times the flying words, and draws a new one into its texture when it starts. */
    private fun advanceLyrics(dt: Float) {
        if (lyricsChanged) {
            lyricsChanged = false
            lyricsShow.setLyrics(lyrics)
        }
        val now = System.currentTimeMillis()
        val pos = if (playAt == 0L) null else playPos + (if (playing) now - playAt else 0L)
        val o = journeyOptions
        if (lyricsShow.update(dt, pos, playing, beatClock, now, o.lyrics, o.lyricRate, o.lyricStyle, o.lyricClean, o.noFlash)) {
            val text = lyricsShow.text ?: return
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = LYRIC_TEXT_PX
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
            }
            val w = (paint.measureText(text) + LYRIC_TEXT_PX * 0.4f).toInt().coerceIn(32, 4096)
            val h = (LYRIC_TEXT_PX * 1.35f).toInt()
            val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(bitmap).drawText(text, LYRIC_TEXT_PX * 0.2f, LYRIC_TEXT_PX * 1.0f, paint)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE5)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lyricTexture)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            bitmap.recycle()
            lyricAspect = w.toFloat() / h
            // Sized to fit the screen's width; placed off centre for the styles that allow it.
            val maxHalf = if (lyricsShow.isLine) 0.13f else 0.2f
            lyricSize = minOf(maxHalf, (aspect * 0.92f) / lyricAspect)
            val r = kotlin.random.Random
            val roomX = (aspect - lyricAspect * lyricSize).coerceAtLeast(0f)
            when (lyricsShow.style) {
                LyricsShow.SLAM, LyricsShow.NEON, LyricsShow.GLITCH, LyricsShow.SPIN, LyricsShow.EXPLODE -> {
                    lyricX = (r.nextFloat() * 2f - 1f) * roomX * 0.7f
                    lyricY = (r.nextFloat() * 2f - 1f) * 0.45f
                }
                else -> { lyricX = 0f; lyricY = 0f }
            }
        }
    }

    /** The flying word over the finished frame, blended with premultiplied alpha. */
    private fun drawLyrics() {
        val prog = lyricProgram ?: return
        if (!lyricsShow.active || lyricTexture == 0) return
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        drawWith(prog, current, -1f, false, 1f, prevTex = lyricTexture, srcTex = 0)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    /** The roll for the director's shot: the crane and side shots keep the horizon level. */
    private fun shotRoll(e: DemoEffect): Float = moments.roll + pass.roll + when (director.shot) {
        JourneyDirector.CRANE, JourneyDirector.SIDE -> 0f
        else -> {
            val to = next
            if (pass.active && to != null && current.world && to.world) {
                // Both worlds are seen from one camera, turning from the last one's roll to the next's.
                val from = journeyRoll(current)
                from + Math.IEEEremainder((journeyRoll(to) - from).toDouble(), 2 * Math.PI).toFloat() * pass.eased
            } else {
                journeyRoll(e)
            }
        }
    }

    /** The director's lens, widened by a hyperspace punch. */
    private fun lensNow(): Float = director.lens * moments.lens * song.lens * pass.lens

    /** The worlds' camera roll: halls and open worlds with a floor bank gently, lattices roll right round. */
    private fun journeyRoll(e: DemoEffect): Float {
        val rollDrift = 0.08f * sin(time * Math.PI * 2.0).toFloat()
        // The Rollercoaster rolls with its rails, and only with them.
        if (e == DemoEffect.COASTER) return coaster.rollAt(travel) + motion.bank
        return if (JourneyWorld.of(e).bankOnly) {
            0.25f * sin(spin * Math.PI).toFloat() + rollDrift + motion.bank + roll.value
        } else {
            (spin * Math.PI).toFloat() + rollDrift + motion.bank + roll.value
        }
    }

    private fun drawWith(
        prog: Program, e: DemoEffect, wipe: Float, incomingSide: Boolean, fadeValue: Float,
        prevTex: Int, srcTex: Int, flockCount: Int = 0,
    ) {
        uniforms = prog.uniforms
        GLES20.glUseProgram(prog.id)
        val drift = clock * 0.1
        u1("uAspect", aspect)
        u2("uCenter", (sin(drift * 3.7) * 0.12).toFloat(), (sin(drift * 2.9 + 1.3) * 0.08).toFloat())
        if (e.floats) {
            // A slow, gentle figure-eight with a second, slower term so the path never quite
            // repeats: about 90 s across and back, and never more than about a sixth of the
            // screen off centre. Wider than tall, since the title and progress sit along the
            // bottom and a framed cover must not drift under them.
            u2(
                "uFloat",
                (sin(clock * 0.07) * 0.3 + sin(clock * 0.029 + 2.0) * 0.05).toFloat(),
                (sin(clock * 0.053 + 1.1) * 0.12).toFloat()
            )
        } else {
            u2("uFloat", 0f, 0f)
        }
        u1("uPhase", phase)
        u1("uSpin", spin)
        u1("uTime", time)
        u1("uFade", fadeValue)
        u1("uWipe", wipe)
        u2("uPx", 1f / surfaceWidth, 1f / surfaceHeight)
        u1("uBlitScale", blitScale)
        u1("uDepthOut", if (depthOut) 1f else 0f)
        u1("uKickFx", if (e.world && journeyOptions.kickFx) 1f else 0f)
        // hexTurns already counts the turn under way, so the one before it plus its progress.
        u1("uFlip", ((hexTurns + 1) % 2) + hexProgress)
        if (lyricsShow.active) {
            uniforms["uLyric"]?.let {
                if (it >= 0) GLES20.glUniform4f(it, lyricsShow.style.toFloat(), lyricsShow.t, lyricsShow.param, if (lyricsShow.isLine) 1f else 0f)
            }
            uniforms["uLyric2"]?.let { if (it >= 0) GLES20.glUniform4f(it, lyricX, lyricY, lyricSize, 0f) }
            u1("uWordAspect", lyricAspect)
        }
        uniforms["uMoment"]?.let {
            if (it >= 0) GLES20.glUniform4f(it, moments.postKind.toFloat(), moments.env, moments.param, momentRandom.nextFloat())
        }
        val look = if (drawingIncoming) lookNext else lookCurrent
        u1("uRainbow", if (look.mode == "ALBUM") rainbow else 0f)
        u1("uTitleAspect", titleAspect)
        u1("uWipeSide", if (incomingSide) 1f else 0f)
        u1("uWipeKind", wipeKind.toFloat())
        if (e == DemoEffect.MANDELBROT) {
            val t = zoomTarget
            uniforms["uZoomCenter"]?.let { if (it >= 0) GLES20.glUniform2f(it, t.cRe.toFloat(), t.cIm.toFloat()) }
            val angle = zoomTurn + spin * Math.PI
            u2("uZoomRot", kotlin.math.cos(angle).toFloat(), kotlin.math.sin(angle).toFloat())
            u1("uZoomScale", zoomScale.toFloat())
            u1("uZoomFlash", if (journeyOptions.noFlash) zoomFlash * 0.25f else zoomFlash)
            u1("uPre", t.preperiod.toFloat())
            u1("uPer", t.period.toFloat())
            val c = t.cycle
            u2("uCyc0", c[0], c[1])
            u2("uCyc1", c.getOrElse(2) { c[0] }, c.getOrElse(3) { c[1] })
            u2("uCyc2", c.getOrElse(4) { c[0] }, c.getOrElse(5) { c[1] })
            u1("uSkip", skipCount.toFloat())
            u2("uA", skipAr.toFloat(), skipAi.toFloat())
            u2("uZ0", skipZr.toFloat(), skipZi.toFloat())
        }
        u1("uSegments", SEGMENTS[(kickCount / KICKS_PER_SEGMENT_CHANGE) % SEGMENTS.size])
        u1("uKicks", (kickCount % 256).toFloat())
        if (e.world) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE7)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pathTexture)
            uniforms["uPath"]?.let { if (it >= 0) GLES20.glUniform1i(it, 7) }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            u1("uPathOn", if (pathTexture != 0) 1f else 0f)
            // The live scene belongs to the world on screen, not to one being arrived in.
            val scene = liveNow()?.takeIf { live.effect != null && !drawingIncoming }
            uniforms["uLiveK"]?.let {
                if (it >= 0) {
                    if (scene == null) GLES20.glUniform4f(it, 0f, 0f, 0f, 0f)
                    else GLES20.glUniform4f(it, live.gate, live.sky, live.end, live.skin)
                }
            }
            if (scene != null) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE6)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, scene.tex)
                uniforms["uLive"]?.let { if (it >= 0) GLES20.glUniform1i(it, 6) }
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            }
            // The gate belongs to the world being left, never the one arrived in.
            u1("uGate", if (drawingIncoming || live.gate <= 0f) 0f else journey.gate)
            u2("uSeed", look.journey.hue, look.journey.density)
            u2("uSong", song.grey, song.light)
            u1("uStyle", look.journey.style.toFloat())
            setJourneyCamera(e)
            uniforms["uMood"]?.let {
                if (it >= 0) GLES20.glUniform4f(it, motion.hue, motion.style, motion.energy, motion.bank)
            }
            uniforms["uHoops"]?.let {
                if (it >= 0) {
                    hoops.pack(hoopData, travel)
                    // Looking back, the rings (placed ahead, crossed along +z) are left out.
                    if (!journeyOptions.rings || director.shot == JourneyDirector.BACK) java.util.Arrays.fill(hoopData, 0f)
                    GLES20.glUniform4fv(it, JourneyHoops.SLOTS * 2, hoopData, 0)
                }
            }
            uniforms["uMarks"]?.let {
                if (it >= 0) {
                    landmarks.pack(marks, travel)
                    GLES20.glUniform4fv(it, JourneyLandmarks.SLOTS * 2, marks, 0)
                }
            }
            // The camera: steady on the CPU, then placed by the director's shot.
            shotCam.basis(shotRoll(e), camBasis)
            val cam = shotCam
            uniforms["uCamRo"]?.let { if (it >= 0) GLES20.glUniform3f(it, cam.pos[0], cam.pos[1], cam.pos[2]) }
            uniforms["uCamFw"]?.let { if (it >= 0) GLES20.glUniform3f(it, cam.fw[0], cam.fw[1], cam.fw[2]) }
            uniforms["uCamRt"]?.let { if (it >= 0) GLES20.glUniform3f(it, camBasis[0], camBasis[1], camBasis[2]) }
            uniforms["uCamUp"]?.let { if (it >= 0) GLES20.glUniform3f(it, camBasis[3], camBasis[4], camBasis[5]) }
            uniforms["uMarkScr"]?.let {
                if (it >= 0) {
                    landmarks.screen(markScreen, travel, cam.pos, cam.fw, camBasis, 1.3f * lensNow())
                    GLES20.glUniform4fv(it, JourneyLandmarks.SLOTS, markScreen, 0)
                }
            }
            u1("uLens", lensNow())
            val wanted = look.journey.weather
            uniforms["uSky"]?.let {
                if (it >= 0) GLES20.glUniform4f(
                    it, ((look.journey.sky + moments.skyShift) % 4).toFloat(), JourneyDirector.weatherIn(e, wanted).toFloat(), 1f,
                    director.mirror.toFloat(),
                )
            }
            uniforms["uTrack"]?.let {
                if (it >= 0) {
                    coaster.pack(trackData, travel)
                    GLES20.glUniform4fv(it, 1, trackData, 0)
                }
            }
            u2("uFall", rainFall.toFloat(), snowFall.toFloat())
            uniforms["uDrop"]?.let {
                if (it >= 0) {
                    if (journeyOptions.drops && journeyOptions.noFlash) GLES20.glUniform4f(it, 0f, director.shock, 0f, 0f)
                    else if (journeyOptions.drops) GLES20.glUniform4f(it, director.flash, director.shock, director.invert, 0f)
                    else GLES20.glUniform4f(it, 0f, 1f, 0f, 0f)
                }
            }
            uniforms["uBend"]?.let { if (it >= 0) GLES20.glUniform4f(it, bend.kind.toFloat(), bend.amount, bend.age, bend.param) }
            uniforms["uHit"]?.let { if (it >= 0) GLES20.glUniform4f(it, snare, hat, snareSeed, hatSeed) }
            uniforms["uBoard"]?.let {
                if (it >= 0) {
                    board.pack(boardData, travel, phase * 3.0 * Math.PI, path)
                    if (!JourneyDirector.roomIn(e)) java.util.Arrays.fill(boardData, 0f)
                    GLES20.glUniform4f(it, boardData[0], boardData[1], boardData[2], boardData[3])
                    uniforms["uBoard2"]?.let { b -> if (b >= 0) GLES20.glUniform4f(b, boardData[4], 0f, 0f, 0f) }
                }
            }
        }
        uniforms["uBalls"]?.let { if (it >= 0) GLES20.glUniform3fv(it, 5, balls, 0) }
        uniforms["uTunnel"]?.let { if (it >= 0) GLES20.glUniform3fv(it, 9, tunnelRings, 0) }
        u1("uTwist", (sin(drift * 1.3) * 0.06).toFloat() + mid * 0.05f)
        val gain = journeyOptions.gain
        u1("uLow", (low * gain).coerceAtMost(1f))
        u1("uMid", (mid * gain).coerceAtMost(1f))
        u1("uHigh", (high * gain).coerceAtMost(1f))
        u1("uKick", ((if (journeyOptions.noFlash) kickSwell else kick) * gain).coerceAtMost(1f))
        uniforms["uGlow"]?.let {
            if (it >= 0) GLES20.glUniform2f(it, if (glowReady) journeyOptions.glowAmount * glowWeight else 0f, if (journeyOptions.flares) FLARES else 0f)
        }
        uniforms["uGlowStep"]?.let {
            if (it >= 0) GLES20.glUniform4f(it, glowStep, if (journeyOptions.lightTrails) LIGHT_TRAILS else 0f, 1f / GLOW_W, 1f / GLOW_H)
        }
        uniforms["uMist"]?.let { if (it >= 0) GLES20.glUniform4f(it, passTint[0], passTint[1], passTint[2], pass.mist) }
        uniforms["uMistGlow"]?.let { if (it >= 0) GLES20.glUniform3f(it, passTint[3], passTint[4], passTint[5]) }
        uniforms["uWay"]?.let { if (it >= 0) GLES20.glUniform4f(it, pass.kind.toFloat(), pass.amount, pass.run, pass.param) }
        u1("uWayOn", WAY_ON)
        uniforms["uBlend"]?.let { if (it >= 0) GLES20.glUniform4f(it, if (current.world && next?.world == true) 0f else 1f, pass.front, blendFrom, pass.progress) }
        uniforms["uFrom"]?.let {
            if (it >= 0) {
                // Unit 7 is the worlds' path, bound again whenever one is drawn.
                GLES20.glActiveTexture(GLES20.GL_TEXTURE7)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, blendTex)
                GLES20.glUniform1i(it, 7)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            }
        }
        uniforms["uShatter"]?.let { if (it >= 0) GLES20.glUniform3f(it, shatter.progress, shatter.param, shatter.kind.toFloat()) }
        u1("uBeat", beatClock?.anticipation(System.currentTimeMillis()) ?: 0f)
        val c = when (look.mode) {
            "RANDOM" -> look.random
            "CYCLE" -> cyclePalette
            else -> palette
        }
        uniforms["uC0"]?.let { GLES20.glUniform3f(it, c[0], c[1], c[2]) }
        uniforms["uC1"]?.let { GLES20.glUniform3f(it, c[3], c[4], c[5]) }
        uniforms["uC2"]?.let { GLES20.glUniform3f(it, c[6], c[7], c[8]) }

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        uniforms["uTex"]?.let { GLES20.glUniform1i(it, 0) }
        uniforms["uSpectrum"]?.let { if (it >= 0) GLES20.glUniform1i(it, 2) }
        uniforms["uWave"]?.let { if (it >= 0) GLES20.glUniform1i(it, 3) }
        uniforms["uHeight"]?.let { if (it >= 0) GLES20.glUniform1i(it, 1) }
        // Unit 1 is the voxel heightmap, or the spectrum's history for the effects that read it.
        if (uniforms["uHistory"]?.let { it >= 0 } == true) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, historyTexture)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            u1("uHistory", historyHead + (historySec / HISTORY_STEP_SEC).coerceIn(0f, 0.999f))
        } else if (uniforms["uHeight"]?.let { it >= 0 } == true) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, heightTexture)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        }
        uniforms["uTitle"]?.let { if (it >= 0) GLES20.glUniform1i(it, 4) }
        val covers = if (prevTex == 0 && uniforms["uCovers"]?.let { it >= 0 } == true) wallTexture.takeIf { wallShown > 0 } ?: 0 else 0
        u1("uCovers", if (covers != 0) wallShown.toFloat() else 0f)
        if (prevTex != 0 || covers != 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE5)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (prevTex != 0) prevTex else covers)
            uniforms["uPrev"]?.let { if (it >= 0) GLES20.glUniform1i(it, 5) }
        }
        if (srcTex != 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE6)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
            uniforms["uBlit"]?.let { if (it >= 0) GLES20.glUniform1i(it, 6) }
            uniforms["uCur"]?.let { if (it >= 0) GLES20.glUniform1i(it, 6) }
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        uniforms["uRings"]?.let { if (it >= 0) GLES20.glUniform4f(it, ringAges[0], ringAges[1], ringAges[2], ringAges[3]) }
        uniforms["uDrops"]?.let { if (it >= 0) GLES20.glUniform2fv(it, 4, dropPos, 0) }

        if (flockCount > 0) {
            // The fish: position, shape and look interleaved, 8 floats a vertex.
            val stride = JourneyFlock.FLOATS * 4
            GLES20.glEnableVertexAttribArray(prog.aPos)
            GLES20.glEnableVertexAttribArray(flockShape)
            GLES20.glEnableVertexAttribArray(flockFish)
            flockBuffer.position(0)
            GLES20.glVertexAttribPointer(prog.aPos, 2, GLES20.GL_FLOAT, false, stride, flockBuffer)
            flockBuffer.position(2)
            GLES20.glVertexAttribPointer(flockShape, 2, GLES20.GL_FLOAT, false, stride, flockBuffer)
            flockBuffer.position(4)
            GLES20.glVertexAttribPointer(flockFish, 4, GLES20.GL_FLOAT, false, stride, flockBuffer)
            flockBuffer.position(0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, flockCount)
            GLES20.glDisableVertexAttribArray(flockShape)
            GLES20.glDisableVertexAttribArray(flockFish)
            GLES20.glDisableVertexAttribArray(prog.aPos)
            return
        }
        GLES20.glEnableVertexAttribArray(prog.aPos)
        GLES20.glVertexAttribPointer(prog.aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(prog.aPos)
    }

    /** Snares and hats since the last frame: each lights up at once and fades. */
    private fun hearDrums(dt: Float) {
        snare *= exp(-dt * SNARE_DECAY)
        hat *= exp(-dt * HAT_DECAY)
        val s = DrumFeed.snares
        val h = DrumFeed.hats
        if (journeyOptions.drums) {
            val soft = (if (journeyOptions.noFlash) 0.35f else 1f) * journeyOptions.gain
            if (s != snaresSeen) {
                // Squared, so what may not have been a snare hardly shows.
                val k = DrumFeed.snareStrength
                snare = maxOf(snare, (k * k * soft).coerceAtMost(1f))
                snareSeed = (snareSeed + 0.618034f) % 1f
            }
            if (h != hatsSeen) {
                hat = maxOf(hat, ((0.3f + 0.7f * DrumFeed.hatStrength) * soft).coerceAtMost(1f))
                hatSeed = (hatSeed + 0.618034f) % 1f
            }
        } else {
            snare = 0f
            hat = 0f
        }
        snaresSeen = s
        hatsSeen = h
    }

    /** Eases the audio toward the latest capture and moves the scene forward by [dt]. */
    private fun advance(dt: Float) {
        var target = pulse
        val grid = beatClock
        // No FFT (permission refused, or the device would not give a capture) but a known
        // tempo: synthesise a kick from the beat grid so the tunnel still moves in time.
        val silent = target.low == 0f && target.mid == 0f && target.high == 0f && target.onset == 0f
        if (silent && grid != null && grid.hasTempo) {
            val sinceBeat = grid.progressAt(System.currentTimeMillis())
            val hit = (1f - sinceBeat).let { it * it * it * it }
            target = AmbientPulse(low = hit * 0.7f, mid = 0.3f, high = 0.2f,
                onset = if (sinceBeat < 0.05f) 1f else 0f)
        }

        low = ease(low, target.low, dt)
        mid = ease(mid, target.mid, dt)
        high = ease(high, target.high, dt)

        // An onset is an event, so trigger on its rising edge and let it decay here at frame
        // rate rather than following the analyser's 20 Hz steps down.
        if (target.onset > 0.9f && lastOnset <= 0.9f) {
            kick = maxOf(kick, 0.5f + 0.5f * target.strength)
            kickCount++
            kicksLogged++
            TvEffectStats.kick(current)
            launchRing()
        }
        lastOnset = target.onset
        hearDrums(dt)
        song.update(dt, beatClock, System.currentTimeMillis(), on = effect == DemoEffect.JOURNEY && journeyOptions.song)
        if (song.hit) DebugLog.d("DemoRenderer", "Chorus")
        kick *= exp(-dt * KICK_DECAY)
        kickSwell += (kick * 0.6f - kickSwell) * (1f - exp(-dt * SWELL_RATE))

        // Bass is the throttle; the kick is a shove.
        // The open sky flies faster: there is room, and the structures are far apart.
        // The open worlds fly faster: there is room, and their landmarks are far apart.
        val worldSpeed = if (current.world) lookCurrent.journey.speed * JourneyWorld.of(current).speed * journeyOptions.speedScale * song.speed else 1f
        var speed = (CRUISE + low * 0.55f + kick * 0.9f) * worldSpeed
        if (current.world) {
            // The worlds glide: bass sets the pace, eased, and kicks show as light, not lurches.
            val target = (CRUISE + low * 0.55f) * worldSpeed
            worldSpeedNow += (target - worldSpeedNow) * (1f - exp(-dt * (if (song.sinceHit < 1f) 5f else 1.5f)))
            speed = worldSpeedNow
        } else {
            worldSpeedNow = speed
        }
        cruiseUnits = (CRUISE + low * 0.55f) * worldSpeed * GATE_UNITS_PER_PHASE
        // A portal is a rush: the camera surges through the gate and settles again.
        sincePortal += dt
        if (sincePortal < PORTAL_BURST_SEC) speed += PORTAL_BURST * sin(Math.PI * sincePortal / PORTAL_BURST_SEC).toFloat()
        // Slower up the Rollercoaster's hills and faster down them.
        if (current == DemoEffect.COASTER) {
            val camZ = phase * 3.0 * Math.PI
            speed *= 1f - 0.4f * path.slopeAt(camZ).coerceIn(-1.2f, 1.2f)
            speed = coasterDrop.update(
                dt, travel, camZ, speed * GATE_UNITS_PER_PHASE,
                beatClock?.takeIf { journeyOptions.drops }?.msToDrop(System.currentTimeMillis(), 0f, CoasterDrop.WINDOW_MS),
                // The director hears drops the grid does not know of; it runs after this, so last frame's.
                dropNow = director.dropAge == 0f,
            ) / GATE_UNITS_PER_PHASE
        } else {
            coasterDrop.reset()
        }
        // Moments: slow motion, a stutter, or a rewind back along the path.
        if (!coasterDrop.climbing) speed *= moments.speedScale
        if (current.world) speed *= pass.speed
        phase = ((phase + speed * dt) % WRAP + WRAP) % WRAP
        travel += speed * dt * GATE_UNITS_PER_PHASE
        spin = (spin + (0.012f + mid * 0.03f) * dt) % WRAP
        time = (time + TIME_RATE * dt) % WRAP
        clock += dt
        moveBalls()
        moveTunnel()
        // The setting changed while nothing was switching: apply it straight away (a MIXED
        // setting keeps whatever the effect on screen already wears).
        if (next == null && colorMode != "MIXED" && lookCurrent.mode != colorMode) {
            lookCurrent = newLook()
            lookNext = lookCurrent
        }
        if (lookCurrent.mode == "CYCLE" || lookNext.mode == "CYCLE") fillCyclePalette()
        advanceSpectrum(target, dt)
        historySec += dt
        if (historySec >= HISTORY_STEP_SEC) {
            historySec = (historySec - HISTORY_STEP_SEC).coerceAtMost(HISTORY_STEP_SEC)
            historyDue = true
        }
        advanceRings(dt)
        advanceDive(dt)
    }

    /**
     * The Mandelbrot dive. Each time the effect comes on screen it picks a fresh random point
     * and dives from the whole set down to [MANDEL_LOOP_SCALE]; from there it loops through one
     * step of the point's self-similarity — the magnification keeps growing, but at the end of
     * each loop the view (scale ÷ |λ|, turned by arg λ) is the picture it started from, so the
     * zoom never ends and the per-pixel work never grows. Every few minutes it cuts to another
     * random point through a white flash, landing on a kick.
     */
    private fun advanceDive(dt: Float) {
        val onScreen = current == DemoEffect.MANDELBROT || next == DemoEffect.MANDELBROT || live.effect == DemoEffect.MANDELBROT
        if (onScreen && !zoomOnScreen) {
            zoomTarget = MandelbrotTargets.random()
            zoomDepth = 0.0
            zoomSinceTarget = 0f
            zoomFlash = 0f
            zoomFlashRising = false
        }
        zoomOnScreen = onScreen
        if (!onScreen) return

        zoomDepth += (0.25f + low * 0.4f + kick * 0.3f) * dt
        zoomSinceTarget += dt
        if (!zoomFlashRising && zoomFlash == 0f && zoomSinceTarget > MANDEL_RETARGET_SEC &&
            (kick > 0.9f || zoomSinceTarget > MANDEL_RETARGET_SEC + BEAT_WAIT_SEC)
        ) {
            zoomFlashRising = true
        }
        if (zoomFlashRising) {
            zoomFlash += dt / 0.12f
            if (zoomFlash >= 1f) {
                // Hidden behind the flash: straight into the new point's loop, no second intro.
                zoomFlash = 1f
                zoomFlashRising = false
                zoomTarget = MandelbrotTargets.random()
                zoomDepth = MANDEL_LOOP_DEPTH
                zoomSinceTarget = 0f
            }
        } else {
            zoomFlash = (zoomFlash - dt / 0.6f).coerceAtLeast(0f)
        }

        if (zoomDepth <= MANDEL_LOOP_DEPTH) {
            zoomScale = MANDEL_START_SCALE * exp(-zoomDepth)
            zoomTurn = 0.0
        } else {
            val loops = (zoomDepth - MANDEL_LOOP_DEPTH) / kotlin.math.ln(zoomTarget.lambdaMag)
            val u = loops - kotlin.math.floor(loops)
            zoomScale = MANDEL_LOOP_SCALE * Math.pow(zoomTarget.lambdaMag, -u)
            zoomTurn = -u * zoomTarget.lambdaArg
        }
        computeSkip()
    }

    /**
     * Series approximation. While a pixel's difference from the reference orbit is tiny it grows
     * almost linearly — ε_n ≈ A_n·δ + B_n·δ², with A_{n+1} = 2·Z_n·A_n + 1 and
     * B_{n+1} = 2·Z_n·B_n + A_n², the same for every pixel — so run those iterations once here
     * and let the shader start from ε = A·δ. Stops as soon as the dropped B·δ² term could reach
     * [SKIP_TOLERANCE] of A·δ anywhere on screen. (Bounding |A·δ| itself instead is far too
     * strict: A grows by |λ| per cycle, and it stopped the skip after four steps.)
     */
    private fun computeSkip() {
        val t = zoomTarget
        // The farthest a pixel's δ reaches: the screen corner plus the centre wander.
        val maxDelta = zoomScale * (kotlin.math.hypot(aspect.toDouble(), 1.0) + 0.2)
        var zr = 0.0; var zi = 0.0
        var ar = 0.0; var ai = 0.0
        var br = 0.0; var bi = 0.0
        var n = 0
        while (n < MAX_SKIP) {
            val nar = 2 * (zr * ar - zi * ai) + 1
            val nai = 2 * (zr * ai + zi * ar)
            val nbr = 2 * (zr * br - zi * bi) + (ar * ar - ai * ai)
            val nbi = 2 * (zr * bi + zi * br) + 2 * ar * ai
            if (kotlin.math.hypot(nbr, nbi) * maxDelta > SKIP_TOLERANCE * kotlin.math.hypot(nar, nai)) break
            val next = n + 1
            val nzr: Double
            val nzi: Double
            if (next < t.preperiod) {
                nzr = zr * zr - zi * zi + t.cRe
                nzi = 2 * zr * zi + t.cIm
            } else {
                val j = (next - t.preperiod) % t.period
                nzr = t.cycle[j * 2].toDouble()
                nzi = t.cycle[j * 2 + 1].toDouble()
            }
            ar = nar; ai = nai; br = nbr; bi = nbi; zr = nzr; zi = nzi
            n = next
        }
        skipCount = n; skipAr = ar; skipAi = ai; skipZr = zr; skipZi = zi
    }

    /**
     * Eases the drawn spectrum toward the latest capture. With no capture at all there is still
     * something to draw: the three smoothed bands spread across the 64, with a slow ripple so
     * the bars are not a flat shelf.
     */
    private fun advanceSpectrum(target: AmbientPulse, dt: Float) {
        val captured = target.spectrum
        for (i in 0 until SPECTRUM_BANDS) {
            val goal = if (captured != null && captured.size == SPECTRUM_BANDS) {
                captured[i]
            } else {
                val t = i / (SPECTRUM_BANDS - 1f)
                val level = when {
                    t < 0.33f -> low
                    t < 0.7f -> mid
                    else -> high
                }
                (level * (0.6f + 0.4f * sin(i * 0.9f + clock.toFloat() * 3f))).coerceIn(0f, 1f)
            }
            spectrum[i] = ease(spectrum[i], goal, dt)
            if (spectrum[i] >= peaks[i]) {
                peaks[i] = spectrum[i]
                peakHold[i] = PEAK_HOLD_SEC
            } else if (peakHold[i] > 0f) {
                peakHold[i] -= dt
            } else {
                peaks[i] = maxOf(peaks[i] - PEAK_FALL_RATE * dt, spectrum[i])
            }
        }
    }

    /** Ages the shockwave rings; with no kicks for a while, launches one anyway. */
    private fun advanceRings(dt: Float) {
        sinceKick += dt
        if (sinceKick > RING_IDLE_SEC) launchRing()
        for (i in ringAges.indices) {
            if (ringAges[i] < 0f) continue
            ringAges[i] += dt
            if (ringAges[i] > RING_LIFE_SEC) ringAges[i] = -1f
        }
    }

    private fun launchRing() {
        sinceKick = 0f
        // Reuse an idle slot, else the oldest ring.
        var slot = ringAges.indexOfFirst { it < 0f }
        if (slot < 0) slot = ringAges.indices.maxBy { ringAges[it] }
        ringAges[slot] = 0f
        dropPos[slot * 2] = (kotlin.random.Random.nextFloat() * 2f - 1f) * aspect * 0.75f
        dropPos[slot * 2 + 1] = (kotlin.random.Random.nextFloat() * 2f - 1f) * 0.75f
    }

    /**
     * The latest captured waveform; without a capture, a sine shaped by the three bands so the
     * scope still breathes with the tempo grid.
     */
    private fun uploadWave() {
        val captured = pulse.waveform
        waveBytes.position(0)
        for (i in 0 until WAVEFORM_POINTS) {
            val v = if (captured != null && captured.size == WAVEFORM_POINTS) captured[i]
            else 0.5f + 0.35f * (low * sin(i * 0.15f + clock.toFloat() * 6f) +
                0.5f * mid * sin(i * 0.61f - clock.toFloat() * 9f)) / 1.5f
            waveBytes.put((v.coerceIn(0f, 1f) * 255f).toInt().toByte())
        }
        waveBytes.position(0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, waveTexture)
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, 0, 0, WAVEFORM_POINTS, 1,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, waveBytes
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /**
     * The voxel landscape's terrain, built once: a tileable heightmap from sines whose
     * frequencies are whole numbers over the tile, so it repeats seamlessly in both directions.
     * Kept bound on texture unit 1, which nothing else uses. Sampling it costs the shader one
     * texture read per step where evaluating the sines cost six.
     */
    /**
     * Where the camera is along a Journey world, worked out here in full precision because
     * the shader may have only 16-bit floats (see JOURNEY_BODY): the camera's z as a fraction
     * of the 6π wrap, 3·z and 4·z wrapped to 2π (the sheets' and the rings' phase), z within the
     * world's cell, and which cell, modulo the world's cell count.
     */
    private fun setJourneyCamera(e: DemoEffect) {
        val z = phase * 3.0 * Math.PI
        val tau = 2.0 * Math.PI
        val w = JourneyWorld.of(e)
        val cell = w.cell
        val cells = w.cells
        fun wrap(x: Double, m: Double) = ((x % m) + m) % m
        uniforms["uCam"]?.let {
            if (it >= 0) GLES20.glUniform4f(
                it,
                wrap(z / (6.0 * Math.PI), 1.0).toFloat(),
                wrap(3.0 * z, tau).toFloat(),
                wrap(4.0 * z, tau).toFloat(),
                wrap(z, cell).toFloat(),
            )
        }
        u1("uCell", wrap(kotlin.math.floor(z / cell), cells).toFloat())
    }

    /** Runs the Journey's sequencer while the Journey effect is up; see [JourneySequencer]. */
    private fun advanceJourney() {
        if (effect != DemoEffect.JOURNEY) {
            journey.reset()
            return
        }
        journey.lengthScale = journeyOptions.lengthScale
        journey.sceneLength = journeyOptions.sceneLength
        journey.followSong = journeyOptions.song
        journey.votes = votes
        journey.voteSeed = journeyLook.order
        if (moveOnDue) journey.moveOn()
        moveOnDue = false
        journey.showsInGate = { it.live && programs.containsKey(it) }
        journey.interludes = when {
            !journeyOptions.interludes -> emptyList()
            journeyOptions.noFlash -> journeyInterludes - FLASHING_EFFECTS
            else -> journeyInterludes
        }
        journey.update(
            current, journeyWorlds, if (journeyOptions.shuffle) journeyLook.order else JourneySequencer.FIXED_ORDER,
            beatClock, System.currentTimeMillis(),
            kick, cruiseUnits, transitioning = next != null,
        )
    }

    /** What the world on screen shows of a flat effect this frame; see [LiveScene]. */
    private fun updateLive(dt: Float) {
        gateScene = null
        // Through a portal the world left keeps what it had; one arrived in starts afresh.
        if (next != null && current.world) return
        if (!current.world || effect != DemoEffect.JOURNEY) {
            live.clear()
            return
        }
        val before = live.effect
        val o = journeyOptions
        val on = if (o.noFlash) journeyInterludes - FLASHING_EFFECTS else journeyInterludes
        val coming = journey.nextScene?.takeIf { it.live }
        live.update(
            dt, current, coming, journey.msLeft(System.currentTimeMillis()), gateUp = journey.gate > 0f,
            skies = if (o.skies) on.filter { it in LiveScene.SKY_SCENES && it.live } else emptyList(),
            skins = if (o.skins) on.filter { it in LiveScene.SKIN_SCENES && it.live } else emptyList(),
            lands = on.filter { it in LiveScene.LAND_SCENES && it.live },
            ringMs = JourneySequencer.gateLeadMs(beatClock),
            // Only the scene coming up may jump the compile queue.
            ready = { if (it == coming) ready(it) else programs.containsKey(it) },
        )
        if (live.effect != before) {
            DebugLog.d("DemoRenderer", "${current.name} shows ${live.effect?.name ?: "nothing"}" + if (live.sky > 0f) " as its sky" else if (live.skin > 0f) " as its skin" else "")
        }
        if (live.gate > 0f) gateScene = live.effect
    }

    /** The buffer the live scene is in just now: the bigger the sharper it has to be. */
    private fun liveNow(): Target? = when {
        live.gate > 0f -> liveTarget
        current == DemoEffect.LANDSCAPE -> liveLand
        else -> liveSmall
    }

    /** Draws the live scene into its buffer: every frame in the ring, every other otherwise. */
    private fun drawLive() {
        val e = live.effect ?: return
        val prog = programs[e] ?: return
        val inRing = live.gate > 0f
        val land = !inRing && current == DemoEffect.LANDSCAPE
        val t = (if (inRing) liveTarget else liveSmall) ?: return
        liveFrame++
        if (!inRing && liveFrame % 2 == 0) {
            if (land) drawGround(t)
            return
        }
        drawingIncoming = false
        blitScale = 1f
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, t.fbo)
        if (inRing) GLES20.glViewport(0, 0, LiveScene.WIDTH, LiveScene.HEIGHT)
        else GLES20.glViewport(0, 0, LiveScene.SMALL_WIDTH, LiveScene.SMALL_HEIGHT)
        drawWith(prog, e, -1f, false, 1f, prevTex = 0, srcTex = 0)
        if (land) drawGround(t)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
    }

    /** Eases the pattern landscape's ground a step toward the picture in [from]. */
    private fun drawGround(from: Target) {
        val prog = groundProgram ?: return
        val to = liveLand ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, to.fbo)
        GLES20.glViewport(0, 0, LiveScene.LAND_WIDTH, LiveScene.LAND_HEIGHT)
        GLES20.glUseProgram(prog.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, from.tex)
        prog.uniforms["uCur"]?.let { if (it >= 0) GLES20.glUniform1i(it, 0) }
        prog.uniforms["uGroundZoom"]?.let { if (it >= 0) GLES20.glUniform1f(it, live.groundZoom) }
        prog.uniforms["uGroundRough"]?.let { if (it >= 0) GLES20.glUniform1f(it, if (live.rough) 1f else 0f) }
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendColor(0f, 0f, 0f, if (live.rough) LiveScene.ROUGH_EASE else LiveScene.LAND_EASE)
        GLES20.glBlendFunc(GLES20.GL_CONSTANT_ALPHA, GLES20.GL_ONE_MINUS_CONSTANT_ALPHA)
        GLES20.glEnableVertexAttribArray(prog.aPos)
        GLES20.glVertexAttribPointer(prog.aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(prog.aPos)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
    }

    /** What keeps [e] fast enough by drawing it smaller, or null when it is always drawn whole. */
    private fun scaleOf(e: DemoEffect): AdaptiveScale? =
        if (e.world) worldScale else effectScales.getOrPut(e) { AdaptiveScale.forEffect(e) }

    /**
     * The Journey's flight path over one wrap (6π of z), as a 256x1 texture the worlds read
     * instead of working out three sines at every march step: [JourneyPath], turns included.
     * Each coordinate is 16 bits, high byte in R/G and low byte in B/A; see `jPath` in
     * [JOURNEY_BODY], whose closed form (web previews only) is the path without its turns.
     */
    private fun uploadPath() {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        pathTexture = ids[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE7)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pathTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        path.pack(pathBytes)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, PATH_SIZE, 1, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pathBytes
        )
        pathUploaded = path.version
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /** The path changed (a turn was placed): send the new samples. A kilobyte. */
    private fun uploadPathData() {
        if (pathTexture == 0) return
        path.pack(pathBytes)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE7)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pathTexture)
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, 0, 0, PATH_SIZE, 1,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pathBytes
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        pathUploaded = path.version
    }

    private fun uploadHeightmap() {
        val n = HEIGHTMAP_SIZE
        val raw = FloatArray(n * n)
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        val tau = (2 * Math.PI).toFloat()
        for (y in 0 until n) for (x in 0 until n) {
            val u = x / n.toFloat()
            val v = y / n.toFloat()
            val h = 0.6f * sin(tau * (u * 2f + sin(tau * v) * 0.3f)) * kotlin.math.cos(tau * v * 3f) +
                0.35f * sin(tau * (u * 5f + v * 4f)) +
                0.15f * sin(tau * (u * 11f - v * 7f)) +
                0.08f * sin(tau * (u * 23f + v * 17f))
            raw[y * n + x] = h
            if (h < lo) lo = h
            if (h > hi) hi = h
        }
        val bytes = ByteBuffer.allocateDirect(n * n)
        for (h in raw) bytes.put(((h - lo) / (hi - lo) * 255f).toInt().toByte())
        bytes.position(0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        heightTexture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, n, n, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, bytes
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun uploadTitle(bitmap: android.graphics.Bitmap) {
        pendingTitle = null
        GLES20.glActiveTexture(GLES20.GL_TEXTURE4)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, titleTexture)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        titleAspect = bitmap.width.toFloat() / bitmap.height
    }

    /** Adds the spectrum as the history's newest row when one is due (Spectrum ridges). */
    private fun uploadHistory() {
        if (!historyDue || historyTexture == 0) return
        historyDue = false
        historyHead = (historyHead + 1) % HISTORY_ROWS
        historyBytes.position(0)
        for (i in 0 until SPECTRUM_BANDS) historyBytes.put((spectrum[i].coerceIn(0f, 1f) * 255f).toInt().toByte())
        historyBytes.position(0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, historyTexture)
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, 0, historyHead, SPECTRUM_BANDS, 1,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, historyBytes
        )
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, heightTexture)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun uploadSpectrum() {
        spectrumBytes.position(0)
        for (i in 0 until SPECTRUM_BANDS) {
            spectrumBytes.put((spectrum[i].coerceIn(0f, 1f) * 255f).toInt().toByte())
            spectrumBytes.put((peaks[i].coerceIn(0f, 1f) * 255f).toInt().toByte())
        }
        spectrumBytes.position(0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, spectrumTexture)
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, 0, 0, SPECTRUM_BANDS, 1,
            GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, spectrumBytes
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /** Three vivid colours a third of the wheel apart, turning once every [CYCLE_SEC]. */
    private fun fillCyclePalette() {
        val base = ((clock / CYCLE_SEC) % 1.0).toFloat() * 360f
        for (i in 0 until 3) {
            hsvInto(cyclePalette, i * 3, (base + i * 120f + if (i == 2) -60f else 0f) % 360f, 0.85f, 1f)
        }
    }

    private fun moveTunnel() {
        val t = time * Math.PI
        for (j in 0 until 9) {
            val f = (j / 9f + phase * 0.5f) % 1f
            val z = maxOf(1f - f, 0.03f)
            tunnelRings[j * 3] = (sin(t * 2 + z * 4) * 0.35 * z).toFloat()
            tunnelRings[j * 3 + 1] = (cos(t * 4 + z * 3) * 0.35 * z).toFloat()
            tunnelRings[j * 3 + 2] = z
        }
    }

    /**
     * Lissajous paths for the metaballs, each at its own speed so they never settle into a
     * pattern. The first three are sized by bass, mids and highs; the other two just drift.
     */
    private fun moveBalls() {
        val t = clock * 0.25
        for (i in 0 until 5) {
            val k = i + 1.0
            balls[i * 3] = (sin(t * (0.61 + 0.13 * k) + k * 1.7) * aspect * 0.62).toFloat()
            balls[i * 3 + 1] = (cos(t * (0.47 + 0.11 * k) + k * 2.3) * 0.62).toFloat()
        }
        // Written in place: this runs every frame, and garbage is what makes a weak CPU stutter.
        balls[2] = 0.20f + low * 0.16f + kick * 0.06f
        balls[5] = 0.17f + mid * 0.12f
        balls[8] = 0.13f + high * 0.12f
        balls[11] = 0.15f
        balls[14] = 0.12f
    }

    private fun ease(value: Float, target: Float, dt: Float): Float {
        val rate = if (target > value) ATTACK_RATE else RELEASE_RATE
        return value + (target - value) * (1f - exp(-dt * rate))
    }

    private fun uploadCover(source: Bitmap) {
        pendingCover = null
        // GLES 2 only repeats power-of-two textures, and 128 keeps the whole cover in GPU cache.
        val pot = if (source.width == TEX_SIZE && source.height == TEX_SIZE) source
        else Bitmap.createScaledBitmap(source, TEX_SIZE, TEX_SIZE, true)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, pot, 0)
    }

    private fun logFps(now: Long) {
        if (fpsWindowStartNs == 0L) fpsWindowStartNs = now
        fpsFrames++
        val elapsed = now - fpsWindowStartNs
        if (elapsed >= FPS_LOG_INTERVAL_NS) {
            val fps = fpsFrames * 1e9f / elapsed
            val extra = when {
                current == DemoEffect.MANDELBROT -> " (skip $skipCount, |λ| %.1f)".format(zoomTarget.lambdaMag)
                else -> scaleOf(current)?.let { " (scale %.2f)".format(it.value) } ?: ""
            }
            DebugLog.d(
                "DemoRenderer",
                "${current.name} %.1f fps, %d kicks, %d snares, %d hats from %.0f looks a second$extra".format(
                    fps, kicksLogged, DrumFeed.snares - snaresLogged, DrumFeed.hats - hatsLogged, (DrumFeed.looks - looksLogged) * 1e9 / elapsed
                )
            )
            snaresLogged = DrumFeed.snares
            hatsLogged = DrumFeed.hats
            looksLogged = DrumFeed.looks
            kicksLogged = 0
            fpsWindowStartNs = now
            fpsFrames = 0
        }
    }

    /** The locations for whichever program is bound this frame. */
    private var uniforms: Map<String, Int> = emptyMap()

    private fun u1(name: String, value: Float) {
        uniforms[name]?.let { if (it >= 0) GLES20.glUniform1f(it, value) }
    }

    private fun u2(name: String, x: Float, y: Float) {
        uniforms[name]?.let { if (it >= 0) GLES20.glUniform2f(it, x, y) }
    }

    private fun buildProgram(vertex: String, fragment: String, e: DemoEffect): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, vertex, e)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragment, e)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            DebugLog.w("DemoRenderer", "${e.name} link failed: ${GLES20.glGetProgramInfoLog(prog)}")
        }
        return prog
    }

    private fun compile(type: Int, source: String, e: DemoEffect): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            DebugLog.w("DemoRenderer", "${e.name} compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
        }
        return shader
    }

    private companion object {
        /** The cover texture. 256 so the framing effects can show the cover itself crisply. */
        const val TEX_SIZE = 256
        const val WRAP = 2f
        /** uTime's speed: one full cycle of the slow, music-independent drift every 40 s. */
        const val TIME_RATE = 0.05f
        const val FADE_RATE = 4f
        const val BEAT_WAIT_SEC = 1.5f
        /** How many wipes `wipeMask` in DemoEffects knows; names in [DEMO_TRANSITIONS]. */
        val WIPE_KINDS = DEMO_TRANSITIONS.size
        const val KICKS_PER_SEGMENT_CHANGE = 16
        val SEGMENTS = floatArrayOf(6f, 8f, 5f, 12f)

        /** Half-height of the view at the top of a dive: the whole set on screen. */
        const val MANDEL_START_SCALE = 1.4
        /**
         * Where the self-similar loop runs. Deep enough that the similarity is exact to the eye
         * (it is only asymptotic), shallow enough that points still escape within 40 iterations.
         */
        const val MANDEL_LOOP_SCALE = 2e-5
        val MANDEL_LOOP_DEPTH = kotlin.math.ln(MANDEL_START_SCALE / MANDEL_LOOP_SCALE)
        /** How long one point is dived into before cutting to another. */
        const val MANDEL_RETARGET_SEC = 150f
        const val MAX_SKIP = 60
        const val RING_LIFE_SEC = 3f
        const val TITLE_TEXT_PX = 96f
        const val HEIGHTMAP_SIZE = 256
        const val RING_IDLE_SEC = 2.5f
        const val PEAK_HOLD_SEC = 0.6f
        val LOOK_MODES = arrayOf("ALBUM", "RANDOM", "CYCLE")
        /** One full turn of the colour wheel in Cycle mode. */
        const val CYCLE_SEC = 40.0

        private val hsvScratch = FloatArray(3)

        /** Writes the HSV colour as 0..1 RGB into [out] at [offset]. */
        fun hsvInto(out: FloatArray, offset: Int, hue: Float, sat: Float, value: Float) {
            hsvScratch[0] = hue; hsvScratch[1] = sat; hsvScratch[2] = value
            val c = android.graphics.Color.HSVToColor(hsvScratch)
            out[offset] = android.graphics.Color.red(c) / 255f
            out[offset + 1] = android.graphics.Color.green(c) / 255f
            out[offset + 2] = android.graphics.Color.blue(c) / 255f
        }

        /**
         * Three vivid colours from a random scheme: a base hue plus either its neighbours
         * (analogous), its opposite, or a triad — so a random palette still looks chosen.
         */
        fun randomVividPalette(): FloatArray {
            val rnd = kotlin.random.Random
            val base = rnd.nextFloat() * 360f
            val offsets = when (rnd.nextInt(3)) {
                0 -> floatArrayOf(0f, 35f, -35f)
                1 -> floatArrayOf(0f, 180f, 150f)
                else -> floatArrayOf(0f, 120f, 240f)
            }
            val out = FloatArray(9)
            for (i in 0 until 3) {
                hsvInto(out, i * 3, (base + offsets[i] + 360f) % 360f, 0.7f + rnd.nextFloat() * 0.3f, 0.85f + rnd.nextFloat() * 0.15f)
            }
            return out
        }
        const val PEAK_FALL_RATE = 0.7f
        const val SKIP_TOLERANCE = 1e-3

        const val CRUISE = 0.12f
        /** The flying words' type size in the texture. */
        const val LYRIC_TEXT_PX = 160f
        /** Spectrum ridges: a row of history every this many seconds, this many rows kept. */
        const val HISTORY_STEP_SEC = 0.11f
        const val HISTORY_ROWS = 32

        /** The iris, in [DEMO_TRANSITIONS]: a glimpse moment opens with it. */
        const val WIPE_IRIS = 1
        /** A ghost moment's dissolve: block dissolve, in [DEMO_TRANSITIONS]. */
        const val GHOST_WIPE = 0
        /** How far past the wipe edge a small iris pass draws, in wipe units. */
        const val IRIS_MARGIN = 0.03f
        /** Liquid melt, in [DEMO_TRANSITIONS], and its small pass's margin. */
        const val WIPE_LIQUID = 20
        const val LIQUID_MARGIN = 0.1f
        /** The glow's buffers: small is what makes the blur wide and cheap. */
        const val GLOW_W = 160
        const val GLOW_H = 90
        const val FLARES = 0.55f
        /** How much of last frame's light a light trail keeps. */
        const val LIGHT_TRAILS = 0.93f
        /** A snare's cracks are gone in about half a second, a hat's glints in a fifth. */
        const val SNARE_DECAY = 6f
        const val HAT_DECAY = 14f
        /** No flashing: how quickly the kick's swell follows it, per second. */
        const val SWELL_RATE = 5f
        /** The portal's surge: extra uPhase per second at its peak, and how long it lasts. */
        const val PORTAL_BURST = 0.45f
        const val PORTAL_BURST_SEC = 1.4f
        /** Journey worlds travel 3π of z per unit of uPhase (see JOURNEY_BODY). */
        val GATE_UNITS_PER_PHASE = (3.0 * Math.PI).toFloat()
        const val PATH_SIZE = 256
        const val ATTACK_RATE = 30f
        const val RELEASE_RATE = 11f
        const val KICK_DECAY = 6f
        /** How much of a WorldPass's touch shows. */
        const val WAY_ON = 0.5f
        /** They are drawn this many times smaller than the screen. */
        const val WAY_SMALLER = 3
        /** How many of the worlds' small shaders (LeanShader) are kept: a few visits' worth. */
        const val LEAN_KEPT = 16
        const val FPS_LOG_INTERVAL_NS = 10_000_000_000L

        val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)

        val UNIFORM_NAMES = listOf(
            "uAspect", "uCenter", "uFloat", "uPhase", "uSpin", "uTime", "uTwist",
            "uLow", "uMid", "uHigh", "uKick", "uBeat", "uFade", "uSegments", "uBalls",
            "uWipe", "uWipeSide", "uWipeKind", "uZoomCenter", "uZoomScale", "uZoomRot", "uZoomFlash",
            "uPre", "uPer", "uCyc0", "uCyc1", "uCyc2", "uSkip", "uA", "uZ0",
            "uSpectrum", "uRings", "uWave", "uTitle", "uTitleAspect", "uPrev", "uPx", "uHeight", "uTunnel", "uBlitScale", "uRainbow", "uDrops", "uKicks",
            "uPath", "uPathOn", "uGate", "uSeed", "uCam", "uCell", "uMood", "uMarks",
            "uMarkScr", "uCamRo", "uCamFw", "uCamRt", "uCamUp", "uLens", "uHistory", "uSky", "uFall", "uDrop", "uBend", "uHit", "uSong", "uMist", "uMistGlow", "uWay", "uWayOn", "uBlend", "uFrom", "uBoard", "uBoard2", "uKickFx", "uMoment", "uLyric", "uLyric2", "uWordAspect", "uFlip", "uDepthOut", "uHoops", "uFlockStyle", "uStyle", "uCovers", "uTrack", "uLive", "uLiveK",
            "uC0", "uC1", "uC2", "uTex",
        )

        val DEFAULT_PALETTE = listOf(Color(0xFFE8B84A), Color(0xFF7C4DFF), Color(0xFF534AB7))

        /**
         * The shader used to work this out per pixel: the first two swatches' saturation, and
         * the less there is, the more classic rainbow shows through (never more than 70%).
         */
        fun rainbowFor(p: FloatArray): Float {
            fun sat(o: Int) = maxOf(p[o], p[o + 1], p[o + 2]) - minOf(p[o], p[o + 1], p[o + 2])
            val coverWeight = ((sat(0) + sat(3)) * 2f).coerceIn(0.3f, 1f)
            return 1f - coverWeight
        }

        fun paletteOf(colors: List<Color>): FloatArray {
            val c = if (colors.size >= 3) colors else DEFAULT_PALETTE
            return floatArrayOf(
                c[0].red, c[0].green, c[0].blue,
                c[1].red, c[1].green, c[1].blue,
                c[2].red, c[2].green, c[2].blue,
            )
        }

        /** Checkerboard in the palette, for a track with no cover. */
        fun fallbackTexture(colors: List<Color>): Bitmap {
            val c = if (colors.size >= 3) colors else DEFAULT_PALETTE
            val a = android.graphics.Color.argb(255, (c[1].red * 255).toInt(), (c[1].green * 255).toInt(), (c[1].blue * 255).toInt())
            val b = android.graphics.Color.argb(255, (c[2].red * 120).toInt(), (c[2].green * 120).toInt(), (c[2].blue * 120).toInt())
            val px = IntArray(TEX_SIZE * TEX_SIZE) { i ->
                val x = (i % TEX_SIZE) / 16
                val y = (i / TEX_SIZE) / 16
                if ((x + y) % 2 == 0) a else b
            }
            return Bitmap.createBitmap(px, TEX_SIZE, TEX_SIZE, Bitmap.Config.ARGB_8888)
        }
    }
}
