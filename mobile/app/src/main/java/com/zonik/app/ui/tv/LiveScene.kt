package com.zonik.app.ui.tv

/**
 * A flat effect playing inside a Journey world: in the ring the flight is about to go through,
 * at the far end of a tunnel, as the sky, or as a skin on the walls and floors. The renderer draws it small into a texture of its
 * own every frame (a few milliseconds even for a slow one) and the world's shader reads it as
 * `uLive`, as strongly as [gate], [end], [sky] and [skin] say (`uLiveK`).
 *
 * Only one plays at a time, so a world has a sky or a skin, not both. A scene coming up in the
 * ring takes over from it once it has faded out.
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

    /** How much of the walls and floors is it. */
    var skin = 0f
        private set

    /** What plays in the world itself, picked on arrival: a sky, a skin or nothing. */
    private var inWorld: DemoEffect? = null
    private var scene: DemoEffect? = null
    private var asSkin = false
    private var pool: List<DemoEffect> = emptyList()

    /** The pattern landscape's ground this time: spikes and towers, or (false) smooth hills. */
    var rough = false
        private set

    /** How much of the picture the ground is made of: see GROUND_FRAGMENT. */
    val groundZoom: Float get() = if (rough) 1.5f else if (effect in LAND_CLOSE) 0.45f else 1f
    private var age = 0f

    /**
     * One frame in [world]. [coming] is the scene the next change goes to (null when that is a
     * world, or cannot be shown in the ring) and [msLeft] when. [skies], [skins] and
     * [lands] (the shape of the pattern landscape) are the effects that may be one; [ready] tells whether one's shader is compiled. [ringMs] is how long before the
     * change the ring goes up.
     */
    fun update(
        dt: Float, world: DemoEffect, coming: DemoEffect?, msLeft: Float, gateUp: Boolean,
        skies: List<DemoEffect>, skins: List<DemoEffect> = emptyList(), lands: List<DemoEffect> = emptyList(), ringMs: Float = LEAD_MS, ready: (DemoEffect) -> Boolean,
    ) {
        if (world != inWorld) {
            inWorld = world
            age = 0f
            pick(world, skies, skins, lands)
        }
        pool = if (world == DemoEffect.LANDSCAPE) lands else if (asSkin) skins else skies
        age += dt
        // Asked for in good time everywhere, drawn early only where there is a far end to see it at.
        val leadMs = if (world in END_WORLDS) LEAD_MS else ringMs
        val compiled = coming != null && msLeft < LEAD_MS + FADE_OUT_MS && ready(coming)
        if (coming != null && compiled && msLeft < leadMs) {
            effect = coming
            gate = if (gateUp) 1f else 0f
            end = if (world in END_WORLDS) ((LEAD_MS - msLeft) / END_FADE_MS).coerceIn(0f, 1f) else 0f
            sky = 0f
            skin = 0f
            return
        }
        gate = 0f
        end = 0f
        val s = scene?.takeIf { it in pool && ready(it) }
        effect = s
        val leaving = if (coming != null) ((msLeft - leadMs) / FADE_OUT_MS).coerceIn(0f, 1f) else 1f
        val k = if (s == null) 0f else (age / FADE_IN_SEC).coerceIn(0f, 1f) * leaving
        sky = if (asSkin) 0f else k
        skin = if (asSkin) k else 0f
    }

    private fun pick(world: DemoEffect, skies: List<DemoEffect>, skins: List<DemoEffect>, lands: List<DemoEffect>) {
        if (world == DemoEffect.LANDSCAPE) {
            // It is made of one, so there always is one.
            asSkin = true
            scene = lands.ifEmpty { null }?.random(random)
            rough = random.nextBoolean()
            return
        }
        val canSky = world in SKY_WORLDS && skies.isNotEmpty()
        val canSkin = world in SKIN_WORLDS && skins.isNotEmpty()
        asSkin = canSkin && (!canSky || random.nextFloat() < 0.5f)
        scene = when {
            !canSky && !canSkin || random.nextFloat() >= CHANCE -> null
            asSkin -> skins.random(random)
            else -> skies.random(random)
        }
    }

    fun clear() {
        effect = null
        gate = 0f
        end = 0f
        sky = 0f
        skin = 0f
        inWorld = null
    }

    companion object {
        const val WIDTH = 640
        const val HEIGHT = 360
        /** As a sky or far away it is small or soft, and there for longer: about a third of the pixels. */
        const val SMALL_WIDTH = 384
        const val SMALL_HEIGHT = 216
        /** The pattern landscape's ground, made from the small one (GROUND_FRAGMENT). */
        const val LAND_WIDTH = 192
        const val LAND_HEIGHT = 108
        /** How far it moves toward the picture each frame. */
        const val LAND_EASE = 0.22f
        const val ROUGH_EASE = 0.6f
        /** How long before the change a coming scene starts to show at the far end of a tunnel. */
        const val LEAD_MS = 7_000f
        const val END_FADE_MS = 2_500f
        const val FADE_OUT_MS = 1_500f
        const val FADE_IN_SEC = 4f
        /** The worlds keep their own look the rest of the time. */
        const val CHANCE = 0.65f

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
        /**
         * Worlds with walls or a floor to put one on; the shader has the same list (jSkin). Not
         * the temples, whose carved edges fill the picture already, nor the city's street, the
         * snow or the hexagon tiles, where a pattern breaks up into speckle.
         */
        val SKIN_WORLDS = setOf(
            DemoEffect.GYROID, DemoEffect.SCHWARZ, DemoEffect.PILLARS, DemoEffect.ICETUNNEL, DemoEffect.ORGANIC,
            DemoEffect.CRYSTALCAVE, DemoEffect.CLOCKWORK, DemoEffect.CANYON, DemoEffect.SEASTACKS, DemoEffect.STATION,
            DemoEffect.CAVES, DemoEffect.NEONFOREST, DemoEffect.PINBALL,
        )
        /** Effects that read as a surface: patterns that fill the picture, with no one middle. */
        val SKIN_SCENES = setOf(
            DemoEffect.TRUCHET, DemoEffect.HEXTRUCHET, DemoEffect.MAZE, DemoEffect.TUBES, DemoEffect.HEXPULSE,
            DemoEffect.HEXRADAR, DemoEffect.TRIPULSE, DemoEffect.HEXFLIP, DemoEffect.CELLPULSE, DemoEffect.OPART,
            DemoEffect.SACRED, DemoEffect.MOIRE, DemoEffect.VORONOI, DemoEffect.PULSEGRID,
            DemoEffect.KALEIDOSCOPE, DemoEffect.APOLLONIAN, DemoEffect.APONEON, DemoEffect.APOPULSE, DemoEffect.APOGLASS,
        )
        /** Effects whose bright parts make good hills and towers. */
        val LAND_SCENES = setOf(
            DemoEffect.PLASMA, DemoEffect.ACIDPLASMA, DemoEffect.SMOOTHPLASMA, DemoEffect.JULIA, DemoEffect.JULIAPULSE,
            DemoEffect.VORONOI, DemoEffect.TRUCHET, DemoEffect.HEXTRUCHET, DemoEffect.MAZE, DemoEffect.TUBES,
            DemoEffect.CELLPULSE, DemoEffect.HEXPULSE, DemoEffect.KALEIDOSCOPE, DemoEffect.APOLLONIAN, DemoEffect.APOGLASS,
            DemoEffect.WORMHOLE, DemoEffect.PULSEGRID, DemoEffect.KALISET, DemoEffect.OPART, DemoEffect.HYPNORINGS,
            DemoEffect.SPECTRUMRINGS, DemoEffect.SPECTRUMSQUARES, DemoEffect.SACRED, DemoEffect.KIFS,
        )
        /** Those with fine, even detail: only the middle is used, twice the size, so it makes hills. */
        val LAND_CLOSE = setOf(
            DemoEffect.VORONOI, DemoEffect.TRUCHET, DemoEffect.HEXTRUCHET, DemoEffect.MAZE, DemoEffect.TUBES, DemoEffect.CELLPULSE,
            DemoEffect.HEXPULSE, DemoEffect.PULSEGRID, DemoEffect.OPART, DemoEffect.KIFS, DemoEffect.SPECTRUMSQUARES, DemoEffect.SPECTRUMRINGS,
            DemoEffect.APOGLASS,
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
