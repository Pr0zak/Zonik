package com.zonik.app.ui.tv

/*
 * A sixth batch of visualizer effects: shader bodies for [DemoEffect], each a `vec3 shade(vec2 p)`
 * that the enum wraps in the shared header and footer. Same rules as the others — no
 * raymarching, short loops, and `uPhase` / `uSpin` / `uTime` only ever used in ways that repeat
 * every 2, so their wrap is invisible.
 *
 * Written against the Chromecast's measured frame rates: the effects that ran under 30 fps were
 * the ones stacking noise octaves or marching rays, so these stick to a handful of distance
 * tests, texture reads and hashes per pixel.
 */

/**
 * Fireworks: every kick launches a shell where a ripple would land, which bursts into streaking
 * sparks that slow, droop under gravity and fade. The treble makes the sparks twinkle.
 */
internal const val FIREWORKS_BODY = """
vec3 shade(vec2 p) {
    vec3 col = mix(colorAt(0.66) * 0.015, colorAt(0.1) * 0.05, clamp(0.5 - p.y * 0.5, 0.0, 1.0));
    vec2 sf = fract(p * 60.0) - 0.5;
    float sh = hash(floor(p * 60.0));
    col += vec3(0.6) * step(0.985, sh) * smoothstep(0.25, 0.0, length(sf))
        * (0.5 + 0.5 * sin(sh * 90.0 + uTime * PI * 8.0));
    for (int i = 0; i < 4; i++) {
        float age = i == 0 ? uRings.x : (i == 1 ? uRings.y : (i == 2 ? uRings.z : uRings.w));
        if (age < 0.0) continue;
        vec2 c = uDrops[i] * vec2(0.8, 0.6) + vec2(0.0, 0.2);
        float seed = hash(uDrops[i] * 17.0 + 3.0);
        vec3 hue = colorAt(seed + float(i) * 0.25);
        // The whole burst sinks, faster as it ages.
        vec2 d = p - c + vec2(0.0, 0.1 * age * age);
        // The sky lights up around each one.
        float near = dot(d, d);
        col += hue * exp(-age * 2.2) * 0.1 / (1.0 + 3.0 * near);
        if (near > 0.42 || age > 3.0) continue;
        d = rot(seed * 6.2831) * d;
        float a = fastAtan2(d.y, d.x) / (2.0 * PI) + 0.5;
        const float N = 30.0;
        float sector = floor(a * N);
        float ang = ((sector + 0.5) / N - 0.5) * 2.0 * PI;
        vec2 dir = vec2(cos(ang), sin(ang));
        float reach = (0.3 + 0.28 * hash(vec2(sector, seed * 50.0))) * (1.0 - exp(-age * 2.5));
        float along = clamp(dot(d, dir), reach * 0.5, reach);
        float streak = exp(-length(d - dir * along) * 170.0) * smoothstep(reach * 0.5, reach, along);
        float spark = exp(-length(d - dir * reach) * 80.0);
        float life = exp(-age * 1.1) * smoothstep(3.0, 2.2, age);
        float twinkle = 0.7 + hash(vec2(sector + seed, floor(uTime * 400.0))) * (0.3 + uHigh);
        col += hue * (streak * 0.7 + spark * 1.3) * life * twinkle;
        col += mix(hue, vec3(1.0), 0.6) * exp(-length(d) * 9.0) * exp(-age * 7.0) * 1.4;
    }
    // A city along the bottom, its windows the spectrum, lit by what bursts above it.
    float bx = floor(p.x * 14.0);
    float top = -0.98 + 0.12 * hash(vec2(bx, 9.0)) + 0.3 * band(mod(abs(bx) * 2.0, 48.0));
    if (p.y < top) {
        vec2 w = vec2(fract(p.x * 14.0) * 4.0, p.y * 40.0);
        float lit = step(0.55, hash(floor(w) + bx * 3.0)) * step(0.25, fract(w.x)) * step(0.35, fract(w.y)) * step(0.04, fract(p.x * 14.0));
        col = col * 0.15 + colorAt(bx * 0.05 + uPhase * 0.25) * lit * (0.35 + 0.4 * uBeat);
    }
    return col * (1.0 + 0.25 * uKick);
}
"""

/**
 * Disco ball: a mirrored sphere of tiles turning under a key light. The tiles glint on the
 * treble and on every kick, the light it throws drifts round the room as coloured spots, and
 * faint beams fan out from it with the bass.
 */
internal const val DISCOBALL_BODY = """
vec3 shade(vec2 p) {
    float R = 0.42 * (1.0 + 0.04 * uKick);
    float r = length(p);
    float spin = uSpin * PI * 2.0;
    vec3 col = colorAt(0.66) * 0.02;
    // The reflections it throws: spots on a slowly turning grid.
    vec2 q = rot(spin) * p;
    vec2 cell = floor(q / 0.22);
    vec2 f = fract(q / 0.22) - 0.5;
    float h = hash(cell + 11.0);
    vec2 off = (vec2(hash(cell + 3.0), hash(cell + 7.0)) - 0.5) * 0.5;
    float spot = exp(-dot(f - off, f - off) * 140.0) * step(0.5, h);
    col += colorAt(h + uPhase * 0.25) * spot * (0.2 + 0.7 * uKick + 0.3 * uHigh) * smoothstep(R, R + 0.2, r);
    float beams = pow(max(cos((fastAtan2(p.y, p.x) + spin) * 6.0), 0.0), 40.0);
    col += colorAt(0.2) * beams * exp(-(r - R) * 2.0) * 0.15 * (0.4 + uLow) * step(R, r);
    // The wire it hangs from.
    col += vec3(0.25) * smoothstep(0.004, 0.0, abs(p.x)) * step(R, p.y);
    if (r < R) {
        vec3 n = vec3(p / R, sqrt(max(1.0 - dot(p, p) / (R * R), 0.0)));
        float lat = asin(clamp(n.y, -1.0, 1.0)) / PI + 0.5;
        float lon = fract((fastAtan2(n.x, n.z) + spin) / (2.0 * PI));
        const float ROWS = 16.0;
        float row = floor(lat * ROWS);
        // Fewer tiles round the narrow rows near the poles, as on a real ball.
        float cols = max(4.0, floor(2.0 * ROWS * sin((row + 0.5) / ROWS * PI)));
        vec2 tile = vec2(floor(lon * cols), row);
        vec2 tf = vec2(fract(lon * cols), fract(lat * ROWS));
        float grout = smoothstep(0.0, 0.14, min(min(tf.x, 1.0 - tf.x), min(tf.y, 1.0 - tf.y)));
        float th = hash(tile + 1.7);
        vec3 l = normalize(vec3(-0.5, 0.6, 0.8));
        float diff = max(dot(n, l), 0.0);
        float spec = pow(max(dot(reflect(-l, n), vec3(0.0, 0.0, 1.0)), 0.0), 10.0);
        float glint = step(1.0 - 0.06 * (0.3 + uHigh + 1.5 * uKick), hash(tile + floor(uTime * 300.0)));
        vec3 ball = colorAt(th + uPhase * 0.3) * (0.12 + 0.45 * th) * (0.35 + 0.65 * diff)
            + vec3(1.0) * (spec * 0.55 * (0.5 + th) + glint * 1.3);
        ball *= (grout * 0.85 + 0.15) * (0.3 + 0.7 * n.z);
        col = mix(col, ball, smoothstep(R, R - 0.006, r));
    }
    return col;
}
"""

/**
 * Hypercube: a tesseract's 32 edges turning through four dimensions, projected to three and
 * then to the screen — the inner cube swallows the outer one and turns inside out. The bass
 * drives the turn and each kick pulses it.
 */
internal const val HYPERCUBE_BODY = """
// A corner already turned, onto the screen.
vec2 hyperProject(vec4 v) {
    vec3 q = v.xyz / (2.6 - v.w);
    return q.xy * 1.55 / (2.4 - q.z);
}
vec3 shade(vec2 p) {
    vec3 col = colorAt(0.66) * 0.02;
    p /= 1.0 + 0.12 * uKick;
    // Everything it draws stays inside this; the rest of the screen skips the edge loop.
    if (dot(p, p) > 0.9) return col;
    float a = uPhase * PI;
    float b = uSpin * PI * 2.0;
    // Where the turn takes each of the four axes: a corner is a sum of these.
    mat4 turn = mat4(1.0);
    mat2 ra = rot(a);
    mat2 rb = rot(b);
    mat2 rc = rot(0.5);
    for (int k = 0; k < 4; k++) {
        vec4 v = turn[k];
        v.xw = ra * v.xw;
        v.yz = rb * v.yz;
        v.xz = rc * v.xz;
        turn[k] = v;
    }
    vec3 acc = vec3(0.0);
    for (int i = 0; i < 16; i++) {
        vec4 bits = mod(floor(float(i) / vec4(1.0, 2.0, 4.0, 8.0)), 2.0);
        vec4 v0 = bits * 2.0 - 1.0;
        vec4 t0 = turn * v0;
        vec2 p0 = hyperProject(t0);
        for (int ax = 0; ax < 4; ax++) {
            vec4 e = vec4(equal(vec4(float(ax)), vec4(0.0, 1.0, 2.0, 3.0)));
            if (dot(bits, e) > 0.5) continue;
            vec2 ba = hyperProject(t0 + turn[ax] * 2.0) - p0;
            vec2 pa = p - p0;
            float d = length(pa - ba * clamp(dot(pa, ba) / dot(ba, ba), 0.0, 1.0));
            acc += colorAt(float(ax) * 0.25 + uPhase * 0.25) * (exp(-d * 220.0) + 0.2 * exp(-d * 30.0));
        }
        acc += vec3(1.0) * exp(-length(p - p0) * 70.0) * (0.3 + 0.9 * uKick);
    }
    return col + acc * (0.5 + 0.5 * uLow);
}
"""

/**
 * Sine dots: a field of dots riding sine waves, the depth of each one setting its size and
 * brightness so the field reads as a ribbon turning in space. The spectrum sets how high each
 * column swings.
 */
internal const val SINEDOTS_BODY = """
vec3 shade(vec2 p) {
    p += uCenter;
    vec3 col = colorAt(0.66) * 0.02;
    const float COLS = 36.0;
    float sp = 2.0 * uAspect / COLS;
    float c = floor(p.x / sp + 0.5);
    float dx = p.x - c * sp;
    float lvl = band(mod(abs(c), 32.0) * 2.0);
    float amp = 0.05 + 0.08 * lvl + 0.04 * uKick;
    for (int r = 0; r < 12; r++) {
        float fr = float(r);
        if (abs(p.y - (fr - 5.5) * 0.13) > amp + 0.1) continue;
        float y = (fr - 5.5) * 0.13 + amp * sin(c * 0.45 + fr * 0.3 + uPhase * PI * 2.0);
        float z = 0.5 + 0.5 * cos(c * 0.35 + fr * 0.55 + uPhase * PI * 2.0);
        float size = 0.011 + 0.011 * z + 0.005 * uKick;
        float d = length(vec2(dx, p.y - y));
        vec3 hue = colorAt(fr / 12.0 + uPhase * 0.25);
        col = mix(col, hue * (0.35 + 0.65 * z) * (0.75 + 0.5 * lvl), smoothstep(size, size * 0.55, d));
        col += hue * exp(-d * 45.0) * 0.04;
    }
    return col;
}
"""

/**
 * Spirograph: a pen tracing hypotrochoids, the lines fading as it laps them so the figure is
 * always being drawn. Every sixteen kicks the wheel changes and a new figure grows out of the
 * old one; the bass thickens the pen.
 */
internal const val SPIROGRAPH_BODY = """
vec3 shade(vec2 p) {
    vec2 uv = vPos * 0.5 + 0.5;
    vec2 q = rot(uSpin * PI * 2.0) * vec2(vPos.x * uAspect, vPos.y);
    vec3 col = max(prevAt(uv) * 0.997 - 0.001, 0.0);
    // Wheel-to-ring ratios whose figures close on a uTime wrap, so the pen never jumps.
    float set = mod(floor(uKicks / 16.0), 5.0);
    float k = set < 0.5 ? 0.3 : (set < 1.5 ? 0.4 : (set < 2.5 ? 0.2857143 : (set < 3.5 ? 0.375 : 0.25)));
    float d = 0.7 + 0.25 * sin(uTime * PI * 2.0);
    // 60 makes every ratio above come back to its start when uTime wraps.
    float t = uTime * PI * 60.0;
    float best = 1e9;
    // Each step back turns the two arms by the same angle.
    float rr = 1.0 - k;
    vec2 arm1 = vec2(cos(t), sin(t)) * rr;
    vec2 arm2 = vec2(cos(rr / k * t), -sin(rr / k * t)) * d * k;
    mat2 back1 = mat2(0.9928086, -0.1197122, 0.1197122, 0.9928086);   // -0.12 rad
    float st = 0.12 * rr / k;
    float cs = cos(st);
    float sn = sin(st);
    mat2 back2 = mat2(cs, sn, -sn, cs);
    vec2 a = (arm1 + arm2) * 0.85;
    // The last stretch of the curve in short straight pieces, about six frames of travel at
    // 60 fps, so it stays unbroken even where frames come slowly (a browser preview, ~10 fps).
    // All of it lies within reach of the pen; the rest of the picture only keeps what is drawn.
    vec2 pen0 = q - a;
    for (int i = 1; i <= 8; i++) {
        if (dot(pen0, pen0) > 1.5) break;
        arm1 = back1 * arm1;
        arm2 = back2 * arm2;
        vec2 b = (arm1 + arm2) * 0.85;
        vec2 pa = q - a;
        vec2 ba = b - a;
        best = min(best, length(pa - ba * clamp(dot(pa, ba) / dot(ba, ba), 0.0, 1.0)));
        a = b;
    }
    vec3 pen = colorAt(uPhase * 0.5 + uTime);
    col += pen * (exp(-best * (420.0 - 200.0 * uLow)) * 0.9 + exp(-best * 50.0) * 0.04) * (0.7 + 0.5 * uKick);
    return min(col, vec3(1.0));
}
"""

/**
 * Galaxy: a two-armed spiral galaxy seen at a tilt, its arms wound in a logarithmic spiral and
 * lit by stars that turn with them, with a dust lane along each arm. The core flares with the
 * bass and the arms brighten on each kick.
 */
internal const val GALAXY_BODY = """
vec3 shade(vec2 p) {
#if VARIANT == 1
    // Galaxy orbit: the view swings round the disc, from nearly face on to nearly edge on and
    // back every 40 s, and each kick sends a ring of light out through the arms.
    float tilt = 0.5 + 0.5 * sin(uTime * PI);
    vec2 q = rot(0.35 + 0.25 * sin(uTime * PI + 1.0)) * p;
    q.y *= 1.2 + 2.6 * tilt;
#else
    vec2 q = rot(0.35) * p;
    q.y *= 1.9;
#endif
    float r = max(length(q), 1e-3);
    float spin = uSpin * PI * 2.0;
    float a = fastAtan2(q.y, q.x);
    float wind = 2.0 * (a - spin) - log(r) * 4.0;
    float arm = pow(0.5 + 0.5 * cos(wind), 3.0) * exp(-r * 1.5);
    float lane = pow(0.5 + 0.5 * cos(wind - 0.7), 14.0) * exp(-r * 1.3);
    vec3 col = colorAt(0.66) * 0.015;
    col += colorAt(r * 0.4 + 0.1 + uPhase * 0.2) * arm * (0.8 + 0.6 * uKick);
    col *= 1.0 - 0.6 * lane;
    // Stars that turn with the disc, thickest in the arms.
    vec2 qs = rot(spin) * q * 55.0;
    float h = hash(floor(qs));
    col += vec3(1.0) * step(0.97 - 0.3 * arm, h) * smoothstep(0.32, 0.0, length(fract(qs) - 0.5)) * (0.4 + arm);
    vec2 bf = fract(p * 70.0) - 0.5;
    col += vec3(0.5) * step(0.993, hash(floor(p * 70.0) + 5.0)) * smoothstep(0.3, 0.0, length(bf));
    col += mix(vec3(1.0, 0.95, 0.85), colorAt(0.1), 0.3) * (exp(-r * 7.0) * (0.7 + 0.9 * uLow) + exp(-r * 2.5) * 0.2);
#if VARIANT == 1
    for (int i = 0; i < 4; i++) {
        float age = i == 0 ? uRings.x : (i == 1 ? uRings.y : (i == 2 ? uRings.z : uRings.w));
        if (age < 0.0) continue;
        col += colorAt(0.3 + age * 0.2) * exp(-abs(r - age * 0.8) * 16.0) * exp(-age * 1.4) * (0.5 + arm);
    }
#endif
    return col;
}
"""

/**
 * Ridgelines, after the Unknown Pleasures sleeve: stacked lines that rise into peaks in the
 * middle, each one hiding the ones behind it. Every line reads the spectrum at its own offset,
 * so the whole range plays out across the stack; kicks lift every peak at once.
 */
internal const val PULSAR_BODY = """
#if VARIANT == 1
// Spectrum ridges: the song's recent past as a range of ridges in perspective, the newest at the
// front rolling back into the distance. Each ridge is one moment of the real spectrum (the CPU
// keeps 32 rows of it, on unit 1), bass on the left and treble on the right; a kick
// lifts the front one. Front to back, a pixel under a ridge is hidden by its fill.
vec3 shade(vec2 p) {
    p += uCenter;
    vec3 col = colorAt(0.66) * 0.012;
    float head = floor(uHistory);
    float fr = fract(uHistory);
    for (int i = 0; i < 32; i++) {
        float fi = float(i);
        float d = fi + fr;
        float s = 1.0 / (1.0 + d * 0.035);
        float y0 = -0.84 + d * 0.046;
        float x = p.x / (s * 1.5);
        if (abs(x) > 1.0 || p.y - y0 > 0.52 * s + 0.01) continue;
        // Bass on the left to treble on the right (skipping the lowest few bands, often all but
        // empty), so the middle carries the mids and vocals rather than going flat; quiet
        // values are lifted.
        float v = pow(texture2D(uHeight, vec2((4.0 + (x * 0.5 + 0.5) * 44.0 + 0.5) / 64.0, (head - fi + 0.5) / 32.0)).r, 0.7);
        float h = v * smoothstep(1.0, 0.25, abs(x)) * 0.3 * s * (1.0 + 0.7 * uKick * smoothstep(2.0, 0.0, d));
        float dy = p.y - (y0 + h);
        float w = 0.007 * s + 0.002;
        if (abs(dy) < w) {
            float fade = smoothstep(0.0, 0.6, d) * (1.0 - d / 33.0);
            vec3 ink = mix(vec3(0.95), colorAt((head - fi) / 32.0 + uPhase * 0.25), 0.45) * (0.55 + 0.9 * v);
            return mix(col, ink, smoothstep(w, w * 0.3, abs(dy)) * fade);
        }
        if (dy < 0.0) return col;
    }
    return col;
}
#else
vec3 shade(vec2 p) {
    p += uCenter;
    vec3 col = vec3(0.0);
    if (abs(p.x) > 0.95) return col;
    const float LINES = 36.0;
    float bottom = -0.8;
    float stepY = 1.42 / LINES;
    float x = p.x / 0.85;
    float env = exp(-x * x * 7.0);
    float cx = floor(x * 9.0);
    float fx = smoothstep(0.0, 1.0, fract(x * 9.0));
    for (int i = 0; i < 36; i++) {
        float fi = float(i);
        if (p.y - bottom - fi * stepY > env * 0.42 + 0.011) continue;
        float lvl = band(mod(abs(x) * 26.0 + fi * 1.7, 48.0));
        float vn = mix(hash(vec2(cx, fi)), hash(vec2(cx + 1.0, fi)), fx);
        float y = bottom + fi * stepY + env * (0.02 + 0.2 * vn * (0.3 + lvl) * (1.0 + 0.5 * uKick));
        float d = p.y - y;
        if (abs(d) < 0.011) {
            vec3 ink = mix(vec3(0.95), colorAt(fi / LINES + uPhase * 0.25), 0.35);
            return ink * smoothstep(0.011, 0.002, abs(d));
        }
        // Below this line's curve: hidden by the black fill under it.
        if (d < 0.0) return col;
    }
    return col;
}
#endif
"""

/**
 * Bubbles: an underwater column of bubbles rising at their own speeds and wobbling as they go,
 * each one's size set by its column's spectrum band, with light rays slanting down from the
 * surface. The bass speeds the rise and each kick puffs them up.
 */
internal const val BUBBLES_BODY = """
vec3 shade(vec2 p) {
    p += uCenter;
    float up = clamp(p.y * 0.5 + 0.5, 0.0, 1.0);
    // Water lit from above, brighter with the bass, with shafts of light swaying down through it.
    vec3 col = mix(colorAt(0.66) * 0.05, colorAt(0.55) * (0.2 + 0.12 * uLow), up * up);
    float shaft = max(sin(p.x * 3.0 + p.y * 0.8 + uTime * PI * 2.0), 0.0);
    float shaft2 = max(sin(p.x * 5.0 + p.y * 1.4 - uTime * PI * 2.0 + 2.0), 0.0);
    shaft *= shaft;
    col += colorAt(0.5) * (0.22 * shaft * shaft + 0.12 * shaft2 * shaft2 * shaft2) * up * (0.6 + 0.8 * uMid);
    // Big bubbles far behind, out of focus, each swelling with its band of the spectrum.
    for (int b = 0; b < 2; b++) {
        float fb = float(b);
        float wb = 0.62 - 0.2 * fb;
        float cb = floor(p.x / wb + 0.5 * fb);
        float hb = hash(vec2(cb, 31.0 + fb));
        float yb = -1.5 + 3.0 * fract(uPhase * 0.5 + hb);
        float rb = wb * (0.2 + 0.14 * hb) * (0.8 + 0.5 * band(4.0 + floor(hb * 40.0)));
        float db = length(p - vec2((cb + 0.5 - 0.5 * fb) * wb, yb));
        float inb = smoothstep(rb, rb * 0.82, db);
        col += colorAt(hb + 0.2) * inb * (0.07 + 0.3 * smoothstep(rb * 0.45, rb, db)) * (0.7 + 0.5 * uBeat);
    }
    const float W = 0.16;
    float cx = floor(p.x / W);
    for (int j = -1; j <= 1; j++) {
        float c = cx + float(j);
        for (int k = 0; k < 3; k++) {
            float fk = float(k);
            float seed = hash(vec2(c, fk * 7.1));
            // Rise speeds whose double is a whole number keep uPhase's wrap seamless.
            float m = 0.5 + floor(seed * 3.0) * 0.5;
            float y = -1.3 + 2.6 * fract(uPhase * m + seed);
            float x = (c + 0.5 + 0.5 * (hash(vec2(c, fk + 2.0)) - 0.5)) * W + 0.02 * sin(y * 8.0 + seed * 20.0);
            float lvl = band(mod(abs(c) * 3.0, 48.0));
            float rad = 0.02 + 0.045 * hash(vec2(c, fk + 3.0)) * (0.6 + 0.8 * lvl) + 0.012 * uKick;
            float d = length(p - vec2(x, y));
            if (d > rad) continue;
            float body = smoothstep(rad, rad - 0.005, d);
            float rim = body * smoothstep(rad * 0.55, rad, d);
            float shine = exp(-length(p - vec2(x, y) - vec2(-0.35, 0.35) * rad) * 4.0 / rad);
            vec3 hue = colorAt(seed + 0.4);
            col = col * (1.0 - body * 0.25) + hue * (rim * (0.8 + 0.7 * lvl) + body * 0.12) + vec3(1.0) * shine * body * 0.9;
        }
    }
    return col;
}
"""

/**
 * Bouncing cover: the album cover crossing the screen and bouncing off its edges, leaving a
 * stack of fading copies and a coloured trail behind it. Each kick swells it; the bass
 * brightens the trail.
 */
internal const val COVERBOUNCE_BODY = """
vec3 shade(vec2 p) {
    vec2 uv = vPos * 0.5 + 0.5;
    vec2 q = vec2(vPos.x * uAspect, vPos.y);
    vec3 col = max(prevAt(uv) * 0.955 - 0.004, 0.0);
    float h = 0.24 * (1.0 + 0.1 * uKick);
    // Bounce speeds whose double is a whole number keep uTime's wrap seamless.
    vec2 c = vec2(tri(uTime * 2.5) * (uAspect - 0.27), tri(uTime * 3.5 + 0.25) * 0.73);
    vec2 d = q - c;
    float dist = coverDist(d, h);
    float edge = exp(-abs(dist) * 60.0);
    col = max(col, colorAt(uPhase * 0.5) * edge * (0.5 + 0.7 * uLow));
    vec3 cover = texture2D(uTex, vec2(d.x, -d.y) / (2.0 * h) + 0.5).rgb;
    return mix(col, cover, 1.0 - smoothstep(0.0, 0.006, dist));
}
"""

/**
 * Ribbons: five glowing ribbons weaving across the screen, each swelling with its own part of
 * the music — two with the bass, two with the mids, one with the treble — and widening on a
 * kick.
 */
internal const val RIBBONS_BODY = """
vec3 shade(vec2 p) {
    vec3 col = colorAt(0.66) * 0.02;
    for (int i = 0; i < 5; i++) {
        float fi = float(i);
        float level = i == 0 ? uLow : (i == 1 ? uMid : (i == 2 ? uHigh : (i == 3 ? uLow : uMid)));
        float k1 = 1.1 + fi * 0.37;
        float k2 = 2.3 + fi * 0.51;
        float t1 = uPhase * PI * (fi < 2.5 ? 1.0 : -1.0) + fi * 1.3;
        float t2 = uTime * PI * 2.0 * (1.0 + fi) - fi;
        float gain = 0.8 + 0.6 * level;
        float y = (0.35 * sin(p.x * k1 + t1) + 0.2 * sin(p.x * k2 - t2)) * gain + (fi - 2.0) * 0.08;
        float slope = (0.35 * k1 * cos(p.x * k1 + t1) + 0.2 * k2 * cos(p.x * k2 - t2)) * gain;
        float d = abs(p.y - y) / sqrt(1.0 + slope * slope);
        float width = 0.004 + 0.012 * (0.5 + 0.5 * sin(p.x * 2.0 + fi + uTime * PI * 2.0)) + 0.01 * uKick;
        vec3 hue = colorAt(fi / 5.0 + uPhase * 0.25);
        col += hue * (smoothstep(width, 0.0, d) * 0.9 + exp(-d * 18.0) * 0.12) * (0.6 + 0.6 * level);
    }
    return col;
}
"""
