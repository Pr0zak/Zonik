<script>
	import { onMount, onDestroy } from 'svelte';
	import { Radio, Heart, Music, Globe, Plug, Disc3, History, SkipForward, RotateCcw } from 'lucide-svelte';
	import { addToast, playTrack as storePlayTrack } from '$lib/stores.js';
	import { formatDuration, formatRelativeTime, coverUrl } from '$lib/utils.js';
	import { currentUser, isAdmin } from '$lib/auth.js';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Segmented from '../../components/ui/Segmented.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';

	// Recently played and Skipped load 50 rows each; show them 15 at a time (client-side).
	const PAGE = 15;
	let historyShown = $state(PAGE);
	let skipsShown = $state(PAGE);

	let nowPlaying = $state([]);
	let history = $state([]);
	let clients = $state({ ws_clients: [], api_clients: [] });
	let skips = $state([]);
	let skipSort = $state('recent');
	let loadingSkips = $state(true);

	let loadingNow = $state(true);
	let loadingHistory = $state(true);
	let loadingClients = $state(true);

	let showUser = $derived(
		isAdmin($currentUser) ||
		new Set([...nowPlaying, ...history].map(x => x.username).filter(Boolean)).size > 1
	);

	let timer = null;
	let tick = 0;

	async function fetchJSON(path) {
		const res = await fetch(path);
		if (!res.ok) throw new Error(`${res.status}`);
		return res.json();
	}

	async function loadNowPlaying() {
		try {
			nowPlaying = await fetchJSON('/api/live/now-playing');
		} catch (e) {
			console.error('Live now-playing:', e);
		} finally {
			loadingNow = false;
		}
	}

	async function loadHistory() {
		try {
			history = await fetchJSON('/api/live/history?limit=50');
		} catch (e) {
			console.error('Live history:', e);
		} finally {
			loadingHistory = false;
		}
	}

	async function loadSkips() {
		try {
			skips = await fetchJSON(`/api/live/skips?sort=${skipSort}&limit=50`);
		} catch (e) {
			console.error('Live skips:', e);
		} finally {
			loadingSkips = false;
		}
	}

	function setSkipSort(sort) {
		if (skipSort === sort) return;
		skipSort = sort;
		skipsShown = PAGE;
		loadingSkips = true;
		loadSkips();
	}

	async function resetSkips(item) {
		try {
			const res = await fetch(`/api/live/skips/${encodeURIComponent(item.track_id)}/reset`, { method: 'POST' });
			if (!res.ok) throw new Error(`${res.status}`);
			skips = skips.filter((s) => s.track_id !== item.track_id);
			addToast('Skips cleared', 'success');
		} catch (e) {
			addToast(`Couldn't clear skips: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	async function loadClients() {
		try {
			clients = await fetchJSON('/api/live/clients');
		} catch (e) {
			console.error('Live clients:', e);
		} finally {
			loadingClients = false;
		}
	}

	onMount(() => {
		loadNowPlaying();
		loadClients();
		loadHistory();
		loadSkips();

		// Single shared timer (per dev_gotchas) — different cadences via tick counter.
		// 3s for now-playing, 9s for clients (every 3rd tick), 30s for history + skips (every 10th tick).
		timer = setInterval(() => {
			tick++;
			loadNowPlaying();
			if (tick % 3 === 0) loadClients();
			if (tick % 10 === 0) {
				loadHistory();
				loadSkips();
			}
		}, 3000);
	});

	onDestroy(() => {
		if (timer) clearInterval(timer);
	});

	async function toggleStar(item, list) {
		try {
			if (item.starred) {
				await fetch('/api/favorites/unstar', {
					method: 'POST',
					headers: { 'Content-Type': 'application/json' },
					body: JSON.stringify({ track_id: item.track_id }),
				});
				addToast('Removed from favorites', 'success');
			} else {
				await fetch('/api/favorites/star', {
					method: 'POST',
					headers: { 'Content-Type': 'application/json' },
					body: JSON.stringify({ track_id: item.track_id }),
				});
				addToast('Added to favorites', 'success');
			}
			// Reflect change across both views.
			const flip = (i) => i.track_id === item.track_id ? { ...i, starred: !item.starred } : i;
			nowPlaying = nowPlaying.map(flip);
			history = history.map(flip);
			skips = skips.map(flip);
		} catch (e) {
			addToast(`Couldn't update favorites: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	function play(item) {
		if (!item.track_id) return;
		storePlayTrack({ id: item.track_id, title: item.title, artist: item.artist });
	}

	function deviceLabel(userAgent) {
		if (!userAgent) return 'Unknown';
		const ua = userAgent.toLowerCase();
		if (ua.includes('zonikapp') || ua.includes('zonik-mobile')) return 'Zonik phone app';
		if (ua.includes('symfonium')) return 'Symfonium';
		if (ua.includes('dsub') || ua.includes('ultrasonic')) return 'Subsonic client';
		if (ua.includes('chrome')) return 'Chrome';
		if (ua.includes('firefox')) return 'Firefox';
		if (ua.includes('safari')) return 'Safari';
		return userAgent.split(' ')[0] || 'Client';
	}

	// Friendly label for a play's originating client (play_history.source / c= param).
	function clientLabel(src) {
		if (!src) return '';
		const s = src.toLowerCase();
		if (s.includes('wear')) return 'Watch';
		if (s.includes('zonikapp') || s.includes('zonik-mobile') || s.includes('android')) return 'Phone';
		if (s === 'web' || s.includes('web')) return 'Web';
		if (s.includes('symfonium')) return 'Symfonium';
		if (s.includes('dsub') || s.includes('ultrasonic')) return 'Subsonic';
		if (s === 'subsonic') return 'Subsonic';
		return src;
	}
</script>

{#snippet cover(item, size)}
	<button class="relative rounded-md bg-[var(--surface-2)] overflow-hidden flex-shrink-0 {size === 56 ? 'w-14 h-14' : 'w-11 h-11'}"
		onclick={() => play(item)}
		title="Play" aria-label="Play">
		{#if coverUrl(item.cover_art)}
			<img src={coverUrl(item.cover_art, size)} alt="" class="w-full h-full object-cover" loading="lazy" />
		{:else}
			<div class="flex items-center justify-center w-full h-full">
				<Music class="w-4 h-4 text-[var(--muted)]" />
			</div>
		{/if}
	</button>
{/snippet}

{#snippet star(item)}
	<button onclick={() => toggleStar(item)}
		class="p-2 min-w-[44px] min-h-[44px] flex items-center justify-center transition-colors flex-shrink-0
			{item.starred ? 'text-red-400 hover:text-red-300' : 'text-[var(--muted)] hover:text-red-300'}"
		title={item.starred ? 'Remove from favorites' : 'Add to favorites'} aria-label={item.starred ? 'Remove from favorites' : 'Add to favorites'}>
		<Heart class="w-4 h-4" fill={item.starred ? 'currentColor' : 'none'} />
	</button>
{/snippet}

{#snippet skipCount(s)}
	<span class="tabular-nums font-semibold {s.skip_count >= 3 ? 'text-[var(--crit-ink)]' : s.skip_count > 0 ? 'text-[var(--warn-ink)]' : 'text-[var(--muted)]'}"
		title="Skips on this track (each full listen removes one)">{s.skip_count} {s.skip_count === 1 ? 'skip' : 'skips'}</span>
{/snippet}

<div class="page-w live-pg">
	<PageHeader
		title="Live"
		subtitle="What every client is doing right now">
		{#snippet actions()}
			<!-- One pulsing dot plus the word, no pill or extra icon (rule 1). -->
			<span class="inline-flex items-center gap-1.5 text-sm font-semibold text-[var(--good)]">
				<span class="inline-block w-2 h-2 rounded-full bg-current animate-pulse"></span>Live
			</span>
		{/snippet}
	</PageHeader>

	<!-- Two independent columns on desktop: clients and recent plays on the left, now playing and skips on the right. -->
	<div class="live-grid">
		<div class="live-col">
		<!-- Connected clients -->
		<Section source="sys" icon={Plug} title="Connected clients" class="a-clients"
			aside={loadingClients ? '' : `${(clients.ws_clients.length + clients.api_clients.length).toLocaleString()} active`}>
			{#if loadingClients}
				<Skeleton variant="list-item" count={2} />
			{:else if !clients.ws_clients.length && !clients.api_clients.length}
				<EmptyState
					compact
					title="No clients connected"
					description="Web pages, apps and Subsonic clients that are connected show here."
				>
					{#snippet icon()}<Plug class="w-6 h-6" />{/snippet}
				</EmptyState>
			{:else}
				<div>
					{#each clients.ws_clients as ws}
						<div class="zrow">
							<div class="w-9 h-9 rounded-md bg-[var(--surface-2)] flex items-center justify-center flex-shrink-0">
								<Globe class="w-4 h-4 text-[var(--ink-2)]" />
							</div>
							<div class="flex-1 min-w-0">
								<p class="text-[15px] font-semibold text-[var(--ink)] truncate">{deviceLabel(ws.user_agent)}</p>
								<p class="text-xs text-[var(--muted)] truncate">
									{ws.ip ? `${ws.ip}, ` : ''}connected {formatRelativeTime(ws.connected_at)}
								</p>
							</div>
							<span class="text-xs text-[var(--muted)] flex-shrink-0">WebSocket</span>
						</div>
					{/each}
					{#each clients.api_clients as api}
						<div class="zrow">
							<div class="w-9 h-9 rounded-md bg-[var(--surface-2)] flex items-center justify-center flex-shrink-0">
								<Radio class="w-4 h-4 text-[var(--ink-2)]" />
							</div>
							<div class="flex-1 min-w-0">
								<p class="text-[15px] font-semibold text-[var(--ink)] truncate">
									{api.client_name || 'Subsonic'}
									<span class="text-[var(--muted)] font-normal">({api.username})</span>
								</p>
								<p class="text-xs text-[var(--muted)] truncate">
									{api.ip ? `${api.ip}, ` : ''}last activity {formatRelativeTime(api.last_seen)}
								</p>
							</div>
							<span class="text-xs text-[var(--muted)] tabular-nums flex-shrink-0 text-right">
								API<span class="hidden sm:inline">, {api.endpoint_count} calls</span>
							</span>
						</div>
					{/each}
				</div>
			{/if}
		</Section>

		<!-- Recently played: 15 rows, Show more adds 15 more (all client-side, same API call). -->
		<Section source="fm" icon={History} title="Recently played" class="a-history">
			{#if loadingHistory}
				<Skeleton variant="list-item" count={6} />
			{:else if !history.length}
				<EmptyState
					title="No plays yet"
					description="Plays show here as soon as a client reports them."
				>
					{#snippet icon()}<History class="w-10 h-10" />{/snippet}
				</EmptyState>
			{:else}
				<div>
					{#each history.slice(0, historyShown) as h (h.id)}
						<div class="zrow">
							{@render cover(h, 40)}
							<div class="flex-1 min-w-0">
								<p class="text-[15px] font-semibold text-[var(--ink)] truncate">{h.title}</p>
								<p class="text-[13px] text-[var(--ink-2)] truncate">
									{h.artist || 'Unknown artist'}{#if h.album}, {h.album}{/if}
								</p>
								<p class="text-xs text-[var(--muted)] truncate">
									{[showUser && h.username, clientLabel(h.source), formatRelativeTime(h.played_at)].filter(Boolean).join(', ')}
								</p>
							</div>
							{#if h.duration}
								<span class="text-xs text-[var(--muted)] tabular-nums hidden sm:block">{formatDuration(h.duration)}</span>
							{/if}
							{@render star(h)}
						</div>
					{/each}
				</div>
				{#if history.length > historyShown}
					<button class="zlink w-full" onclick={() => (historyShown += PAGE)}>
						Show more ({(history.length - historyShown).toLocaleString()} left)
					</button>
				{/if}
			{/if}
		</Section>

		</div>
		<div class="live-col">
		<!-- Now playing -->
		<Section source="fm" icon={Disc3} title="Now playing" class="a-now"
			aside={loadingNow ? '' : `${nowPlaying.length.toLocaleString()} streaming`}>
			{#if loadingNow}
				<Skeleton variant="list-item" count={2} />
			{:else if !nowPlaying.length}
				<EmptyState
					compact
					title="Nothing playing"
					description="Tracks that clients are actively streaming will show up here."
				>
					{#snippet icon()}<Disc3 class="w-6 h-6" />{/snippet}
				</EmptyState>
			{:else}
				<div>
					{#each nowPlaying as np}
						<div class="zrow">
							{@render cover(np, 56)}
							<div class="flex-1 min-w-0">
								<p class="text-[15px] font-semibold text-[var(--ink)] truncate">{np.title}</p>
								<p class="text-[13px] text-[var(--ink-2)] truncate">
									{np.artist || 'Unknown artist'}{#if np.album}, {np.album}{/if}
								</p>
								<p class="text-xs text-[var(--muted)] mt-0.5 truncate">
									{[showUser && np.username, np.client, `started ${formatRelativeTime(np.started_at)}`].filter(Boolean).join(', ')}
								</p>
							</div>
							{@render star(np)}
						</div>
					{/each}
				</div>
			{/if}
		</Section>

		<!-- Skipped -->
		<Section source="fm" icon={SkipForward} title="Skipped" class="a-skips">
			<Segmented class="mb-2" label="Sort skipped tracks" value={skipSort} onchange={setSkipSort}
				options={[{ value: 'recent', label: 'Recent' }, { value: 'most', label: 'Most skipped' }]} />
			{#if loadingSkips}
				<Skeleton variant="list-item" count={4} />
			{:else if !skips.length}
				<EmptyState
					title="No skips yet"
					description="A track counts as skipped when the phone or watch moves on before it reaches the halfway mark."
				>
					{#snippet icon()}<SkipForward class="w-10 h-10" />{/snippet}
				</EmptyState>
			{:else}
				<div>
					{#each skips.slice(0, skipsShown) as s (s.track_id)}
						<div class="zrow">
							{@render cover(s, 40)}
							<div class="flex-1 min-w-0">
								<p class="text-[15px] font-semibold text-[var(--ink)] truncate">{s.title}</p>
								<p class="text-[13px] text-[var(--ink-2)] truncate">
									{s.artist || 'Unknown artist'}{#if s.album}, {s.album}{/if}
								</p>
								<!-- Below md the skip count leads this line so the title keeps the width. -->
								<p class="text-xs text-[var(--muted)] truncate">
									<span class="md:hidden">{@render skipCount(s)}, </span>last skipped {formatRelativeTime(s.last_skipped_at)}, {s.play_count} {s.play_count === 1 ? 'play' : 'plays'}
								</p>
							</div>
							<span class="hidden md:inline text-xs whitespace-nowrap">{@render skipCount(s)}</span>
							<button onclick={() => resetSkips(s)}
								class="p-2 min-w-[44px] min-h-[44px] flex items-center justify-center transition-colors flex-shrink-0 text-[var(--muted)] hover:text-[var(--ink)]"
								title="Clear skips" aria-label="Clear skips">
								<RotateCcw class="w-4 h-4" />
							</button>
							{@render star(s)}
						</div>
					{/each}
				</div>
				{#if skips.length > skipsShown}
					<button class="zlink w-full" onclick={() => (skipsShown += PAGE)}>
						Show more ({(skips.length - skipsShown).toLocaleString()} left)
					</button>
				{/if}
			{/if}
		</Section>
		</div>
	</div>
</div>

<style>
	/* Phone: one column in reading order (clients, now playing, recent, skipped). Desktop: two
	   independent columns, each stacking its own sections, so no row heights are shared. */
	.live-grid { display: flex; flex-direction: column; gap: 14px; }
	.live-col { display: contents; }
	.live-pg :global(.a-clients) { order: 1; }
	.live-pg :global(.a-now) { order: 2; }
	.live-pg :global(.a-history) { order: 3; }
	.live-pg :global(.a-skips) { order: 4; }
	@media (min-width: 1024px) {
		.live-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); align-items: start; }
		.live-col { display: flex; flex-direction: column; gap: 14px; min-width: 0; }
	}
</style>
