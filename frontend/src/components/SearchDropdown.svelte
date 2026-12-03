<script>
	import { goto } from '$app/navigation';
	import { Search, Play, Download, Check, Loader2 } from 'lucide-svelte';
	import { api } from '$lib/api.js';
	import { playTrack, addToast } from '$lib/stores.js';
	import { formatSize } from '$lib/utils.js';
	import FormatBadge from './ui/FormatBadge.svelte';
	import Skeleton from './ui/Skeleton.svelte';

	let { query = '', onclose = () => {}, onnavigate = () => {} } = $props();

	let libraryResults = $state([]);
	let catalogResults = $state([]);
	let p2pResults = $state([]);
	let libraryLoading = $state(false);
	let catalogLoading = $state(false);
	let p2pLoading = $state(false);
	let downloadingKeys = $state(new Set());
	let selectedIndex = $state(-1);
	let abortController = $state(null);

	// Simple NL detection (mirrors TopBar)
	function looksLikeNL(q) {
		if (q.length < 8) return false;
		const nlWords = /\b(find|show|get|give|play)\b.*\b(me|some|all)\b/i;
		const moodWords = /\b(chill|upbeat|energetic|mellow|dark|happy|sad|relaxing|ambient)\b.*\b(track|song|music)\b/i;
		const timeWords = /\bfrom\s+(last|this)\s+(week|month|year)\b/i;
		const topWords = /\b(top|best|most)\s+(played|rated|popular)\b/i;
		return nlWords.test(q) || moodWords.test(q) || timeWords.test(q) || topWords.test(q) || (q.split(' ').length > 4 && !q.includes(' - '));
	}

	// Flat list of all results for keyboard nav
	let allResults = $derived([
		...libraryResults.map(t => ({ type: 'library', data: t })),
		...catalogResults.map(t => ({ type: 'catalog', data: t })),
		...p2pResults.map(t => ({ type: 'p2p', data: t })),
	]);

	// Deduplicate: hide Deezer results that are already in library results
	let filteredCatalog = $derived(() => {
		const libraryKeys = new Set(libraryResults.map(t =>
			`${(t.artist || '').toLowerCase()}|${(t.title || '').toLowerCase()}`
		));
		return catalogResults.filter(t => {
			const key = `${(t.artist || '').toLowerCase()}|${(t.name || '').toLowerCase()}`;
			return !libraryKeys.has(key);
		});
	});

	let anyLoading = $derived(libraryLoading || catalogLoading || p2pLoading);
	let hasResults = $derived(libraryResults.length > 0 || filteredCatalog().length > 0 || p2pResults.length > 0);

	// Re-derive flat results with deduped catalog
	let flatResults = $derived([
		...libraryResults.map(t => ({ type: 'library', data: t })),
		...filteredCatalog().map(t => ({ type: 'catalog', data: t })),
		...p2pResults.map(t => ({ type: 'p2p', data: t })),
	]);

	$effect(() => {
		const q = query.trim();
		if (!q) {
			libraryResults = [];
			catalogResults = [];
			p2pResults = [];
			selectedIndex = -1;
			return;
		}

		// Debounce
		const timer = setTimeout(() => doSearch(q), 300);
		return () => clearTimeout(timer);
	});

	async function doSearch(q) {
		// Cancel previous
		if (abortController) abortController.abort();
		const ac = new AbortController();
		abortController = ac;
		selectedIndex = -1;

		const isNL = looksLikeNL(q);

		// Lane 1: Library (instant)
		libraryLoading = true;
		(async () => {
			try {
				if (isNL) {
					const data = await api.aiSearch(q, 5, ac.signal);
					if (!ac.signal.aborted) libraryResults = data.tracks || [];
				} else {
					const data = await api.getTracks({ search: q, limit: 5 }, ac.signal);
					if (!ac.signal.aborted) libraryResults = (data.tracks || data || []).slice(0, 5);
				}
			} catch (e) {
				if (e.name !== 'AbortError' && !ac.signal.aborted) libraryResults = [];
			} finally {
				if (!ac.signal.aborted) libraryLoading = false;
			}
		})();

		// Lane 2: catalog search on Deezer (1-3s)
		if (q.length >= 3) {
			catalogLoading = true;
			(async () => {
				try {
					const data = await api.discoverySearch(q, 5, ac.signal);
					if (!ac.signal.aborted) catalogResults = (data.tracks || []).slice(0, 5);
				} catch (e) {
					if (e.name !== 'AbortError' && !ac.signal.aborted) catalogResults = [];
				} finally {
					if (!ac.signal.aborted) catalogLoading = false;
				}
			})();
		} else {
			catalogResults = [];
			catalogLoading = false;
		}

		// Lane 3: P2P (10-25s) — only if query looks like "Artist - Track"
		if (q.length >= 5 && q.includes(' - ')) {
			p2pLoading = true;
			(async () => {
				try {
					const data = await api.p2pSearch({ query: q, timeout: 10 }, ac.signal);
					if (!ac.signal.aborted) p2pResults = (data.results || []).slice(0, 3);
				} catch (e) {
					if (e.name !== 'AbortError' && !ac.signal.aborted) p2pResults = [];
				} finally {
					if (!ac.signal.aborted) p2pLoading = false;
				}
			})();
		} else {
			p2pResults = [];
			p2pLoading = false;
		}
	}

	function formatListeners(count) {
		if (!count) return '';
		if (count >= 1_000_000) return `${(count / 1_000_000).toFixed(1)}M`;
		if (count >= 1_000) return `${(count / 1_000).toFixed(0)}K`;
		return String(count);
	}

	function shortFilename(path) {
		if (!path) return '';
		const name = path.split(/[/\\]/).pop() || path;
		return name.length > 40 ? name.slice(0, 37) + '...' : name;
	}

	async function downloadCatalog(track) {
		const key = `catalog:${track.artist}:${track.name}`;
		if (downloadingKeys.has(key)) return;
		downloadingKeys = new Set([...downloadingKeys, key]);
		try {
			const res = await fetch('/api/download/trigger', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ artist: track.artist, track: track.name, source: 'search' }),
			});
			if (!res.ok) throw new Error(`the server answered ${res.status}`);
			addToast(`Downloading ${track.artist} — ${track.name}`, 'success');
		} catch (e) {
			addToast(`Couldn't start the download: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}

	async function downloadP2P(result) {
		const key = `p2p:${result.username}:${result.filename}`;
		if (downloadingKeys.has(key)) return;
		downloadingKeys = new Set([...downloadingKeys, key]);
		// Parse artist/track from query
		const parts = query.trim().split(/\s*[-–—]\s*/);
		const artist = parts[0] || '';
		const track = parts.slice(1).join(' ') || '';
		try {
			const res = await fetch('/api/download/trigger', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({
					artist, track,
					username: result.username,
					filename: result.filename,
					source: 'search',
				}),
			});
			if (!res.ok) throw new Error(`the server answered ${res.status}`);
			addToast(`Downloading from ${result.username}`, 'success');
		} catch (e) {
			addToast(`Couldn't start the download: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}

	function handlePlay(track) {
		playTrack(track);
		onclose();
	}

	function goToDownloads() {
		const q = query.trim();
		if (q) {
			const parts = q.split(/\s*[-–—]\s*/);
			if (parts.length >= 2) {
				onnavigate(`/downloads?artist=${encodeURIComponent(parts[0])}&track=${encodeURIComponent(parts.slice(1).join(' '))}`);
			} else {
				onnavigate(`/downloads?search=${encodeURIComponent(q)}`);
			}
		} else {
			onnavigate('/downloads');
		}
	}

	export function handleKeydown(e) {
		const total = flatResults.length;
		if (e.key === 'ArrowDown') {
			e.preventDefault();
			selectedIndex = selectedIndex < total - 1 ? selectedIndex + 1 : 0;
		} else if (e.key === 'ArrowUp') {
			e.preventDefault();
			selectedIndex = selectedIndex > 0 ? selectedIndex - 1 : total - 1;
		} else if (e.key === 'Enter') {
			e.preventDefault();
			if (selectedIndex >= 0 && selectedIndex < total) {
				const item = flatResults[selectedIndex];
				if (item.type === 'library') handlePlay(item.data);
				else if (item.type === 'catalog') downloadCatalog(item.data);
				else if (item.type === 'p2p') downloadP2P(item.data);
			} else {
				goToDownloads();
			}
		}
	}
</script>

<!-- svelte-ignore a11y_click_events_have_key_events -->
<!-- svelte-ignore a11y_no_static_element_interactions -->
<div class="absolute top-full left-0 right-0 mt-1 w-full max-w-80 sm:max-w-none glass rounded-lg shadow-float z-50 overflow-hidden animate-fade-slide-in max-h-[70vh] overflow-y-auto">
	<!-- Library Section -->
	{#if libraryLoading && !libraryResults.length}
		<div class="px-3 py-1.5 text-xs text-[var(--text-disabled)] ">In your library</div>
		<div class="px-3 py-2 space-y-2">
			<Skeleton class="h-4 w-3/4" />
			<Skeleton class="h-4 w-1/2" />
		</div>
	{:else if libraryResults.length}
		<div class="px-3 py-1.5 text-xs text-[var(--text-disabled)]  flex items-center justify-between">
			<span>In your library</span>
			<span class="text-[var(--text-disabled)]">{libraryResults.length}</span>
		</div>
		{#each libraryResults as track, i}
			{@const flatIdx = i}
			<button onclick={() => handlePlay(track)}
				class="w-full flex items-center gap-3 px-3 py-2 text-left hover:bg-[var(--surface-container-high)] transition-colors group {selectedIndex === flatIdx ? 'bg-[var(--surface-container-high)]' : ''}">
				<div class="flex-1 min-w-0">
					<p class="text-sm text-[var(--text-primary)] truncate">{track.title}</p>
					<p class="text-xs text-[var(--text-muted)] truncate">{track.artist || ''}</p>
				</div>
				{#if track.extension || track.format}
					<FormatBadge format={track.extension || track.format || ''} />
				{/if}
				<Play class="w-3.5 h-3.5 text-[var(--text-disabled)] group-hover:text-[var(--s1)] flex-shrink-0" />
			</button>
		{/each}
	{/if}

	<!-- Catalog (Deezer) section -->
	{#if catalogLoading && !filteredCatalog().length}
		<div class="px-3 py-1.5 text-xs text-[var(--color-discovery)] ">Deezer</div>
		<div class="px-3 py-2 space-y-2">
			<Skeleton class="h-4 w-3/4" />
			<Skeleton class="h-4 w-1/2" />
		</div>
	{:else if filteredCatalog().length}
		<div class="px-3 py-1.5 text-xs text-[var(--color-discovery)]  flex items-center justify-between">
			<span>Deezer</span>
			<span class="text-[var(--text-disabled)]">{filteredCatalog().length}</span>
		</div>
		{#each filteredCatalog() as track, i}
			{@const flatIdx = libraryResults.length + i}
			{@const key = `catalog:${track.artist}:${track.name}`}
			<div class="w-full flex items-center gap-3 px-3 py-2 hover:bg-[var(--surface-container-high)] transition-colors {selectedIndex === flatIdx ? 'bg-[var(--surface-container-high)]' : ''}">
				<div class="flex-1 min-w-0">
					<p class="text-sm text-[var(--text-primary)] truncate">{track.name}</p>
					<p class="text-xs text-[var(--text-muted)] truncate">{track.artist || ''}</p>
				</div>
				{#if track.listeners}
					<span class="text-xs text-[var(--text-disabled)] font-mono flex-shrink-0">{formatListeners(track.listeners)}</span>
				{/if}
				{#if track.in_library}
					<Check class="w-3.5 h-3.5 text-emerald-400 flex-shrink-0" />
				{:else if downloadingKeys.has(key)}
					<Loader2 class="w-3.5 h-3.5 text-[var(--color-downloads)] animate-spin flex-shrink-0" />
				{:else}
					<button onclick={() => downloadCatalog(track)}
						class="p-1 rounded hover:bg-[var(--surface-container)] text-[var(--text-disabled)] hover:text-[var(--color-downloads)] transition-colors flex-shrink-0"
						title="Download" aria-label="Download">
						<Download class="w-3.5 h-3.5" />
					</button>
				{/if}
			</div>
		{/each}
	{/if}

	<!-- P2P Section -->
	{#if p2pLoading && !p2pResults.length}
		<div class="px-3 py-1.5 text-xs text-[var(--color-downloads)] ">Soulseek</div>
		<div class="px-3 py-2 space-y-2">
			<Skeleton class="h-4 w-full" />
			<Skeleton class="h-4 w-2/3" />
		</div>
	{:else if p2pResults.length}
		<div class="px-3 py-1.5 text-xs text-[var(--color-downloads)]  flex items-center justify-between">
			<span>Soulseek</span>
			<span class="text-[var(--text-disabled)]">{p2pResults.length}</span>
		</div>
		{#each p2pResults as result, i}
			{@const flatIdx = libraryResults.length + filteredCatalog().length + i}
			{@const key = `p2p:${result.username}:${result.filename}`}
			<div class="w-full flex items-center gap-2 px-3 py-2 hover:bg-[var(--surface-container-high)] transition-colors {selectedIndex === flatIdx ? 'bg-[var(--surface-container-high)]' : ''}">
				<div class="flex-1 min-w-0">
					<p class="text-sm text-[var(--text-primary)] truncate font-mono text-xs">{shortFilename(result.filename)}</p>
					<p class="text-xs text-[var(--text-muted)] truncate">{result.username}</p>
				</div>
				{#if result.extension}
					<FormatBadge format={result.extension} />
				{/if}
				<span class="text-xs text-[var(--text-disabled)] font-mono flex-shrink-0">{formatSize(result.size)}</span>
				{#if downloadingKeys.has(key)}
					<Loader2 class="w-3.5 h-3.5 text-[var(--color-downloads)] animate-spin flex-shrink-0" />
				{:else}
					<button onclick={() => downloadP2P(result)}
						class="p-1 rounded hover:bg-[var(--surface-container)] text-[var(--text-disabled)] hover:text-[var(--color-downloads)] transition-colors flex-shrink-0"
						title="Download" aria-label="Download">
						<Download class="w-3.5 h-3.5" />
					</button>
				{/if}
			</div>
		{/each}
	{/if}

	<!-- Footer: always visible when there's a query -->
	{#if query.trim()}
		<button onclick={goToDownloads}
			class="w-full flex items-center gap-2 px-3 py-2.5 text-left  hover:bg-[var(--surface-container-high)] transition-colors text-[var(--color-downloads)]">
			<Search class="w-3.5 h-3.5" />
			<span class="text-sm">Search all sources for "{query.trim()}"</span>
		</button>
	{/if}
</div>
