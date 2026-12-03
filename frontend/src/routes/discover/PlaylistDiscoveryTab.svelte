<script>
	import { addToast } from '$lib/stores.js';
	import { api } from '$lib/api.js';
	import { onMount, onDestroy, untrack, tick } from 'svelte';
	import { page } from '$app/state';
	import { setParams, openOverlay, closeOverlay, overlayOpen } from '$lib/urlstate.js';
	import { trackKey as _trackKey, pollJob as _pollJob } from '$lib/download.js';
	import { Loader2, RefreshCw, ListMusic, ExternalLink, Download, ChevronLeft, Music, Play, Pause, Search, Shuffle, TrendingUp, Sparkles } from 'lucide-svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import Badge from '../../components/ui/Badge.svelte';

	let { getArtwork, playPreview, previewKey } = $props();

	// --- Taste-based discover ---
	let playlists = $state([]);
	let loading = $state(false);
	let queries = $state([]);

	// --- Keyword search ---
	let searchQuery = $state(page.url.searchParams.get('pq') || '');
	// The playlist search follows ?pq= (replaced, not pushed), so a reload or Back shows the same results.
	let urlQuery = $derived(page.url.searchParams.get('pq') || '');
	let searchedQuery = '';
	let searchResults = $state([]);
	let searchLoading = $state(false);

	// --- Popular ---
	let popularPlaylists = $state([]);
	let popularLoading = $state(false);

	// --- Random ---
	let randomPlaylists = $state([]);
	let randomLoading = $state(false);

	// --- Track detail view ---
	// The open playlist is a shallow history entry (openOverlay), so the phone's Back closes it.
	let selectedPlaylist = $derived(overlayOpen('playlist') ? page.state.playlist : null);
	let loadedFor = null;
	let detailHeading = $state(null);
	let playlistTracks = $state([]);
	let tracksLoading = $state(false);
	let trackStatus = $state({});

	const RANDOM_QUERIES = [
		'top hits 2025', 'chill vibes', 'workout energy', 'road trip', 'indie gems', 'jazz essentials',
		'throwback classics', 'dance party', 'lo-fi beats', 'acoustic sessions', 'summer anthems',
		'hip hop bangers', 'rock classics', 'electronic mix', 'r&b soul', 'folk acoustic',
		'punk rock', 'heavy metal', 'latin fire', 'pop hits', 'blues legends', 'reggae roots',
		'ambient chill', 'classical focus', 'k-pop', 'country roads', '90s nostalgia', 'new music friday',
	];

	function pickRandom(arr, n) {
		const shuffled = [...arr].sort(() => Math.random() - 0.5);
		return shuffled.slice(0, n);
	}

	let _destroyed = false;
	onDestroy(() => { _destroyed = true; });

	function trackKey(t) {
		return _trackKey(t, 'title');
	}

	// --- Search ---
	function searchPlaylists() {
		const q = searchQuery.trim();
		if (!q) return;
		if (q === urlQuery) runSearch(q);
		else setParams({ pq: q }, { push: false });
	}

	$effect(() => {
		const q = urlQuery;
		untrack(() => {
			if (!q || q === searchedQuery) return;
			searchQuery = q;
			runSearch(q);
		});
	});

	async function runSearch(q) {
		searchedQuery = q;
		searchLoading = true;
		searchResults = [];
		try {
			const data = await api.searchExternalPlaylists(q, null, 20);
			searchResults = data.results || [];
		} catch (e) {
			addToast(`Couldn't search playlists: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			searchLoading = false;
		}
	}


	// --- Popular ---
	async function loadPopularPlaylists() {
		popularLoading = true;
		try {
			const popularQueries = ['top 50 global', 'viral hits', 'most popular 2025'];
			const seen = new Set();
			const results = [];
			for (const q of popularQueries) {
				try {
					const data = await api.searchExternalPlaylists(q, null, 6);
					for (const pl of (data.results || [])) {
						const key = `${pl.source}:${pl.id}`;
						if (!seen.has(key)) {
							seen.add(key);
							results.push(pl);
						}
					}
				} catch {}
			}
			popularPlaylists = results.slice(0, 10);
		} catch {}
		finally { popularLoading = false; }
	}

	// --- Random ---
	async function loadRandomPlaylists() {
		randomLoading = true;
		try {
			const picks = pickRandom(RANDOM_QUERIES, 3);
			const seen = new Set();
			const results = [];
			for (const q of picks) {
				try {
					const data = await api.searchExternalPlaylists(q, null, 6);
					for (const pl of (data.results || [])) {
						const key = `${pl.source}:${pl.id}`;
						if (!seen.has(key)) {
							seen.add(key);
							pl.matched_query = q;
							results.push(pl);
						}
					}
				} catch {}
			}
			randomPlaylists = results.slice(0, 12);
		} catch {}
		finally { randomLoading = false; }
	}

	onMount(() => {
		loadPopularPlaylists();
		loadRandomPlaylists();
	});

	// --- Taste discover ---
	async function loadPlaylists() {
		loading = true;
		try {
			const data = await api.discoverPlaylists(20);
			playlists = data.playlists || [];
			queries = data.queries || [];
			if (playlists.length > 1) {
				try {
					const ranked = await api.aiRankPlaylists(playlists);
					if (ranked.playlists) playlists = ranked.playlists;
				} catch {}
			}
		} catch (e) { addToast(`Couldn't find playlists: ${e.message || 'no answer from the server'}`, 'error'); }
		finally { loading = false; }
	}

	// --- Open playlist detail ---
	function openPlaylist(pl) {
		openOverlay('playlist', { playlist: $state.snapshot(pl) });
	}

	const sourceName = (src = '') => src.replace('_', ' ').replace(/^./, (c) => c.toUpperCase());

	function plKey(pl) { return pl ? `${pl.source}:${pl.id}` : null; }

	// Fetch the tracks whenever the open playlist changes (also after Forward), and move focus to its title.
	$effect(() => {
		const pl = selectedPlaylist;
		untrack(() => {
			if (!pl) { loadedFor = null; return; }
			if (loadedFor === plKey(pl)) return;
			loadedFor = plKey(pl);
			fetchTracks(pl);
			tick().then(() => detailHeading?.focus());
		});
	});

	async function fetchTracks(pl) {
		tracksLoading = true;
		playlistTracks = [];
		try {
			const data = await api.fetchExternalPlaylist(pl.id, pl.source);
			if (loadedFor !== plKey(pl)) return;
			if (data.error) {
				addToast(`Couldn't load the playlist: ${data.error}`, 'error');
				closeOverlay('playlist');
				return;
			}
			playlistTracks = data.tracks || [];
		} catch (e) {
			addToast(`Couldn't load the playlist: ${e.message || 'no answer from the server'}`, 'error');
			closeOverlay('playlist');
		} finally {
			tracksLoading = false;
		}
	}

	function goBack() {
		closeOverlay('playlist');
	}

	// --- Downloads ---
	async function downloadTrack(t) {
		const key = trackKey(t);
		trackStatus[key] = 'downloading';
		try {
			const res = await fetch('/api/download/trigger', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ artist: t.artist, track: t.title, source: 'playlist' }),
			});
			const data = await res.json();
			if (data.error) { trackStatus[key] = 'failed'; return; }
			trackStatus[key] = 'queued';
			pollJob(data.job_id, key);
		} catch { trackStatus[key] = 'failed'; }
	}

	async function pollJob(jobId, key) {
		await _pollJob(jobId, key, (k, s) => { trackStatus[k] = s; }, () => _destroyed);
	}

	async function downloadAllMissing() {
		const missing = playlistTracks.filter(t => !t.in_library && !trackStatus[trackKey(t)]);
		if (!missing.length) return;
		for (const t of missing) trackStatus[trackKey(t)] = 'queued';
		let started = 0;
		for (const t of missing) {
			try {
				const res = await fetch('/api/download/trigger', {
					method: 'POST',
					headers: { 'Content-Type': 'application/json' },
					body: JSON.stringify({ artist: t.artist, track: t.title, source: 'playlist', bulk: true }),
				});
				const data = await res.json();
				if (data.error) { trackStatus[trackKey(t)] = 'failed'; continue; }
				trackStatus[trackKey(t)] = 'downloading';
				pollJob(data.job_id, trackKey(t));
				started++;
			} catch { trackStatus[trackKey(t)] = 'failed'; }
		}
		addToast(`Queued ${started} downloads`, 'success');
	}

	let missingCount = $derived(
		playlistTracks.filter(t => !t.in_library && !trackStatus[trackKey(t)]).length
	);
	let inLibraryCount = $derived(
		playlistTracks.filter(t => t.in_library).length
	);
</script>

{#snippet playlistCard(pl)}
	<button onclick={() => openPlaylist(pl)} class="zrow plcard">
		<span class="cover pl-cover">
			<ListMusic class="w-5 h-5" aria-hidden="true" />
			{#if pl.image_url}<img src={pl.image_url} alt="" loading="lazy" />{/if}
		</span>
		<span class="flex-1 min-w-0 text-left">
			<span class="rt truncate block">{pl.name}</span>
			<span class="rs truncate block">{pl.owner}, {pl.track_count} tracks, on <span class="capitalize">{pl.source.replace('_', ' ')}</span>{pl.matched_query ? `, for “${pl.matched_query}”` : ''}</span>
		</span>
		{#if pl.ai_score}
			<span class="flex flex-col items-end flex-shrink-0">
				<span class="text-xs font-bold tabular-nums {pl.ai_score >= 0.7 ? 'text-[var(--good)]' : pl.ai_score >= 0.4 ? 'text-[var(--warn-ink)]' : 'text-[var(--muted)]'}">{Math.round(pl.ai_score * 100)}% match</span>
				{#if pl.ai_reason}
					<span class="text-[12px] text-[var(--muted)] max-w-28 truncate" title={pl.ai_reason}>{pl.ai_reason}</span>
				{/if}
			</span>
		{:else}
			<ExternalLink class="w-4 h-4 text-[var(--muted)] flex-shrink-0" aria-hidden="true" />
		{/if}
	</button>
{/snippet}

{#snippet cardSkeleton(n)}
	<div class="space-y-1" aria-hidden="true">
		{#each Array(n) as _}
			<div class="py-2.5 flex items-center gap-3">
				<Skeleton class="h-12 w-12 rounded-lg" />
				<div class="flex-1 space-y-1.5">
					<Skeleton class="h-4 w-40 max-w-full" />
					<Skeleton class="h-3 w-28" />
				</div>
			</div>
		{/each}
	</div>
{/snippet}

{#if selectedPlaylist}
	<!-- One playlist's tracks. Back (the button or the phone gesture) returns to the lists. -->
	<Section source="fm" icon={ListMusic} from="From {sourceName(selectedPlaylist.source)}" title={selectedPlaylist.name}
		aside={!tracksLoading && playlistTracks.length ? `${missingCount} missing` : ''}>
		<div class="dhead">
			<div class="dacts">
				<Button variant="secondary" size="sm" onclick={goBack}>
					<ChevronLeft class="w-4 h-4" />
					Back to playlists
				</Button>
				{#if !tracksLoading && missingCount > 0}
					<Button variant="success" size="sm" onclick={downloadAllMissing}>
						<Download class="w-3.5 h-3.5" />
						Download {missingCount} missing
					</Button>
				{/if}
			</div>
			<p class="dline" tabindex="-1" bind:this={detailHeading}>
				By {selectedPlaylist.owner}{#if !tracksLoading && playlistTracks.length}: <b>{inLibraryCount}</b> of <b>{playlistTracks.length}</b> tracks already in your library{/if}.
			</p>
		</div>

		{#if tracksLoading}
			{@render cardSkeleton(8)}
		{:else if playlistTracks.length}
			<div class="overflow-x-auto dtable">
				<table class="w-full text-sm">
					<thead>
						<tr class="text-[var(--muted)] text-xs text-left">
							<th class="px-3 py-2 w-10 font-medium">#</th>
							<th class="px-3 py-2 font-medium">Track</th>
							<th class="px-3 py-2 font-medium hidden sm:table-cell">Artist</th>
							<th class="px-3 py-2 font-medium text-right">Status</th>
						</tr>
					</thead>
					<tbody>
						{#each playlistTracks as t, i}
							{@const tKey = trackKey(t)}
							{@const status = trackStatus[tKey]}
							{@const art = getArtwork(t.artist, t.title)}
							<tr class={status === 'completed' ? 'row-done' : status === 'failed' ? 'row-fail' : ''}>
								<td class="px-3 py-2 text-[var(--muted)] tabular-nums text-xs">{i + 1}</td>
								<td class="px-3 py-2">
									<div class="flex items-center gap-3">
										<button aria-label={previewKey === tKey ? 'Stop preview' : 'Play preview'} onclick={() => playPreview(art?.preview, tKey)}
											class="cover pvbtn" disabled={!art?.preview}>
											<Music class="w-4 h-4" aria-hidden="true" />
											{#if art?.image}<img src={art.image} alt="" />{/if}
											{#if art?.preview}
												<span class="pv {previewKey === tKey ? 'on' : ''}" aria-hidden="true">
													{#if previewKey === tKey}<Pause class="w-4 h-4" />{:else}<Play class="w-4 h-4" />{/if}
												</span>
											{/if}
										</button>
										<div class="min-w-0">
											<span class="rt truncate block">{t.title}</span>
											<span class="rs truncate block sm:hidden">{t.artist}</span>
										</div>
									</div>
								</td>
								<td class="px-3 py-2 text-[var(--ink-2)] hidden sm:table-cell">{t.artist}</td>
								<td class="px-3 py-2 text-right">
									{#if t.in_library}
										<Badge variant="success">In library</Badge>
									{:else if status === 'completed'}
										<Badge variant="success">Downloaded</Badge>
									{:else if status === 'failed'}
										<span class="inline-flex items-center gap-1">
											<Badge variant="error">Failed</Badge>
											<button onclick={() => downloadTrack(t)} class="txtbtn" aria-label="Retry download of {t.title}">Retry</button>
										</span>
									{:else if status === 'downloading' || status === 'queued'}
										<span class="busy"><Loader2 class="w-3.5 h-3.5 animate-spin" aria-hidden="true" />{status === 'queued' ? 'Queued' : 'Downloading'}</span>
									{:else}
										<button onclick={() => downloadTrack(t)} class="ibtn dl" title="Download" aria-label="Download {t.title}">
											<Download class="w-4 h-4" aria-hidden="true" />
										</button>
									{/if}
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			</div>
		{:else}
			<EmptyState compact title="No tracks found" description="This playlist appears to be empty.">
				{#snippet action()}<Button variant="secondary" size="sm" onclick={goBack}>Back to playlists</Button>{/snippet}
			</EmptyState>
		{/if}
	</Section>

{:else}
	<div class="pl-cols">
		<!-- Search -->
		<Section source="fm" icon={Search} from="From Spotify and Deezer" title="Search playlists" class="pl-wide"
			aside={searchResults.length ? `${searchResults.length} found` : ''}>
			<form class="flex gap-2" role="search" onsubmit={(e) => { e.preventDefault(); searchPlaylists(); }}>
				<div class="relative flex-1 min-w-0">
					<Search class="absolute left-3 top-1/2 -translate-y-1/2 w-4 h-4 text-[var(--muted)]" aria-hidden="true" />
					<input type="search" bind:value={searchQuery} enterkeyhint="search"
						placeholder="Search playlists on Spotify and Deezer…" aria-label="Search playlists on Spotify and Deezer"
						class="dsearch" />
				</div>
				<Button type="submit" variant="primary" loading={searchLoading} disabled={!searchQuery.trim()}>
					{#if !searchLoading}<Search class="w-4 h-4" />{/if}
					Search
				</Button>
			</form>
			{#if searchLoading}
				<div class="mt-2">{@render cardSkeleton(4)}</div>
			{:else if searchResults.length}
				<div class="pl-list mt-2">
					{#each searchResults as pl}
						{@render playlistCard(pl)}
					{/each}
				</div>
			{/if}
		</Section>

		<!-- Popular -->
		<Section source="fm" icon={TrendingUp} from="From Spotify and Deezer" title="Popular">
			{#if popularLoading && !popularPlaylists.length}
				{@render cardSkeleton(4)}
			{:else if popularPlaylists.length}
				{#each popularPlaylists as pl}
					{@render playlistCard(pl)}
				{/each}
			{:else}
				<EmptyState compact title="No popular playlists" description="Spotify and Deezer didn't answer. Check their credentials in Settings.">
					{#snippet action()}<Button variant="secondary" size="sm" onclick={loadPopularPlaylists} loading={popularLoading}>Try again</Button>{/snippet}
				</EmptyState>
			{/if}
		</Section>

		<!-- Taste-based -->
		<Section source="fm" icon={Sparkles} from="From your taste" title="For you">
			<div class="dhead">
				{#if queries.length}
					<p class="dline">Based on: {queries.join(', ')}.</p>
				{:else}
					<p class="dline">Playlists that match what you play, ranked by AI when it is set up.</p>
				{/if}
				<div class="dacts">
					<Button variant="default" size="sm" onclick={loadPlaylists} loading={loading}>
						{#if !loading}<RefreshCw class="w-3.5 h-3.5" />{/if}
						{playlists.length ? 'Find again' : 'Find playlists for you'}
					</Button>
				</div>
			</div>
			{#if loading}
				{@render cardSkeleton(4)}
			{:else if playlists.length}
				{#each playlists as pl}
					{@render playlistCard(pl)}
				{/each}
			{/if}
		</Section>

		<!-- Random -->
		<Section source="fm" icon={Shuffle} from="From Spotify and Deezer" title="Explore">
			<div class="dacts mb-2">
				<Button variant="default" size="sm" onclick={loadRandomPlaylists} loading={randomLoading}>
					{#if !randomLoading}<Shuffle class="w-3.5 h-3.5" />{/if}
					Shuffle
				</Button>
			</div>
			{#if randomLoading && !randomPlaylists.length}
				{@render cardSkeleton(6)}
			{:else if randomPlaylists.length}
				{#each randomPlaylists as pl}
					{@render playlistCard(pl)}
				{/each}
			{:else}
				<EmptyState compact title="No playlists" description="Couldn't load playlists. Check your Spotify and Deezer credentials in Settings.">
					{#snippet icon()}<ListMusic class="w-12 h-12" />{/snippet}
					{#snippet action()}
						<Button variant="secondary" size="sm" onclick={loadRandomPlaylists} loading={randomLoading}>Try again</Button>
					{/snippet}
				</EmptyState>
			{/if}
		</Section>
	</div>
{/if}

<style>
	.pl-cols { display: grid; gap: 14px; }
	@media (min-width: 1024px) {
		.pl-cols { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); align-items: start; }
		.pl-cols :global(.pl-wide) { grid-column: 1 / -1; }
		.pl-list { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); column-gap: 24px; }
	}
	.plcard { width: 100%; min-height: 64px; color: inherit; border-radius: 0; }
	.plcard:hover :global(.rt) { text-decoration: underline; text-underline-offset: 3px; }
	:global(.disc) .plcard :global(.pl-cover) { width: 48px; height: 48px; }
</style>
