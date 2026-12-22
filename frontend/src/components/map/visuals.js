// Pure helpers for the cover wall, release timeline, artist web and monthly river.

/** The albums answer (one array per field) as a list of albums. */
export function toAlbums(d) {
	const keys = ['id', 'title', 'artist', 'year', 'family', 'tracks', 'plays', 'played', 'slot', 'hue', 'colour', 'light'];
	return (d?.id || []).map((_, i) => Object.fromEntries([['i', i], ...keys.map((k) => [k, d[k][i]])]));
}

/** Rows and columns that fill a box with n square tiles. */
export function wallShape(n, width, height) {
	if (!n || width <= 0 || height <= 0) return { cols: 1, rows: 0 };
	const cols = Math.max(1, Math.ceil(Math.sqrt((n * width) / height)));
	return { cols, rows: Math.ceil(n / cols) };
}

// Below this a cover reads as black, white or grey, and its hue means nothing.
export const GREY = 9;

/**
 * Where each cover goes on the wall: a list of albums (or null) by tile, row after row.
 * By colour the columns run through the rainbow, light at the top, with the greys last.
 */
export function wallOrder(albums, by, cols, rows) {
	if (by === 'year') return [...albums].sort((a, b) => (a.year ?? 9999) - (b.year ?? 9999) || a.i - b.i);
	if (by === 'plays') return [...albums].sort((a, b) => b.plays - a.plays || a.i - b.i);
	// Red sits at both ends of the hue circle; starting at 340 keeps it in one piece.
	const turn = (h) => (h + 20) % 360;
	const bright = albums.filter((a) => a.colour > GREY).sort((a, b) => turn(a.hue) - turn(b.hue) || a.i - b.i);
	const grey = albums.filter((a) => a.colour <= GREY).sort((a, b) => b.light - a.light || a.i - b.i);
	const line = [...bright, ...grey];
	const out = new Array(cols * rows).fill(null);
	for (let c = 0; c < cols; c++) {
		const col = line.slice(c * rows, (c + 1) * rows).sort((a, b) => b.light - a.light || a.i - b.i);
		col.forEach((a, r) => { out[r * cols + c] = a; });
	}
	return out;
}

/** One bar per year from the first to the last, empty years included. */
export function yearBars(albums) {
	const by = new Map();
	let unknown = 0;
	for (const a of albums) {
		if (a.year == null) { unknown += a.tracks; continue; }
		const y = by.get(a.year) || { year: a.year, tracks: 0, played: 0, plays: 0, albums: 0 };
		y.tracks += a.tracks; y.played += a.played; y.plays += a.plays; y.albums++;
		by.set(a.year, y);
	}
	if (!by.size) return { bars: [], unknown };
	const ys = [...by.keys()], bars = [];
	for (let y = Math.min(...ys); y <= Math.max(...ys); y++) bars.push(by.get(y) || { year: y, tracks: 0, played: 0, plays: 0, albums: 0 });
	return { bars, unknown };
}

/** The same per decade, with the share of its songs played at least once. */
export function decades(bars) {
	const by = new Map();
	for (const b of bars) {
		const d = Math.floor(b.year / 10) * 10, e = by.get(d) || { decade: d, tracks: 0, played: 0, plays: 0, albums: 0 };
		for (const k of ['tracks', 'played', 'plays', 'albums']) e[k] += b[k];
		by.set(d, e);
	}
	return [...by.values()].filter((d) => d.tracks).map((d) => ({ ...d, share: d.played / d.tracks }));
}

/** Weekly plays added up per month; a week counts for the month it starts in. */
export function byMonth(river) {
	const months = [], at = river.weeks.map((w) => {
		const m = w.slice(0, 7) + '-01';
		if (months.at(-1) !== m) months.push(m);
		return months.length - 1;
	});
	return {
		...river, weeks: months,
		counts: river.counts.map((c) => { const o = months.map(() => 0); c.forEach((n, k) => { o[at[k]] += n; }); return o; }),
	};
}

/** Days since an artist was last played; null when never. */
export const daysSince = (iso, now = Date.now()) => (iso ? Math.max(0, Math.floor((now - new Date(iso).getTime()) / 86400000)) : null);

export const FRESHNESS = [
	{ id: 'now', label: 'This month', color: '#22d3ee', fits: (d) => d != null && d <= 30 },
	{ id: 'recent', label: 'Last 3 months', color: '#5c9df0', fits: (d) => d != null && d > 30 && d <= 90 },
	{ id: 'old', label: 'Longer ago', color: '#e8b53a', fits: (d) => d != null && d > 90 },
	{ id: 'never', label: 'Never', color: '#7c8594', fits: (d) => d == null },
];
export const freshness = (n) => FRESHNESS.find((f) => f.fits(daysSince(n.last_played)));

/** An artist's neighbours of one kind, closest first. */
export function neighbours(links, k, kind) {
	return links.filter((l) => l[kind] > 0 && (l.a === k || l.b === k))
		.sort((p, q) => q[kind] - p[kind])
		.map((l) => ({ k: l.a === k ? l.b : l.a, v: l[kind] }));
}
