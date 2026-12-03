<script>
	import { onDestroy, untrack } from 'svelte';
	import { page } from '$app/state';
	import { setParams } from '$lib/urlstate.js';
	import { addToast } from '$lib/stores.js';
	import { downloadAndPoll } from '$lib/download.js';
	import { formatRelativeTime, parseUTC } from '$lib/utils.js';
	import { Loader2, RefreshCw, Music, Radar, Download, Shuffle } from 'lucide-svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Badge from '../../components/ui/Badge.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';

	let { trackStatus = $bindable({}) } = $props();

	// Tailored or general, from ?radar= (a view filter: it replaces the history entry).
	let mode = $derived(page.url.searchParams.get('radar') === 'general' ? 'general' : 'tailored');
	let loadedMode = null;
	let loadReq = 0;
	let tracks = $state([]);
	let loading = $state(false);
	let fetchedAt = $state(null);
	let lastRefreshed = $state(null);
	let message = $state(null);
	let runningRefresh = $state(false);
	let bulkDownloading = $state(false);

	let _destroyed = false;
	onDestroy(() => { _destroyed = true; });

	function trackKey(t) {
		return `${t.artist}::${t.track}`.toLowerCase();
	}

	let total = $derived(tracks.length);
	let inLibraryCount = $derived(tracks.filter(t => t.in_library).length);
	let missingCount = $derived(
		tracks.filter(t => !t.in_library && !trackStatus[trackKey(t)]).length
	);

	async function load() {
		const req = ++loadReq;
		loading = true;
		message = null;
		try {
			const data = await fetch(`/api/discovery/weekly-radar?mode=${mode}`).then(r => r.json());
			if (req !== loadReq) return;
			tracks = data.tracks || [];
			fetchedAt = data.fetched_at;
			lastRefreshed = data.last_refreshed;
			message = data.message || null;
		} catch (e) {
			if (req !== loadReq) return;
			addToast(`Couldn't load Weekly radar: ${e.message || 'no answer from the server'}`, 'error');
			tracks = [];
		} finally {
			if (req === loadReq) loading = false;
		}
	}

	function setMode(next) {
		if (next === mode) return;
		setParams({ radar: next === 'tailored' ? null : next }, { push: false });
	}

	// Load when the tab opens and whenever the mode in the URL changes (Back, reload, a pill).
	$effect(() => {
		const m = mode;
		untrack(() => {
			if (loadedMode === m) return;
			loadedMode = m;
			tracks = [];
			message = null;
			lastRefreshed = null;
			load();
		});
	});

	async function regenerate() {
		runningRefresh = true;
		try {
			const res = await fetch('/api/schedule/recommendation_refresh/run', { method: 'POST' });
			const data = await res.json();
			if (data.error) {
				addToast(data.error, 'error');
				runningRefresh = false;
				return;
			}
			addToast('Refreshing recommendations — check Logs for progress', 'success');
			pollUntilFresh(data.job_id);
		} catch (e) {
			addToast(`Couldn't start the refresh: ${e.message || 'no answer from the server'}`, 'error');
			runningRefresh = false;
		}
	}

	async function pollUntilFresh(jobId) {
		for (let i = 0; i < 60; i++) {
			if (_destroyed) return;
			await new Promise(r => setTimeout(r, 3000));
			if (_destroyed) return;
			try {
				const job = await fetch(`/api/jobs/${jobId}`).then(r => r.json());
				if (job.status === 'completed') {
					await load();
					runningRefresh = false;
					return;
				}
				if (job.status === 'failed') {
					addToast("Couldn't refresh Weekly radar: the job failed. Logs has the reason.", 'error');
					runningRefresh = false;
					return;
				}
			} catch {}
		}
		runningRefresh = false;
	}

	async function downloadOne(t) {
		const key = trackKey(t);
		await downloadAndPoll({
			artist: t.artist,
			track: t.track,
			source: mode === 'tailored' ? 'recommendation' : 'weekly-radar',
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
		const source = mode === 'tailored' ? 'recommendation' : 'weekly-radar';
		for (const t of missing) {
			try {
				const res = await fetch('/api/download/trigger', {
					method: 'POST',
					headers: { 'Content-Type': 'application/json' },
					body: JSON.stringify({ artist: t.artist, track: t.track, source, bulk: true }),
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

	function formatDate(iso) {
		if (!iso) return '—';
		try {
			return parseUTC(iso).toLocaleDateString(undefined, { weekday: 'short', month: 'short', day: 'numeric' });
		} catch { return iso; }
	}

</script>

{#snippet trackRow(t, i)}
	{@const status = trackStatus[trackKey(t)]}
	<div class="zrow {status === 'completed' ? 'row-done' : ''} {status === 'failed' ? 'row-fail' : ''}">
		<span class="text-[var(--muted)] tabular-nums text-xs w-6 text-right flex-shrink-0">{i + 1}</span>
		<div class="cover">
			<Music class="w-4 h-4" aria-hidden="true" />
			{#if t.cover_url}<img src={t.cover_url} alt="" loading="lazy" />{/if}
		</div>
		<div class="flex-1 min-w-0">
			<div class="rt truncate" class:dim={t.in_library}>{t.track}</div>
			<div class="rs truncate">{t.artist}{t.album ? `, ${t.album}` : ''}{t.year ? `, ${t.year}` : ''}{mode === 'tailored' && t.score != null ? `, score ${t.score.toFixed(2)}` : ''}</div>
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

<Section source="fm" icon={mode === 'tailored' ? Radar : Shuffle}
	from={mode === 'tailored' ? 'From your recommender, refreshed weekly' : 'From Spotify and Last.fm'}
	title="Weekly radar"
	aside={total > 0 ? `${missingCount.toLocaleString()} missing` : ''}>
	<div class="dhead">
		<div class="chips !mb-0" role="group" aria-label="Kind of picks">
			<button class="chip" onclick={() => setMode('tailored')} aria-pressed={mode === 'tailored'}>Tailored</button>
			<button class="chip" onclick={() => setMode('general')} aria-pressed={mode === 'general'}>General</button>
		</div>
		<p class="dline">
			{#if mode === 'tailored'}
				Taste-driven picks from your AI recommender — tracks similar to what you already love that aren't in your library yet.
				{#if lastRefreshed}Last refreshed {formatDate(lastRefreshed)} ({formatRelativeTime(lastRefreshed)}).{:else}Not refreshed yet.{/if}
			{:else}
				Broader discovery — Spotify new releases and Last.fm chart movers, filtered to tracks you don't have yet. Mixed new music, explore freely.
			{/if}
			{#if total > 0}<b>{missingCount}</b> missing{inLibraryCount > 0 ? `, ${inLibraryCount} in your library` : ''}.{/if}
		</p>
		<!-- With nothing to show, the empty state below carries the action. -->
		{#if tracks.length || loading || (message && mode === 'general')}
		<div class="dacts">
			<Button variant="default" size="sm" onclick={load} loading={loading} disabled={runningRefresh}>
				{#if !loading}<RefreshCw class="w-3.5 h-3.5" />{/if}
				Reload
			</Button>
			{#if missingCount > 0}
				<Button variant="success" size="sm" onclick={downloadAllMissing} loading={bulkDownloading}>
					<Download class="w-3.5 h-3.5" />
					Download {missingCount}
				</Button>
			{/if}
			{#if mode === 'tailored'}
				<Button variant="primary" size="sm" onclick={regenerate} loading={runningRefresh}>
					<Radar class="w-3.5 h-3.5" />
					Regenerate
				</Button>
			{/if}
		</div>
		{/if}
	</div>

	{#if loading && !tracks.length}
		<div class="space-y-1" aria-hidden="true">
			{#each Array(8) as _}
				<div class="py-2.5 flex items-center gap-3">
					<Skeleton class="h-4 w-6" />
					<Skeleton class="h-10 w-10 rounded-lg" />
					<div class="flex-1 space-y-1.5">
						<Skeleton class="h-4 w-40 max-w-full" />
						<Skeleton class="h-3 w-28" />
					</div>
					<Skeleton class="h-5 w-16 rounded-full" />
				</div>
			{/each}
		</div>
	{:else if message}
		<EmptyState compact title="No tailored picks yet" description={message}>
			{#snippet icon()}<Radar class="w-12 h-12" />{/snippet}
			{#snippet action()}
				{#if mode === 'tailored'}
					<Button variant="primary" size="sm" onclick={regenerate} loading={runningRefresh}>
						<Radar class="w-3.5 h-3.5" />
						Regenerate now
					</Button>
				{/if}
			{/snippet}
		</EmptyState>
	{:else if !tracks.length}
		<EmptyState compact title="Nothing to show" description={mode === 'tailored' ? 'No pending recommendations match.' : 'No new tracks found right now. Try again in a bit.'}>
			{#snippet icon()}<Music class="w-12 h-12" />{/snippet}
			{#snippet action()}
				{#if mode === 'tailored'}
					<Button variant="primary" size="sm" onclick={regenerate} loading={runningRefresh}><Radar class="w-3.5 h-3.5" /> Regenerate</Button>
				{:else}
					<Button variant="secondary" size="sm" onclick={load} loading={loading}><RefreshCw class="w-3.5 h-3.5" /> Reload</Button>
				{/if}
			{/snippet}
		</EmptyState>
	{:else}
		<div>
			{#each tracks as t, i}
				{@render trackRow(t, i)}
			{/each}
		</div>
	{/if}
</Section>

<style>
	/* In-library rows grey their title (DESIGN.md rule 11: never opacity). */
	.rt.dim { color: var(--ink-2); font-weight: 500; }
</style>
