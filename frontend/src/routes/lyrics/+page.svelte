<script>
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import ScheduleLink from '../../components/ui/ScheduleLink.svelte';
	import { onMount } from 'svelte';
	import { Mic2, Search, RefreshCw, Pencil, X, Clock3, FileText, AlignLeft, CircleMinus, CircleDashed } from 'lucide-svelte';
	import { replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import { openOverlay, closeOverlay, overlayOpen } from '$lib/urlstate.js';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import FilterPills from '../../components/ui/FilterPills.svelte';
	import Pagination from '../../components/ui/Pagination.svelte';
	import Toggle from '../../components/ui/Toggle.svelte';
	import { addToast } from '$lib/stores.js';
	import { inputClass } from '$lib/utils.js';

	const COLOR = 'var(--color-lyrics)';
	const SOURCES = { tags: 'File tags', lrc: '.lrc file', lrclib: 'LRCLIB', manual: 'Typed in' };

	let stats = $state(null);
	let items = $state([]);
	let total = $state(0);
	let offset = $state(0);
	let limit = $state(50);
	let filter = $state('all');
	let query = $state('');
	let searchTimer = null;
	let loading = $state(true);


	// The open track
	let open = $state(null);
	let openLoading = $state(false);
	let fetching = $state(false);
	let editing = $state(false);
	let editText = $state('');
	let savingEdit = $state(false);


	async function loadStats() {
		stats = await fetch('/api/lyrics/stats').then((r) => r.json());
	}

	async function loadItems() {
		const p = new URLSearchParams({ status: filter, limit: String(limit), offset: String(offset) });
		if (query.trim()) p.set('q', query.trim());
		const res = await fetch(`/api/lyrics/tracks?${p}`).then((r) => r.json());
		items = res.items;
		total = res.total;
	}

	function onSearch() {
		clearTimeout(searchTimer);
		searchTimer = setTimeout(() => { offset = 0; loadItems(); }, 300);
	}

	// Opening a track is a shallow history entry (rule 7), so the phone's Back closes the sheet.
	// Picking another track while one is open swaps it in place: one entry for the panel.
	async function openTrack(id) {
		if (overlayOpen('lyrics')) replaceState('', { ...page.state, overlay: 'lyrics', lyricsId: id });
		else openOverlay('lyrics', { lyricsId: id });
		openLoading = true;
		editing = false;
		try {
			open = await fetch(`/api/lyrics/track/${id}`).then((r) => r.json());
		} finally {
			openLoading = false;
		}
	}

	async function lookUp() {
		if (!open) return;
		fetching = true;
		try {
			const r = await fetch(`/api/lyrics/track/${open.id}/fetch`, { method: 'POST' });
			if (!r.ok) throw new Error((await r.json()).detail || r.status);
			const p = await r.json();
			open = { ...open, ...p };
			addToast(p.status === 'found' ? 'Lyrics found' : 'No lyrics found', p.status === 'found' ? 'success' : 'info');
			loadStats();
			loadItems();
		} catch (e) {
			addToast(`Couldn't look up the lyrics: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			fetching = false;
		}
	}

	function fmt(ms) {
		const s = Math.floor(ms / 1000);
		return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
	}

	function startEdit() {
		editText = (open?.lines || [])
			.map((l) => (l.ms >= 0 ? `[${fmt(l.ms)}.${String(Math.floor((l.ms % 1000) / 10)).padStart(2, '0')}]${l.text}` : l.text))
			.join('\n');
		editing = true;
	}

	async function saveEdit() {
		savingEdit = true;
		try {
			const r = await fetch(`/api/lyrics/track/${open.id}`, {
				method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ text: editText }),
			});
			if (!r.ok) throw new Error(r.status);
			open = { ...open, ...(await r.json()) };
			editing = false;
			addToast('Lyrics saved', 'success');
			loadStats();
			loadItems();
		} catch (e) {
			addToast(`Couldn't save the lyrics: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			savingEdit = false;
		}
	}

	async function setOnline(on) {
		await fetch('/api/tv/visualizer/config', {
			method: 'PUT', headers: { 'Content-Type': 'application/json' },
			body: JSON.stringify({ config: { lyrics_online: on }, updated_by: 'web' }),
		});
		stats = { ...stats, online: on };
	}

	function closeTrack() {
		if (overlayOpen('lyrics')) closeOverlay('lyrics');
		else { open = null; editing = false; }
	}

	// Back (or closeTrack) took the entry away: empty the panel.
	$effect(() => {
		if (!overlayOpen('lyrics') && open) { open = null; editing = false; }
	});

	// A row's lyrics state as an icon plus a word (rule 1), no pill.
	function stateOf(it) {
		if (it.status === 'found') return it.synced
			? { word: 'Timed', icon: Clock3, cls: 'text-[var(--good)]' }
			: { word: 'Plain', icon: AlignLeft, cls: 'text-[var(--ink-2)]' };
		if (it.status === 'none') return { word: 'None', icon: CircleMinus, cls: 'text-[var(--muted)]' };
		return { word: 'Not checked', icon: CircleDashed, cls: 'text-[var(--warn-ink)]' };
	}

	onMount(async () => {
		try {
			await Promise.all([loadStats(), loadItems()]);
		} catch (e) {
			console.error('Lyrics load failed', e);
		} finally {
			loading = false;
		}
	});
</script>

<svelte:window onkeydown={(e) => { if (e.key === 'Escape' && open && !editing) closeTrack(); }} />

{#snippet lyricsState(it)}
	{@const s = stateOf(it)}
	<span class="inline-flex items-center gap-1.5 text-xs font-semibold whitespace-nowrap {s.cls}">
		<s.icon class="w-3.5 h-3.5 flex-shrink-0" />{s.word}
	</span>
{/snippet}

<div class="page-w">
	<PageHeader title="Lyrics"
		subtitle={stats ? `${stats.found.toLocaleString()} of ${stats.tracks.toLocaleString()} tracks have lyrics${stats.tracks ? ` (${Math.round((stats.found / stats.tracks) * 100)}%)` : ''}, ${stats.timed.toLocaleString()} of them timed line by line for the TV.` : 'Lyrics for your library'} />

	<Section source="an" icon={Mic2} title="Finding lyrics" class="mb-4">
		<div class="flex flex-col lg:flex-row gap-4 lg:items-center justify-between">
			<div class="min-w-0">
				<p class="text-[13px] text-[var(--ink-2)] max-w-[70ch]">
					Each track is checked for lyrics in its own tags and in a .lrc file beside it, then on LRCLIB, a free
					lyrics database that mostly has them timed line by line. LRCLIB is sent the artist, title, album and
					length only. Tracks with no lyrics are tried again after 30 days.
				</p>
				{#if stats?.by_source && Object.keys(stats.by_source).length}
					<!-- Where the lyrics came from, as one plain line (no pills). -->
					<p class="text-xs text-[var(--muted)] mt-2 tabular-nums">
						Found in {Object.entries(stats.by_source).map(([src, n]) => `${SOURCES[src] || src} ${Number(n).toLocaleString()}`).join(', ')}
					</p>
				{/if}
			</div>
			<div class="flex-shrink-0">
				{#if stats}
					<Toggle checked={stats.online} label="Look up online (LRCLIB)" color={COLOR} onchange={(v) => setOnline(v)} />
				{/if}
			</div>
		</div>
		<ScheduleLink tasks={['lyrics_fetch']} anchor="library" class="mt-4" />
	</Section>

	<div class="grid grid-cols-1 xl:grid-cols-[minmax(0,1fr)_minmax(0,26rem)] gap-4 items-start">
		<Section source="an" icon={FileText} title="Tracks" aside={loading ? '' : `${total.toLocaleString()} ${total === 1 ? 'track' : 'tracks'}`}>
			<div class="flex flex-wrap items-center justify-between gap-3 mb-3">
				<!-- The counts that used to sit in a tile strip live in the chips now. -->
				<FilterPills value={filter} onchange={(v) => { filter = v; offset = 0; loadItems(); }} options={[
					{ value: 'all', label: 'All', color: COLOR, count: stats?.tracks ?? null },
					{ value: 'timed', label: 'Timed', color: COLOR, count: stats?.timed ?? null },
					{ value: 'plain', label: 'Plain', color: COLOR, count: stats?.plain ?? null },
					{ value: 'none', label: 'None found', color: COLOR, count: stats?.none ?? null },
					{ value: 'unchecked', label: 'Not checked yet', color: COLOR, count: stats?.unchecked ?? null },
				]} />
				<div class="relative w-full sm:w-64">
					<Search class="w-4 h-4 absolute left-2.5 top-1/2 -translate-y-1/2 text-[var(--muted)]" />
					<input id="lyrics-search" type="search" class="{inputClass} !w-full !pl-8" placeholder="Search title or artist"
						aria-label="Search title or artist" bind:value={query} oninput={onSearch} />
				</div>
			</div>

			{#if loading}
				<Skeleton variant="list-item" count={6} tone="high" />
			{:else if !items.length}
				<p class="py-4 text-sm text-[var(--muted)]">No tracks match.</p>
			{:else}
				<table class="w-full text-sm">
					<thead>
						<tr class="text-left text-xs text-[var(--muted)] border-b border-[var(--grid)]">
							<th class="px-2 py-2 font-medium">Title</th>
							<th class="px-2 py-2 font-medium hidden md:table-cell">Artist</th>
							<th class="px-2 py-2 font-medium">Lyrics</th>
							<th class="px-2 py-2 font-medium hidden lg:table-cell">Source</th>
						</tr>
					</thead>
					<tbody>
						{#each items as it (it.id)}
							<tr class="border-b border-[var(--grid)] last:border-0 cursor-pointer hover:bg-[var(--surface-2)] {open?.id === it.id ? 'bg-[var(--surface-2)]' : ''}"
								onclick={() => openTrack(it.id)}>
								<td class="px-2 py-2.5 max-w-[16rem]">
									<div class="text-[var(--ink)] font-medium truncate">{it.title}</div>
									<!-- Phone: the artist sits under the title (the Artist column shows from md). -->
									<div class="text-xs text-[var(--muted)] truncate md:hidden">{it.artist || '—'}</div>
								</td>
								<td class="px-2 py-2.5 text-[var(--ink-2)] truncate max-w-[12rem] hidden md:table-cell">{it.artist || '—'}</td>
								<td class="px-2 py-2.5">{@render lyricsState(it)}</td>
								<td class="px-2 py-2.5 text-xs text-[var(--muted)] hidden lg:table-cell">{SOURCES[it.source] || ''}</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
			<Pagination {total} {offset} {limit} onchange={(o, l) => { offset = o; limit = l; loadItems(); }} />
		</Section>

		<!-- The open track. From xl up a sticky column beside the list; below xl a bottom sheet that
		     only shows while a track is open, opened as a history entry so Back closes it. -->
		{#if open || openLoading}
			<button class="lyr-scrim xl:hidden" aria-label="Close lyrics" onclick={closeTrack}></button>
		{/if}
		<div class="lyr-panel {open || openLoading ? 'is-open' : ''}">
			<Section source="an" icon={Mic2} title="Lyrics">
				{#if openLoading}
					<p class="text-sm text-[var(--muted)]">Loading…</p>
				{:else if !open}
					<div class="text-sm text-[var(--muted)] flex items-center gap-2"><FileText class="w-4 h-4" /> Pick a track to see its lyrics.</div>
				{:else}
					<div class="flex items-start justify-between gap-2 mb-3">
						<div class="min-w-0">
							<div class="text-[15px] font-semibold text-[var(--ink)] truncate">{open.title}</div>
							<div class="text-xs text-[var(--ink-2)] truncate">{open.artist || ''}{open.album ? `, ${open.album}` : ''}</div>
							<div class="text-xs text-[var(--muted)] mt-1 flex items-center gap-1">
								{#if open.status === 'found'}
									{open.synced ? 'Timed' : 'Plain'}, from {SOURCES[open.source] || open.source}
								{:else if open.status === 'none'}No lyrics found{:else}Not checked yet{/if}
								{#if open.checked_at}<Clock3 class="w-3 h-3 ml-1" /> {new Date(open.checked_at + 'Z').toLocaleDateString()}{/if}
							</div>
						</div>
						<button class="w-11 h-11 -mr-2 -mt-2 grid place-items-center rounded-full hover:bg-[var(--surface-2)] text-[var(--muted)]" aria-label="Close" onclick={closeTrack}><X class="w-4 h-4" /></button>
					</div>
					<div class="flex gap-2 mb-3">
						<Button size="sm" variant="secondary" loading={fetching} onclick={lookUp}><RefreshCw class="w-3.5 h-3.5 mr-1" /> Look up again</Button>
						{#if !editing}<Button size="sm" variant="secondary" onclick={startEdit}><Pencil class="w-3.5 h-3.5 mr-1" /> Edit</Button>{/if}
					</div>
					{#if editing}
						<p class="text-xs text-[var(--muted)] mb-1">Plain lines, or LRC with [mm:ss.xx] times at the start of each line. Empty clears them.</p>
						<textarea id="lyrics-edit" aria-label="Lyrics" class="{inputClass} !h-80 font-mono text-xs" bind:value={editText}></textarea>
						<div class="flex gap-2 mt-2">
							<Button size="sm" loading={savingEdit} onclick={saveEdit}>Save</Button>
							<Button size="sm" variant="ghost" onclick={() => (editing = false)}>Cancel</Button>
						</div>
					{:else if open.lines?.length}
						<div class="lyr-lines overflow-y-auto pr-1 space-y-0.5">
							{#each open.lines as l}
								<div class="flex gap-3 text-sm leading-relaxed">
									{#if open.synced}<span class="text-xs text-[var(--muted)] w-10 flex-shrink-0 pt-0.5 tabular-nums">{fmt(l.ms)}</span>{/if}
									<span class="text-[var(--ink-2)]">{l.text || '♪'}</span>
								</div>
							{/each}
						</div>
					{:else}
						<p class="text-sm text-[var(--muted)]">No lyrics yet. Look them up, or paste them in with Edit.</p>
					{/if}
				{/if}
			</Section>
		</div>
	</div>
</div>

<style>
	.lyr-lines { max-height: 60vh; }
	/* Below xl: a bottom sheet over the page, shown only while a track is open. */
	@media (max-width: 1279px) {
		.lyr-panel { display: none; }
		.lyr-panel.is-open {
			display: block; position: fixed; left: 0; right: 0; bottom: 0; z-index: 50;
			max-height: 85vh; overflow-y: auto; padding: 0 8px 8px;
		}
		.lyr-panel.is-open :global(.zsec) { box-shadow: 0 -8px 30px rgb(0 0 0 / 0.5); }
		.lyr-lines { max-height: 55vh; }
		.lyr-scrim { position: fixed; inset: 0; z-index: 49; background: rgb(0 0 0 / 0.55); }
	}
	/* xl and up: a column beside the list that stays in view while the list scrolls. */
	@media (min-width: 1280px) {
		.lyr-panel { position: sticky; top: 8px; align-self: start; }
		.lyr-lines { max-height: calc(100vh - 260px); }
	}
</style>
