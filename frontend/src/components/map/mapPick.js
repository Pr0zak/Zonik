// Finding and picking tracks on the sound atlas. Plain functions over the page's
// points ({ i, id, title, artist, x, y, plays }), so they can be tested without a page.

const plain = (s) => (s || '').toLowerCase().normalize('NFD').replace(/\p{Mn}/gu, '').replace(/[^\p{L}\p{N}]+/gu, ' ').trim();

/** Artists and songs whose name holds the query, best first. */
export function findOnMap(points, query, { artists = 5, songs = 6 } = {}) {
	const q = plain(query);
	if (q.length < 2) return { artists: [], songs: [] };
	const rank = (name) => (name === q ? 0 : name.startsWith(q) ? 1 : (' ' + name).includes(' ' + q) ? 2 : name.includes(q) ? 3 : 9);
	const byArtist = new Map(), hits = [];
	for (const p of points) {
		const a = plain(p.artist), r = rank(a);
		if (r < 9) {
			let e = byArtist.get(a);
			if (!e) byArtist.set(a, (e = { name: p.artist, rank: r, idxs: [] }));
			e.idxs.push(p.i);
		}
		const t = plain(p.title), s = rank(t);
		// "beck loser" names both.
		if (s < 9) hits.push({ p, rank: s });
		else if (q.includes(' ') && r === 9 && q.split(' ').every((w) => (' ' + a + ' ' + t).includes(' ' + w))) hits.push({ p, rank: 2.5 });
	}
	return {
		artists: [...byArtist.values()].sort((a, b) => a.rank - b.rank || b.idxs.length - a.idxs.length).slice(0, artists),
		songs: hits.sort((a, b) => a.rank - b.rank || (b.p.plays || 0) - (a.p.plays || 0)).slice(0, songs).map((h) => h.p),
	};
}

const onMap = (p) => p.x != null && p.y != null;
const dist2 = (p, x, y) => (p.x - x) ** 2 + (p.y - y) ** 2;

/**
 * `size` tracks round a spot. `taste` runs from -1 (tracks you play most) through 0 (just
 * the closest) to 1 (never played); the further from 0, the wider it looks for them.
 */
export function pickAround(points, visible, spot, size, taste = 0) {
	const near = points.filter((p) => visible[p.i] && onMap(p))
		.map((p) => ({ p, d: dist2(p, spot.x, spot.y) }))
		.sort((a, b) => a.d - b.d)
		.slice(0, size * (1 + Math.round(Math.abs(taste) * 5)));
	const pull = Math.abs(taste);
	if (pull) {
		const wanted = near.map((_, k) => k).sort((a, b) => {
			const pa = near[a].p.plays || 0, pb = near[b].p.plays || 0;
			return (taste > 0 ? pa - pb : pb - pa) || a - b;
		});
		const place = [];
		let last = null, tie = 0;
		wanted.forEach((k, r) => {
			// Tracks played equally often share a place, so distance decides between them.
			const plays = near[k].p.plays || 0;
			if (plays !== last) { tie = r; last = plays; }
			place[k] = tie;
		});
		near.forEach((n, k) => { n.score = k * (1 - pull) + place[k] * pull; });
		near.forEach((n, k) => { n.k = k; });
		near.sort((a, b) => a.score - b.score || a.k - b.k);
	}
	return near.slice(0, size).map((n) => n.p.i);
}

/** `size` tracks along a drawn line, in the order the line passes them. */
export function pickAlong(points, visible, line, size) {
	const cands = points.filter((p) => visible[p.i] && onMap(p));
	if (!line.length || !cands.length) return [];
	const at = [0];
	for (let k = 1; k < line.length; k++) at.push(at[k - 1] + Math.hypot(line[k].x - line[k - 1].x, line[k].y - line[k - 1].y));
	const total = at.at(-1), out = [], used = new Set();
	let seg = 0, lastArtist = null;
	const n = Math.min(size, cands.length);
	for (let s = 0; s < n; s++) {
		const want = n === 1 ? 0 : (total * s) / (n - 1);
		while (seg < at.length - 2 && at[seg + 1] < want) seg++;
		const span = (at[seg + 1] ?? 0) - at[seg];
		const t = span > 0 ? Math.min(1, (want - at[seg]) / span) : 0;
		const a = line[seg], b = line[seg + 1] ?? a;
		const x = a.x + (b.x - a.x) * t, y = a.y + (b.y - a.y) * t;
		let best = null, bd = Infinity;
		for (const p of cands) {
			if (used.has(p.i)) continue;
			// The same artist twice running only when they're clearly the closest.
			const d = Math.sqrt(dist2(p, x, y)) + (p.artist && p.artist === lastArtist ? 0.02 : 0);
			if (d < bd) { bd = d; best = p; }
		}
		if (!best) break;
		used.add(best.i); lastArtist = best.artist; out.push(best.i);
	}
	return out;
}

/** Tracks per area: each one belongs to the area with the closest centre. */
export function areaMembers(points, visible, areas) {
	const out = areas.map(() => []);
	if (!areas.length) return out;
	for (const p of points) {
		if (!visible[p.i] || !onMap(p)) continue;
		let best = 0, bd = Infinity;
		for (let k = 0; k < areas.length; k++) {
			const d = dist2(p, areas[k].x, areas[k].y);
			if (d < bd) { bd = d; best = k; }
		}
		out[best].push(p.i);
	}
	return out;
}

/** Which size of area suits a zoom: broad ones first, small ones close up. */
export const areaLevel = (zoom, levels) => Math.min(levels - 1, zoom < 1.8 ? 0 : zoom < 4.5 ? 1 : 2);

export const areaName = (a) => [a.style, (a.artists || []).join(', ')].filter(Boolean).join(': ') || 'Unnamed area';
