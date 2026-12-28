package com.zonik.app.ui.tv

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How the Journey gets from one scene to the next: the two are blended by distance. Every world
 * shares one path and one camera, so both can be drawn from the same place, and the next one shows
 * first where the view is deepest: its sky, then its far walls, then nearer and nearer until the
 * camera is inside it. [front] is how far away the change has got to; MIX_FRAGMENT does the
 * mixing, from the distances both worlds leave in their buffers. There is no moment of change.
 *
 * On its own that is [BLEND]. The other kinds add a light touch over it, which swells and is gone
 * again before the blend is done, and never hides the picture:
 * - [LIGHT_SPEED]: thin streaks run past and the flight picks up a little.
 * - [FOG]: a haze drifts through the distance.
 * - [TUNNEL]: panels form at the edges of the view.
 * - [DIVE]: the camera leans down (or up) through wisps of cloud.
 * - [GATES]: a few thin neon frames go by.
 * - [VORTEX]: narrow ribbons wind round the flight and the camera leans with them.
 * - [CUBES]: a few cubes tumble past.
 * - [BUBBLES]: bubbles drift past.
 *
 * Pure logic: the renderer draws WAY_FRAGMENT over the scene and passes [mist] to the world.
 */
class WorldPass(private val random: kotlin.random.Random = kotlin.random.Random.Default) {
    var kind = NONE
        private set
    /** 0..1: how far the blend is. */
    var progress = 0f
        private set
    /** How strong the touch is, 0..[PEAK]: nothing at either end. */
    var amount = 0f
        private set
    /** How far the streaks, clouds and walls have run past, in their own units, 0..[WRAP]. */
    var run = 0f
        private set
    /** A value per pass: which way it turns, how the tunnel bends. */
    var param = 0f
        private set
    private var seconds = 1f
    private var lastTouch = NONE
    private var plainLast = false

    val active: Boolean get() = kind != NONE
    /** Whether there is anything to draw over the scene. */
    val visible: Boolean get() = kind != NONE && kind != BLEND && amount > 0.01f

    /**
     * Starts a blend of [seconds]. [choice]: one of [KINDS] by its place, from 1, or 0 for a mix
     * (every other change is plain). [flat]: one of the two is a flat effect, which has no camera
     * to lean.
     */
    fun start(choice: Int, flat: Boolean, seconds: Float) {
        val fixed = KINDS.getOrNull(choice - 1)
        kind = when {
            fixed != null -> if (flat && fixed == DIVE) BLEND else fixed
            !plainLast -> BLEND
            else -> KINDS.filter { it != BLEND && it != lastTouch && !(flat && it == DIVE) }.random(random)
        }
        plainLast = kind == BLEND
        if (kind != BLEND) lastTouch = kind
        this.seconds = seconds.coerceAtLeast(0.1f)
        param = random.nextFloat()
        progress = 0f
        amount = 0f
    }

    /** One frame; true when the next scene is all there is. */
    fun update(dt: Float): Boolean {
        if (kind == NONE) return false
        progress += dt / seconds
        if (progress >= 1f) return true
        val swell = sin(PI * progress).toFloat()
        amount = PEAK[kind] * swell * swell
        run = (run + dt * RUN[kind]) % WRAP
        return false
    }

    fun end() {
        kind = NONE
        amount = 0f
        progress = 0f
    }

    /** Where the change has got to: log2 of a distance in world units, going from past the sky to the lens. */
    val front: Float get() {
        for (i in 1 until FRONT_AT.size) if (progress <= FRONT_AT[i]) {
            return FRONT[i - 1] + (FRONT[i] - FRONT[i - 1]) * (progress - FRONT_AT[i - 1]) / (FRONT_AT[i] - FRONT_AT[i - 1])
        }
        return FRONT.last()
    }

    /** 0..1: how much of the way everything the two worlds do not share (their roll) has gone. */
    val eased: Float get() = smooth(progress)

    /** How sharp the worlds are drawn meanwhile: both are, so each gets fewer pixels. */
    val sharpness: Float get() = 1f - SOFTER * smooth((minOf(progress, 1f - progress) / 0.12f).coerceAtMost(1f))

    /** The same for a flat effect, which is drawn at full size otherwise. */
    val flatSharpness: Float get() = 1f - FLAT_SOFTER * smooth((minOf(progress, 1f - progress) / 0.12f).coerceAtMost(1f))

    /** What the flight's speed is multiplied by. */
    val speed: Float get() = 1f + amount * when (kind) { LIGHT_SPEED -> 1.6f; TUNNEL, GATES, CUBES -> 0.5f; else -> 0f }

    /** What the focal length is multiplied by: below 1 is wider. */
    val lens: Float get() = if (kind == LIGHT_SPEED) 1f - 0.25f * amount else 1f

    /** Fog in the worlds themselves, 0..1. */
    val mist: Float get() = when (kind) {
        FOG -> amount * 0.8f
        DIVE -> amount * 0.4f
        else -> 0f
    }

    /** How far a vortex leans the camera, in radians. */
    val roll: Float get() = if (kind == VORTEX) (if (param < 0.5f) -1f else 1f) * VORTEX_LEAN * amount / PEAK[VORTEX] else 0f

    /** Leans [camera] over for a dive: down, or now and then up. */
    fun tilt(camera: JourneyCamera) {
        if (kind != DIVE || amount <= 0f) return
        val k = amount / PEAK[DIVE]
        val way = if (param < 0.65f) -1f else 1f
        val fw = camera.fw
        val flatLen = sqrt(fw[0] * fw[0] + fw[2] * fw[2]).coerceAtLeast(1e-4f)
        val now = kotlin.math.atan2(fw[1], flatLen)
        val to = (now + way * DIVE_ANGLE * k).coerceIn(-MAX_ANGLE, MAX_ANGLE)
        val c = cos(to) / flatLen
        fw[0] *= c
        fw[2] *= c
        fw[1] = sin(to)
        camera.pos[1] += way * DIVE_DROP * k
    }

    private fun smooth(x: Float) = x * x * (3f - 2f * x)

    companion object {
        const val NONE = 0
        const val LIGHT_SPEED = 1
        const val FOG = 2
        const val TUNNEL = 3
        const val DIVE = 4
        const val GATES = 5
        const val VORTEX = 6
        const val CUBES = 7
        const val BUBBLES = 8
        const val BLEND = 9
        /** In the order of JourneyOptions.PORTAL_LABELS, after its "Mixed". */
        val KINDS = listOf(BLEND, LIGHT_SPEED, FOG, TUNNEL, DIVE, GATES, VORTEX, CUBES, BUBBLES)
        /** By kind: how strong it gets, and how fast [run] goes. */
        val PEAK = floatArrayOf(0f, 0.28f, 0.45f, 0.26f, 0.35f, 0.25f, 0.2f, 0.12f, 0.2f, 0f)
        private val RUN = floatArrayOf(0f, 0.7f, 0.2f, 1.8f, 0.4f, 2f, 0.25f, 1.1f, 0.8f, 0f)
        /** The clouds' depths and the walls' cells both repeat within this. */
        const val WRAP = 16f
        /**
         * Where [front] is by [progress]. The sky counts as 20 units away and turns first; most of
         * the time goes to the stretch from the far walls to about a unit off, where there is most
         * to see. The mix is one octave wide either side (MIX_FRAGMENT).
         */
        private val FRONT_AT = floatArrayOf(0f, 0.2f, 0.85f, 1f)
        private val FRONT = floatArrayOf(5.4f, 3.9f, 0f, -2.4f)
        const val SOFTER = 0.22f
        const val FLAT_SOFTER = 0.5f
        /** How many beats a blend takes, and the shortest and longest that may be. */
        const val BEATS = 8f
        const val MIN_SEC = 2.8f
        const val MAX_SEC = 5f
        const val DIVE_ANGLE = 0.22f
        private const val MAX_ANGLE = 1.4f
        private const val VORTEX_LEAN = 0.3f
        /** Well inside the clear tube round the path (radius 0.42). */
        private const val DIVE_DROP = 0.08f
    }
}

/**
 * What a [WorldPass] puts over the scene, premultiplied, drawn at a third of the size. Every part is placed
 * in depth round the flight: streaks and walls at a distance worked out from the ray, clouds in
 * layers that come at the camera. The fog between things is in the worlds themselves (jMist).
 */
internal val WAY_FRAGMENT: String = HEADER + """
uniform vec4 uWay;    // kind, amount 0..1, how far it has run (0..16), a value per pass
uniform float uWayOn;  // how much of it shows, all in all

const float W_TAU = 6.2831853;

float wSoft(vec2 q) {
    vec2 i = floor(q);
    vec2 f = fract(q);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), f.x),
               mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), f.x), f.y);
}

// Stars in lanes round the flight, drawn out into streaks as the speed builds.
vec4 wStreaks(vec2 p, float k) {
    float r = max(length(p), 0.03);
    float a = fastAtan2(p.y, p.x) / W_TAU + 0.5;
    vec3 col = vec3(0.0);
    for (int i = 0; i < 3; i++) {
        float fi = float(i);
        float lanes = 46.0 + 38.0 * fi;
        float at = a * lanes;
        float id = mod(floor(at), lanes);
        float h = hash(vec2(id, fi * 7.0 + 1.0));
        float h2 = fract(h * 23.0);
        // The lane's distance from the flight decides how deep this pixel looks along it.
        float depth = (0.35 + 1.1 * h2) * 1.1 / r;
        float s = fract(depth * 0.16 + uWay.z * (0.75 + 0.25 * fi) + h * 9.0);
        float len = mix(0.03, 0.75, k);
        float streak = smoothstep(len, 0.0, s) * smoothstep(0.0, 0.03, s);
        float wide = mix(0.16, 0.42, k);
        float line = smoothstep(wide, wide * 0.2, abs(fract(at) - 0.5));
        vec3 c = mix(vec3(1.0), colorAt(h2 + 0.2 * fi), 0.35 + 0.4 * h);
        col += c * streak * line * smoothstep(9.0, 1.0, depth) * (0.5 + 1.1 * k) * step(0.35 - 0.3 * k, h);
    }
    // Everything ahead runs together into one light.
    float core = exp(-r * mix(9.0, 2.2, k)) * k * k;
    col += mix(vec3(1.0), vivid(uC0), smoothstep(0.0, 0.7, r)) * core * (0.9 + 0.3 * uBeat);
    float dark = smoothstep(0.3, 0.97, k);
    return vec4(col * 0.85 * smoothstep(0.0, 0.15, k), dark);
}

// Clouds in four layers, each coming from far off to past the camera, lit from deep ahead.
vec4 wClouds(vec2 p, float k, float dive) {
    float a = 0.0;
    float light = 0.0;
    float r = length(p);
    for (int i = 0; i < 4; i++) {
        float fi = float(i);
        float s = fract(uWay.z * 0.5 + fi * 0.25);
        float scale = 3.4 * exp2(-2.6 * s);
        vec2 at = vec2(hash(vec2(fi, 3.0)), hash(vec2(fi, 8.0))) * 37.0;
        float n;
        if (dive > 0.5) {
            // A plunge smears them along the way down.
            n = 0.0;
            for (int j = 0; j < 2; j++) n += wSoft(p * scale * 1.7 * (1.0 - 0.26 * float(j)) + at) * 0.5;
            n = 0.5 + (n - 0.5) * 1.5;
        } else {
            n = 0.62 * wSoft(p * scale + at) + 0.38 * wSoft(p * scale * 2.3 + at + 11.0);
        }
        float d = smoothstep(0.4, 0.8, n) * sin(s * PI);
        light += d * n * (1.0 - a);
        a += d * (1.0 - a);
    }
    float al = a * k * 0.85;
    float deep = exp(-1.7 * r);
    vec3 col = uMist.rgb * (0.7 + 1.5 * light) + uMistGlow * (deep * (0.7 + 0.5 * uBeat) + 0.45 * light * light);
    vec4 o = vec4(col * al, al);
    if (dive > 0.5) o.rgb += wStreaks(p, 0.55 * k).rgb * 0.45 * k;
    return o;
}

// Walls of panels built up round the flight, from beside the camera to far ahead. Seen from
// inside, so what is still open is the way out.
vec4 wTunnel(vec2 p, float k) {
    const float R = 0.62;
    // It bends away in the distance.
    float bend = (uWay.w - 0.5) * 0.9;
    float z = R * 1.3 / max(length(p), 0.02);
    vec2 q = p - vec2(bend, bend * 0.5) * z / (z + 9.0) * k;
    float r = max(length(q), 0.02);
    z = R * 1.3 / r;
    float a = fastAtan2(q.y, q.x) / W_TAU + 0.5;
    float lane = floor(a * 16.0);
    float along = z * 1.6 + uWay.z;
    float cell = mod(floor(along), 16.0);
    float h = hash(vec2(lane, cell));
    // How far the walls reach: past the last pixel when the pass is complete.
    float reach = 0.3 * exp2(k * 7.0);
    float edge = z * (1.0 + 0.5 * (h - 0.5)) / reach;
    float wall = step(edge, 1.0);
    vec2 f = abs(vec2(fract(a * 16.0), fract(along)) - 0.5);
    float seam = max(smoothstep(0.42, 0.5, f.x), smoothstep(0.44, 0.5, f.y));
    float lvl = band(floor(mod(lane * 7.0, 16.0) * 3.5) + 2.0);
    vec3 own = colorAt(lane / 16.0 + cell / 16.0);
    vec3 col = own * (0.05 + 0.12 * h);
    col += own * seam * (0.35 + 1.3 * lvl + 0.5 * uKick);
    col += own * step(0.72, h) * (0.25 + 1.1 * lvl);
    // A ring of light running ahead on the beat.
    col += vivid(uC0) * exp(-abs(fract(along * 0.125 - uTime * 8.0) - 0.5) * 22.0) * (0.35 + 0.9 * uBeat);
    // Panels glow as they drop into place.
    col += mix(own, vec3(1.0), 0.4) * smoothstep(0.7, 1.0, edge) * 0.35;
    float far = exp(-z * 0.16);
    col = mix(vivid(uC1) * 0.3, col, far);
    float al = max(wall, smoothstep(0.88, 1.0, k));
    return vec4(col * al, al);
}

// Neon frames round the flight, one behind another, turning a little from each to the next.
vec4 wGates(vec2 p, float k) {
    float f = fract(uWay.z);
    float first = floor(uWay.z);
    float gap = mix(1.7, 0.42, k);
    float way = uWay.w < 0.5 ? -1.0 : 1.0;
    float sides = fract(uWay.w * 5.0);
    vec3 col = vec3(0.0);
    float open = 1.0;
    for (int i = 0; i < 9; i++) {
        float n = float(i) + 1.0 - f;
        float z = 0.12 + n * gap;
        float id = mod(first + float(i), 16.0);
        vec2 q = abs(rot(way * (n * 0.16 + 0.1 * uWay.z)) * p) * z / 1.3;
        // Squares, hexagons or octagons.
        float d = sides < 0.34 ? max(q.x, q.y)
                : sides < 0.67 ? max(q.y, q.x * 0.866 + q.y * 0.5)
                : max(max(q.x, q.y), (q.x + q.y) * 0.7071);
        float e = abs(d - 0.72);
        float wide = mix(0.035, 0.2, k * k);
        float fog = exp(-z * 0.13) * smoothstep(9.0, 7.0, n);
        vec3 c = colorAt(id / 8.0);
        float lvl = band(floor(id * 3.0) + 2.0);
        float bar = smoothstep(wide, wide * 0.6, e) * smoothstep(0.0, 0.1, k);
        vec3 tube = mix(c, vec3(1.0), (0.65 - 0.35 * k) * smoothstep(wide * 0.5, 0.0, e)) * (0.45 + 0.8 * lvl + 0.35 * uBeat) * (1.0 - 0.4 * k);
        col += open * (tube * bar + c * exp(-e / wide * 0.9) * 0.14 * k) * fog;
        open *= 1.0 - bar;
    }
    float al = max(1.0 - open, smoothstep(0.35, 0.97, k));
    col += vivid(uC0) * exp(-length(p) * 3.0) * k * k * 0.9;
    return vec4(col, al);
}

// Ribbons wound round the flight; as they widen the gaps between them close.
vec4 wVortex(vec2 p, float k) {
    float r = max(length(p), 0.02);
    float z = 0.62 * 1.3 / r;
    float way = uWay.w < 0.5 ? -1.0 : 1.0;
    float turn = (fastAtan2(p.y, p.x) / W_TAU + 0.5) * 5.0 + way * (min(z, 12.0) * 0.32 + uWay.z * 2.0);
    float lane = mod(floor(turn), 5.0);
    float f = abs(fract(turn) - 0.5);
    float cover = 0.52 * k;
    float on = step(f, cover);
    vec3 c = colorAt(lane / 5.0 + 0.1);
    float lvl = band(floor(lane * 9.0) + 3.0);
    // Rounded like a ribbon, with threads of light running down it.
    float across = f / max(cover, 0.01);
    float thread = smoothstep(0.35, 0.5, abs(fract(f * 14.0) - 0.5));
    float dash = smoothstep(0.55, 0.9, sin(W_TAU * fract(z * 0.45 + uWay.z * 3.0 + lane * 0.37)));
    vec3 col = c * (0.12 + 0.35 * (1.0 - across * across));
    col += c * thread * (0.25 + 1.2 * lvl) + mix(c, vec3(1.0), 0.5) * dash * thread * 0.9;
    col += mix(c, vec3(1.0), 0.4) * smoothstep(0.86, 1.0, across) * (0.8 + 0.6 * uBeat);
    col = mix(vivid(uC1) * 0.35, col, exp(-z * 0.13));
    float al = max(on, smoothstep(0.88, 1.0, k));
    return vec4(col * al, al);
}

// Cubes (or bubbles) in layers round the flight, one to a cell, coming at the camera.
vec4 wSwarm(vec2 p, float k, float bubbles) {
    float f = fract(uWay.z);
    float first = floor(uWay.z);
    vec3 col = vec3(0.0);
    float open = 1.0;
    for (int i = 0; i < 7; i++) {
        float n = float(i) + 1.0 - f;
        float z = 0.3 + n * 0.85;
        float id = mod(first + float(i), 16.0);
        // Each layer has its own place, so the cells never line up.
        vec2 off = vec2(hash(vec2(id, 2.0)), hash(vec2(id, 5.0)));
        const float C = 1.05;
        vec2 q = p * z / 1.3 / C + off;
        vec2 cell = floor(q);
        float h = hash(cell + id * 3.7);
        // More of them as it builds, each growing from nothing.
        float grown = smoothstep(0.0, 0.12, 0.12 + 0.88 * k - h);
        if (grown <= 0.01) continue;
        float h2 = fract(h * 91.0);
        float h3 = fract(h * 517.0);
        float fog = exp(-z * 0.2) * smoothstep(7.0, 5.5, n);
        // One about to pass goes clear, so none cuts off at the lens.
        float near = smoothstep(0.32, 0.75, z);
        vec3 c = colorAt(h2 + 0.1 * id);
        float lvl = band(floor(h3 * 40.0) + 2.0);
        vec2 mid = (cell + 0.5 - off) * C;
        if (bubbles > 0.5) {
            float size = C * (0.16 + 0.24 * h2) * grown;
            vec2 e = p * z / 1.3 - mid - (0.5 * C - size) * vec2(sin(uWay.z * 0.7854 * 2.0 + h * 40.0), cos(uWay.z * 0.7854 + h3 * 20.0)) * 0.8;
            float d = length(e) / size;
            if (d > 1.0) continue;
            float rim = d * d * d * d;
            vec3 film = 0.5 + 0.5 * cos(W_TAU * (d * 0.9 + h2 + vec3(0.0, 0.33, 0.67)));
            vec2 g = e / size + vec2(0.38, -0.42);
            vec3 o = c * (0.1 + 0.9 * rim * (0.6 + lvl)) + film * rim * 0.45 + vec3(1.0) * exp(-dot(g, g) * 26.0) * 0.9;
            float a = (0.16 + 0.75 * rim) * smoothstep(1.0, 0.95, d) * near;
            col += open * (o * fog + uMist.rgb * (1.0 - fog)) * a;
            open *= 1.0 - a;
            continue;
        }
        float size = C * (0.15 + 0.12 * h2) * grown;
        // The ray in the cube's own frame, turned two ways.
        vec3 ro = vec3(-mid, -z);
        vec3 rd = vec3(p / 1.3, 1.0);
        mat2 m1 = rot(W_TAU * h + uWay.z * 0.7854 * (h2 < 0.5 ? 1.0 : -1.0));
        mat2 m2 = rot(W_TAU * h3 + uWay.z * 0.7854);
        ro.xz = m1 * ro.xz; rd.xz = m1 * rd.xz;
        ro.xy = m2 * ro.xy; rd.xy = m2 * rd.xy;
        rd += vec3(0.0011, 0.0013, 0.0017);
        vec3 inv = 1.0 / rd;
        vec3 t0 = -ro * inv - abs(inv) * size;
        vec3 t1 = -ro * inv + abs(inv) * size;
        float tn = max(max(t0.x, t0.y), t0.z);
        float tf = min(min(t1.x, t1.y), t1.z);
        if (tn > tf) continue;
        vec3 s = abs(ro + rd * tn) / size;
        // The two coordinates across the face that was hit.
        vec2 u = tn == t0.x ? s.yz : tn == t0.y ? s.xz : s.xy;
        float lit = tn == t0.x ? 0.55 : tn == t0.y ? 0.9 : 0.3;
        float edge = smoothstep(0.8, 0.95, max(u.x, u.y));
        vec3 o = c * (lit * 0.35 + (1.0 - max(u.x, u.y)) * lvl * 0.8) + mix(c, vec3(1.0), 0.45) * edge * (0.55 + 0.7 * lvl + 0.4 * uBeat);
        col += open * near * (o * fog + uMist.rgb * (1.0 - fog));
        open *= 1.0 - near;
    }
    return vec4(col, 1.0 - open) * smoothstep(0.0, 0.12, k);
}

void main() {
    vec2 p = vec2(vPos.x * uAspect, vPos.y);
    float k = uWay.y;
    if (uWay.x < 1.5) gl_FragColor = wStreaks(p, k);
    else if (uWay.x < 2.5) gl_FragColor = wClouds(p, k, 0.0);
    else if (uWay.x < 3.5) gl_FragColor = wTunnel(p, k);
    else if (uWay.x < 4.5) gl_FragColor = wClouds(p, k, 1.0);
    else if (uWay.x < 5.5) gl_FragColor = wGates(p, k);
    else if (uWay.x < 6.5) gl_FragColor = wVortex(p, k);
    else if (uWay.x < 7.5) gl_FragColor = wSwarm(p, k, 0.0);
    else gl_FragColor = wSwarm(p, k, 1.0);
    gl_FragColor *= uWayOn;
}
"""
