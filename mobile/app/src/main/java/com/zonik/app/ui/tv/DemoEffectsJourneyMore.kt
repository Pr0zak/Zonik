package com.zonik.app.ui.tv

/**
 * Six more Journey worlds (2026-12-22), spliced into [JOURNEY_BODY] between its two halves and
 * reached from them through jBackN, jEnvN and jShadeN. The rules at the top of
 * DemoEffectsJourney.kt hold here too: everything is camera-relative, repeats within the 6π
 * wrap, and keeps its angles wrapped.
 *
 * 32. Cover tunnel: six flat walls tiled with covers from the listener's own albums (an atlas in
 *    uPrev, uCovers of them; the playing cover alone without it). Tiles light with the spectrum,
 *    a wave of light runs away down the walls on a kick, and one tile in eight flips over.
 * 33. Sound tunnel: the walls are the last few seconds of the music: the spectrum round them,
 *    bass on the floor and treble overhead, and time along them, the newest sound nearest.
 * 34. Black hole: a disc of light round a hole that bends the stars and the far side of the disc
 *    over itself. A drop pulls the camera through and out again far off.
 * 35. Rollercoaster: neon rails through deep dips, corkscrews, S-rolls and stretches upside down
 *    (JourneyPath.hills, CoasterTrack),
 *    fireworks overhead on the kicks.
 * 36. Vinyl canyon: along one groove of a giant record, the groove's walls cut by the music, the
 *    record's label turning on the horizon.
 * 37. Mirror tunnel: mirrored walls that fold between a hexagon and a triangle, each ray followed
 *    through three reflections.
 *
 * 38. Pattern landscape: the bright parts of a flat effect (LiveScene) rise into hills and towers.
 *
 * The black hole is worked out in closed form: nothing is marched. In the mirror tunnel only the
 * first wall is marched to; the reflections are closed form.
 */
internal const val JOURNEY_BODY_N = """
#if VARIANT >= 32
#if VARIANT == 34 || VARIANT == 35
const float JFAR = 15.0;
#elif VARIANT == 33
const float JFAR = 11.0;
#else
const float JFAR = 13.0;
#endif
float jStars(vec3 rd);

// The spectrum's recent past: band 0..63, and how long ago in rows (0 the newest, 30 the oldest).
float jPast(float b, float rows) {
    return texture2D(uHeight, vec2((b + 0.5) / 64.0, fract((uHistory - 0.5 - clamp(rows, 0.0, 30.0)) / 32.0))).r;
}

#if VARIANT == 32 || VARIANT == 37
// The six walls round the flight, as three axes with a wall at each end: ap holds the distance to
// the even walls (at 0, 120 and 240 degrees) and to the odd ones between them.
float jSix(vec2 o, vec2 ap) {
    float a = max(o.x - ap.x, -o.x - ap.y);
    float d1 = dot(o, vec2(0.5, 0.8660254));
    float d2 = dot(o, vec2(-0.5, 0.8660254));
    return -max(a, max(max(d1 - ap.y, -d1 - ap.x), max(d2 - ap.x, -d2 - ap.y)));
}

// Which wall a point is nearest, 0..5 going round, and the way out through it.
void jSide(vec2 o, vec2 ap, out float side, out vec2 n) {
    float best = -99.0;
    side = 0.0;
    n = vec2(1.0, 0.0);
    for (int i = 0; i < 3; i++) {
        vec2 ax = i == 0 ? vec2(1.0, 0.0) : (i == 1 ? vec2(0.5, 0.8660254) : vec2(-0.5, 0.8660254));
        float d = dot(o, ax);
        bool odd = i == 1;
        float dp = d - (odd ? ap.y : ap.x);
        float dm = -d - (odd ? ap.x : ap.y);
        if (dp > best) { best = dp; side = float(i); n = ax; }
        if (dm > best) { best = dm; side = float(i) + 3.0; n = -ax; }
    }
}
#endif

#if VARIANT == 32
// One cover: tile (side, row) at uv, a different picture each time it has flipped.
vec3 jCover(float side, float row, float turn, vec2 uv) {
    vec2 f = clamp(uv, 0.01, 0.99);
    if (uCovers < 0.5) return texture2D(uTex, vec2(f.x, 1.0 - f.y)).rgb;
    float i = floor(mod(floor(hash(vec2(side + 1.0, row + 2.0)) * uCovers) + turn * 5.0, uCovers));
    vec2 cell = vec2(mod(i, 4.0), floor(i / 4.0));
    return texture2D(uPrev, (cell + vec2(f.x, 1.0 - f.y)) * 0.25).rgb;
}

const float WALLR = 1.05;
vec3 jWall(vec3 q, vec2 off, vec3 rd, float hue) {
    float side; vec2 n;
    jSide(off, vec2(WALLR), side, n);
    float u = dot(off, vec2(-n.y, n.x)) / (WALLR * 1.1547);
    float v = (q.z + jCam.w) / JCELL;
    float row = jCellZ(floor(v));
    vec2 g = vec2(u, fract(v) - 0.5);
    float h = hash(vec2(side * 3.1 + 1.0, row + 4.0));
    // One tile in eight turns over on each kick, showing another cover from halfway round.
    float grp = floor(h * 7.99);
    float mine = abs(mod(uKicks, 8.0) - grp) < 0.5 ? 1.0 : 0.0;
    float turn = floor(mod(uKicks - grp + 256.0, 256.0) / 8.0) - mine * step(0.5, uKick) + 32.0;
    float squeeze = mix(1.0, max(abs(cos(PI * uKick)), 0.04), mine);
    vec2 uv = vec2(g.x / squeeze, g.y) / 0.92 + 0.5;
    float inside = step(abs(uv.x - 0.5), 0.5) * step(abs(uv.y - 0.5), 0.5);
    float lvl = band(floor(fract(h * 7.3) * 44.0) + 3.0);
    // The kick's light running away down the walls.
    float wave = exp(-abs(q.z - (1.0 - uKick) * JFAR) * 1.1) * smoothstep(0.02, 0.3, uKick);
    vec3 cov = jCover(side, row, turn, uv);
    vec3 col = cov * (0.32 + 0.75 * lvl + 0.9 * wave) * inside;
    float edge = max(abs(g.x), abs(g.y));
    float frame = smoothstep(0.445, 0.475, edge);
    vec3 fc = colorAt(hue * 2.0 + side / 6.0 + row * 0.0625);
    col = mix(col, fc * (0.15 + 0.9 * lvl + 0.8 * uBeat + 1.2 * wave), frame);
    return col;
}
#endif

#if VARIANT == 37
// Folding: the odd walls slide out until the even three alone make a triangle, and back; the
// whole tunnel turns a sixth with each fold.
float jFold() {
    float f = uFlip < 1.0 ? uFlip : 2.0 - uFlip;
    return f * f * (3.0 - 2.0 * f);
}
vec2 jFoldAp(float f) { return mix(vec2(1.05, 1.05), vec2(0.86, 1.72), f); }
vec2 jFoldTurn(vec2 a, float dir) {
    float tw = jFold() * 1.0471976;
    float s = sin(tw) * dir;
    float c = cos(tw);
    return vec2(a.x * c + a.y * s, -a.x * s + a.y * c);
}

vec3 jWall(vec3 q, vec2 off, vec3 rd, float hue) {
    float f = jFold();
    vec2 ap = jFoldAp(f);
    // From here on the tunnel is taken as straight: the mirrors only need to look right.
    vec2 l = jFoldTurn(off, 1.0);
    vec3 d = vec3(jFoldTurn(rd.xy, 1.0), rd.z);
    float z = q.z;
    float total = 0.0;
    float w = 1.0;
    vec3 col = vec3(0.0);
    for (int b = 0; b < 3; b++) {
        float side; vec2 n;
        jSide(l, ap, side, n);
        float even = mod(side, 2.0) < 0.5 ? 1.0 : 0.0;
        // Along the wall: 0 in the middle, 1 at its corners. In a triangle the even walls are long.
        float len = even > 0.5 ? mix(0.606, 1.49, f) : mix(0.606, 0.05, f);
        float u = dot(l, vec2(-n.y, n.x)) / len;
        float zz = 3.0 * z + jCam.y;
        float fog = 1.0 - smoothstep(3.0, JFAR, z + total * 0.3);
        float lvl = band(floor(fract(side * 0.37 + 0.1) * 44.0) + 3.0);
        vec3 wc = colorAt(hue * 2.0 + side * 0.17 + float(b) * 0.12);
        // Glowing corners, chevrons of light running down every wall, frames across the tunnel.
        float corner = exp(-(1.0 - min(abs(u), 1.0)) * 18.0);
        float chev = abs(fract((zz + abs(u) * 2.0) / TAU * 1.0 - uTime * 4.0) - 0.5);
        float line = smoothstep(0.1, 0.03, chev) * step(abs(u), 0.8);
        float frame = exp(-abs(fract(zz / TAU) - 0.5) * 60.0);
        col += wc * (0.025 + corner * (0.3 + 0.8 * uBeat) + line * (0.2 + 1.3 * lvl) + frame * (0.35 + 1.0 * uKick)) * w * fog;
        // On into the mirror: turned back at the wall, then straight to the next one.
        d.xy -= 2.0 * dot(d.xy, n) * n;
        l -= n * 0.02;
        w *= 0.62;
        float t = 9.0;
        for (int i = 0; i < 3; i++) {
            vec2 ax = i == 0 ? vec2(1.0, 0.0) : (i == 1 ? vec2(0.5, 0.8660254) : vec2(-0.5, 0.8660254));
            float dn = dot(ax, d.xy);
            bool pos = dn > 0.0;
            float r = (i == 1) != pos ? ap.x : ap.y;
            t = min(t, (r - (pos ? 1.0 : -1.0) * dot(ax, l)) / max(abs(dn), 0.02));
        }
        t = max(t, 0.0);
        l += d.xy * t;
        z += d.z * t;
        total += t;
    }
    return col;
}
#endif

#if VARIANT == 34
// The disc of light at a point in its plane (relative to the hole): colour, and how solid.
vec4 jDisc(vec3 x, float hue) {
    float r = length(x);
    float dens = smoothstep(1.75, 2.15, r) * (1.0 - smoothstep(3.4, 5.6, r));
    if (dens <= 0.0) return vec4(0.0);
    float a = fastAtan2(x.z, x.x);
    float swirl = a * 3.0 + 9.0 * log(r) - uTime * PI * 14.0;
    float arms = 0.55 + 0.45 * sin(wrapA(swirl)) * sin(wrapA(a * 5.0 - 13.0 * log(r) - uTime * PI * 10.0));
    float lvl = band(floor(clamp((r - 1.75) / 3.8, 0.0, 1.0) * 46.0) + 2.0);
    float rings = 0.7 + 0.3 * sin(r * 26.0);
    // White hot inside, the palette further out; the side turning toward us is brighter.
    vec3 c = mix(vec3(1.0, 0.92, 0.8), colorAt(hue * 2.0 + r * 0.16), smoothstep(1.8, 3.2, r));
    float toward = 1.0 + 0.55 * sin(a);
    return vec4(c * arms * rings * toward * (0.45 + 1.3 * lvl + 0.5 * uKick), dens);
}

vec3 jHole(vec3 rd, float hue) {
    float dist = 7.2 - 1.2 * uLow;
    float y = uDrop.y;
    if (y > 0.0 && y < 1.0) dist = y < 0.5 ? mix(dist, 1.6, smoothstep(0.0, 0.5, y)) : mix(22.0, dist, smoothstep(0.5, 1.0, y));
    vec3 c = normalize(vec3(0.04, 0.05, 1.0)) * dist;
    float tca = dot(c, rd);
    vec3 p = rd * tca - c;
    float b = length(p);
    vec3 pd = p / max(b, 0.01);
    float front = tca > 0.0 ? 1.0 : 0.0;
    float bend = min(1.9 / max(b, 0.4), 2.8) * front;
    vec3 d2 = rd * cos(bend) - pd * sin(bend);
    float hole = smoothstep(1.42, 1.32, b) * front;
    // The sky as bent past it: stars, and clouds of colour winding inward.
    float a = fastAtan2(p.y, p.x);
    float lb = log(max(b, 0.2));
    float cloud = 0.5 + 0.5 * sin(wrapA(a * 3.0 + lb * 5.0 + uTime * PI * 6.0));
    cloud *= 0.55 + 0.45 * sin(wrapA(a * 5.0 - lb * 7.0 + uTime * PI * 4.0));
    vec3 col = colorAt(hue * 2.0 + 0.55 + 0.12 * lb) * (0.05 + 0.5 * cloud * cloud) * (0.6 + 0.9 * uMid);
    // Streaks of light falling in from all round, quicker with the music.
    float lane = floor(a / TAU * 40.0);
    float hl = hash(vec2(lane, 9.0));
    float fall = fract(lb * 0.55 + uTime * (6.0 + floor(hl * 4.0) * 2.0) + hl);
    float streak = smoothstep(0.5, 0.95, fall) * smoothstep(1.0, 0.95, fall) * exp(-abs(fract(a / TAU * 40.0) - 0.5) * 9.0) * step(0.25, hl);
    col += colorAt(hue * 2.0 + hl) * streak * (0.25 + 1.1 * band(floor(hl * 44.0) + 3.0)) * smoothstep(1.4, 3.0, b);
    vec3 sd = vec3(d2.xy, abs(d2.z));
    col += vec3(1.0) * jStars(sd) * 1.3;
    col *= 1.0 - hole;
    vec3 nrm = normalize(vec3(0.2 * sin(wrapA(uTime * PI)), 1.0, -0.3));
    // The far side of the disc, lifted over and under the hole by the bending.
    float den = dot(d2, nrm);
    float s = -dot(p, nrm) / (abs(den) > 0.01 ? den : 0.01);
    if (s > 0.0 && s < 12.0 && front > 0.5) {
        vec4 k = jDisc(p + d2 * s, hue);
        col = mix(col, k.rgb, k.a * (1.0 - hole) * 0.9);
    }
    col += mix(vec3(1.0, 0.9, 0.75), colorAt(hue * 2.0 + 0.1), 0.35) * exp(-abs(b - 1.47) * 15.0) * front * (0.8 + 0.9 * uKick);
    // The near side, straight across in front.
    den = dot(rd, nrm);
    s = dot(c, nrm) / (abs(den) > 0.01 ? den : 0.01);
    if (s > 0.0 && s < tca) {
        vec4 k = jDisc(rd * s - c, hue);
        col = mix(col, k.rgb, k.a * 0.92);
    }
    return col;
}
#endif

#if VARIANT == 35
// How far the track is rolled at z (CoasterTrack.rollAt): the camera rolls with it.
vec2 jOnTrack(vec2 off, float z) {
    float u = (z - uTrack.x) / uTrack.y;
    // Only a roll needs turning; most of the track is level.
    if (uPathOn < 0.5 || abs(u) > 1.0) return off;
    float a;
    if (uTrack.w > 1.5) a = 1.9 * sin(PI * u) * (1.0 - u * u);
    else if (uTrack.w > 0.5) a = PI * (smoothstep(-1.0, -0.4, u) + smoothstep(0.4, 1.0, u));
    else a = TAU * smoothstep(-1.0, 1.0, u);
    a = wrapA(a * uTrack.z);
    vec2 cs = vec2(cos(a), sin(a));
    return vec2(off.x * cs.x + off.y * cs.y, -off.x * cs.y + off.y * cs.x);
}

// The night over the fairground: stars, a band of light on the horizon lit by the spectrum, a
// grid of lights far below, and a firework for each of the last kicks.
vec3 jFair(vec3 ro, vec3 rd, float hue) {
    vec3 col = mix(colorAt(hue * 2.0 + 0.7) * 0.1, vec3(0.0, 0.004, 0.02), smoothstep(-0.05, 0.5, rd.y));
    if (rd.y < -0.02) {
        float t = (-3.6 - ro.y) / rd.y;
        vec2 g = vec2(ro.x + rd.x * t, ro.z + rd.z * t + jCam.w) / (JCELL / 2.0);
        vec2 e = abs(fract(g) - 0.5);
        vec2 id = floor(g);
        float h = hash(vec2(id.x, mod(id.y + jCell * 2.0, JCELLS * 2.0)));
        float lvl = band(floor(h * 44.0) + 3.0);
        float fog = 1.0 - smoothstep(6.0, 24.0, t);
        col += colorAt(hue * 2.0 + 0.2) * exp(-(0.5 - max(e.x, e.y)) * 26.0) * (0.25 + 0.6 * uLow) * fog;
        col += colorAt(hue * 2.0 + h) * smoothstep(0.32, 0.05, length(fract(g) - 0.5)) * step(0.5, h) * (0.1 + 1.3 * lvl) * fog;
        return col;
    }
    float az = fastAtan2(rd.x, rd.z) / PI;
    col += colorAt(az + hue * 2.0) * band(floor(abs(az) * 60.0) + 1.0) * exp(-abs(rd.y - 0.02) * 12.0) * 0.6;
    col += vec3(1.0) * jStars(rd);
    vec2 sv = rd.xy / max(rd.z, 0.3);
    for (int i = 0; i < 4; i++) {
        float age = i == 0 ? uRings.x : (i == 1 ? uRings.y : (i == 2 ? uRings.z : uRings.w));
        if (age < 0.0 || age > 2.0) continue;
        vec2 o = uDrops[i];
        vec2 v = sv - vec2(o.x * 0.7, 0.45 + 0.35 * abs(o.y));
        v.y += age * age * 0.05;
        float r = length(v);
        if (r > 0.62) continue;
        float grow = 0.42 * (1.0 - exp(-age * 2.6));
        float ray = abs(fract(fastAtan2(v.y, v.x) / TAU * 18.0) - 0.5);
        float spark = exp(-abs(r - grow) * 34.0) * exp(-ray * 5.0) + exp(-ray * 9.0) * smoothstep(grow, grow * 0.3, r) * 0.22;
        col += colorAt(hue * 2.0 + float(i) * 0.27) * spark * (1.0 - age * 0.5) * 1.7;
    }
    return col;
}
#endif

#if VARIANT == 36
// Over the record: its label turning on the horizon, the playing cover on it, and light sliding
// round the grooves outside.
vec3 jRecord(vec3 rd, float hue) {
    // The same ahead and behind, so a look back finds it too.
    vec2 v = rd.xy / max(abs(rd.z), 0.25) - vec2(0.0, 0.42);
    float r = length(v);
    float size = 0.5 + 0.04 * uLow + 0.03 * uKick;
    float a = wrapA(uTime * PI * 6.0);
    vec2 l = vec2(v.x * cos(a) - v.y * sin(a), v.x * sin(a) + v.y * cos(a));
    vec3 col = colorAt(hue * 2.0 + 0.6) * 0.03;
    float groove = 0.75 + 0.25 * sin(r * 150.0);
    float ang = fastAtan2(v.y, v.x);
    float sheen = pow(0.5 + 0.5 * cos(wrapA(2.0 * ang + 0.8)), 8.0) + 0.6 * pow(0.5 + 0.5 * cos(wrapA(2.0 * ang - 1.4)), 14.0);
    float lvl = band(floor(clamp((r - size) * 28.0, 0.0, 44.0)) + 2.0);
    if (abs(rd.z) > 0.1) col += colorAt(hue * 2.0 + r * 0.7) * groove * (sheen * 0.32 + lvl * 0.4) * smoothstep(2.6, 0.5, r);
    if (r < size && abs(rd.z) > 0.1) {
        vec3 c = texture2D(uTex, vec2(l.x, -l.y) / (2.0 * size) + 0.5).rgb * (0.85 + 0.5 * uKick);
        col = mix(c, vec3(0.0), smoothstep(0.045, 0.035, r));
    }
    return col + colorAt(hue * 2.0 + 0.1) * exp(-abs(r - size) * 40.0) * (0.5 + 0.9 * uBeat);
}
#endif

#if VARIANT == 38
// The flat effect lying over the land (GROUND_FRAGMENT): its colours, and the height in alpha.
// One picture is 8.4 wide and half a cell long; past its edges, mirrored.
vec4 jLandPic(vec3 q) {
    vec2 uv = 1.0 - abs(mod(vec2(0.5 + q.x / 8.4, jCellPos(q).z / JCELL * 2.0), 2.0) - 1.0);
    return texture2D(uLive, clamp(uv, 0.006, 0.994));
}

// How high the land is, 0..1: the picture's brightness, or low dunes while there is none. It
// stays low along the path.
float jLand(vec3 q, vec2 off) {
    float dunes = 0.2 + 0.1 * sin(wrapA(1.7 * q.x)) * sin(wrapA(3.0 * q.z + jCam.y));
    float h = dunes;
    if (uLiveK.w > 0.0) h = mix(dunes, jLandPic(q).a, uLiveK.w);
    return h * mix(0.28, 1.0, smoothstep(0.4, 1.8, abs(off.x)));
}
const float LANDH = 2.5;
#endif

vec3 jBackN(vec3 ro, vec3 rd, float hue) {
#if VARIANT == 34
    return jHole(rd, hue);
#elif VARIANT == 35
    return jFair(ro, rd, hue);
#elif VARIANT == 36
    return jRecord(rd, hue);
#elif VARIANT == 38
    // Night over the land: stars, and a glow along the horizon that swells with the bass.
    float el = max(rd.y, 0.0);
    return colorAt(hue * 2.0 + 0.6) * 0.04 + vec3(1.0) * jStars(rd) * smoothstep(0.05, 0.25, el) * 0.7
         + colorAt(hue * 2.0 + 0.1) * exp(-el * 7.0) * (0.2 + 0.4 * uLow + 0.2 * uBeat);
#else
    // Down a tunnel: a glow at the far end that swells with the bass.
    return colorAt(hue * 2.0 + 0.3) * (0.02 + 0.1 * uLow + 0.1 * uKick);
#endif
}

// How far a vinyl wall leans in at a height: 0 in the groove, 1 on the ridge beside it.
float jRidge(float x) { return abs(fract(x / 3.2 + 0.5) - 0.5) * 2.0; }

float jEnvN(vec3 q, vec2 off) {
#if VARIANT == 38
    float y = off.y + 1.3;
    if (y > LANDH + 0.15) return y - LANDH;
    return (y - LANDH * jLand(q, off) * (0.88 + 0.12 * uKick)) * 0.5;
#elif VARIANT == 32
    return jSix(off, vec2(WALLR)) * 0.9;
#elif VARIANT == 37
    return jSix(jFoldTurn(off, 1.0), jFoldAp(jFold())) * 0.9;
#elif VARIANT == 33
    float r = length(off);
    float a = abs(fastAtan2(off.x, -off.y)) / PI;
    float h = jPast(a * 46.0 + 1.0, abs(q.z) * 2.6);
    return (1.2 - 0.62 * h * smoothstep(0.0, 0.8, abs(q.z)) - r) * 0.6;
#elif VARIANT == 35
    // Well clear of the track and its frames: no need for the parts.
    float far = max(abs(off.x), abs(off.y));
    if (far > 2.4) return (far - 1.8) * 0.68;
    vec2 l = jOnTrack(off, q.z);
    float rail = length(vec2(abs(l.x) - 0.3, l.y + 0.42)) - 0.035;
    float spine = length(vec2(l.x, l.y + 0.62)) - 0.06;
    float z = (fract((3.0 * q.z + jCam.y) / TAU * 4.0) - 0.5) * JCELL * 0.25;
    vec2 k = abs(vec2(l.y + 0.5, z)) - vec2(0.03, 0.025);
    float tie = max(max(k.x, k.y), abs(l.x) - 0.34);
    // A frame of light over the track, every third of a cell's nine.
    float fz = (fract((3.0 * q.z + jCam.y) / TAU) - 0.5) * JCELL;
    float hoop = length(vec2(abs(max(abs(l.x), abs(l.y)) - 1.15), fz)) - 0.035;
    return min(min(min(rail, spine), tie), hoop) * 0.68;
#elif VARIANT == 36
    float s = jRidge(off.x);
    float cut = jPast(4.0 + s * 40.0, abs(q.z) * 2.2);
    return (off.y + 1.05 - smoothstep(0.22, 0.96, s) * 1.75 - 0.4 * cut * smoothstep(0.3, 0.7, s)) * 0.42;
#else
    return 9.0;
#endif
}

vec3 jShadeN(vec3 q, vec2 off, vec3 n, vec3 rd, float hue) {
    float facing = clamp(dot(n, -rd), 0.0, 1.0);
#if VARIANT == 38
    // The picture's own colours, lit from the side and from within: the higher, the brighter,
    // with contour lines climbing on the beat.
    float h = jLand(q, off);
    vec3 pic = mix(colorAt(hue * 2.0 + h * 0.5) * 0.25, jLandPic(q).rgb, uLiveK.w);
    float light = clamp(dot(n, normalize(vec3(-0.5, 0.6, -0.5))), 0.0, 1.0);
    vec3 col = pic * (0.3 + 0.8 * light + 0.5 * h + 0.4 * uKick * h);
    col /= 1.0 + 0.45 * max(col.r, max(col.g, col.b));    // bright pictures keep their colours
    float line = exp(-abs(fract(h * 9.0 - uTime * 4.0) - 0.5) * 16.0);
    col += colorAt(hue * 2.0 + h * 0.4 + 0.2) * line * (0.1 + 0.4 * uBeat) * smoothstep(0.02, 0.15, h);
    return col + colorAt(hue * 2.0 + 0.5) * pow(1.0 - facing, 4.0) * 0.12;
#elif VARIANT == 32 || VARIANT == 37
    return jWall(q, off, rd, hue);
#elif VARIANT == 33
    float a = abs(fastAtan2(off.x, -off.y)) / PI;
    float rows = abs(q.z) * 2.6;
    float h = jPast(a * 46.0 + 1.0, rows);
    vec3 c = colorAt(hue * 2.0 + a * 0.6 + h * 0.15);
    vec3 col = c * (0.03 + 0.2 * facing) + c * h * h * (0.7 + 1.5 * facing) + vec3(1.0) * pow(h, 6.0) * 0.5;
    // Lines round the walls and along them, standing still as the flight passes them.
    float ring = exp(-abs(sin(wrapA(1.5 * (3.0 * q.z + jCam.y)))) * 16.0);
    float lane = exp(-abs(fract(a * 12.0) - 0.5) * 22.0);
    return col + colorAt(hue * 2.0 + 0.5) * (ring * (0.16 + 0.7 * uBeat) + lane * 0.12) * (0.4 + h);
#elif VARIANT == 35
    vec2 l = jOnTrack(off, q.z);
    float zz = 3.0 * q.z + jCam.y;
    if (max(abs(l.x), abs(l.y)) > 0.95) {
        float id = jCellZ(floor(jCellPos(q).z / JCELL));
        return colorAt(hue * 2.0 + id * 0.11) * (0.45 + 1.5 * band(floor(fract(id * 0.37) * 44.0) + 3.0) + 0.8 * uKick);
    }
    if (l.y < -0.46) return colorAt(hue * 2.0 + 0.6) * (0.08 + 0.35 * facing + 0.5 * uBeat);
    // Light racing ahead along the rails.
    float race = pow(0.5 + 0.5 * sin(wrapA(zz - uTime * PI * 20.0)), 8.0);
    return colorAt(hue * 2.0 + 0.1) * (0.5 + 0.7 * uLow + 1.2 * race) + vec3(1.0) * pow(facing, 12.0) * 0.3;
#elif VARIANT == 36
    // Black vinyl: fine grooves, a hard rainbow sheen, and the cut wall lit by what cut it.
    float s = jRidge(off.x);
    float cut = jPast(4.0 + s * 40.0, abs(q.z) * 2.2);
    float fine = 0.6 + 0.4 * sin(s * 190.0);
    float sheen = pow(clamp(dot(reflect(rd, n), normalize(vec3(0.0, 0.5, 1.0))), 0.0, 1.0), 6.0);
    vec3 col = vec3(0.012) * (0.5 + facing) + colorAt(hue * 2.0 + s * 0.8 + q.z * 0.05) * sheen * fine * (0.4 + 0.4 * uMid);
    col += colorAt(hue * 2.0 + s * 0.6) * cut * cut * fine * 1.5;
    // The bottom of the groove, where the needle runs.
    return col + colorAt(hue * 2.0 + 0.1) * exp(-abs(off.x) * 9.0) * (0.25 + 0.9 * uBeat + 0.7 * uLow);
#else
    return vec3(0.0);
#endif
}
#endif
"""
