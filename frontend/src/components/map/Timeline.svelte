<script>
	// Songs you own by release year, with the part you've played filled in, and the covers of
	// the chosen year or decade sized by plays.
	import { onMount } from 'svelte';
	import { api } from '$lib/api.js';
	import { addToast } from '$lib/stores.js';
	import { coverUrl } from '$lib/utils.js';
	import AlbumCard from './AlbumCard.svelte';
	import SelectionBar from './SelectionBar.svelte';
	import { decades, toAlbums, yearBars } from './visuals.js';
	import { Loader2 } from 'lucide-svelte';

	let albums = $state.raw(null), failed = $state(false), width = $state(0);
	let range = $state.raw(null); // { from, to, label }
	let hover = $state.raw(null), picked = $state.raw(null), songs = $state.raw([]), limit = $state(80);

	const H = 230, PAD = { l: 44, r: 8, t: 12, b: 24 };
	const years = $derived(yearBars(albums || []));
	const decs = $derived(decades(years.bars));
	// A few strays from long ago would squeeze everything else, so start where the library does.
	const bars = $derived.by(() => {
		const total = years.bars.reduce((a, b) => a + b.tracks, 0);
		let k = 0, sum = 0;
		while (k < years.bars.length && sum + years.bars[k].tracks < total * 0.002) sum += years.bars[k++].tracks;
		return years.bars.slice(k);
	});
	const early = $derived(years.bars.slice(0, years.bars.length - bars.length).reduce((a, b) => a + b.albums, 0));
	const top = $derived(Math.max(1, ...bars.map((b) => b.tracks)));
	const step = $derived((Math.max(200, width) - PAD.l - PAD.r) / Math.max(1, bars.length));
	const y = (v) => (H - PAD.t - PAD.b) * (v / top);
	const ticks = $derived.by(() => { const raw = top / 3, p = 10 ** Math.floor(Math.log10(raw)), s = [1, 2, 5, 10].map((m) => m * p).find((v) => v >= raw) || raw; const o = []; for (let v = s; v <= top; v += s) o.push(v); return o; });

	const inRange = $derived(range && albums ? albums.filter((a) => a.year != null && a.year >= range.from && a.year <= range.to).sort((a, b) => b.plays - a.plays || b.tracks - a.tracks || a.i - b.i) : []);
	const most = $derived(Math.max(1, inRange[0]?.plays || 0));
	// Area grows with plays; an album never played keeps a readable size.
	const side = (a) => Math.round((width < 640 ? 58 : 68) + (width < 640 ? 74 : 112) * Math.sqrt(a.plays / most));
	const sum = $derived(inRange.reduce((o, a) => ({ tracks: o.tracks + a.tracks, played: o.played + a.played }), { tracks: 0, played: 0 }));
	const pct = (v) => (v > 0 && v < 0.01 ? 'under 1%' : `${Math.round(v * 100)}%`);

	let ask = 0;
	async function load(list) {
		const mine = ++ask;
		songs = [];
		if (!list.length) return;
		try { const r = await api.getTracksOf({ album_ids: list.slice(0, 1500).map((a) => a.id) }); if (mine === ask) songs = r.tracks; }
		catch (e) { addToast(`Couldn't load the songs: ${e.message || 'no answer from the server'}`, 'error'); }
	}
	function choose(from, to, label) { ask++; range = { from, to, label }; picked = null; songs = []; limit = 80; }
	function pick(a) { picked = a; load([a]); }

	onMount(async () => {
		try { albums = toAlbums(await api.getMapAlbums()); } catch { failed = true; return; }
		const best = decades(yearBars(albums).bars).sort((a, b) => b.plays - a.plays)[0];
		if (best) choose(best.decade, best.decade + 9, `${best.decade}s`);
	});
</script>

{#if failed}
	<p class="text-[13px] text-[var(--ink-2)]">Couldn't load the albums.</p>
{:else if !albums}
	<p class="flex items-center gap-2 text-[13px] text-[var(--ink-2)]"><Loader2 class="w-4 h-4 animate-spin" /> Loading…</p>
{:else if !years.bars.length}
	<p class="text-[13px] text-[var(--ink-2)]">No album in the library has a year.</p>
{:else}
	<div class="space-y-3">
		<div class="rounded-lg border border-[var(--grid)] bg-[var(--surface)] p-3 md:p-4">
			<div class="flex flex-wrap items-center gap-x-4 gap-y-1 text-xs text-[var(--ink-2)]">
				<span class="text-[15px] font-semibold text-[var(--ink)]">Songs by release year</span>
				<span class="flex items-center gap-1.5"><span class="w-3 h-3 rounded-sm bg-[#22d3ee]"></span> Played</span>
				<span class="flex items-center gap-1.5"><span class="w-3 h-3 rounded-sm bg-[#4a5560]"></span> Never played</span>
				<span class="ml-auto tabular-nums text-[var(--muted)]">{#if hover}{hover.year}: {hover.tracks.toLocaleString()} songs, {hover.played.toLocaleString()} played{:else}Select a year or a decade{/if}</span>
			</div>
			<div bind:clientWidth={width} class="mt-2">
				<svg width="100%" height={H} role="group" aria-label="Songs by release year">
					{#each ticks as t (t)}
						<line x1={PAD.l} x2={width - PAD.r} y1={H - PAD.b - y(t)} y2={H - PAD.b - y(t)} stroke="var(--grid)" />
						<text x={PAD.l - 6} y={H - PAD.b - y(t) + 4} text-anchor="end" font-size="11" fill="var(--muted)">{t.toLocaleString()}</text>
					{/each}
					{#each bars as b, k (b.year)}
						{@const x = PAD.l + k * step}
						{@const on = range && b.year >= range.from && b.year <= range.to}
						<g role="button" tabindex="0" aria-label="{b.year}: {b.tracks} songs, {b.played} played" class="cursor-pointer outline-none focus-visible:[&>rect:first-child]:fill-[var(--grid)]"
							onclick={() => choose(b.year, b.year, String(b.year))} onkeydown={(e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); choose(b.year, b.year, String(b.year)); } }}
							onpointerenter={() => (hover = b)} onpointerleave={() => (hover = null)}>
							<rect {x} y={PAD.t} width={step} height={H - PAD.t - PAD.b} fill={hover === b ? 'var(--surface-2)' : 'transparent'} />
							<rect x={x + 0.75} y={H - PAD.b - y(b.tracks)} width={Math.max(1, step - 1.5)} height={y(b.tracks)} fill={on ? '#66737f' : '#4a5560'} />
							<rect x={x + 0.75} y={H - PAD.b - y(b.played)} width={Math.max(1, step - 1.5)} height={y(b.played)} fill={on || !range ? '#22d3ee' : '#1a8a9b'} />
						</g>
						{#if b.year % 10 === 0}<text x={x + step / 2} y={H - 7} text-anchor="middle" font-size="11" fill="var(--muted)">{b.year}</text>{/if}
					{/each}
				</svg>
			</div>
			<div class="flex flex-wrap gap-1.5 mt-2 text-xs">
				{#each decs as d (d.decade)}
					{@const on = range?.from === d.decade && range?.to === d.decade + 9}
					<button onclick={() => choose(d.decade, d.decade + 9, `${d.decade}s`)} aria-pressed={on}
						class="px-2.5 py-2 md:py-1 rounded-md border tabular-nums {on ? 'border-[#22d3ee]/60 bg-[#22d3ee]/10 text-[var(--ink)]' : 'border-[var(--grid)] text-[var(--ink-2)] hover:bg-[var(--surface-2)]'}">{d.decade}s: {pct(d.share)} played</button>
				{/each}
			</div>
			{#if years.unknown || early}
				<p class="text-xs text-[var(--muted)] mt-2">{#if years.unknown}{years.unknown.toLocaleString()} songs have no year.{/if} {#if early}{early} older {early === 1 ? 'album is' : 'albums are'} left of the chart; use the decade buttons.{/if}</p>
			{/if}
		</div>

		{#if range}
			<div class="flex flex-wrap items-center gap-3">
				<h3 class="text-[15px] font-semibold text-[var(--ink)]">{range.label}</h3>
				<p class="text-[13px] text-[var(--ink-2)] tabular-nums">{inRange.length.toLocaleString()} {inRange.length === 1 ? 'album' : 'albums'}, {sum.played.toLocaleString()} of {sum.tracks.toLocaleString()} songs played</p>
				{#if inRange.length && !picked && !songs.length}
					<button onclick={() => load(inRange.filter((a) => a.plays > 0))} disabled={!sum.played} class="text-xs text-[var(--s1)] hover:underline disabled:text-[var(--muted)] disabled:no-underline">Use the albums I play</button>
					<button onclick={() => load(inRange.filter((a) => !a.plays))} class="text-xs text-[var(--s1)] hover:underline">Use the ones I haven't</button>
				{/if}
			</div>
			{#if picked}<AlbumCard album={picked} onclose={() => { ask++; picked = null; songs = []; }} />{/if}
			<SelectionBar tracks={songs} name={picked ? picked.title : range.label} onclear={() => { ask++; picked = null; songs = []; }} />
			<div class="flex flex-wrap items-end gap-1.5">
				{#each inRange.slice(0, limit) as a (a.id)}
					<button onclick={() => pick(a)} title="{a.title}, {a.artist || 'Unknown artist'}, {a.plays ? `${a.plays} plays` : 'never played'}" aria-label="{a.title} by {a.artist || 'Unknown artist'}"
						class="rounded overflow-hidden bg-[var(--surface-2)] flex items-center justify-center {picked === a ? 'ring-2 ring-[#22d3ee]' : ''}" style="width:{side(a)}px;height:{side(a)}px">
						<img src={coverUrl(a.id, 240)} alt="" loading="lazy" class="w-full h-full object-cover" onerror={(e) => (e.currentTarget.style.visibility = 'hidden')} />
					</button>
				{/each}
			</div>
			{#if inRange.length > limit}<button onclick={() => (limit += 160)} class="text-[13px] text-[var(--s1)] hover:underline py-2">Show more ({(inRange.length - limit).toLocaleString()} left)</button>{/if}
		{/if}
	</div>
{/if}
