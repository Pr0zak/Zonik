<script>
	import { onMount, onDestroy } from 'svelte';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import { setParams } from '$lib/urlstate.js';
	import { addToast } from '$lib/stores.js';
	import { downloadAndPoll } from '$lib/download.js';
	import { Loader2, RefreshCw, Download, Music, Disc3, ExternalLink, Rocket } from 'lucide-svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Badge from '../../components/ui/Badge.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';

	let { trackStatus = $bindable({}) } = $props();

	let tracks = $state([]);
	let loading = $state(false);
	let fetchedAt = $state(null);
	let cached = $state(false);
	let errorMessage = $state(null);
	// Services that gave results, and why ListenBrainz gave none (state: ok / no_listens / no_match / unavailable).
	let sources = $state([]);
	let lbStatus = $state({});
	let bulkDownloading = $state(false);
	// Grouped by album unless ?flat=1 (a view filter, so it replaces the history entry).
	let groupByAlbum = $derived(page.url.searchParams.get('flat') !== '1');

	let _destroyed = false;
	onDestroy(() => { _destroyed = true; });

	function trackKey(t) {
		return `${t.artist}::${t.track}`.toLowerCase();
	}

	let inLibraryCount = $derived(tracks.filter(t => t.in_library).length);
	let missingCount = $derived(
		tracks.filter(t => !t.in_library && !trackStatus[trackKey(t)]).length
	);
	let total = $derived(tracks.length);

	const SOURCE_NAMES = { listenbrainz: 'ListenBrainz', deezer: 'Deezer', spotify: 'Spotify' };
	function joinNames(list) {
		if (list.length <= 1) return list[0] || '';
		return `${list.slice(0, -1).join(', ')} and ${list[list.length - 1]}`;
	}
	let sourceNames = $derived(joinNames((sources.length ? sources : ['listenbrainz']).map(s => SOURCE_NAMES[s] || s)));
	let lbEmpty = $derived(!sources.includes('listenbrainz'));

	function formatDate(d) {
		if (!d || d.length < 10) return d || '';
		const dt = new Date(`${d.slice(0, 10)}T00:00:00Z`);
		if (isNaN(dt)) return d;
		const sameYear = dt.getUTCFullYear() === new Date().getUTCFullYear();
		return dt.toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: sameYear ? undefined : 'numeric', timeZone: 'UTC' });
	}

	function typeLabel(t) {
		const v = (t || '').toLowerCase();
		return v === 'ep' ? 'EP' : v ? v[0].toUpperCase() + v.slice(1) : '';
	}

	function reasonLabel(g) {
		if (g.reason === 'library_artist') return 'Artist in your library';
		if (g.reason === 'listened') return 'Artist you listen to';
		if (g.reason === 'genre') return g.reason_detail ? `Your genre: ${g.reason_detail.toLowerCase()}` : 'One of your genres';
		return '';
	}

	let groupedByAlbum = $derived.by(() => {
		const groups = new Map();
		for (const t of tracks) {
			const key = t.album_id || `${t.album}::${t.artist}`;
			if (!groups.has(key)) {
				groups.set(key, {
					album: t.album,
					artist: t.artist,
					year: t.year,
					cover_url: t.cover_url,
					spotify_url: t.spotify_url,
					musicbrainz_url: t.musicbrainz_url,
					release_date: t.release_date,
					release_type: t.release_type,
					reason: t.reason,
					reason_detail: t.reason_detail,
					source: t.source,
					tracks: [],
				});
			}
			groups.get(key).tracks.push(t);
		}
		return [...groups.values()];
	});

	async function load() {
		loading = true;
		errorMessage = null;
		try {
			const data = await fetch('/api/discovery/new-releases').then(r => r.json());
			sources = data.sources || [];
			lbStatus = data.listenbrainz || {};
			if (data.error) {
				errorMessage = data.error;
				tracks = [];
			} else {
				tracks = data.tracks || [];
				fetchedAt = data.fetched_at;
				cached = !!data.cached;
			}
		} catch (e) {
			errorMessage = `Couldn't load new releases: ${e.message || 'no answer from the server'}`;
			addToast(`Couldn't load new releases: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			loading = false;
		}
	}

	async function downloadOne(t) {
		const key = trackKey(t);
		await downloadAndPoll({
			artist: t.artist,
			track: t.track,
			source: 'new-releases',
			key,
			onStatus: (k, s) => { trackStatus[k] = s; },
			isDestroyed: () => _destroyed,
		});
	}

	async function downloadAllMissing() {
		const missing = tracks.filter(t => !t.in_library && !trackStatus[trackKey(t)]);
		if (!missing.length) return;
		bulkDownloading = true;
		for (const t of missing) trackStatus[trackKey(t)] = 'queued';
		let started = 0;
		for (const t of missing) {
			try {
				const res = await fetch('/api/download/trigger', {
					method: 'POST',
					headers: { 'Content-Type': 'application/json' },
					body: JSON.stringify({ artist: t.artist, track: t.track, source: 'new-releases', bulk: true }),
				});
				const data = await res.json();
				if (data.error) { trackStatus[trackKey(t)] = 'failed'; continue; }
				if (data.status === 'in_library') { delete trackStatus[trackKey(t)]; t.in_library = true; continue; }
				trackStatus[trackKey(t)] = 'downloading';
				started++;
			} catch {
				trackStatus[trackKey(t)] = 'failed';
			}
		}
		addToast(`Queued ${started} downloads`, 'success');
		bulkDownloading = false;
	}

	function formatAge(iso) {
		if (!iso) return '';
		const ms = Date.now() - new Date(iso).getTime();
		const h = Math.floor(ms / 3600000);
		if (h < 1) return 'just now';
		if (h < 24) return `${h}h ago`;
		const d = Math.floor(h / 24);
		return `${d}d ago`;
	}

	// Load once when the tab opens (the old $effect re-ran itself whenever a load came back empty).
	onMount(load);
</script>

{#snippet trackRow(t)}
	{@const status = trackStatus[trackKey(t)]}
	<div class="zrow {status === 'completed' ? 'row-done' : ''} {status === 'failed' ? 'row-fail' : ''}">
		<div class="cover">
			<Music class="w-4 h-4" aria-hidden="true" />
			{#if t.cover_url}<img src={t.cover_url} alt="" loading="lazy" />{/if}
		</div>
		<div class="flex-1 min-w-0">
			<div class="rt truncate">{t.track}</div>
			<div class="rs truncate">{t.artist}{t.album ? `, ${t.album}` : ''}{!groupByAlbum && t.release_type ? `, ${typeLabel(t.release_type).toLowerCase()}` : ''}{t.release_date ? `, ${formatDate(t.release_date)}` : (t.year ? `, ${t.year}` : '')}</div>
		</div>
		<div class="flex items-center gap-1 flex-shrink-0">
			{#if t.in_library}
				<Badge variant="success">In library</Badge>
			{:else if status === 'completed'}
				<Badge variant="success">Downloaded</Badge>
			{:else if status === 'failed'}
				<Badge variant="error">Failed</Badge>
				<button onclick={() => downloadOne(t)} class="txtbtn" aria-label="Retry download of {t.track}">Retry</button>
			{:else if status === 'downloading' || status === 'queued'}
				<span class="busy"><Loader2 class="w-3.5 h-3.5 animate-spin" aria-hidden="true" />{status === 'queued' ? 'Queued' : 'Downloading'}</span>
			{:else}
				<button onclick={() => downloadOne(t)} class="ibtn dl wide" title="Download" aria-label="Download {t.track}">
					<Download class="w-4 h-4" aria-hidden="true" />
					<span class="hidden md:inline">Download</span>
				</button>
			{/if}
		</div>
	</div>
{/snippet}

<Section source="fm" icon={Rocket} from="From {sourceNames}" title="New releases"
	aside={tracks.length ? `${missingCount.toLocaleString()} missing` : ''}>
	<div class="dhead">
		<p class="dline">
			{#if tracks.length}
				<b>{total.toLocaleString()}</b> tracks on {groupedByAlbum.length} {groupedByAlbum.length === 1 ? "release" : "releases"}, <b>{inLibraryCount.toLocaleString()}</b> already in your library{fetchedAt ? `. Fetched ${formatAge(fetchedAt)}${cached ? ' (cached)' : ''}` : ''}.
			{:else}
				Recent releases by artists in your library and artists you listen to, from ListenBrainz.
			{/if}
		</p>
		{#if tracks.length && lbEmpty && lbStatus.state}
			<p class="dline lbnote">
				{#if lbStatus.username === false}Add your ListenBrainz user name in Settings for releases by artists you listen to.
				{:else if lbStatus.state === 'no_listens'}ListenBrainz needs some of your listens first, so these come from {sourceNames} charts.
				{:else if lbStatus.state === 'no_match'}Nothing new on ListenBrainz from your artists or genres yet.
				{:else}ListenBrainz didn't answer, so these come from {sourceNames}.{/if}
			</p>
		{/if}
		<!-- With nothing to show, the empty state below carries the action. -->
		{#if tracks.length || loading}
		<div class="dacts">
			<Button variant="default" size="sm" onclick={load} loading={loading}>
				{#if !loading}<RefreshCw class="w-3.5 h-3.5" />{/if}
				Refresh
			</Button>
			{#if missingCount > 0}
				<Button variant="success" size="sm" onclick={downloadAllMissing} loading={bulkDownloading}>
					<Download class="w-3.5 h-3.5" />
					Download {missingCount}
				</Button>
			{/if}
			{#if tracks.length}
				<label class="chk">
					<input type="checkbox" checked={groupByAlbum} onchange={(e) => setParams({ flat: e.currentTarget.checked ? null : '1' }, { push: false })} />
					Group by album
				</label>
			{/if}
		</div>
		{/if}
	</div>

	{#if loading && !tracks.length}
		<div class="space-y-1" aria-hidden="true">
			{#each Array(8) as _}
				<div class="py-2.5 flex items-center gap-3">
					<Skeleton class="h-10 w-10 rounded-lg" />
					<div class="flex-1 space-y-1.5">
						<Skeleton class="h-4 w-40 max-w-full" />
						<Skeleton class="h-3 w-28" />
					</div>
					<Skeleton class="h-5 w-16 rounded-full" />
				</div>
			{/each}
		</div>
	{:else if !tracks.length && lbStatus.state === 'no_listens'}
		<EmptyState compact title="ListenBrainz needs some of your listens first" description="New releases here come from the artists you play. Once ListenBrainz has some of your listens, releases by those artists show up here. Charts from Deezer and Spotify had nothing either.">
			{#snippet icon()}<Disc3 class="w-12 h-12" />{/snippet}
			{#snippet action()}
				<Button variant="secondary" size="sm" onclick={load} loading={loading}><RefreshCw class="w-3.5 h-3.5" /> Refresh</Button>
			{/snippet}
		</EmptyState>
	{:else if !tracks.length && lbStatus.username === false}
		<EmptyState compact title="No new releases yet" description="Add your ListenBrainz user name and token in Settings to see new releases by artists you listen to.">
			{#snippet icon()}<Disc3 class="w-12 h-12" />{/snippet}
			{#snippet action()}
				<Button variant="secondary" size="sm" onclick={() => goto('/settings')}>Open Settings</Button>
			{/snippet}
		</EmptyState>
	{:else if errorMessage}
		<EmptyState compact title="Couldn't load new releases" description={errorMessage}>
			{#snippet icon()}<Disc3 class="w-12 h-12" />{/snippet}
			{#snippet action()}
				<Button variant="secondary" size="sm" onclick={load} loading={loading}>Try again</Button>
			{/snippet}
		</EmptyState>
	{:else if !tracks.length}
		<EmptyState compact title="No new releases" description="ListenBrainz had nothing new from your artists or genres. Try again in a few hours.">
			{#snippet icon()}<Disc3 class="w-12 h-12" />{/snippet}
			{#snippet action()}
				<Button variant="secondary" size="sm" onclick={load} loading={loading}><RefreshCw class="w-3.5 h-3.5" /> Refresh</Button>
			{/snippet}
		</EmptyState>
	{:else if groupByAlbum}
		<div class="nr-albums">
			{#each groupedByAlbum as g}
				<div class="nr-album">
					<div class="nr-ahead">
						<div class="cover nr-cover">
							<Disc3 class="w-5 h-5" aria-hidden="true" />
							{#if g.cover_url}<img src={g.cover_url} alt="" loading="lazy" />{/if}
						</div>
						<div class="flex-1 min-w-0">
							<h3 class="rt truncate m-0">{g.album}</h3>
							<div class="rs truncate">{g.artist}</div>
							<div class="rs nr-meta">
								{#if g.release_type}<span class="nr-type">{typeLabel(g.release_type)}</span>{/if}
								<span>{g.release_date ? formatDate(g.release_date) : (g.year || '')}</span>
								{#if reasonLabel(g)}<span class="nr-why">{reasonLabel(g)}</span>{/if}
							</div>
						</div>
						{#if g.musicbrainz_url}
							<a href={g.musicbrainz_url} target="_blank" rel="noopener noreferrer" class="ibtn"
								title="Open on MusicBrainz" aria-label="Open {g.album} on MusicBrainz">
								<ExternalLink class="w-4 h-4" aria-hidden="true" />
							</a>
						{:else if g.spotify_url}
							<a href={g.spotify_url} target="_blank" rel="noopener noreferrer" class="ibtn"
								title="Open on Spotify" aria-label="Open {g.album} on Spotify">
								<ExternalLink class="w-4 h-4" aria-hidden="true" />
							</a>
						{/if}
					</div>
					{#each g.tracks as t}
						{@render trackRow(t)}
					{/each}
				</div>
			{/each}
		</div>
	{:else}
		<div>
			{#each tracks as t}
				{@render trackRow(t)}
			{/each}
		</div>
	{/if}
</Section>

<style>
	.nr-albums { display: flex; flex-direction: column; gap: 10px; }
	.nr-album { border-radius: 12px; padding: 4px 10px; background: color-mix(in srgb, var(--surface) 55%, transparent); }
	.nr-ahead { display: flex; align-items: center; gap: 12px; padding: 8px 0 6px; }
	:global(.disc) .nr-ahead :global(.nr-cover) { width: 48px; height: 48px; }
	.nr-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 2px 8px; margin-top: 2px; }
	.nr-type {
		font-size: 11px; font-weight: 600; line-height: 1; padding: 3px 6px; border-radius: 6px;
		background: color-mix(in srgb, var(--src-fm) 18%, transparent); color: var(--ink);
	}
	.nr-why { opacity: 0.8; }
	.lbnote { margin-top: 4px; opacity: 0.85; }
</style>
