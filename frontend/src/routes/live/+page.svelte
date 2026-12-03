<script>
	import { onMount, onDestroy } from 'svelte';
	import { Radio, Heart, Music, Globe, Plug, Disc3, History, SkipForward, RotateCcw } from 'lucide-svelte';
	import { addToast, playTrack as storePlayTrack } from '$lib/stores.js';
	import { formatDuration, formatRelativeTime, coverUrl } from '$lib/utils.js';
	import { currentUser, isAdmin } from '$lib/auth.js';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Card from '../../components/ui/Card.svelte';
	import Badge from '../../components/ui/Badge.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';

	const SECTION_COLOR = 'var(--color-live, #f43f5e)';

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

<div class="max-w-6xl">
	<PageHeader
		title="Live"
		icon={Radio}
		color={SECTION_COLOR}
		subtitle="What every client is doing right now">
		{#snippet actions()}
			<Badge variant="info">
				<span class="inline-block w-1.5 h-1.5 rounded-full bg-current animate-pulse mr-1.5"></span>
				Live
			</Badge>
		{/snippet}
	</PageHeader>

	<!-- Top row: Connected clients + Now playing side-by-side -->
	<div class="grid grid-cols-1 lg:grid-cols-2 gap-4 mb-6">
		<!-- Connected clients -->
		<section class="flex flex-col">
			<div class="flex items-center justify-between mb-2">
				<div class="flex items-center gap-2">
					<Plug class="w-4 h-4" style="color: {SECTION_COLOR}" />
					<h2 class="text-xs font-mono font-bold text-[var(--text-muted)]">Connected clients</h2>
				</div>
				{#if !loadingClients}
					<span class="text-xs font-mono text-[var(--text-disabled)]">{clients.ws_clients.length + clients.api_clients.length} active</span>
				{/if}
			</div>
			<Card padding="p-0" class="flex-1 flex flex-col justify-center">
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
					<div class="divide-y divide-[var(--border-subtle)]">
						{#each clients.ws_clients as ws}
							<div class="flex items-center gap-3 px-4 py-3">
								<div class="w-9 h-9 rounded-md bg-[var(--surface-container-high)] flex items-center justify-center flex-shrink-0">
									<Globe class="w-4 h-4 text-[var(--text-secondary)]" />
								</div>
								<div class="flex-1 min-w-0">
									<p class="text-sm font-medium text-[var(--text-primary)] truncate">{deviceLabel(ws.user_agent)} (WebSocket)</p>
									<p class="text-xs text-[var(--text-muted)] truncate">
										{ws.ip ? `${ws.ip}, ` : ''}connected {formatRelativeTime(ws.connected_at)}
									</p>
								</div>
								<Badge variant="success">WS</Badge>
							</div>
						{/each}
						{#each clients.api_clients as api}
							<div class="flex items-center gap-3 px-4 py-3">
								<div class="w-9 h-9 rounded-md bg-[var(--surface-container-high)] flex items-center justify-center flex-shrink-0">
									<Radio class="w-4 h-4" style="color: {SECTION_COLOR}" />
								</div>
								<div class="flex-1 min-w-0">
									<p class="text-sm font-medium text-[var(--text-primary)] truncate">
										{api.client_name || 'Subsonic'}
										<span class="text-[var(--text-disabled)] font-normal">({api.username})</span>
									</p>
									<p class="text-xs text-[var(--text-muted)] truncate">
										{api.ip ? `${api.ip}, ` : ''}last activity {formatRelativeTime(api.last_seen)}
									</p>
								</div>
								<span class="text-xs text-[var(--text-muted)] font-mono mr-2 hidden sm:inline">
									{api.endpoint_count} calls
								</span>
								<Badge variant="info">API</Badge>
							</div>
						{/each}
					</div>
				{/if}
			</Card>
		</section>

		<!-- Now playing -->
		<section class="flex flex-col">
			<div class="flex items-center justify-between mb-2">
				<div class="flex items-center gap-2">
					<Disc3 class="w-4 h-4" style="color: {SECTION_COLOR}" />
					<h2 class="text-xs font-mono font-bold text-[var(--text-muted)]">Now playing</h2>
				</div>
				{#if !loadingNow}
					<span class="text-xs font-mono text-[var(--text-disabled)]">{nowPlaying.length} streaming</span>
				{/if}
			</div>
			<Card padding="p-0" class="flex-1 flex flex-col justify-center">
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
					<div class="divide-y divide-[var(--border-subtle)]">
						{#each nowPlaying as np}
							<div class="flex items-center gap-3 px-4 py-3 group">
								<button class="relative w-14 h-14 rounded-md bg-[var(--surface-base)] overflow-hidden flex-shrink-0"
									onclick={() => play(np)}
									title="Play" aria-label="Play">
									{#if coverUrl(np.cover_art)}
										<img src={coverUrl(np.cover_art, 56)} alt="" class="w-full h-full object-cover" loading="lazy" />
									{:else}
										<div class="flex items-center justify-center w-full h-full">
											<Music class="w-5 h-5 text-[var(--text-disabled)]" />
										</div>
									{/if}
								</button>
								<div class="flex-1 min-w-0">
									<p class="text-sm font-medium text-[var(--text-primary)] truncate">{np.title}</p>
									<p class="text-xs text-[var(--text-muted)] truncate">
										{np.artist || 'Unknown artist'}{#if np.album}, {np.album}{/if}
									</p>
									<p class="text-xs text-[var(--text-disabled)] mt-0.5 truncate">
										{#if showUser && np.username}{np.username}, {/if}{#if np.client}{np.client}, {/if}started {formatRelativeTime(np.started_at)}
									</p>
								</div>
								<button onclick={() => toggleStar(np)}
									class="p-2 min-w-[44px] min-h-[44px] flex items-center justify-center transition-colors flex-shrink-0
										{np.starred ? 'text-red-400 hover:text-red-300' : 'text-[var(--text-muted)] hover:text-red-300'}"
									title={np.starred ? 'Remove from favorites' : 'Add to favorites'} aria-label={np.starred ? 'Remove from favorites' : 'Add to favorites'}>
									<Heart class="w-4 h-4" fill={np.starred ? 'currentColor' : 'none'} />
								</button>
							</div>
						{/each}
					</div>
				{/if}
			</Card>
		</section>
	</div>

	<!-- Recently played -->
	<section class="mb-6">
		<div class="flex items-center gap-2 mb-2">
			<History class="w-4 h-4" style="color: {SECTION_COLOR}" />
			<h2 class="text-sm font-semibold text-[var(--text-primary)]">Recently played</h2>
		</div>
		<Card padding="p-0">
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
				<div class="divide-y divide-[var(--border-subtle)]">
					{#each history as h (h.id)}
						<div class="flex items-center gap-3 px-4 py-2.5 group">
							<button class="relative w-10 h-10 rounded bg-[var(--surface-base)] overflow-hidden flex-shrink-0"
								onclick={() => play(h)}
								title="Play" aria-label="Play">
								{#if coverUrl(h.cover_art)}
									<img src={coverUrl(h.cover_art, 40)} alt="" class="w-full h-full object-cover" loading="lazy" />
								{:else}
									<div class="flex items-center justify-center w-full h-full">
										<Music class="w-4 h-4 text-[var(--text-disabled)]" />
									</div>
								{/if}
							</button>
							<div class="flex-1 min-w-0">
								<p class="text-sm text-[var(--text-primary)] truncate">{h.title}</p>
								<p class="text-xs text-[var(--text-muted)] truncate">
									{h.artist || 'Unknown artist'}{#if h.album}, {h.album}{/if}
								</p>
								<p class="text-xs text-[var(--text-disabled)] truncate">
									{#if showUser && h.username}{h.username}, {/if}{#if clientLabel(h.source)}{clientLabel(h.source)}, {/if}{formatRelativeTime(h.played_at)}
								</p>
							</div>
							{#if h.duration}
								<span class="text-xs text-[var(--text-muted)] font-mono hidden sm:block">{formatDuration(h.duration)}</span>
							{/if}
							<button onclick={() => toggleStar(h)}
								class="p-2 min-w-[44px] min-h-[44px] flex items-center justify-center transition-colors flex-shrink-0
									{h.starred ? 'text-red-400 hover:text-red-300' : 'text-[var(--text-muted)] hover:text-red-300'}"
								title={h.starred ? 'Remove from favorites' : 'Add to favorites'} aria-label={h.starred ? 'Remove from favorites' : 'Add to favorites'}>
								<Heart class="w-4 h-4" fill={h.starred ? 'currentColor' : 'none'} />
							</button>
						</div>
					{/each}
				</div>
			{/if}
		</Card>
	</section>

	<!-- Skipped -->
	<section class="mb-6">
		<div class="flex items-center gap-2 mb-2">
			<SkipForward class="w-4 h-4" style="color: {SECTION_COLOR}" />
			<h2 class="text-sm font-semibold text-[var(--text-primary)]">Skipped</h2>
			<div class="ml-auto flex rounded-md border border-[var(--border-subtle)] overflow-hidden text-xs">
				{#each [['recent', 'Recent'], ['most', 'Most skipped']] as [key, label]}
					<button onclick={() => setSkipSort(key)} aria-pressed={skipSort === key}
						class="px-2.5 py-1 transition-colors
							{skipSort === key ? 'bg-[var(--surface-container-high)] text-[var(--text-primary)]' : 'text-[var(--text-muted)] hover:text-[var(--text-primary)]'}">
						{label}
					</button>
				{/each}
			</div>
		</div>
		<Card padding="p-0">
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
				<div class="divide-y divide-[var(--border-subtle)]">
					{#each skips as s (s.track_id)}
						<div class="flex items-center gap-3 px-4 py-2.5 group">
							<button class="relative w-10 h-10 rounded bg-[var(--surface-base)] overflow-hidden flex-shrink-0"
								onclick={() => play(s)}
								title="Play" aria-label="Play">
								{#if coverUrl(s.cover_art)}
									<img src={coverUrl(s.cover_art, 40)} alt="" class="w-full h-full object-cover" loading="lazy" />
								{:else}
									<div class="flex items-center justify-center w-full h-full">
										<Music class="w-4 h-4 text-[var(--text-disabled)]" />
									</div>
								{/if}
							</button>
							<div class="flex-1 min-w-0">
								<p class="text-sm text-[var(--text-primary)] truncate">{s.title}</p>
								<p class="text-xs text-[var(--text-muted)] truncate">
									{s.artist || 'Unknown artist'}{#if s.album}, {s.album}{/if}
								</p>
								<p class="text-xs text-[var(--text-disabled)] truncate">
									Last skipped {formatRelativeTime(s.last_skipped_at)}, {s.play_count} {s.play_count === 1 ? 'play' : 'plays'}
								</p>
							</div>
							<span title="Skips on this track (each full listen removes one)">
								<Badge variant={s.skip_count >= 3 ? 'error' : s.skip_count > 0 ? 'warning' : 'default'}>
									{s.skip_count} {s.skip_count === 1 ? 'skip' : 'skips'}
								</Badge>
							</span>
							<button onclick={() => resetSkips(s)}
								class="p-2 min-w-[44px] min-h-[44px] flex items-center justify-center transition-colors flex-shrink-0 text-[var(--text-muted)] hover:text-[var(--text-primary)]"
								title="Clear skips" aria-label="Clear skips">
								<RotateCcw class="w-4 h-4" />
							</button>
							<button onclick={() => toggleStar(s)}
								class="p-2 min-w-[44px] min-h-[44px] flex items-center justify-center transition-colors flex-shrink-0
									{s.starred ? 'text-red-400 hover:text-red-300' : 'text-[var(--text-muted)] hover:text-red-300'}"
								title={s.starred ? 'Remove from favorites' : 'Add to favorites'} aria-label={s.starred ? 'Remove from favorites' : 'Add to favorites'}>
								<Heart class="w-4 h-4" fill={s.starred ? 'currentColor' : 'none'} />
							</button>
						</div>
					{/each}
				</div>
			{/if}
		</Card>
	</section>
</div>
