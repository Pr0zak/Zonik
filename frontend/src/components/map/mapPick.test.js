import { describe, expect, it } from 'vitest';
import { areaLevel, areaMembers, areaName, findOnMap, pickAlong, pickAround } from './mapPick.js';

const pts = (rows) => rows.map((r, i) => ({ i, id: 't' + i, title: 'Song ' + i, artist: 'A' + i, plays: 0, x: null, y: null, ...r }));
const all = (p) => new Uint8Array(p.length).fill(1);

describe('findOnMap', () => {
	const p = pts([
		{ artist: 'Beck', title: 'Loser' }, { artist: 'Beck', title: 'Devils Haircut' }, { artist: 'Jeff Beck', title: 'Diamond Dust' },
		{ artist: 'Beyoncé', title: 'Halo' }, { artist: 'Someone', title: 'Beck and Call' }, { artist: 'X', title: 'Quarterbeck' },
	]);
	it('puts the exact artist first', () => {
		const r = findOnMap(p, 'beck');
		expect(r.artists.map((a) => [a.name, a.idxs.length])).toEqual([['Beck', 2], ['Jeff Beck', 1]]);
		expect(r.songs.map((s) => s.title)).toEqual(['Beck and Call', 'Quarterbeck']);
	});
	it('ignores accents and reads artist plus song', () => {
		expect(findOnMap(p, 'beyonce').artists[0].name).toBe('Beyoncé');
		expect(findOnMap(p, 'beck loser').songs.map((s) => s.title)).toEqual(['Loser']);
	});
	it('waits for two letters', () => expect(findOnMap(p, 'b')).toEqual({ artists: [], songs: [] }));
});

describe('pickAround', () => {
	const p = pts(Array.from({ length: 60 }, (_, k) => ({ x: k / 60, y: 0.5, plays: k % 2 ? 0 : 5 })));
	it('takes the closest', () => expect(pickAround(p, all(p), { x: 0, y: 0.5 }, 4)).toEqual([0, 1, 2, 3]));
	it('leans to never played or to familiar, still from nearby', () => {
		expect(pickAround(p, all(p), { x: 0, y: 0.5 }, 4, 1)).toEqual([1, 3, 5, 7]);
		expect(pickAround(p, all(p), { x: 0, y: 0.5 }, 4, -1)).toEqual([0, 2, 4, 6]);
	});
	it('leaves out hidden and unplaced tracks', () => {
		const v = all(p); v[0] = 0;
		expect(pickAround([...p, { i: 60, x: null, y: null }], v, { x: 0, y: 0.5 }, 2)).toEqual([1, 2]);
	});
});

describe('pickAlong', () => {
	const p = pts(Array.from({ length: 11 }, (_, k) => ({ x: k / 10, y: 0 })));
	it('follows the line in order and never repeats', () => {
		expect(pickAlong(p, all(p), [{ x: 0, y: 0 }, { x: 0.5, y: 0 }, { x: 1, y: 0 }], 6)).toEqual([0, 2, 4, 6, 8, 10]);
		expect(pickAlong(p, all(p), [{ x: 1, y: 0 }, { x: 0, y: 0 }], 3)).toEqual([10, 5, 0]);
		expect(new Set(pickAlong(p, all(p), [{ x: 0, y: 0 }, { x: 0.1, y: 0 }], 50)).size).toBe(11);
	});
	it('spreads artists out', () => {
		const q = pts([{ x: 0, y: 0, artist: 'B' }, { x: 0.01, y: 0, artist: 'B' }, { x: 0.02, y: 0, artist: 'C' }]);
		expect(pickAlong(q, all(q), [{ x: 0, y: 0 }, { x: 0.01, y: 0 }], 2)).toEqual([0, 2]);
	});
	it('copes with nothing to pick', () => {
		expect(pickAlong([], [], [{ x: 0, y: 0 }], 5)).toEqual([]);
		expect(pickAlong(p, all(p), [{ x: 0.3, y: 0 }], 1)).toEqual([3]);
	});
});

describe('areas', () => {
	it('gives each track to the closest area', () => {
		const p = pts([{ x: 0.1, y: 0 }, { x: 0.9, y: 0 }, { x: 0.8, y: 0 }, {}]);
		expect(areaMembers(p, all(p), [{ x: 0, y: 0 }, { x: 1, y: 0 }])).toEqual([[0], [1, 2]]);
	});
	it('shows smaller areas closer up', () => expect([1, 3, 9].map((z) => areaLevel(z, 3))).toEqual([0, 1, 2]));
	it('names them', () => {
		expect(areaName({ style: 'House', artists: ['Lane 8', 'MK'] })).toBe('House: Lane 8, MK');
		expect(areaName({ style: null, artists: [] })).toBe('Unnamed area');
	});
});
