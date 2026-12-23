package com.zonik.app.ui.tv

/**
 * A flat effect playing inside a Journey world: in the ring the flight is about to go through,
 * at the far end of a tunnel, or as the sky. The renderer draws it small into a texture of its
 * own every frame (a few milliseconds even for a slow one) and the world's shader reads it as
 * `uLive`, as strongly as [gate], [end] and [sky] say (`uLiveK`).
 *
 * Only one plays at a time. A scene coming up in the ring takes over from the sky, which fades
 * out just before.
 */
internal class LiveScene(private val random: kotlin.random.Random = kotlin.random.Random.Default) {
    /** The effect to draw, or null for none. */
    var effect: DemoEffect? = null
        private set
    /** 1 while the ring ahead shows it. */
    var gate = 0f
        private set
    /** How much of the light at the end of a tunnel is it. */
    var end = 0f
        private set
    /** How much of an open world's sky is it. */
    var sky = 0f
        private set

    private var skyWorld: DemoEffect? = null
    private var skyScene: DemoEffect? = null
    private var skyAge = 0f

    /**
     * One frame in [world]. [coming] is the scene the next change goes to (null when that is a
     * world, or cannot be shown in the ring) and [msLeft] when. [skies] are the effects that may
     * be a sky; [ready] tells whether one's shader is compiled. [ringMs] is how long before the
     * change the ring goes up.
     */
    fun update(
        dt: Float, world: DemoEffect, coming: DemoEffect?, msLeft: Float, gateUp: Boolean,
        skies: List<DemoEffect>, ringMs: Float = LEAD_MS, ready: (DemoEffect) -> Boolean,
    ) {
        if (world != skyWorld) {
            skyWorld = world
            skyAge = 0f
            skyScene = if (world in SKY_WORLDS && skies.isNotEmpty() && random.nextFloat() < SKY_CHANCE) skies.random(random) else null
        }
        skyAge += dt
        // Asked for in good time everywhere, drawn early only where there is a far end to see it at.
        val leadMs = if (world in END_WORLDS) LEAD_MS else ringMs
        val compiled = coming != null && msLeft < LEAD_MS + SKY_FADE_MS && ready(coming)
        if (coming != null && compiled && msLeft < leadMs) {
            effect = coming
            gate = if (gateUp) 1f else 0f
            end = if (world in END_WORLDS) ((LEAD_MS - msLeft) / END_FADE_MS).coerceIn(0f, 1f) else 0f
            sky = 0f
            return
        }
        gate = 0f
        end = 0f
        val s = skyScene?.takeIf { it in skies && ready(it) }
        effect = s
        val leaving = if (coming != null) ((msLeft - leadMs) / SKY_FADE_MS).coerceIn(0f, 1f) else 1f
        sky = if (s == null) 0f else (skyAge / SKY_IN_SEC).coerceIn(0f, 1f) * leaving
    }

    fun clear() {
        effect = null
        gate = 0f
        end = 0f
        sky = 0f
        skyWorld = null
    }

    companion object {
        const val WIDTH = 640
        const val HEIGHT = 360
        /** As a sky or far away it is small or soft, and there for longer: about a third of the pixels. */
        const val SMALL_WIDTH = 384
        const val SMALL_HEIGHT = 216
        /** How long before the change a coming scene starts to show at the far end of a tunnel. */
        const val LEAD_MS = 7_000f
        const val END_FADE_MS = 2_500f
        const val SKY_FADE_MS = 1_500f
        const val SKY_IN_SEC = 4f
        /** The worlds keep their own sky the rest of the time. */
        const val SKY_CHANCE = 0.65f

        /** Tunnels with a light at the far end; the shader has the same list. */
        val END_WORLDS = setOf(
            DemoEffect.TEMPLE, DemoEffect.TWISTTEMPLE, DemoEffect.LATTICE, DemoEffect.ICETUNNEL,
            DemoEffect.ORGANIC, DemoEffect.DATASTREAM, DemoEffect.CRYSTALCAVE, DemoEffect.CLOCKWORK,
        )
        /** Worlds with a sky (or open space) to show one in; the shader has the same list. */
        val SKY_WORLDS = setOf(
            DemoEffect.CANYON, DemoEffect.NIGHTCITY, DemoEffect.STATION, DemoEffect.ASTEROIDS, DemoEffect.TUNDRA,
            DemoEffect.TESSERACT, DemoEffect.SPEAKERCANYON, DemoEffect.NEONFOREST, DemoEffect.ISLANDS,
            DemoEffect.PINBALL, DemoEffect.RIBBONSKY, DemoEffect.HEXWORLD, DemoEffect.COASTER, DemoEffect.VINYL,
        )
        /** Effects that read as a sky: clouds of colour, stars and slow fractals, not hard patterns. */
        val SKY_SCENES = setOf(
            DemoEffect.STARFIELD, DemoEffect.NEBULA, DemoEffect.GALAXYORBIT, DemoEffect.GALAXY, DemoEffect.JULIA,
            DemoEffect.JULIAPULSE, DemoEffect.KALISET, DemoEffect.APOLLONIAN, DemoEffect.ACIDPLASMA,
            DemoEffect.SMOOTHPLASMA, DemoEffect.PLASMA, DemoEffect.AURORA, DemoEffect.CLOUDS, DemoEffect.MANDELBROT,
            DemoEffect.KIFS, DemoEffect.VORONOI, DemoEffect.RAINBOWWARP, DemoEffect.HYPERSPACE,
        )
    }
}
