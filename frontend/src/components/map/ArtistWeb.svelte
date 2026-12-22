<script>
	// Your main artists as a web: linked when they sound alike, or when you play them
	// within a few songs of each other. Colour by genre, or by how long ago you last played them.
	import { onMount, onDestroy } from 'svelte';
	import * as d3 from 'd3';
	import { api } from '$lib/api.js';
	import { addToast } from '$lib/stores.js';
	import SelectionBar from './SelectionBar.svelte';
	import { ago, familyColor, pointerPos } from './explore.js';
	import { FRESHNESS, freshness, neighbours } from './visuals.js';
	import { Loader2, X } from 'lucide-svelte';

	let web = $state.raw(null), failed = $state(false), canvas = $state(), width = $state(0);
	let kind = $state('sound'); // sound | together
	let colour = $state('family'); // family | last
	let sel = $state(null), hover = $state(null), query = $state('');
	let songs = $state.raw([]), name = $state('');
	const height = $derived(width < 640 ? 460 : 640);

	const nodes = $derived(web?.nodes || []);
	const links = $derived((web?.links || []).filter((l) => l[kind] > 0));
	const radius = (n) => 3 + Math.sqrt(n.tracks) * 1.3;
	const colorOf = (n) => (colour === 'family' ? familyColor(n.family) : freshness(n).color);
	const families = $derived([...new Set(nodes.map((n) => n.family))].slice(0, 12));

	// Laid out once per kind of link, before drawing, so nothing jiggles.
	const spots = $derived.by(() => {
		if (!nodes.length) return [];
		const linked = new Set(links.flatMap((l) => [l.a, l.b]));
		const pts = nodes.map((n, k) => ({ k, r: radius(n), loose: !linked.has(k) }));
		const strongest = Math.max(1e-6, ...links.map((l) => l[kind]));
		d3.forceSimulation(pts)
			.force('link', d3.forceLink(links.map((l) => ({ source: l.a, target: l.b, w: l[kind] / strongest }))).distance((l) => 34 + 40 * (1 - l.w)).strength((l) => 0.25 + 0.5 * l.w))
			.force('push', d3.forceManyBody().strength(-70).distanceMax(320))
			.force('room', d3.forceCollide((p) => p.r + 3))
			.force('x', d3.forceX().strength((p) => (p.loose ? 0.09 : 0.045))).force('y', d3.forceY().strength((p) => (p.loose ? 0.12 : 0.07)))
			.stop().tick(260);
		return pts;
	});
	const fit = $derived.by(() => {
		if (!spots.length || !width) return { s: 1, x: 0, y: 0 };
		const [x0, x1] = d3.extent(spots, (p) => p.x), [y0, y1] = d3.extent(spots, (p) => p.y);
		const s = Math.min((width - 60) / (x1 - x0 || 1), (height - 50) / (y1 - y0 || 1));
		return { s, x: width / 2 - (s * (x0 + x1)) / 2, y: height / 2 - (s * (y0 + y1)) / 2 };
	});
	const near = $derived(sel == null ? [] : neighbours(links, sel, kind));

	let transform = $state.raw(d3.zoomIdentity), zoom, frame = 0;
	const at = (p) => ({ x: transform.applyX(fit.x + p.x * fit.s), y: transform.applyY(fit.y + p.y * fit.s) });
	const size = (n) => radius(n) * Math.min(1.5, Math.max(0.6, fit.s)) * Math.sqrt(transform.k);
	function draw() {
		frame = 0;
		if (!canvas || !spots.length || !width) return;
		const dpr = window.devicePixelRatio || 1, ctx = canvas.getContext('2d');
		canvas.width = Math.round(width * dpr); canvas.height = Math.round(height * dpr);
		ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
		const lit = sel == null ? null : new Set([sel, ...near.map((n) => n.k)]);
		const p = spots.map(at);
		for (const l of links) {
			const on = sel != null && (l.a === sel || l.b === sel);
			ctx.strokeStyle = on ? '#22d3ee' : '#8a94a0';
			ctx.globalAlpha = on ? 0.9 : lit ? 0.07 : 0.28;
			ctx.lineWidth = on ? 1.8 : 1;
			ctx.beginPath(); ctx.moveTo(p[l.a].x, p[l.a].y); ctx.lineTo(p[l.b].x, p[l.b].y); ctx.stroke();
		}
		nodes.forEach((n, k) => {
			ctx.globalAlpha = lit && !lit.has(k) ? 0.18 : 1;
			ctx.fillStyle = colorOf(n);
			ctx.beginPath(); ctx.arc(p[k].x, p[k].y, size(n), 0, 6.2832); ctx.fill();
			if (k === sel || k === hover) { ctx.strokeStyle = '#fff'; ctx.lineWidth = 2; ctx.stroke(); }
		});
		// Names: the chosen ones first, then the biggest that still have room.
		ctx.textAlign = 'center'; ctx.textBaseline = 'top'; ctx.lineJoin = 'round';
		const first = new Set([hover, sel, ...near.map((n) => n.k)].filter((k) => k != null));
		const line = [...first, ...nodes.map((_, k) => k).filter((k) => !first.has(k) && !lit)];
		const used = [];
		for (const k of line) {
			const strong = first.has(k), y = p[k].y + size(nodes[k]) + 2;
			ctx.font = `${strong ? 600 : 500} ${strong ? 13 : 11}px Barlow, sans-serif`;
			const w = ctx.measureText(nodes[k].name).width / 2 + 3, box = [p[k].x - w, y, p[k].x + w, y + 14];
			if (box[2] < 0 || box[0] > width || box[3] < 0 || box[1] > height) continue;
			if (k !== hover && k !== sel && used.some((u) => box[0] < u[2] && box[2] > u[0] && box[1] < u[3] && box[3] > u[1])) continue;
			used.push(box);
			ctx.globalAlpha = 1; ctx.strokeStyle = '#0d0d0d'; ctx.lineWidth = 3; ctx.strokeText(nodes[k].name, p[k].x, y);
			ctx.fillStyle = strong ? '#fff' : '#c3c2b7'; ctx.fillText(nodes[k].name, p[k].x, y);
		}
		ctx.globalAlpha = 1;
	}
	$effect(() => { spots; fit; near; sel; hover; colour; transform; if (!frame) frame = requestAnimationFrame(draw); });
	$effect(() => {
		if (!canvas || !width) return;
		zoom = d3.zoom().scaleExtent([0.8, 8]).extent([[0, 0], [width, height]]).translateExtent([[-width / 2, -height / 2], [width * 1.5, height * 1.5]])
			.on('zoom', (ev) => (transform = ev.transform));
		d3.select(canvas).call(zoom).on('dblclick.zoom', null);
	});

	function nodeAt(ev) {
		const q = pointerPos(canvas, ev);
		let best = null, bd = ev.pointerType === 'touch' ? 22 : 12;
		spots.forEach((s, k) => { const p = at(s), d = Math.hypot(p.x - q.x, p.y - q.y) - size(nodes[k]); if (d < bd) { bd = d; best = k; } });
		return best;
	}

	let ask = 0;
	async function use(ks, label) {
		const mine = ++ask;
		name = label;
		try { const r = await api.getTracksOf({ artist_ids: ks.map((k) => nodes[k].id) }); if (mine === ask) songs = r.tracks; }
		catch (e) { addToast(`Couldn't load the songs: ${e.message || 'no answer from the server'}`, 'error'); }
	}
	function pick(k) { ask++; songs = []; sel = k; }
	function find() {
		const q = query.trim().toLowerCase();
		if (!q) return;
		let k = nodes.findIndex((n) => n.name.toLowerCase() === q);
		if (k < 0) k = nodes.findIndex((n) => n.name.toLowerCase().includes(q));
		if (k < 0) { addToast(`“${query.trim()}” isn't in the web, which holds your ${nodes.length} main artists`, 'info'); return; }
		pick(k);
		const s = spots[k], z = 2.2;
		d3.select(canvas).transition().duration(500).call(zoom.transform, d3.zoomIdentity.translate(width / 2, height / 2).scale(z).translate(-(fit.x + s.x * fit.s), -(fit.y + s.y * fit.s)));
	}
	onMount(async () => { try { web = await api.getArtistWeb(); } catch { failed = true; } });
	onDestroy(() => cancelAnimationFrame(frame));
	const seg = (on) => `px-2.5 py-2 md:py-1 ${on ? 'bg-[#22d3ee]/15 text-[#22d3ee] font-medium' : 'text-[var(--ink-2)] hover:bg-[var(--surface-2)]'}`;
</script>

{#if failed}
	<p class="text-[13px] text-[var(--ink-2)]">Couldn't load the artists.</p>
{:else if !web}
	<p class="flex items-center gap-2 text-[13px] text-[var(--ink-2)]"><Loader2 class="w-4 h-4 animate-spin" /> Loading…</p>
{:else if !nodes.length}
	<p class="text-[13px] text-[var(--ink-2)]">No artist has three songs yet.</p>
{:else}
	<div class="space-y-3">
		<div class="flex flex-wrap items-center gap-2 text-xs">
			{#each [['Link', [['sound', 'Sound alike'], ['together', 'Played together']], kind, (v) => { kind = v; pick(null); d3.select(canvas).call(zoom.transform, d3.zoomIdentity); }], ['Colour', [['family', 'Genre'], ['last', 'Last played']], colour, (v) => (colour = v)]] as [label, opts, value, set] (label)}
				<div class="flex items-center rounded-md overflow-hidden border border-[var(--grid)] bg-[var(--surface)]" role="group" aria-label={label}>
					<span class="px-2.5 text-[var(--muted)]">{label}</span>
					{#each opts as [v, l] (v)}<button onclick={() => set(v)} aria-pressed={value === v} class={seg(value === v)}>{l}</button>{/each}
				</div>
			{/each}
			<form onsubmit={(e) => { e.preventDefault(); find(); }}>
				<input bind:value={query} onchange={find} list="web-artists" placeholder="Find an artist" aria-label="Find an artist" autocomplete="off"
					class="w-48 px-2.5 py-2 md:py-1 rounded-md bg-[var(--surface-2)] border border-[var(--control-edge)] text-base md:text-xs text-[var(--ink)]" />
				<datalist id="web-artists">{#each nodes as n (n.id)}<option value={n.name}></option>{/each}</datalist>
			</form>
		</div>
		<div class="flex flex-wrap gap-x-3 gap-y-1 text-xs text-[var(--ink-2)]">
			{#each colour === 'family' ? families.map((f) => ({ label: f, color: familyColor(f) })) : FRESHNESS as f (f.label)}
				<span class="flex items-center gap-1.5"><span class="w-2.5 h-2.5 rounded-full" style="background:{f.color}"></span>{f.label}</span>
			{/each}
		</div>

		<div class="relative rounded-lg border border-[var(--grid)] bg-[var(--plane)] overflow-hidden" bind:clientWidth={width}>
			<canvas bind:this={canvas} style="width:100%;height:{height}px;touch-action:none" class="block select-none {hover != null ? 'cursor-pointer' : 'cursor-grab'}"
				aria-label="Web of {nodes.length} artists; use the search box to pick one"
				onpointermove={(ev) => { if (ev.pointerType === 'mouse' && !ev.buttons) hover = nodeAt(ev); }} onpointerleave={() => (hover = null)}
				onclick={(ev) => pick(nodeAt(ev))}></canvas>
			{#if sel != null || songs.length}
			<div class="space-y-2 p-2 md:p-0 md:absolute md:left-3 md:top-3 md:w-96">
				{#if sel != null}
					{@const n = nodes[sel]}
					<div class="rounded-lg border border-[var(--grid)] bg-[var(--surface)] p-3">
						<div class="flex items-start gap-3">
							<div class="min-w-0 flex-1">
								<p class="text-[15px] font-semibold text-[var(--ink)]">{n.name}</p>
								<p class="text-xs text-[var(--muted)] tabular-nums">{n.tracks} songs, {n.plays ? `${n.plays} ${n.plays === 1 ? 'play' : 'plays'}, last ${ago(n.last_played)}` : 'never played'}</p>
							</div>
							<button onclick={() => pick(null)} aria-label="Close" class="p-2 -m-1 text-[var(--muted)] hover:text-[var(--ink)]"><X class="w-4 h-4" /></button>
						</div>
						{#if near.length}
							<div class="flex flex-wrap items-center gap-1.5 mt-2 text-xs">
								<span class="text-[var(--muted)]">{kind === 'sound' ? 'Sounds like' : 'Played together with'}</span>
								{#each near.slice(0, 12) as m (m.k)}
									<button onclick={() => pick(m.k)} class="px-2 py-1.5 md:py-0.5 rounded-md bg-[var(--surface-2)] text-[var(--ink-2)] hover:text-[var(--ink)]">{nodes[m.k].name}{kind === 'together' ? ` (${m.v})` : ''}</button>
								{/each}
							</div>
						{/if}
						<div class="flex flex-wrap gap-4 mt-2 text-xs">
							<button onclick={() => use([sel], n.name)} class="text-[var(--s1)] hover:underline py-1">Use {n.name}'s songs</button>
							{#if near.length}<button onclick={() => use([sel, ...near.map((m) => m.k)], `${n.name} and neighbours`)} class="text-[var(--s1)] hover:underline py-1">Use neighbours too</button>{/if}
						</div>
					</div>
				{/if}
				<div class="rounded-lg bg-[var(--plane)]"><SelectionBar tracks={songs} {name} onclear={() => { ask++; songs = []; }} /></div>
			</div>
			{/if}
		</div>
		<p class="text-xs text-[var(--muted)]">Your {nodes.length} main artists; a bigger dot is more songs.{#if kind === 'together'}{' '}Linked artists came up within six songs of each other at least twice.{/if} Scroll or pinch to zoom, and select an artist to see who is close.</p>
	</div>
{/if}
