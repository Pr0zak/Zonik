<script>
	import { onMount, onDestroy } from 'svelte';
	import { Tv, Check, AlertTriangle, Loader2, ChevronDown, SlidersHorizontal, Orbit, Sparkles, Mic2 } from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Toggle from '../../components/ui/Toggle.svelte';
	import FilterPills from '../../components/ui/FilterPills.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Modal from '../../components/ui/Modal.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import { api } from '$lib/api.js';
	import { inputClass } from '$lib/utils.js';
	import { loadTvShaders, TvPreviewEngine } from '$lib/tvPreview.js';

	const COLOR = 'var(--color-visualizer)';

	let shaders = $state(null);
	// Every card shows a still (scripts/render-tv-stills.mjs); only the one pointed at, and the
	// large view, run live. The engine is made for the first of those.
	const stills = Object.fromEntries(
		Object.entries(import.meta.glob('$lib/tv-stills/*.webp', { eager: true, query: '?url', import: 'default' }))
			.map(([path, url]) => [path.split('/').pop().replace('.webp', ''), url]));
	let engine = null;
	let live = $state(null); // id of the effect whose card is playing
	let liveTimer;
	let engineError = $state('');
	let cfg = $state(null); // { config, defaults, options, updated_at, updated_by }
	let stats = $state(null);
	let loadError = $state('');
	let saving = $state(false);
	let savedAt = $state(0);

	let filter = $state('all');
	let query = $state('');
	let sort = $state('group');
	let days = $state(30);
	let enlarged = $state(null); // effect shown large

	let off = $derived(new Set(cfg?.config.effects_off ?? []));
	let effects = $derived(shaders?.effects ?? []);
	let onCount = $derived(effects.filter((e) => !off.has(e.id)).length);

	let visible = $derived.by(() => {
		const q = query.trim().toLowerCase();
		let list = effects.filter((e) =>
			(filter === 'on' ? !off.has(e.id) : filter === 'off' ? off.has(e.id) : true) &&
			(!q || e.label.toLowerCase().includes(q) || e.group.toLowerCase().includes(q)));
		const st = (e) => stats?.effects[e.id];
		if (sort === 'name') list = [...list].sort((a, b) => a.label.localeCompare(b.label));
		else if (sort === 'shown') list = [...list].sort((a, b) => (st(b)?.seconds ?? 0) - (st(a)?.seconds ?? 0));
		else if (sort === 'fps') list = [...list].sort((a, b) => (st(a)?.fps ?? 999) - (st(b)?.fps ?? 999));
		return list;
	});

	// With the "Group" sort the grid is split under group headings; otherwise one flat list.
	let sections = $derived.by(() => {
		if (sort !== 'group' || !shaders) return [{ title: null, items: visible }];
		return shaders.groups
			.map((g) => ({ title: g, items: visible.filter((e) => e.group === g) }))
			.filter((s) => s.items.length);
	});

	async function loadStats() {
		try {
			stats = await api.getTvVisualizerStats(days);
		} catch (e) {
			console.error('TV visualizer stats', e);
		}
	}

	onMount(async () => {
		try {
			[shaders, cfg] = await Promise.all([loadTvShaders(), api.getTvVisualizerConfig()]);
		} catch (e) {
			loadError = `Couldn't load the visualizer: ${e.message || 'no answer from the server'}`;
			return;
		}
		loadStats();
	});

	onDestroy(() => {
		clearTimeout(liveTimer);
		engine?.destroy();
	});

	async function save(patch) {
		saving = true;
		try {
			cfg = await api.putTvVisualizerConfig({ config: patch, updated_by: 'web' });
			savedAt = Date.now();
		} catch (e) {
			loadError = `Couldn't save the settings: ${e.message || 'no answer from the server'}`;
		} finally {
			saving = false;
		}
	}

	// The mood whose settings are all in place, or none once something in it was changed.
	let mood = $derived(cfg?.moods?.find((m) => Object.entries(m.config).every(([k, v]) => cfg.config[k] === v))?.name ?? null);

	// "More" and "less" from the TV's remote: effect id -> -2..2.
	let votes = $derived(Object.fromEntries((cfg?.config.effect_votes ?? []).map((v) => {
		const [id, n] = v.split(':');
		return [id, Number(n)];
	})));
	const VOTE_LABELS = { 2: 'Much more', 1: 'More', '-1': 'Less', '-2': 'Much less' };

	function setEffect(id, on) {
		const next = new Set(off);
		if (on) next.delete(id);
		else next.add(id);
		// The TV refuses to switch every effect off; so does this page.
		if (next.size >= effects.length) return;
		save({ effects_off: [...next] });
	}

	function setGroup(items, on) {
		const next = new Set(off);
		for (const e of items) on ? next.delete(e.id) : next.add(e.id);
		if (next.size >= effects.length) return;
		save({ effects_off: [...next] });
	}

	/** Plays a card's effect after a moment, so sweeping across the grid does not start them all. */
	function play(id) {
		clearTimeout(liveTimer);
		liveTimer = setTimeout(() => (live = id), 120);
	}

	function stop(id) {
		clearTimeout(liveTimer);
		if (live === id) live = null;
	}

	/** Svelte action: run an effect live in this canvas, which stays clear until its first frame. */
	function preview(canvas, effectId) {
		if (!engine && !engineError) {
			try {
				engine = new TvPreviewEngine(shaders);
			} catch (e) {
				engineError = e.message;
			}
		}
		const handle = engine?.register(canvas, effectId);
		handle?.setVisible(true);
		return { destroy: () => handle?.remove() };
	}

	function fmtDuration(sec) {
		if (!sec) return '0m';
		const h = Math.floor(sec / 3600);
		const m = Math.round((sec % 3600) / 60);
		return h ? `${h}h ${m}m` : `${m}m`;
	}

	function fmtAgo(iso) {
		if (!iso) return '';
		const s = (Date.now() - new Date(iso).getTime()) / 1000;
		if (s < 90) return 'just now';
		if (s < 3600) return `${Math.round(s / 60)} min ago`;
		if (s < 86400) return `${Math.round(s / 3600)} h ago`;
		return `${Math.round(s / 86400)} d ago`;
	}

	// Below this the effect visibly stutters on the TV.
	const LOW_FPS = 30;

	const SETTINGS = [
		{ key: 'delay_sec', label: 'Start after' },
		{ key: 'rotate_sec', label: 'Change effect' },
		{ key: 'transition', label: 'Transition' },
		{ key: 'transition_ms', label: 'Transition speed' },
		{ key: 'colors', label: 'Colours' },
		{ key: 'info', label: 'Track info' },
		{ key: 'intensity', label: 'Intensity', slider: true },
		{ key: 'glow', label: 'Glow', slider: true },
		{ key: 'journey_length', label: 'Journey: time per world' },
		{ key: 'journey_scene_length', label: 'Journey: time in flat effects' },
		{ key: 'journey_speed', label: 'Journey: speed' },
		{ key: 'journey_ring_pattern', label: 'Journey: ring patterns' },
		{ key: 'journey_style', label: 'Journey: style' },
		{ key: 'journey_portal', label: 'Journey: between worlds' },
		{ key: 'moments', label: 'Moments' },
		{ key: 'moments_rate', label: 'Moments: how often' },
		{ key: 'moments_length', label: 'Moments: length' },
		{ key: 'lyrics', label: 'Lyrics' },
		{ key: 'lyrics_rate', label: 'Lyrics: how often' },
		{ key: 'lyrics_style', label: 'Lyrics: style' },
	];
	const SWITCHES = [
		{ key: 'enabled', label: 'Visualizer on' },
		{ key: 'beat_reactive', label: 'React to music' },
		{ key: 'trails', label: 'Motion trails' },
		{ key: 'light_trails', label: 'Light trails (needs glow)' },
		{ key: 'lens_flares', label: 'Lens flares (needs glow)' },
		{ key: 'drop_shatter', label: 'Picture breaks on the drop' },
		{ key: 'no_flash', label: 'No flashing' },
		{ key: 'journey_only', label: 'Journey only (no other effects)' },
		{ key: 'journey_rings', label: 'Journey rings' },
		{ key: 'journey_fish', label: 'Journey fish' },
		{ key: 'journey_shuffle', label: 'Journey order per track' },
		{ key: 'journey_camera', label: 'Journey camera shots' },
		{ key: 'journey_drops', label: 'Journey drop moments' },
		{ key: 'journey_weather', label: 'Journey weather' },
		{ key: 'journey_boards', label: 'Journey cover billboards' },
		{ key: 'journey_mirror', label: 'Journey mirror bars' },
		{ key: 'journey_kick_fx', label: 'Journey kick effects' },
		{ key: 'journey_interludes', label: 'Journey fly into flat effects' },
		{ key: 'journey_skies', label: 'Journey flat effects as skies' },
		{ key: 'journey_skins', label: 'Journey patterns on walls and floors' },
		{ key: 'journey_bends', label: 'Journey drops bend the world' },
		{ key: 'journey_drums', label: 'Journey snares and hi-hats' },
		{ key: 'journey_song', label: 'Journey follows verses and choruses' },
		{ key: 'moments_glimpses', label: 'Moments: world glimpses (not in the Journey)' },
		{ key: 'lyrics_clean', label: 'Lyrics: clean (no explicit words)' },
	];

	// The settings split into four sections by what they control (prefix of the key). Inside a
	// section the "Journey: " / "Journey " prefix is dropped from the label, since the title says it.
	function groupOf(key) {
		const p = key.split('_')[0];
		return p === 'journey' ? 'Journey' : p === 'moments' ? 'Moments' : p === 'lyrics' ? 'Lyrics' : 'General';
	}
	function shortLabel(label, group) {
		if (group === 'General' || label === group || label.startsWith(`${group} only`)) return label;
		const rest = label.replace(new RegExp(`^${group}:?\\s+`), '');
		return rest.charAt(0).toUpperCase() + rest.slice(1);
	}
	const SETTING_GROUPS = [
		{ title: 'General', icon: SlidersHorizontal },
		{ title: 'Journey', icon: Orbit },
		{ title: 'Moments', icon: Sparkles },
		{ title: 'Lyrics', icon: Mic2 },
	].map((g) => ({
		...g,
		switches: SWITCHES.filter((s) => groupOf(s.key) === g.title).map((s) => ({ ...s, label: shortLabel(s.label, g.title) })),
		selects: SETTINGS.filter((s) => groupOf(s.key) === g.title).map((s) => ({ ...s, label: shortLabel(s.label, g.title) })),
	}));
</script>

<div class="page-w vis">
<PageHeader
	title="TV Visualizer"
	subtitle={shaders ? `${onCount} of ${effects.length} effects on; the settings apply to every TV` : 'Google TV app'}
/>

{#if loadError}
	<p class="mb-4 text-sm text-[var(--crit-ink)] flex items-center gap-2"><AlertTriangle class="w-4 h-4" />{loadError}</p>
{/if}

{#if !cfg || !shaders}
	{#if !loadError}<Skeleton variant="card" count={2} />{/if}
{:else}
	<p class="text-xs text-[var(--muted)] flex items-center gap-1.5 mb-3">
		{#if saving}<Loader2 class="w-3 h-3 animate-spin" />Saving…
		{:else if savedAt}<Check class="w-3 h-3 text-[var(--good)]" />Saved. Open TVs apply it.
		{:else if cfg.updated_at}Last changed {fmtAgo(cfg.updated_at)} from {cfg.updated_by === 'web' ? 'the web' : cfg.updated_by}
		{:else}Using the app's defaults{/if}
	</p>

	{#if cfg.moods?.length}
		<!-- One press sets a whole mood; the settings below show what it chose. -->
		<div class="flex flex-wrap items-center gap-2 mb-4" role="group" aria-label="Mood">
			<span class="text-[13px] text-[var(--muted)] mr-1">Mood</span>
			{#each cfg.moods as m (m.name)}
				<button onclick={() => save(m.config)} aria-pressed={mood === m.name}
					class="px-3 min-h-[44px] md:min-h-[32px] rounded-md text-[13px] font-medium transition-colors {mood === m.name ? 'bg-[var(--ink)] text-[var(--surface)]' : 'bg-[var(--surface-2)] text-[var(--ink-2)] hover:text-[var(--ink)]'}">
					{m.name}
				</button>
			{/each}
			{#if !mood}<span class="text-[13px] text-[var(--muted)]">Custom</span>{/if}
		</div>
	{/if}

	<!-- Settings in four sections, each folded behind a summary that names what is inside;
	     General starts open. -->
	<div class="grid grid-cols-1 lg:grid-cols-2 gap-4 mb-4 items-start">
		<!-- Two independent columns: General on its own, the other three stacked beside it. -->
		{#each [SETTING_GROUPS.slice(0, 1), SETTING_GROUPS.slice(1)] as col, ci (ci)}
		<div class="flex flex-col gap-4 min-w-0">
		{#each col as g (g.title)}
			<Section source="an" icon={g.icon} title={g.title}>
				<details class="vis-group" open={g.title === 'General'}>
					<summary class="zrow cursor-pointer select-none">
						<span class="vis-closed flex-1 min-w-0 text-[13px] text-[var(--muted)] truncate">{[...g.switches, ...g.selects].map((s) => s.label).join(', ')}</span>
						<span class="vis-open flex-1 text-[13px] text-[var(--muted)]">Hide {(g.switches.length + g.selects.length)} settings</span>
						<ChevronDown class="vis-chev w-4 h-4 text-[var(--muted)] flex-shrink-0" />
					</summary>
					<div class="pt-2">
						<div class="flex flex-wrap gap-x-6 gap-y-2 mb-4">
							{#each g.switches as s}
								<Toggle label={s.label} checked={cfg.config[s.key]} color={COLOR}
									onchange={(v) => save({ [s.key]: v })} />
							{/each}
						</div>
						<div class="grid grid-cols-2 gap-3">
							{#each g.selects as s}
								<label class="text-xs text-[var(--muted)]">
									{s.label}{#if s.slider}: <span class="text-[var(--ink-2)]">{cfg.options[s.key].find(([v]) => v === cfg.config[s.key])?.[1]}</span>{/if}
									{#if s.slider}
									<input type="range" class="block w-full mt-1 min-h-[36px]" style="accent-color: {COLOR}" min="0" max={cfg.options[s.key].length - 1} step="1"
										value={cfg.config[s.key]} onchange={(e) => save({ [s.key]: Number(e.currentTarget.value) })} />
									{:else}
									<select class="{inputClass} mt-1" value={cfg.config[s.key]}
										onchange={(e) => {
											const raw = e.currentTarget.value;
											save({ [s.key]: typeof cfg.defaults[s.key] === 'number' ? Number(raw) : raw });
										}}>
										{#each cfg.options[s.key] as [value, label]}
											<option {value}>{label}{value === cfg.defaults[s.key] ? ' (default)' : ''}</option>
										{/each}
									</select>
									{/if}
								</label>
							{/each}
						</div>
					</div>
				</details>
			</Section>
		{/each}
		</div>
		{/each}
	</div>

	<Section source="an" icon={Tv} title="Effects" aside="{onCount} of {effects.length} on">
		<div class="flex flex-wrap items-center justify-between gap-3 mb-3">
			<FilterPills value={filter} onchange={(v) => (filter = v)} options={[
				{ value: 'all', label: 'All', count: effects.length, color: 'visualizer' },
				{ value: 'on', label: 'On', count: onCount, color: 'visualizer' },
				{ value: 'off', label: 'Off', count: effects.length - onCount, color: 'visualizer' },
			]} />
			<div class="flex flex-wrap items-center gap-2">
				<input id="effect-search" type="search" class="{inputClass} !w-48" placeholder="Search effects"
					aria-label="Search effects" bind:value={query} />
				<select class="{inputClass} !w-auto" bind:value={sort} aria-label="Sort effects">
					<option value="group">By group</option>
					<option value="name">By name</option>
					<option value="shown">Most shown</option>
					<option value="fps">Slowest first</option>
				</select>
				<select class="{inputClass} !w-auto" bind:value={days} onchange={loadStats} aria-label="Stats period">
					<option value={7}>Last 7 days</option>
					<option value={30}>Last 30 days</option>
					<option value={0}>All time</option>
				</select>
			</div>
		</div>

		{#if engineError}
			<p class="text-xs text-[var(--warn-ink)] mb-3">Live previews unavailable: {engineError}</p>
		{/if}
		{#if stats && !stats.devices.length}
			<p class="text-xs text-[var(--muted)] mb-3">No stats yet. TVs report them from app 1.48.</p>
		{:else if stats}
			<p class="text-xs text-[var(--muted)] mb-3">
				{fmtDuration(stats.total_seconds)} on screen from {stats.devices.map((d) => d.name || 'a TV').join(', ')}.
				Frame rates are measured on the TV; red is below {LOW_FPS} fps.
			</p>
		{/if}

		{#if Object.keys(votes).length}
			<p class="text-xs text-[var(--muted)] mb-3">
				{Object.keys(votes).length} voted up or down with the TV remote (up for more, down for less).
				<button class="underline hover:text-[var(--ink)]" onclick={() => save({ effect_votes: [] })}>Clear votes</button>
			</p>
		{/if}

		{#if query.trim() && !visible.length}
			<p class="text-sm text-[var(--muted)] mt-4">No effects match “{query.trim()}”.</p>
		{/if}
		{#each sections as section (section.title)}
			{#if section.title}
				<div class="flex items-center justify-between mt-5 mb-2.5 gap-2">
					<div class="flex items-baseline gap-2 min-w-0">
						<h3 class="text-[15px] font-semibold text-[var(--ink)] truncate">{section.title}</h3>
						<span class="text-xs tabular-nums text-[var(--muted)]">{section.items.length}</span>
					</div>
					<div class="flex gap-1.5 flex-shrink-0">
						<button onclick={() => setGroup(section.items, true)}
							class="px-2.5 min-h-[44px] md:min-h-[28px] rounded-md text-xs font-medium bg-[var(--surface-2)] text-[var(--ink-2)] hover:text-[var(--ink)] transition-colors">
							All on
						</button>
						<button onclick={() => setGroup(section.items, false)}
							class="px-2.5 min-h-[44px] md:min-h-[28px] rounded-md text-xs font-medium text-[var(--muted)] hover:text-[var(--ink)] hover:bg-[var(--surface-2)] transition-colors">
							All off
						</button>
					</div>
				</div>
			{/if}
			<div class="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-4 2xl:grid-cols-6 gap-3">
				{#each section.items as e (e.id)}
					{@const st = stats?.effects[e.id]}
					{@const isOn = !off.has(e.id)}
					<!-- An effect that is off greys its text and desaturates its preview (rule 11: no opacity). -->
					<div class="bg-[var(--surface-2)] rounded-xl overflow-hidden border border-[var(--grid)] transition-colors {isOn ? 'hover:border-[var(--muted)]' : 'is-off'}">
						<button class="block w-full aspect-video bg-black relative group" onclick={() => { stop(e.id); enlarged = e; }} title="Show larger" aria-label="Show {e.label} larger"
							onpointerenter={(ev) => ev.pointerType === 'mouse' && play(e.id)} onpointerleave={() => stop(e.id)}
							onfocus={(ev) => ev.currentTarget.matches(':focus-visible') && play(e.id)} onblur={() => stop(e.id)}>
							<img src={stills[e.id]} alt="" width="400" height="225" loading="lazy" decoding="async" class="vis-thumb w-full h-full block object-cover" />
							{#if live === e.id}
								<canvas width="400" height="225" class="vis-thumb absolute inset-0 w-full h-full block" use:preview={e.id}></canvas>
							{/if}
							{#if st?.fps != null}
								<span class="absolute top-1.5 right-1.5 text-[11px] tabular-nums font-semibold px-1.5 py-0.5 rounded bg-black/70 {st.fps < LOW_FPS ? 'text-[var(--crit-ink)]' : 'text-[var(--good)]'}">
									{st.fps} fps
								</span>
							{/if}
						</button>
						<div class="p-2.5">
							<div class="flex items-center justify-between gap-2">
								<span class="text-sm font-medium truncate {isOn ? 'text-[var(--ink)]' : 'text-[var(--muted)]'}">{e.label}</span>
								<Toggle size="sm" checked={isOn} color={COLOR} ariaLabel={`Show ${e.label}`} onchange={(v) => setEffect(e.id, v)} />
							</div>
							<p class="text-[11px] text-[var(--muted)] mt-0.5 truncate tabular-nums">
								{#if votes[e.id]}<span class="text-[var(--ink-2)]">{VOTE_LABELS[votes[e.id]]}</span>, {/if}
								{#if st}
									{fmtDuration(st.seconds)}, shown {st.shows}×{#if st.kicks_per_min != null}, {Math.round(st.kicks_per_min)} bpm{/if}
								{:else}
									Not shown yet
								{/if}
							</p>
						</div>
					</div>
				{/each}
			</div>
		{/each}
	</Section>
{/if}
</div>

{#if enlarged}
	<Modal title={enlarged.label} maxWidth="max-w-5xl" onclose={() => (enlarged = null)}>
		<div class="relative w-full aspect-video bg-black rounded overflow-hidden">
			<img src={stills[enlarged.id]} alt="" class="absolute inset-0 w-full h-full object-cover" />
			<canvas width="960" height="540" class="absolute inset-0 w-full h-full block" use:preview={enlarged.id}></canvas>
		</div>
		<p class="text-xs text-[var(--muted)] mt-2">
			{enlarged.group}{enlarged.floats ? ', floats around the screen' : ''}{enlarged.framesCover ? ', frames the album cover' : ''}{enlarged.feedback ? ', draws on its previous frame' : ''}.
			Simulated 120 bpm beat and a stand-in cover; on the TV it follows the music and the album art.
		</p>
	</Modal>
{/if}

<style>
	.vis .is-off .vis-thumb { filter: grayscale(1) brightness(0.6); }
	.vis-group > summary { list-style: none; }
	.vis-group > summary::-webkit-details-marker { display: none; }
	.vis-group[open] > summary :global(.vis-chev) { transform: rotate(180deg); }
	.vis-group > summary > .vis-open { display: none; }
	.vis-group[open] > summary > .vis-open { display: block; }
	.vis-group[open] > summary > .vis-closed { display: none; }
</style>
