import { describe, expect, it } from 'vitest';
import { byMonth, decades, freshness, neighbours, toAlbums, wallOrder, wallShape, yearBars } from './visuals.js';

const album = (i, o = {}) => ({ i, id: 'a' + i, year: 2000, tracks: 1, played: 0, plays: 0, hue: 0, colour: 50, light: 50, ...o });

describe('cover wall', () => {
	it('fits the box', () => {
		const { cols, rows } = wallShape(12000, 1000, 600);
		expect(cols * rows).toBeGreaterThanOrEqual(12000);
		expect(cols / rows).toBeCloseTo(1000 / 600, 1);
		expect(wallShape(0, 10, 10).rows).toBe(0);
	});
	it('runs through the rainbow with light on top and greys last', () => {
		const a = [album(0, { hue: 200, light: 20 }), album(1, { hue: 200, light: 90 }), album(2, { hue: 350 }), album(3, { hue: 5, light: 60 }), album(4, { colour: 2, light: 10 })];
		const w = wallOrder(a, 'colour', 3, 2);
		expect(w.map((x) => x?.i ?? null)).toEqual([3, 1, 4, 2, 0, null]);
	});
	it('puts unknown years last and most played first', () => {
		const a = [album(0, { year: null, plays: 9 }), album(1, { year: 1990 }), album(2, { year: 1980 })];
		expect(wallOrder(a, 'year').map((x) => x.i)).toEqual([2, 1, 0]);
		expect(wallOrder(a, 'plays').map((x) => x.i)).toEqual([0, 1, 2]);
	});
	it('reads the answer', () => {
		const d = Object.fromEntries(['id', 'title', 'artist', 'year', 'family', 'tracks', 'plays', 'played', 'slot', 'hue', 'colour', 'light'].map((k) => [k, [k + 0, k + 1]]));
		expect(toAlbums(d)[1]).toMatchObject({ i: 1, id: 'id1', light: 'light1' });
		expect(toAlbums(null)).toEqual([]);
	});
});

describe('timeline', () => {
	const { bars, unknown } = yearBars([album(0, { year: 1998, tracks: 4, played: 1 }), album(1, { year: 2001, tracks: 2, played: 2 }), album(2, { year: null, tracks: 3 })]);
	it('keeps empty years and counts the undated', () => {
		expect(bars.map((b) => [b.year, b.tracks])).toEqual([[1998, 4], [1999, 0], [2000, 0], [2001, 2]]);
		expect(unknown).toBe(3);
	});
	it('adds up decades', () => expect(decades(bars).map((d) => [d.decade, d.share])).toEqual([[1990, 0.25], [2000, 1]]));
	it('copes with no years', () => expect(yearBars([]).bars).toEqual([]));
});

it('adds weeks up per month', () => {
	const r = byMonth({ weeks: ['2026-03-23', '2026-03-30', '2026-04-06'], families: ['Pop'], counts: [[1, 2, 4]], total: 7 });
	expect(r.weeks).toEqual(['2026-03-01', '2026-04-01']);
	expect(r.counts).toEqual([[3, 4]]);
	expect(r.total).toBe(7);
});

it('sorts artists by when they were last played', () => {
	const ago = (d) => new Date(Date.now() - d * 86400000).toISOString();
	expect([null, ago(2), ago(60), ago(200)].map((last_played) => freshness({ last_played }).id)).toEqual(['never', 'now', 'recent', 'old']);
});

it('finds the neighbours of one kind', () => {
	const links = [{ a: 0, b: 1, sound: 0.5, together: 0 }, { a: 2, b: 0, sound: 0.9, together: 3 }, { a: 1, b: 2, sound: 1, together: 0 }];
	expect(neighbours(links, 0, 'sound')).toEqual([{ k: 2, v: 0.9 }, { k: 1, v: 0.5 }]);
	expect(neighbours(links, 0, 'together')).toEqual([{ k: 2, v: 3 }]);
});
