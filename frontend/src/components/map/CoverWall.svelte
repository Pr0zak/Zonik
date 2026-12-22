<script>
	// Every album cover at once, sorted by colour. The small covers come packed in sheets;
	// once you zoom in far enough the covers in view are fetched larger.
	import { onMount, onDestroy } from 'svelte';
	import * as d3 from 'd3';
	import { api } from '$lib/api.js';
	import { addToast } from '$lib/stores.js';
	import { coverUrl } from '$lib/utils.js';
	import AlbumCard from './AlbumCard.svelte';
	import SelectionBar from './SelectionBar.svelte';
	import { toAlbums, wallOrder, wallShape } from './visuals.js';
	import { pointerPos } from './explore.js';
	import { Loader2, BoxSelect, Hand } from 'lucide-svelte';

	let data = $state.raw(null);
	let failed = $state(false);
	let order = $state('colour'); // colour | year | plays
	let show = $state('all'); // all | played | never
	let mode = $state('pan'); // pan | select
	let canvas = $state(), width = $state(0);
	const height = $derived(width < 640 ? 460 : 640);
	let picked = $state.raw(null); // one album
	let songs = $state.raw([]), name = $state('');
	let chosen = $state.raw(new Set()); // tiles in the selection
	let hover = $state.raw(null);

	const albums = $derived(toAlbums(data));
	const shown = $derived(albums.filter((a) => a.slot >= 0 && (show === 'all' || (show === 'played') === a.plays > 0)));
	const bare = $derived(albums.filter((a) => a.slot < 0).length);
	const shape = $derived(wallShape(shown.length, width, height));
	const tiles = $derived(wallOrder(shown, order, shape.cols, shape.rows));
	const cell = $derived(shape.rows ? Math.min(width / shape.cols, height / shape.rows) : 1);
	const offX = $derived((width - cell * shape.cols) / 2), offY = $derived((height - cell * shape.rows) / 2);

	// --- pictures ---
	const sheets = new Map(), large = new Map();
	let loading = 0;
	function sheet(n) {
		// A full sheet never changes; the growing one gets a new address each time.
		const full = data.packed >= (n + 1) * data.sheet_side ** 2;
		const src = `/api/map/covers/${n}?v=${full ? 'full' : data.packed}`;
		let im = sheets.get(src);
		if (!im) { im = new Image(); im.onload = requestDraw; im.src = src; sheets.set(src, im); }
		return im.complete && im.naturalWidth ? im : null;
	}
	function bigCover(id) {
		let im = large.get(id);
		if (!im) {
			if (loading >= 8) return null;
			im = new Image(); loading++;
			im.onload = im.onerror = () => { loading--; requestDraw(); };
			im.src = coverUrl(id, 240);
		} else large.delete(id);
		large.set(id, im); // last used goes last
		if (large.size > 500) large.delete(large.keys().next().value);
		return im.complete && im.naturalWidth ? im : null;
	}

	// --- drawing ---
	let transform = d3.zoomIdentity, zoom, frame = 0, drag = null;
	function requestDraw() { if (!frame) frame = requestAnimationFrame(() => { frame = 0; draw(); }); }
	function draw() {
		if (!canvas || !data || !width) return;
		const dpr = window.devicePixelRatio || 1, ctx = canvas.getContext('2d');
		if (canvas.width !== Math.round(width * dpr) || canvas.height !== Math.round(height * dpr)) { canvas.width = Math.round(width * dpr); canvas.height = Math.round(height * dpr); }
		ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
		ctx.fillStyle = '#0d0d0d'; ctx.fillRect(0, 0, width, height);
		const { k, x: tx, y: ty } = transform, s = cell * k, T = data.thumb, side = data.sheet_side;
		const ox = tx + offX * k, oy = ty + offY * k, gap = s > 24 ? 1.5 : 0;
		const c0 = Math.max(0, Math.floor(-ox / s)), c1 = Math.min(shape.cols - 1, Math.floor((width - ox) / s));
		const r0 = Math.max(0, Math.floor(-oy / s)), r1 = Math.min(shape.rows - 1, Math.floor((height - oy) / s));
		const close = s * dpr > 80;
		ctx.imageSmoothingQuality = 'high';
		for (let r = r0; r <= r1; r++) for (let c = c0; c <= c1; c++) {
			const a = tiles[r * shape.cols + c];
			if (!a) continue;
			const x = ox + c * s, y = oy + r * s, w = s - gap;
			const big = close ? bigCover(a.id) : null;
			ctx.globalAlpha = chosen.size && !chosen.has(a.i) ? 0.25 : 1;
			if (big) {
				const m = Math.min(big.naturalWidth, big.naturalHeight);
				ctx.drawImage(big, (big.naturalWidth - m) / 2, (big.naturalHeight - m) / 2, m, m, x, y, w, w);
			} else {
				const im = sheet(Math.floor(a.slot / side ** 2)), p = a.slot % side ** 2;
				// A hair of overlap hides the seams between tiny tiles.
				if (im) ctx.drawImage(im, (p % side) * T, Math.floor(p / side) * T, T, T, x, y, gap ? w : s + 0.6, gap ? w : s + 0.6);
			}
		}
		ctx.globalAlpha = 1;
		for (const [a, col] of [[hover, '#ffffff'], [picked, '#22d3ee']]) {
			const at = a ? tiles.indexOf(a) : -1;
			if (at < 0) continue;
			ctx.strokeStyle = col; ctx.lineWidth = 2;
			ctx.strokeRect(ox + (at % shape.cols) * s, oy + Math.floor(at / shape.cols) * s, s, s);
		}
		if (drag?.box) {
			const { x0, y0, x1, y1 } = drag.box;
			ctx.fillStyle = 'rgba(34,211,238,0.15)'; ctx.fillRect(x0, y0, x1 - x0, y1 - y0);
			ctx.strokeStyle = '#22d3ee'; ctx.lineWidth = 1; ctx.strokeRect(x0, y0, x1 - x0, y1 - y0);
		}
	}
	$effect(() => { tiles; cell; hover; picked; chosen; requestDraw(); });
	$effect(() => {
		if (!canvas || !width) return;
		zoom = d3.zoom().scaleExtent([1, Math.max(8, 220 / cell)]).translateExtent([[0, 0], [width, height]]).extent([[0, 0], [width, height]])
			.filter((ev) => ev.type === 'wheel' || ev.touches?.length > 1 || (mode === 'pan' && !ev.button))
			.on('zoom', (ev) => { transform = ev.transform; requestDraw(); });
		d3.select(canvas).call(zoom).on('dblclick.zoom', null);
	});
	// A new order is a new wall: show all of it.
	$effect(() => { order; show; if (canvas && zoom) d3.select(canvas).call(zoom.transform, d3.zoomIdentity); });

	const colRow = (x, y) => [Math.floor(((x - transform.x) / transform.k - offX) / cell), Math.floor(((y - transform.y) / transform.k - offY) / cell)];
	function tileAt(x, y) {
		const [c, r] = colRow(x, y);
		return c < 0 || r < 0 || c >= shape.cols || r >= shape.rows ? null : tiles[r * shape.cols + c] || null;
	}

	// --- choosing ---
	let ask = 0;
	async function choose(list, label) {
		const mine = ++ask;
		name = label;
		try {
			const r = await api.getTracksOf({ album_ids: list.map((a) => a.id) });
			if (mine === ask) songs = r.tracks;
		} catch (e) { addToast(`Couldn't load the songs: ${e.message || 'no answer from the server'}`, 'error'); }
	}
	function clear() { ask++; picked = null; songs = []; chosen = new Set(); }
	function pick(a) { clear(); if (a) { picked = a; choose([a], a.title); } }

	function down(ev) {
		if (ev.button) return;
		const p = pointerPos(canvas, ev);
		drag = { ...p, moved: false };
		if (mode === 'select') canvas.setPointerCapture?.(ev.pointerId);
	}
	function move(ev) {
		const p = pointerPos(canvas, ev);
		if (drag && Math.hypot(p.x - drag.x, p.y - drag.y) > 5) drag.moved = true;
		if (drag?.moved && mode === 'select') {
			drag.box = { x0: Math.min(p.x, drag.x), y0: Math.min(p.y, drag.y), x1: Math.max(p.x, drag.x), y1: Math.max(p.y, drag.y) };
			requestDraw();
		} else if (ev.pointerType === 'mouse') hover = tileAt(p.x, p.y);
	}
	function up(ev) {
		const d = drag; drag = null;
		if (!d) return;
		if (d.box) {
			const [c0, r0] = colRow(d.box.x0, d.box.y0), [c1, r1] = colRow(d.box.x1, d.box.y1), list = [];
			for (let r = Math.max(0, r0); r <= Math.min(shape.rows - 1, r1); r++) for (let c = Math.max(0, c0); c <= Math.min(shape.cols - 1, c1); c++) { const a = tiles[r * shape.cols + c]; if (a) list.push(a); }
			clear();
			if (list.length) { chosen = new Set(list.map((a) => a.i)); choose(list, 'From the cover wall'); }
			requestDraw();
		} else if (!d.moved) { const p = pointerPos(canvas, ev); pick(tileAt(p.x, p.y)); }
	}

	// --- loading; the first time the server is still packing covers ---
	let timer;
	async function load() {
		clearTimeout(timer);
		try {
			data = await api.getMapAlbums();
			if (data.waiting) timer = setTimeout(load, 6000);
		} catch { if (!data) failed = true; else timer = setTimeout(load, 15000); }
	}
	onMount(load);
	onDestroy(() => { clearTimeout(timer); cancelAnimationFrame(frame); });

	const seg = (on) => `px-2.5 py-2 md:py-1 ${on ? 'bg-[#22d3ee]/15 text-[#22d3ee] font-medium' : 'text-[var(--ink-2)] hover:bg-[var(--surface-2)]'}`;
</script>

<div class="space-y-3">
	<div class="flex flex-wrap items-center gap-2 text-xs">
		{#each [['Sort', [['colour', 'Colour'], ['year', 'Year'], ['plays', 'Plays']], order, (v) => (order = v)], ['Show', [['all', 'All'], ['played', 'Played'], ['never', 'Never played']], show, (v) => (show = v)]] as [label, opts, value, set] (label)}
			<div class="flex items-center rounded-md overflow-hidden border border-[var(--grid)] bg-[var(--surface)]" role="group" aria-label={label}>
				<span class="px-2.5 text-[var(--muted)]">{label}</span>
				{#each opts as [v, l] (v)}<button onclick={() => { clear(); set(v); }} aria-pressed={value === v} class={seg(value === v)}>{l}</button>{/each}
			</div>
		{/each}
		<div class="flex items-center rounded-md overflow-hidden border border-[var(--grid)] bg-[var(--surface)]" role="group" aria-label="Drag">
			<button onclick={() => (mode = 'pan')} aria-pressed={mode === 'pan'} class="flex items-center gap-1 {seg(mode === 'pan')}"><Hand class="w-3.5 h-3.5" /> Move</button>
			<button onclick={() => (mode = 'select')} aria-pressed={mode === 'select'} class="flex items-center gap-1 {seg(mode === 'select')}"><BoxSelect class="w-3.5 h-3.5" /> Select</button>
		</div>
		<span class="text-[var(--muted)] tabular-nums">{shown.length.toLocaleString()} covers{#if data && !data.waiting && bare}, {bare.toLocaleString()} albums have none{/if}</span>
	</div>

	{#if data?.waiting}
		<p class="flex items-center gap-2 text-[13px] text-[var(--ink-2)]"><Loader2 class="w-4 h-4 animate-spin" /> Preparing covers, {data.waiting.toLocaleString()} to go. This takes a few minutes the first time.</p>
	{/if}

	<div class="relative rounded-lg border border-[var(--grid)] overflow-hidden" bind:clientWidth={width}>
		{#if failed}
			<p class="p-6 text-[13px] text-[var(--ink-2)]">Couldn't load the albums.</p>
		{:else if !data}
			<p class="flex items-center gap-2 p-6 text-[13px] text-[var(--ink-2)]"><Loader2 class="w-4 h-4 animate-spin" /> Loading…</p>
		{:else}
			<canvas bind:this={canvas} style="width:100%;height:{height}px;touch-action:none" class="block select-none {mode === 'pan' ? 'cursor-grab' : 'cursor-crosshair'}"
				aria-label="Wall of {shown.length} album covers"
				onpointerdown={down} onpointermove={move} onpointerup={up} onpointercancel={() => { drag = null; requestDraw(); }} onpointerleave={() => (hover = null)}></canvas>
			{#if picked || songs.length}
				<!-- Over the wall, so choosing a cover doesn't move the covers. -->
				<div class="absolute left-2 right-2 bottom-2 md:right-auto md:w-[460px] space-y-2">
					{#if picked}<AlbumCard album={picked} onclose={clear} />{/if}
					<div class="rounded-lg bg-[var(--plane)]"><SelectionBar tracks={songs} {name} onclear={picked ? null : clear} /></div>
				</div>
			{:else if hover}
				<p class="absolute left-2 bottom-2 max-w-[80%] truncate rounded-md bg-black/80 px-2 py-1 text-xs text-white pointer-events-none">{hover.title}, {hover.artist || 'Unknown artist'}{hover.year ? `, ${hover.year}` : ''}</p>
			{/if}
		{/if}
	</div>
	<p class="text-xs text-[var(--muted)]">Scroll or pinch to zoom. Select a cover to see the album, or use Select and drag a box to take several.</p>
</div>
