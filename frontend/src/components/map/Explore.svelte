<script>
	// Explore: one set of tracks, three ways to lay them out (key wheel, tempo ×
	// loudness, sound atlas). Filters, colouring and the current selection are
	// shared, so a selection made on one layout can be checked on another before
	// it's saved as a playlist.
	import { onMount, onDestroy, untrack } from 'svelte';
	import { api } from '$lib/api.js';
	import { addToast } from '$lib/stores.js';
	import Button from '../ui/Button.svelte';
	import Toggle from '../ui/Toggle.svelte';
	import SelectionBar from './SelectionBar.svelte';
	import ExploreWheel from './ExploreWheel.svelte';
	import ExploreTempo from './ExploreTempo.svelte';
	import ExploreAtlas from './ExploreAtlas.svelte';
	import TrackCard from './TrackCard.svelte';
	import { findOnMap, pickAlong, pickAround } from './mapPick.js';
	import { camelot, familyColor, FAMILY_COLORS } from './explore.js';
	import { Search, X, RefreshCw, TriangleAlert, Loader2, Route, Grid3x3, User, Music, AudioLines } from 'lucide-svelte';

	const LAYOUTS = [['atlas', 'Sound atlas'], ['wheel', 'Key wheel'], ['tempo', 'Tempo × loudness']];

	let layout = $state(load('zonik.map.view', 'atlas'));
	let colorMode = $state(load('zonik.map.color', 'family')); // family | plays
	let unplayedOnly = $state(false);
	let weight = $state(load('zonik.map.weight', 'tracks')); // wheel shading: tracks | plays
	let trailRange = $state(load('zonik.map.trail', 'off')); // off | 0 (today) | 24 | 168
	let territory = $state(load('zonik.map.territory', '') === '1');
	let trailData = $state(null);
	let trailTimer = 0;
	let focus = $state(null); // track id shown in the track card
	let hiddenFamilies = $state(new Set());

	let loading = $state(true);
	let points = $state([]);
	let health = $state(null);
	let rebuilding = $state(false);
	let analysing = $state(false);
	let pollTimer = 0;

	let sel = $state({ idxs: [], name: '' });
	const selected = $derived(new Set(sel.idxs));

	let vibe = $state('');
	let vibeBusy = $state(false);
	let pin = $state(null);

	let regions = $state([]);
	let fly = $state(null);
	let foundName = $state(''); // the artist or song the current selection came from

	// A playlist from a place or a drawn line: kept so the length and taste can still change.
	let spot = $state(null); // { x, y, name }
	let route = $state([]);
	let picking = $state(''); // '' | 'spot' | 'route'
	let pickSize = $state(Number(load('zonik.map.size', '50')) || 50);
	let taste = $state(0); // -1 familiar … 1 never played

	function load(k, d) { try { return localStorage.getItem(k) || d; } catch { return d; } }
	function save(k, v) { try { localStorage.setItem(k, v); } catch {} }
	$effect(() => save('zonik.map.view', layout));
	$effect(() => save('zonik.map.color', colorMode));
	$effect(() => save('zonik.map.weight', weight));
	$effect(() => save('zonik.map.trail', trailRange));
	$effect(() => save('zonik.map.territory', territory ? '1' : ''));

	// --- data ---
	async function loadAll() {
		const [feat, atlas, h] = await Promise.all([
			api.getAudioFeatures().catch(() => null),
			api.getSoundscape().catch(() => null),
			api.getMapHealth().catch(() => null),
		]);
		health = h;
		api.getMapRegions().then((r) => (regions = r?.levels || [])).catch(() => {});
		if (atlas?.computing) { rebuilding = true; poll(); }
		const byId = new Map();
		const get = (id) => {
			let p = byId.get(id);
			if (!p) { p = { id, cam: null, bpm: null, loudness: null, x: null, y: null, plays: 0, skips: 0, family: 'Unknown' }; byId.set(id, p); }
			return p;
		};
		if (feat) for (let k = 0; k < feat.count; k++) {
			const p = get(feat.ids[k]);
			Object.assign(p, {
				title: feat.title[k], artist: feat.artist[k], album_id: feat.album_id[k],
				cam: camelot(feat.key[k], feat.scale[k]), bpm: feat.bpm[k], loudness: feat.loudness[k],
				family: feat.family[k], plays: feat.play_count[k] || 0, skips: feat.skip_count?.[k] || 0,
			});
		}
		if (atlas) for (let k = 0; k < atlas.count; k++) {
			const p = get(atlas.ids[k]);
			p.x = atlas.x[k]; p.y = atlas.y[k];
			p.title ??= atlas.title[k]; p.artist ??= atlas.artist[k]; p.album_id ??= atlas.album_id[k];
			if (!feat) { p.family = atlas.family[k]; p.plays = atlas.play_count[k] || 0; p.skips = atlas.skip_count?.[k] || 0; }
		}
		const bad = new Set((h?.loudness_outliers || []).map((o) => o.track_id));
		points = [...byId.values()].map((p, i) => ({ ...p, i, bad: bad.has(p.id) }));
		sel = { idxs: [], name: '' };
		loading = false;
	}

	function poll() {
		if (pollTimer) return;
		pollTimer = setInterval(async () => {
			try {
				const s = await api.getSoundscape();
				if (!s.computing) {
					clearInterval(pollTimer); pollTimer = 0; rebuilding = false;
					addToast(`Sound atlas rebuilt with ${s.count.toLocaleString()} tracks`, 'success');
					await loadAll();
				}
			} catch {}
		}, 5000);
	}

	async function rebuildAtlas() {
		try { rebuilding = true; await api.recomputeSoundscape(); addToast('Rebuilding the sound atlas', 'info'); poll(); }
		catch (e) { rebuilding = false; addToast(`Couldn't start the rebuild: ${e.message || 'no answer from the server'}`, 'error'); }
	}

	async function analyse() {
		analysing = true;
		try {
			await api.startAnalysis();
			await api.startEmbeddings();
			addToast('Analysis queued; follow it on the Analysis page', 'success');
		} catch (e) { addToast(`Couldn't start the analysis: ${e.message || 'no answer from the server'}`, 'error'); }
		finally { analysing = false; }
	}

	function selectOutliers() {
		const ids = new Set((health?.loudness_outliers || []).map((o) => o.track_id));
		const idxs = points.filter((p) => ids.has(p.id)).map((p) => p.i);
		layout = 'tempo';
		sel = { idxs, name: 'Bad loudness readings' };
	}

	// --- filtering + colour ---
	const familyCounts = $derived.by(() => {
		const c = new Map();
		for (const p of points) c.set(p.family, (c.get(p.family) || 0) + 1);
		return [...c.entries()].sort((a, b) => (a[0] === 'Unknown') - (b[0] === 'Unknown') || b[1] - a[1]);
	});

	const visible = $derived.by(() => {
		const v = new Uint8Array(points.length);
		for (const p of points) v[p.i] = !hiddenFamilies.has(p.family) && (!unplayedOnly || !p.plays) ? 1 : 0;
		return v;
	});
	const visibleCount = $derived(visible.reduce((a, b) => a + b, 0));

	const heat = $derived(colorMode === 'plays');
	const colorOf = $derived(colorMode === 'plays'
		? (p) => (p.plays ? `rgba(34,211,238,${Math.min(1, 0.35 + Math.log2(1 + p.plays) / 5).toFixed(2)})` : '#f59e0b')
		: (p) => familyColor(p.family));

	function toggleFamily(f, only) {
		if (only) {
			const all = familyCounts.map(([k]) => k);
			const soloed = hiddenFamilies.size === all.length - 1 && !hiddenFamilies.has(f);
			hiddenFamilies = soloed ? new Set() : new Set(all.filter((k) => k !== f));
			return;
		}
		const next = new Set(hiddenFamilies);
		next.has(f) ? next.delete(f) : next.add(f);
		hiddenFamilies = next;
	}

	// --- selection ---
	function onselect(idxs, name, { add = false, toggle = false } = {}) {
		endPick();
		if (toggle && idxs.length === 1) {
			const i = idxs[0];
			sel = selected.has(i)
				? { idxs: sel.idxs.filter((k) => k !== i), name: sel.name }
				: { idxs: [...sel.idxs, i], name: sel.idxs.length ? sel.name : name };
			return;
		}
		if (add && sel.idxs.length) {
			const seen = new Set(sel.idxs);
			sel = { idxs: [...sel.idxs, ...idxs.filter((i) => !seen.has(i))], name: `${sel.name} + ${name}` };
		} else {
			sel = { idxs, name };
		}
	}
	function clearSelection() { endPick(); sel = { idxs: [], name: '' }; }

	// --- playlists from a place or a line ---
	function endPick() { picking = ''; spot = null; route = []; foundName = ''; if (!vibeBusy) pin = null; }
	function repick() {
		if (picking === 'spot' && spot) {
			sel = { idxs: pickAround(points, visible, spot, pickSize, taste), name: spot.name ? `Around ${spot.name}` : 'Around here' };
		} else if (picking === 'route' && route.length > 1) {
			sel = { idxs: pickAlong(points, visible, route, pickSize), name: 'Route across the map' };
		}
	}
	function onspot(s) { endPick(); picking = 'spot'; spot = s; pin = { x: s.x, y: s.y, still: true }; repick(); }
	function onroute(line, done) {
		if (picking !== 'route') { endPick(); picking = 'route'; sel = { idxs: [], name: '' }; }
		route = line;
		if (done) { if (line.length > 1) repick(); else endPick(); }
	}
	function around(id) {
		const p = points[indexById.get(id)];
		if (p?.x == null) { addToast('This song isn’t on the sound atlas yet', 'info'); return; }
		layout = 'atlas'; focus = null;
		onspot({ x: p.x, y: p.y, name: p.title });
		fly = { xs: sel.idxs.map((i) => points[i].x), ys: sel.idxs.map((i) => points[i].y) };
	}
	$effect(() => save('zonik.map.size', String(pickSize)));
	// A genre filter changed while picking: choose again from what still shows.
	$effect(() => { visible; untrack(repick); });

	// --- find a song or artist ---
	let findOpen = $state(false);
	const found = $derived(findOpen ? findOnMap(points, vibe) : { artists: [], songs: [] });
	const options = $derived(vibe.trim().length < 2 ? [] : [
		...found.artists.map((a) => ({ kind: 'artist', label: a.name, note: `${a.idxs.length} ${a.idxs.length === 1 ? 'song' : 'songs'}`, idxs: a.idxs })),
		...found.songs.map((p) => ({ kind: 'song', label: p.title, note: p.artist || '', idxs: [p.i] })),
		{ kind: 'sound', label: `Sounds like “${vibe.trim()}”`, note: '' },
	]);
	let active = $state(0);
	$effect(() => { vibe; active = 0; });

	function choose(o) {
		if (!o) return;
		findOpen = false;
		if (o.kind === 'sound') { findVibe(); return; }
		endPick();
		sel = { idxs: o.idxs, name: o.label };
		foundName = o.label;
		const placed = o.idxs.map((i) => points[i]).filter((p) => p.x != null);
		if (o.kind === 'song') focus = points[o.idxs[0]].id;
		if (placed.length) fly = { xs: placed.map((p) => p.x), ys: placed.map((p) => p.y) };
		else if (layout === 'atlas') addToast(`${o.label} isn’t on the sound atlas yet`, 'info');
	}
	function findKey(ev) {
		if (ev.key === 'Escape') { findOpen = false; return; }
		if (!options.length || !['ArrowDown', 'ArrowUp'].includes(ev.key)) return;
		ev.preventDefault(); findOpen = true;
		active = (active + (ev.key === 'ArrowDown' ? 1 : options.length - 1)) % options.length;
	}

	const selTracks = $derived(sel.idxs.map((i) => points[i]).filter(Boolean));

	async function findVibe() {
		const q = vibe.trim();
		if (!q) return;
		endPick();
		vibeBusy = true;
		try {
			const r = await api.locateSoundscape(q, 40);
			if (r.error && !r.tracks) { addToast(r.error, 'error'); return; }
			const byId = new Map(points.map((p) => [p.id, p.i]));
			const idxs = (r.tracks || []).map((t) => byId.get(t.track_id)).filter((i) => i != null);
			sel = { idxs, name: `Sounds like: ${q}` };
			pin = r.x != null ? { x: r.x, y: r.y } : null;
			if (!idxs.length) addToast('No tracks match that description', 'info');
		} catch (e) { addToast(`Couldn't search by sound: ${e.message || 'no answer from the server'}`, 'error'); }
		finally { vibeBusy = false; }
	}
	function clearVibe() { vibe = ''; pin = null; }

	// --- listening trail (atlas) ---
	const indexById = $derived(new Map(points.map((p) => [p.id, p.i])));

	async function loadTrail() {
		if (trailRange === 'off') { trailData = null; return; }
		try { trailData = await api.getTrail(Number(trailRange)); } catch { trailData = null; }
	}
	$effect(() => {
		trailRange;
		loadTrail();
		clearInterval(trailTimer);
		trailTimer = trailRange === 'off' ? 0 : setInterval(loadTrail, 30000);
		return () => clearInterval(trailTimer);
	});

	// Trail resolved to point indexes; plays of tracks not on the map are dropped.
	const trail = $derived.by(() => {
		if (!trailData || !points.length) return null;
		const steps = [];
		for (const pl of trailData.plays || []) {
			const i = indexById.get(pl.track_id);
			if (i != null) steps.push({ i, at: pl.played_at, source: pl.source });
		}
		const np = trailData.now_playing?.[0];
		const now = np ? indexById.get(np.track_id) ?? null : null;
		const next = (trailData.queue?.next || []).map((id) => indexById.get(id)).filter((i) => i != null).slice(0, 8);
		return { steps, now, next, missing: (trailData.plays?.length || 0) - steps.length, queued: !!trailData.queue };
	});

	function selectTrail() {
		if (!trail) return;
		const seen = new Set(), idxs = [];
		for (const s of trail.steps) if (!seen.has(s.i)) { seen.add(s.i); idxs.push(s.i); }
		const label = { 0: 'today', 24: 'last 24 hours', 168: 'last 7 days' }[trailRange] || '';
		sel = { idxs, name: `Played ${label}` };
	}

	function onfocus(i) { focus = i >= 0 ? points[i]?.id ?? null : null; }

	onMount(loadAll);
	onDestroy(() => { if (pollTimer) clearInterval(pollTimer); clearInterval(trailTimer); });

	// Owned vs played, by key: the gap the "Plays" shading shows.
	const keyInsight = $derived.by(() => {
		const own = new Map(), play = new Map();
		for (const p of points) {
			if (!p.cam || !visible[p.i]) continue;
			const k = p.cam.num + p.cam.letter;
			own.set(k, (own.get(k) || 0) + 1);
			play.set(k, (play.get(k) || 0) + (p.plays || 0));
		}
		const top = (m) => [...m.entries()].sort((a, b) => b[1] - a[1])[0]?.[0];
		const o = top(own), q = top(play);
		if (!o || !q) return '';
		return o === q ? `Most owned and most played: ${o}` : `Most owned: ${o}; most played: ${q}`;
	});

	// Health items worth a banner, each with a fix.
	const issues = $derived.by(() => {
		if (!health) return [];
		const out = [];
		if (health.unprojected > 0) out.push({ key: 'atlas', text: `${health.unprojected.toLocaleString()} tracks not on the atlas`, action: 'Rebuild atlas', run: rebuildAtlas, busy: rebuilding });
		// Two different gaps, named apart so they match the Analysis page's figures.
		const parts = [];
		if (health.unanalysed > 0) parts.push(`${health.unanalysed.toLocaleString()} not analysed`);
		if (health.no_embedding > 0) parts.push(`${health.no_embedding.toLocaleString()} without sound-alike data`);
		if (parts.length) out.push({ key: 'analyse', text: parts.join(', '), action: 'Analyze', run: analyse, busy: analysing });
		if (health.loudness_outliers?.length) out.push({ key: 'loud', text: `${health.loudness_outliers.length} impossible loudness readings`, action: 'Show them', run: selectOutliers });
		if (health.no_genre > 0) out.push({ key: 'genre', text: `${health.no_genre.toLocaleString()} tracks with no genre`, action: 'Open library', href: '/library' });
		return out;
	});
</script>

{#if issues.length}
	<div class="flex flex-wrap gap-1.5 mt-2.5">
		{#each issues as it (it.key)}
			<div class="flex items-center gap-1.5 rounded-lg bg-amber-500/10 border border-amber-500/20 pl-2.5 pr-1.5 py-0.5 text-xs">
				<TriangleAlert class="w-3 h-3 text-amber-400 flex-shrink-0" />
				<span class="text-[var(--text-secondary)]">{it.text}</span>
				{#if it.href}
					<a href={it.href} class="px-1.5 py-0.5 text-amber-300 font-medium hover:underline whitespace-nowrap">{it.action}</a>
				{:else}
					<Button variant="warning" size="sm" loading={it.busy} onclick={it.run} class="whitespace-nowrap">{it.action}</Button>
				{/if}
			</div>
		{/each}
	</div>
{/if}

<!-- toolbar -->
<div class="flex flex-wrap items-center gap-2 mt-2.5 bg-[var(--surface-container-low)] p-1.5 rounded-xl ghost-border">
	<div class="flex rounded-lg overflow-hidden bg-[var(--surface-lowest)] p-0.5 text-xs">
		{#each LAYOUTS as [v, label]}
			<button onclick={() => (layout = v)} aria-pressed={layout === v}
				class="px-2.5 py-1 rounded-md whitespace-nowrap transition-colors {layout === v ? 'bg-[#22d3ee] text-black font-semibold' : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'}">{label}</button>
		{/each}
	</div>
	<form class="relative flex-1 min-w-[180px] max-w-xs" onsubmit={(e) => { e.preventDefault(); findOpen ? choose(options[active]) : findVibe(); }}>
		<Search class="w-3.5 h-3.5 absolute left-2.5 top-1/2 -translate-y-1/2 text-[var(--text-muted)]" />
		<input type="text" bind:value={vibe} placeholder="Find an artist, a song or a sound" aria-label="Find an artist or song, or describe a sound"
			role="combobox" aria-expanded={findOpen && options.length > 0} aria-controls="map-find" aria-activedescendant={findOpen && options.length ? `map-find-${active}` : undefined} autocomplete="off"
			oninput={() => (findOpen = true)} onfocus={() => (findOpen = true)} onblur={() => (findOpen = false)} onkeydown={findKey}
			class="pl-8 pr-7 py-1 text-xs rounded-lg bg-[var(--surface-lowest)] ghost-border text-[var(--text-primary)] placeholder:text-[var(--text-disabled)] w-full focus:outline-none focus:ring-1 focus:ring-[#22d3ee]/40" />
		{#if vibeBusy}<Loader2 class="w-3.5 h-3.5 absolute right-2 top-1/2 -translate-y-1/2 animate-spin text-[var(--text-muted)]" />
		{:else if vibe}<button type="button" onclick={clearVibe} class="absolute right-2 top-1/2 -translate-y-1/2 text-[var(--text-muted)] hover:text-[var(--text-primary)]" aria-label="Clear the search"><X class="w-3.5 h-3.5" /></button>{/if}
		{#if findOpen && options.length}
			<!-- mousedown, not click: the field loses focus first and would close the list -->
			<ul id="map-find" role="listbox" class="absolute z-30 left-0 top-full mt-1 w-[min(340px,86vw)] max-h-80 overflow-auto rounded-lg border border-[var(--border-subtle)] bg-[var(--surface-container)] shadow-xl p-1 text-xs">
				{#each options as o, k (o.kind + k)}
					<li id="map-find-{k}" role="option" aria-selected={k === active}
						onmousedown={(e) => { e.preventDefault(); choose(o); }} onmouseenter={() => (active = k)}
						class="flex items-center gap-2 px-2 py-2 md:py-1.5 rounded cursor-pointer {k === active ? 'bg-[var(--surface-container-high)]' : ''}">
						{#if o.kind === 'artist'}<User class="w-3.5 h-3.5 flex-shrink-0 text-[var(--text-muted)]" />{:else if o.kind === 'song'}<Music class="w-3.5 h-3.5 flex-shrink-0 text-[var(--text-muted)]" />{:else}<AudioLines class="w-3.5 h-3.5 flex-shrink-0 text-[var(--text-muted)]" />{/if}
						<span class="truncate text-[var(--text-primary)]">{o.label}</span>
						<span class="ml-auto truncate max-w-[45%] text-[var(--text-muted)]">{o.note}</span>
					</li>
				{/each}
			</ul>
		{/if}
	</form>
	{#if layout === 'wheel'}
		<div class="flex rounded-lg overflow-hidden bg-[var(--surface-lowest)] p-0.5 text-xs items-center">
			<span class="px-2 py-1 text-[var(--text-muted)]">Shade</span>
			{#each [['tracks', 'Owned'], ['plays', 'Plays']] as [m, label]}
				<button onclick={() => (weight = m)} aria-pressed={weight === m}
					class="px-2 py-1 rounded-md {weight === m ? 'bg-[#22d3ee]/15 text-[#22d3ee] font-medium' : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'}">{label}</button>
			{/each}
		</div>
	{/if}
	<div class="flex items-center gap-2.5 ml-auto">
		<div class="flex rounded-lg overflow-hidden bg-[var(--surface-lowest)] p-0.5 text-xs items-center">
			<span class="px-2 py-1 text-[var(--text-muted)]">Colour</span>
			{#each [['family', 'Genre'], ['plays', 'Plays']] as [m, label]}
				<button onclick={() => (colorMode = m)} aria-pressed={colorMode === m}
					class="px-2 py-1 rounded-md {colorMode === m ? 'bg-[#22d3ee]/15 text-[#22d3ee] font-medium' : 'text-[var(--text-secondary)] hover:text-[var(--text-primary)]'}">{label}</button>
			{/each}
		</div>
		<Toggle size="sm" checked={unplayedOnly} onchange={(v) => (unplayedOnly = v)} label="Never played" color="#f59e0b" />
		{#if layout === 'atlas'}
			<Button variant="icon" size="sm" loading={rebuilding} onclick={rebuildAtlas} title="Rebuild the sound atlas" aria-label="Rebuild the sound atlas"><RefreshCw class="w-3.5 h-3.5" /></Button>
		{/if}
	</div>
</div>

{#if layout === 'atlas'}
	<div class="flex flex-wrap items-center gap-2 mt-2 text-xs">
		<div class="flex rounded-md overflow-hidden border border-[var(--border-subtle)]">
			<span class="flex items-center gap-1 px-2 py-1.5 text-[var(--text-muted)] bg-[var(--surface-lowest)]"><Route class="w-3.5 h-3.5" /> Trail</span>
			{#each [['off', 'Off'], ['0', 'Today'], ['24', '24 h'], ['168', '7 days']] as [v, label]}
				<button onclick={() => (trailRange = v)} aria-pressed={trailRange === v}
					class="px-2.5 py-1.5 {trailRange === v ? 'bg-[#22d3ee]/15 text-[#22d3ee] font-medium' : 'bg-[var(--surface-lowest)] text-[var(--text-secondary)] hover:bg-[var(--surface-container-high)]'}">{label}</button>
			{/each}
		</div>
		<button onclick={() => (territory = !territory)} aria-pressed={territory}
			class="flex items-center gap-1 px-2.5 py-1.5 rounded-md border {territory ? 'border-[#22d3ee]/50 bg-[#22d3ee]/15 text-[#22d3ee] font-medium' : 'border-[var(--border-subtle)] bg-[var(--surface-lowest)] text-[var(--text-secondary)] hover:bg-[var(--surface-container-high)]'}">
			<Grid3x3 class="w-3.5 h-3.5" /> Explored territory
		</button>
		{#if trail}
			<span class="text-[var(--text-muted)]">
				{trail.steps.length} {trail.steps.length === 1 ? 'play' : 'plays'} on the map{#if trail.missing}, {trail.missing} not on the atlas{/if}
				· {trail.queued ? `${trail.next.length} queued next` : 'no queue saved by the phone yet'}
			</span>
			{#if trail.steps.length}<button onclick={selectTrail} class="text-[#22d3ee] hover:underline">Select these</button>{/if}
		{/if}
	</div>
{/if}

<div class="mt-2">
	{#if selTracks.length}
		<SelectionBar tracks={selTracks} name={sel.name} onclear={clearSelection}>
			{#if picking}
				<label class="flex items-center gap-1.5 text-xs text-[var(--text-secondary)]">Songs
					<select value={pickSize} onchange={(e) => { pickSize = Number(e.currentTarget.value); repick(); }}
						class="min-h-[36px] md:min-h-[28px] rounded-md bg-[var(--surface-lowest)] border border-[var(--control-edge)] px-1.5 text-base md:text-xs text-[var(--text-primary)]">
						{#each [15, 25, 50, 100] as n}<option value={n}>{n}</option>{/each}
					</select>
				</label>
				{#if picking === 'spot'}
					<label class="flex items-center gap-1.5 text-xs text-[var(--text-secondary)]">Familiar
						<input type="range" min="-1" max="1" step="0.25" value={taste} aria-label="Familiar to never played"
							oninput={(e) => { taste = Number(e.currentTarget.value); repick(); }} class="w-24 accent-[#22d3ee]" />
						Never played
					</label>
				{/if}
			{/if}
		</SelectionBar>
	{:else}
		<div class="flex flex-wrap items-center justify-between gap-2 text-xs text-[var(--text-muted)] py-1 px-1">
			<span><strong class="text-[var(--text-secondary)] font-mono">{visibleCount.toLocaleString()}</strong> of {points.length.toLocaleString()} tracks shown. Select or drag on the map to build a playlist.</span>
			{#if layout === 'wheel' && keyInsight}<span class="font-mono text-[11px] text-[#22d3ee]/80">{keyInsight}</span>{/if}
		</div>
	{/if}
</div>

<div class="relative mt-1.5 rounded-xl overflow-hidden ghost-border bg-[var(--surface-base)]" style="height: 58vh; min-height: 400px;">
	{#if loading}
		<div class="absolute inset-0 flex items-center justify-center gap-2 text-sm text-[var(--text-secondary)]">
			<Loader2 class="w-5 h-5 animate-spin text-[#22d3ee]" /> Loading the map…
		</div>
	{:else if layout === 'wheel'}
		<ExploreWheel {points} {visible} {selected} {colorOf} {onselect} {onfocus} {heat} {weight} />
	{:else if layout === 'tempo'}
		<ExploreTempo {points} {visible} {selected} {colorOf} {onselect} {onfocus} {heat} />
	{:else}
		<ExploreAtlas {points} {visible} {selected} {colorOf} {onselect} {onfocus} {heat} {pin} {trail} {territory} {regions} {fly} {route} soft={!!foundName} {onspot} {onroute} />
	{/if}
	{#if focus}
		<TrackCard id={focus} onclose={() => (focus = null)} onpick={(id) => (focus = id)} onaround={around}
			onselect={(ids, name) => { const idxs = ids.map((id) => indexById.get(id)).filter((i) => i != null); if (idxs.length) sel = { idxs, name }; }} />
	{/if}
</div>

<!-- legend doubles as the genre filter -->
<div class="flex flex-wrap items-center gap-1.5 mt-3 text-xs">
	{#if colorMode === 'plays'}
		<span class="flex items-center gap-1 text-[var(--text-secondary)] mr-2"><span class="w-2.5 h-2.5 rounded-full bg-[#f59e0b]"></span>never played</span>
		<span class="flex items-center gap-1 text-[var(--text-secondary)] mr-2"><span class="w-2.5 h-2.5 rounded-full bg-[#22d3ee]"></span>played (bigger, brighter = more)</span>
		<span class="flex items-center gap-1 text-[var(--text-secondary)] mr-3"><span class="w-2.5 h-2.5 rounded-full border border-[#f87171]"></span>skipped as often as finished</span>
	{/if}
	<span class="text-[var(--text-muted)] mr-1">Genres:</span>
	{#each familyCounts as [f, n] (f)}
		<button onclick={(e) => toggleFamily(f, e.altKey || e.metaKey)} title="Select to hide or show; Alt-select to show only this genre"
			class="flex items-center gap-1.5 px-2 py-1 rounded-md border transition-colors {hiddenFamilies.has(f) ? 'border-transparent text-[var(--text-disabled)] line-through' : 'border-[var(--border-subtle)] text-[var(--text-secondary)] hover:bg-[var(--surface-container-high)]'}">
			<span class="w-2.5 h-2.5 rounded-full flex-shrink-0" style="background:{FAMILY_COLORS[f] || familyColor(f)}; opacity:{hiddenFamilies.has(f) ? 0.3 : 1}"></span>{f}<span class="text-[var(--text-disabled)]">{n.toLocaleString()}</span>
		</button>
	{/each}
	{#if hiddenFamilies.size}<button onclick={() => (hiddenFamilies = new Set())} class="px-2 py-1 text-[#22d3ee] hover:underline">Show all</button>{/if}
</div>
