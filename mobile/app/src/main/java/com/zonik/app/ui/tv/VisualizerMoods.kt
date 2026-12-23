package com.zonik.app.ui.tv

/**
 * One-press moods: each sets the options that decide how lively the picture is and leaves the
 * rest (which effects, lyrics, rings, colours) alone. The server has the same table for the web
 * page (MOODS in backend/api/tv_visualizer.py): keep the two in step.
 */
enum class VisualizerMood(val label: String, private val set: (JourneyOptions) -> JourneyOptions) {
    CALM("Calm", {
        it.copy(
            speed = 0, length = 2, intensity = 1, glow = 2, lightTrails = true, flares = false, moments = 1, momentRate = 0,
            drops = false, mirror = false, kickFx = false, shatter = false, portal = 2,
        )
    }),
    PARTY("Party", {
        it.copy(
            speed = 2, length = 0, intensity = 4, glow = 3, lightTrails = true, flares = true, moments = 3, momentRate = 2,
            drops = true, mirror = true, kickFx = true, shatter = true, portal = 0,
        )
    }),
    TRIPPY("Trippy", {
        it.copy(
            speed = 1, length = 1, intensity = 3, glow = 3, lightTrails = true, flares = false, moments = 3, momentRate = 2,
            drops = true, mirror = true, kickFx = true, shatter = true, portal = 2,
        )
    }),
    CINEMA("Cinema", {
        it.copy(
            speed = 0, length = 2, intensity = 2, glow = 2, lightTrails = false, flares = true, moments = 1, momentRate = 1,
            drops = true, mirror = false, kickFx = false, shatter = false, portal = 1,
        )
    });

    fun applyTo(o: JourneyOptions): JourneyOptions = set(o)

    companion object {
        /** The mood [o] is set to, or null when something was changed since. */
        fun of(o: JourneyOptions): VisualizerMood? = entries.firstOrNull { it.applyTo(o) == o }
    }
}

/**
 * The viewer's "more of this" and "less of this" from the remote, -2 to 2 per effect or world,
 * kept as "NAME:2" strings (the server stores them as a list).
 */
object EffectVotes {
    const val LIMIT = 2

    fun parse(raw: Collection<String>?): Map<String, Int> = raw.orEmpty().mapNotNull {
        val name = it.substringBefore(':')
        val n = it.substringAfter(':', "").toIntOrNull()?.coerceIn(-LIMIT, LIMIT) ?: return@mapNotNull null
        if (name.isBlank() || n == 0) null else name to n
    }.toMap()

    fun encode(votes: Map<String, Int>): List<String> = votes.filterValues { it != 0 }.map { "${it.key}:${it.value}" }.sorted()

    fun vote(votes: Map<String, Int>, e: DemoEffect, by: Int): Map<String, Int> {
        val n = ((votes[e.name] ?: 0) + by).coerceIn(-LIMIT, LIMIT)
        return if (n == 0) votes - e.name else votes + (e.name to n)
    }

    /** What the remote's press did, for the screen. */
    fun message(e: DemoEffect, n: Int): String = when (n) {
        2 -> "Much more of ${e.label}"
        1 -> "More of ${e.label}"
        -1 -> "Less of ${e.label}"
        -2 -> "Much less of ${e.label}"
        else -> "${e.label}: as often as the others"
    }

    /**
     * [order] with the votes worked in: an effect voted up comes round two or three times, spread
     * out, and one voted down is there for one [seed] (track) in three, or in eight. Never empty.
     */
    fun route(order: List<DemoEffect>, votes: Map<String, Int>, seed: Int): List<DemoEffect> {
        if (votes.isEmpty() || order.size < 2) return order
        val kept = order.filter { e ->
            val every = when (votes[e.name] ?: 0) { -1 -> 3; -2 -> 8; else -> 1 }
            every == 1 || Math.floorMod(seed * 31 + e.ordinal * 17, every) == 0
        }.ifEmpty { listOf(order[Math.floorMod(seed, order.size)]) }
        if (kept.size < 3) return kept
        // Each visit gets a place along the route; the extra ones a half or thirds of the way on.
        val places = ArrayList<Pair<Float, DemoEffect>>()
        kept.forEachIndexed { i, e ->
            val visits = 1 + (votes[e.name] ?: 0).coerceAtLeast(0)
            for (k in 0 until visits) places += ((i + k * kept.size.toFloat() / visits) % kept.size + k * 0.01f) to e
        }
        val route = places.sortedBy { it.first }.map { it.second }
        // Two visits side by side would read as staying put.
        return route.filterIndexed { i, e -> i == 0 || route[i - 1] != e }
    }
}

/**
 * Times a drop's freeze and shatter. With a beat grid the picture freezes [HOLD_BEATS] before the
 * drop and breaks on it; without one it is caught at the drop itself and breaks straight away.
 * Pure logic: the renderer copies the picture when [update] says so, and draws it over the live
 * one while [active]. Each break is one of the ways in [SECONDS], all of them used before any comes again.
 */
class DropShatter(seed: Int = 83) {
    private val random = kotlin.random.Random(seed)
    var active = false
        private set
    /** 0 while the picture is held, then 0..1 as it breaks. */
    var progress = 0f
        private set
    /** A value per break, so no two crack alike. */
    var param = 0f
        private set
    /** Which break it is: SHATTER_FRAGMENT draws them by this number. */
    var kind = 0
        private set
    private val bag = ArrayDeque<Int>()
    private var holdMs = 0f
    private var since = 99f

    /** One frame; true when the picture now on screen should be caught. [dropNow]: a drop was heard. */
    fun update(dt: Float, clock: BeatClock?, nowMs: Long, on: Boolean, dropNow: Boolean, noFlash: Boolean = false): Boolean {
        since += dt
        if (active) {
            if (holdMs > 0f) {
                holdMs -= dt * 1000f
                if (holdMs <= 0f) progress = 0.001f
            } else {
                progress += dt / SECONDS[kind]
            }
            if (progress >= 1f || !on) {
                active = false
                progress = 0f
            }
            return false
        }
        if (!on || since < MIN_GAP_SEC) return false
        val ahead = clock?.takeIf { it.hasTempo }?.let { it.msToDrop(nowMs, 30f, it.beatMs * HOLD_BEATS) }
        if (ahead == null && !dropNow) return false
        active = true
        since = 0f
        holdMs = ahead ?: 0f
        progress = if (ahead == null) 0.001f else 0f
        param = random.nextFloat()
        kind = pick(noFlash)
        return true
    }

    private fun pick(noFlash: Boolean): Int {
        if (bag.isEmpty()) {
            bag += SECONDS.indices.shuffled(random)
            // The last of one round and the first of the next are two breaks in a row.
            if (bag.first() == kind) bag.addLast(bag.removeFirst())
        }
        val k = bag.removeFirst()
        return if (noFlash && k == FLASH) pick(noFlash) else k
    }

    companion object {
        const val HOLD_BEATS = 0.5f
        /**
         * How long each break takes: triangles, glass from the middle, tumbling blocks, slices, melting,
         * sucked in and burst, none (a flash and a ring), burning, hexagons flipping, a tear, pixels
         * flying, a ripple, a zoom, ink.
         */
        val SECONDS = floatArrayOf(1.1f, 1.2f, 1.3f, 0.9f, 1.6f, 1.3f, 0.8f, 1.6f, 1.2f, 1.1f, 1.2f, 1.1f, 0.6f, 1.4f)
        const val FLASH = 6
        /** A drop heard and the grid's own drop are the same one. */
        const val MIN_GAP_SEC = 4f
    }
}

/** Effects that strobe by nature: with no flashing they stay out of the rotation. */
val FLASHING_EFFECTS = setOf(
    DemoEffect.LIGHTNING, DemoEffect.STROBEKALEIDO, DemoEffect.OPART, DemoEffect.LASERS, DemoEffect.HYPNO,
    DemoEffect.VHS, DemoEffect.STORMSEA,
)
