<script>
	import { onMount, onDestroy, tick } from 'svelte';
	import { currentUser, isAdmin } from '$lib/auth.js';
	import { api } from '$lib/api.js';
	import { formatSize, formatRelativeTime, formatDateTime } from '$lib/utils.js';
	import { activeTransfers, addToast } from '$lib/stores.js';
	import { goto } from '$app/navigation';
	import {
		Music, Users, Disc3, HardDrive, Clock, RefreshCw, Wifi, Share2,
		Activity, Heart, Copy, Calendar, Play, Zap,
		Search, AudioWaveform, Sparkles, TrendingUp, ChevronDown, ChevronUp,
		Download, Check, X, Loader2, FileSearch, BarChart3, ArrowUp
	} from 'lucide-svelte';
	import PageHeader from '../components/ui/PageHeader.svelte';
	import Card from '../components/ui/Card.svelte';
	import Button from '../components/ui/Button.svelte';
	import Badge from '../components/ui/Badge.svelte';
	import Skeleton from '../components/ui/Skeleton.svelte';
	import StatTile from '../components/ui/StatTile.svelte';
	import AttentionList from '../components/AttentionList.svelte';
	import { LayoutDashboard } from 'lucide-svelte';

	let stats = $state(null);
	let health = $state(null);
	let version = $state(null);
	let lastScan = $state(null);
	let slsk = $state(null);
	let dashboard = $state(null);
	let loading = $state(true);
	let transfers = $state([]);
	let showRunMenu = $state(false);
	let attention = $state(null);
	function summarise(a) { attention = a; }

	// The header line covers everything this page shows, not only the attention list: a red
	// service or a disconnected Soulseek must never sit under "All clear".
	let attentionSummary = $derived.by(() => {
		const c = attention?.counts || {};
		const parts = [];
		if (c.critical) parts.push(`${c.critical} problem${c.critical === 1 ? '' : 's'}`);
		if (c.warning) parts.push(`${c.warning} to review`);
		const down = Object.entries(health?.services || {}).filter(([, v]) => v.status === 'error').map(([k]) => k);
		// Only failing services count; "not configured" ones show as notes in the attention list.
		if (down.length) parts.push(`${down.join(', ')} down`);
		if (parts.length) return parts.join(' · ');
		if (!attention) return '';
		return c.info ? `Nothing urgent · ${c.info} note${c.info === 1 ? '' : 's'}` : 'All clear';
	});

	const unsubTransfers = activeTransfers.subscribe(v => { transfers = v; });
	onDestroy(unsubTransfers);

	let added30 = $derived(dashboard?.growth?.reduce((s, d) => s + d.count, 0) || 0);

	const JOB_LABELS = {
		library_scan: 'Library Scan',
		download: 'Download',
		bulk_download: 'Bulk Download',
		audio_analysis: 'Audio Analysis',
		enrichment: 'Metadata Enrichment',

		recommendation_refresh: 'Music Discovery AI',
		lastfm_top_tracks: 'Top Charts Sync',
		discover_similar: 'Similar Track Discovery',
		lastfm_sync: 'Last.fm Love Sync',
		upgrade_scan: 'Quality Upgrade Scan',
	};

	function jobLabel(type) {
		if (JOB_LABELS[type]) return JOB_LABELS[type];
		const t = (type || '').replace(/_/g, ' ');
		return t.charAt(0).toUpperCase() + t.slice(1);
	}

	function statusColor(status) {
		if (status === 'completed') return 'text-emerald-400';
		if (status === 'failed') return 'text-red-400';
		if (status === 'running') return 'text-blue-400';
		return 'text-[var(--text-muted)]';
	}

	function statusIcon(status) {
		if (status === 'completed') return Check;
		if (status === 'failed') return X;
		if (status === 'running') return Loader2;
		return Clock;
	}

	import { qualityColor, qualityBarColor, FORMAT_HEX } from '$lib/colors.js';

	// Quick actions. Names match the Schedule page, so a task is called the same everywhere.
	async function startTask(url, label, body = null) {
		try {
			const res = await fetch(url, { method: 'POST', ...(body ? { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) } : {}) });
			if (!res.ok) throw new Error(res.status === 403 ? 'needs an admin' : `server answered ${res.status}`);
			addToast(`${label} started`, 'success');
		} catch (e) {
			addToast(`${label} didn't start: ${e.message || 'no answer from the server'}`, 'error');
		}
	}
	async function quickScan() {
		try {
			await api.scanLibrary();
			addToast('Library scan started', 'success');
		} catch (e) { addToast(`Library scan didn't start: ${e.message || 'no answer from the server'}`, 'error'); }
	}
	const RUN_TASKS = [
		{ label: 'Music Discovery AI', hint: 'Score new music against your taste', run: () => startTask('/api/recommendations/refresh', 'Music Discovery AI', { limit: 100 }) },
		{ label: 'Top Charts Sync', hint: "Last.fm top tracks you don't have yet", run: () => startTask('/api/schedule/lastfm_top_tracks/run', 'Top Charts Sync') },
		{ label: 'Audio Analysis', hint: 'Tempo, key and sound of new tracks', run: () => startTask('/api/schedule/audio_analysis/run', 'Audio Analysis') },
	];
	let runMenuEl = $state(null);
	function runMenuKey(e) {
		const items = [...(runMenuEl?.querySelectorAll('[role="menuitem"]') || [])];
		const i = items.indexOf(document.activeElement);
		if (e.key === 'Escape') { e.preventDefault(); showRunMenu = false; runMenuButton?.focus(); }
		else if (e.key === 'ArrowDown') { e.preventDefault(); items[(i + 1) % items.length]?.focus(); }
		else if (e.key === 'ArrowUp') { e.preventDefault(); items[(i - 1 + items.length) % items.length]?.focus(); }
		else if (e.key === 'Tab') { showRunMenu = false; }
	}
	let runMenuButton = $state(null);
	$effect(() => {
		if (showRunMenu) tick().then(() => runMenuEl?.querySelector('[role="menuitem"]')?.focus());
	});

	const getJson = (url) => fetch(url).then(r => (r.ok ? r.json() : null)).catch(() => null);

	onMount(async () => {
		try {
			[stats, health, version, lastScan, slsk, dashboard] = await Promise.all([
				api.getStats(),
				// Some of these are admin-only: a 403 body must read as "no data", not as data.
				getJson('/api/config/health'),
				getJson('/api/config/version'),
				getJson('/api/jobs?limit=50').then(data => data && (data.items || data).find(j => j.type === 'library_scan' && j.status === 'completed')),
				getJson('/api/download/soulseek-stats'),
				getJson('/api/library/stats/dashboard'),
			]);
		} catch (e) {
			console.error('Failed to load dashboard:', e);
		} finally {
			loading = false;
		}
	});
</script>

<div class="max-w-6xl">
	<PageHeader title="Dashboard" icon={LayoutDashboard} color="var(--color-dashboard)" subtitle={attentionSummary}>
		{#snippet actions()}
			{#if isAdmin($currentUser)}
				<div class="flex items-center gap-2">
					<Button variant="primary" size="sm" onclick={quickScan}>
						<RefreshCw class="w-3.5 h-3.5" /> Scan library
					</Button>
					<div class="relative">
						<button bind:this={runMenuButton} onclick={() => showRunMenu = !showRunMenu} aria-expanded={showRunMenu} aria-haspopup="menu"
							class="inline-flex items-center gap-1.5 px-2.5 py-1 text-xs font-medium rounded-md text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-container-high)]">
							Run a task <ChevronDown class="w-3.5 h-3.5" />
						</button>
						{#if showRunMenu}
							<!-- svelte-ignore a11y_click_events_have_key_events -->
							<!-- svelte-ignore a11y_no_static_element_interactions -->
							<div class="fixed inset-0 z-30" onclick={() => showRunMenu = false}></div>
							<div bind:this={runMenuEl} role="menu" tabindex="-1" onkeydown={runMenuKey}
								class="absolute right-0 top-full mt-1 z-40 w-64 rounded-lg bg-[var(--surface-container-high)] shadow-float p-1">
								{#each RUN_TASKS as item}
									<button role="menuitem" onclick={() => { showRunMenu = false; item.run(); }}
										class="w-full text-left px-3 py-2 rounded-md hover:bg-[var(--surface-container-highest)]">
										<span class="block text-xs font-medium text-[var(--text-primary)]">{item.label}</span>
										<span class="block text-[11px] text-[var(--text-muted)]">{item.hint}</span>
									</button>
								{/each}
								<a href="/schedule" role="menuitem" class="block px-3 py-2 rounded-md text-xs text-[var(--text-secondary)] hover:bg-[var(--surface-container-highest)]">All tasks on the Schedule page</a>
							</div>
						{/if}
					</div>
				</div>
			{/if}
		{/snippet}
	</PageHeader>

	<!-- What needs the admin comes first; the library overview follows. -->
	<AttentionList onsummary={summarise} />

	{#if loading}
		<div class="grid grid-cols-2 md:grid-cols-4 gap-4 mb-6">
			<Skeleton variant="card" count={4} />
		</div>
		<div class="grid grid-cols-1 md:grid-cols-2 gap-4 mb-6">
			<Skeleton class="h-48 rounded-lg" />
			<Skeleton class="h-48 rounded-lg" />
		</div>
		<Skeleton class="h-64 rounded-lg" />
	{:else if stats}
		<h2 class="text-sm font-semibold text-[var(--text-primary)] mb-3">Downloads and jobs</h2>
		<div class="grid grid-cols-1 md:grid-cols-2 gap-4 mb-4">
			<!-- Active Transfers -->
			<Card padding="p-4">
				<div class="flex items-center justify-between mb-3">
					<h3 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Active Transfers</h3>
					{#if transfers.length}
						<Badge variant="info">{transfers.length} active</Badge>
					{/if}
				</div>
				{#if transfers.length}
					<div class="space-y-2">
						{#each transfers.slice(0, 5) as t}
							{@const pct = t.total_bytes ? Math.min(100, Math.round((t.received_bytes / t.total_bytes) * 100)) : 0}
							<div class="p-2 rounded bg-[var(--surface-container-high)]">
								<div class="flex items-center justify-between mb-1">
									<span class="text-xs text-[var(--text-primary)] truncate flex-1">{t.filename?.split(/[\\/]/).pop() || 'Unknown'}</span>
									<span class="text-xs text-[var(--text-muted)] font-mono ml-2">{pct}%</span>
								</div>
								<div class="h-1.5 bg-[var(--surface-container)] rounded-full overflow-hidden">
									<div class="h-full bg-blue-500 rounded-full transition-all" style="width: {pct}%"></div>
								</div>
								<div class="flex justify-between mt-1">
									<span class="text-xs text-[var(--text-disabled)] truncate">{t.username || ''}</span>
									<span class="text-xs text-[var(--text-disabled)] font-mono">
										{t.speed ? formatSize(t.speed) + '/s' : ''}
										{t.eta_seconds ? ' · ' + (t.eta_seconds < 60 ? t.eta_seconds + 's' : Math.round(t.eta_seconds / 60) + 'm') : ''}
									</span>
								</div>
							</div>
						{/each}
						{#if transfers.length > 5}
							<button onclick={() => goto('/downloads')} class="text-xs text-blue-400 hover:underline">
								+{transfers.length - 5} more →
							</button>
						{/if}
					</div>
				{:else}
					<div class="flex items-center gap-2 py-4 justify-center">
						<Download class="w-4 h-4 text-[var(--text-disabled)]" />
						<span class="text-xs text-[var(--text-disabled)]">No active transfers</span>
					</div>
				{/if}
			</Card>

			<!-- Recent Activity -->
			{#if dashboard?.recent_activity}
				<Card padding="p-4">
					<div class="flex items-center justify-between mb-3">
						<h3 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Recent Activity</h3>
						<button onclick={() => goto('/logs')} class="text-xs text-blue-400 hover:underline">View all →</button>
					</div>
					<div class="space-y-1">
						{#each dashboard.recent_activity.slice(0, 8) as job}
							{@const SIcon = statusIcon(job.status)}
							<button onclick={() => goto(`/logs?job=${job.id}`)}
								class="w-full flex items-center gap-2 py-1.5 px-2 rounded hover:bg-[var(--surface-container-high)] transition-colors text-left">
								<SIcon class="w-3 h-3 flex-shrink-0 {statusColor(job.status)} {job.status === 'running' ? 'animate-spin' : ''}" />
								<span class="text-xs text-[var(--text-secondary)] flex-1 truncate">{jobLabel(job.type)}</span>
								<span class="text-xs text-[var(--text-disabled)] font-mono">{formatRelativeTime(job.finished_at)}</span>
							</button>
						{/each}
					</div>
				</Card>
			{/if}
		</div>
		<div class="grid grid-cols-1 md:grid-cols-2 gap-4 mb-8">
			{#if slsk}
				<Card padding="p-4">
					<h3 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)] mb-3">Soulseek P2P</h3>
					<div class="grid grid-cols-2 gap-3">
						<div class="flex items-center gap-3">
							<Wifi class="w-4 h-4 flex-shrink-0 {slsk.connected ? 'text-emerald-400' : 'text-red-400'}" />
							<div>
								<p class="text-sm font-semibold text-[var(--text-primary)]">{slsk.connected ? 'Online' : 'Offline'}</p>
								{#if slsk.username}
									<p class="text-xs text-[var(--text-muted)] truncate">{slsk.username}</p>
								{/if}
							</div>
						</div>
						<div class="flex items-center gap-3">
							<Users class="w-4 h-4 flex-shrink-0 text-[var(--color-downloads)]" />
							<div>
								<p class="text-sm font-semibold text-[var(--text-primary)]">{slsk.peers} peers</p>
								<p class="text-xs text-[var(--text-muted)]">connected</p>
							</div>
						</div>
						<div class="flex items-center gap-3">
							<Share2 class="w-4 h-4 flex-shrink-0 text-[var(--color-discover)]" />
							<div>
								<p class="text-sm font-semibold text-[var(--text-primary)]">{slsk.shared_files.toLocaleString()} files</p>
								<p class="text-xs text-[var(--text-muted)]">{slsk.shared_folders} folders</p>
							</div>
						</div>
						<div class="flex items-center gap-3">
							<HardDrive class="w-4 h-4 flex-shrink-0 text-[var(--color-downloads)]" />
							<div>
								<p class="text-sm font-semibold text-[var(--text-primary)]">{slsk.active_transfers} active</p>
								<p class="text-xs text-[var(--text-muted)]">{slsk.completed_transfers} done · {slsk.failed_transfers} failed</p>
							</div>
						</div>
						{#if slsk.uploads}
							<div class="flex items-center gap-3 col-span-2">
								<ArrowUp class="w-4 h-4 flex-shrink-0 text-[var(--color-discover)]" />
								<div>
									<p class="text-sm font-semibold text-[var(--text-primary)]">{slsk.uploads.active} uploading · {slsk.uploads.queued} queued</p>
									<p class="text-xs text-[var(--text-muted)]">{formatSize(slsk.uploads.bytes_sent)} sent · {slsk.uploads.completed} done · {slsk.uploads.failed} failed</p>
								</div>
							</div>
						{/if}
					</div>
				</Card>
			{/if}

			<div class="space-y-4">
				{#if health}
					<Card padding="p-4">
						<div class="flex items-center justify-between mb-3">
							<h3 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">System Health</h3>
							<Badge variant={health.status === 'ok' ? 'success' : 'warning'}>{health.status}</Badge>
						</div>
						<div class="flex flex-wrap gap-3">
							{#each Object.entries(health.services || {}) as [name, check]}
								<div class="flex items-center gap-1.5">
									<div class="w-2 h-2 rounded-full {check.status === 'ok' ? 'bg-emerald-400' : check.status === 'warning' ? 'bg-amber-400' : 'bg-red-400'}"></div>
									<span class="text-xs text-[var(--text-body)] capitalize">{name}</span>
								</div>
							{/each}
						</div>
					</Card>
				{/if}

				<div class="grid grid-cols-2 gap-4">
					{#if lastScan}
						<Card padding="p-4">
							<div class="flex items-center gap-2 mb-1">
								<RefreshCw class="w-3.5 h-3.5 text-[var(--color-library)]" />
								<span class="text-xs font-mono text-[var(--text-muted)] uppercase">Last Scan</span>
							</div>
							<p class="text-sm font-bold text-[var(--text-primary)]">{formatRelativeTime(lastScan.finished_at)}</p>
						</Card>
					{/if}
					{#if version}
						<Card padding="p-4">
							<div class="flex items-center gap-2 mb-1">
								<Clock class="w-3.5 h-3.5 text-[var(--color-settings)]" />
								<span class="text-xs font-mono text-[var(--text-muted)] uppercase">Version</span>
							</div>
							<p class="text-sm font-bold text-[var(--text-primary)]">v{version.version}</p>
							{#if version.commit}
								<p class="text-xs text-[var(--text-muted)] font-mono">{version.commit.slice(0, 7)}</p>
							{/if}
						</Card>
					{/if}
				</div>
			</div>
		</div>

		<h2 class="text-sm font-semibold text-[var(--text-primary)] mb-3">Library</h2>
		<!-- Row 1: Stat cards -->
		<div class="grid grid-cols-2 md:grid-cols-4 gap-4 mb-6">
			<StatTile label="Tracks" value={stats.tracks.toLocaleString()} color="var(--color-library)"
				href="/library" detail={added30 ? `+${added30.toLocaleString()} in 30 days` : ''} />
			<StatTile label="Artists" value={stats.artists.toLocaleString()} color="var(--color-discover)" href="/library" />
			<StatTile label="Albums" value={stats.albums.toLocaleString()} color="var(--color-playlists)" href="/library" />
			<StatTile label="Total size" value={formatSize(stats.total_size_bytes)} color="var(--color-stats)" href="/stats"
				detail={dashboard?.quality?.pct_lossless != null ? `${dashboard.quality.pct_lossless}% lossless` : ''} />
		</div>

		<div class="grid grid-cols-1 md:grid-cols-3 gap-4 mb-6">
			<!-- Quality Health Score -->
			{#if dashboard?.quality}
				{@const q = dashboard.quality}
				<Card padding="p-4">
					<div class="flex items-center justify-between mb-3">
						<h3 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Library Quality</h3>
						<span class="text-[11px] font-mono text-[var(--text-muted)]">{Math.round(q.avg_bitrate / 1000)} kbps avg</span>
					</div>
					<div class="flex items-center gap-4">
						<div class="relative w-20 h-20 flex-shrink-0">
							<svg viewBox="0 0 36 36" class="w-20 h-20 -rotate-90">
								<circle cx="18" cy="18" r="15.9" fill="none" stroke="var(--bg-hover)" stroke-width="3.2" />
								<circle cx="18" cy="18" r="15.9" fill="none" stroke-width="3.2"
									class="{qualityBarColor(q.score).replace('bg-', 'stroke-')}"
									stroke-dasharray="{q.score}, 100"
									stroke-linecap="round" />
							</svg>
							<div class="absolute inset-0 flex flex-col items-center justify-center">
								<span class="text-xl font-bold leading-none {qualityColor(q.score)}">{Math.round(q.score)}</span>
								<span class="text-[11px] font-mono uppercase text-[var(--text-disabled)] mt-0.5">score</span>
							</div>
						</div>
						<div class="space-y-2 flex-1 min-w-0">
							<div>
								<div class="flex justify-between text-xs mb-0.5">
									<span class="text-[var(--text-muted)]">Lossless</span>
									<span class="text-[var(--text-primary)] font-mono">{q.pct_lossless}%</span>
								</div>
								<div class="h-1 bg-[var(--surface-container-high)] rounded-full overflow-hidden">
									<div class="h-full bg-emerald-400 rounded-full" style="width: {q.pct_lossless}%"></div>
								</div>
							</div>
							<div>
								<div class="flex justify-between text-xs mb-0.5">
									<span class="text-[var(--text-muted)]">Analyzed</span>
									<span class="text-[var(--text-primary)] font-mono">{q.pct_analyzed}%</span>
								</div>
								<div class="h-1 bg-[var(--surface-container-high)] rounded-full overflow-hidden">
									<div class="h-full bg-[var(--color-accent)] rounded-full" style="width: {q.pct_analyzed}%"></div>
								</div>
							</div>
							{#if q.low_quality_count > 0}
								<div class="flex justify-between items-center text-xs pt-0.5">
									<span class="text-amber-400">Low Quality</span>
									<a href="/upgrades" class="text-amber-400 font-mono hover:underline">{q.low_quality_count} tracks →</a>
								</div>
							{/if}
						</div>
					</div>
				</Card>
			{/if}
			<!-- Storage Usage -->
			{#if dashboard?.storage}
				{@const storage = dashboard.storage}
				<Card padding="p-4" class="md:col-span-2">
					<div class="flex items-center justify-between mb-3">
						<h3 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Storage Usage</h3>
						<span class="text-sm font-bold text-[var(--text-primary)] font-mono">{formatSize(storage.total_size)}</span>
					</div>
					<!-- Stacked bar -->
					{@const fmtColors = FORMAT_HEX}
					<div class="flex h-3.5 rounded-full overflow-hidden mb-3 gap-0.5 bg-[var(--surface-container-high)] p-0.5">
						{#each storage.by_format as fmt}
							{@const pct = (fmt.size / Math.max(storage.total_size, 1)) * 100}
							{#if pct > 0.5}
								<div style="width: {pct}%; background: {fmtColors[fmt.format] || '#6b7280'}"
									title="{fmt.format.toUpperCase()}: {formatSize(fmt.size)} ({fmt.count} tracks)"
									class="transition-all hover:opacity-80 first:rounded-l-full last:rounded-r-full"></div>
							{/if}
						{/each}
					</div>
					<div class="grid grid-cols-2 sm:grid-cols-3 gap-1.5">
						{#each storage.by_format.slice(0, 6) as fmt}
							<div class="flex items-center justify-between gap-1.5 px-2.5 py-1.5 rounded-lg bg-[var(--surface-container-high)]/60">
								<div class="flex items-center gap-1.5 min-w-0">
									<div class="w-2 h-2 rounded-full flex-shrink-0" style="background: {fmtColors[fmt.format] || '#6b7280'}"></div>
									<span class="text-xs font-medium text-[var(--text-secondary)]">{fmt.format.toUpperCase()}</span>
								</div>
								<span class="text-[11px] text-[var(--text-muted)] font-mono">{formatSize(fmt.size)}</span>
							</div>
						{/each}
					</div>
				</Card>
			{/if}
		</div>
		<div class="grid grid-cols-1 md:grid-cols-3 gap-4 mb-6">
			<!-- Library Growth Chart -->
			{#if dashboard?.growth?.length}
				<Card padding="p-4">
					<h3 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)] mb-3">Library Growth (30 days)</h3>
					{@const maxCount = Math.max(...dashboard.growth.map(d => d.count), 1)}
					<div class="flex items-end gap-0.5 h-24">
						{#each dashboard.growth as day}
							{@const pct = (day.count / maxCount) * 100}
							<div class="flex-1 group relative h-full flex items-end">
								<div class="w-full bg-indigo-500/70 hover:bg-indigo-400 rounded-t transition-colors cursor-default min-h-[2px]"
									style="height: {Math.max(pct, 2)}%"
									title="{day.date}: {day.count} tracks"></div>
							</div>
						{/each}
					</div>
					<div class="flex justify-between mt-1.5">
						<span class="text-xs text-[var(--text-disabled)]">{dashboard.growth[0]?.date?.slice(5)}</span>
						<span class="text-xs text-[var(--text-muted)]">{dashboard.growth.reduce((s, d) => s + d.count, 0)} tracks added</span>
						<span class="text-xs text-[var(--text-disabled)]">{dashboard.growth[dashboard.growth.length - 1]?.date?.slice(5)}</span>
					</div>
				</Card>
			{/if}

			<!-- Duplicate Alert -->
			{#if dashboard?.duplicates}
				<Card padding="p-4">
					<div class="flex items-center justify-between mb-3">
						<h3 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Duplicates</h3>
						{#if dashboard.duplicates.groups > 0}
							<button onclick={() => goto('/duplicates')} class="text-xs text-blue-400 hover:underline">Manage →</button>
						{/if}
					</div>
					{#if dashboard.duplicates.groups > 0}
						<div class="flex items-center gap-3 mb-2">
							<div class="p-2 rounded-lg bg-amber-500/10">
								<Copy class="w-5 h-5 text-amber-400" />
							</div>
							<div>
								<p class="text-lg font-bold text-amber-400">{dashboard.duplicates.groups} groups</p>
								<p class="text-xs text-[var(--text-muted)]">{formatSize(dashboard.duplicates.reclaimable_bytes)} reclaimable</p>
							</div>
						</div>
						<p class="text-xs text-[var(--text-disabled)]">Duplicate tracks detected. Review and remove extras to free up space.</p>
					{:else}
						<div class="flex items-center gap-2 py-4 justify-center">
							<Check class="w-4 h-4 text-emerald-400" />
							<span class="text-xs text-emerald-400">No duplicates found</span>
						</div>
					{/if}
				</Card>
			{/if}

			<!-- Scheduled Tasks -->
			{#if dashboard?.upcoming_tasks}
				<Card padding="p-4">
					<div class="flex items-center justify-between mb-3">
						<h3 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Scheduled Tasks</h3>
						<button onclick={() => goto('/schedule')} class="text-xs text-blue-400 hover:underline">Manage →</button>
					</div>
					<div class="space-y-1.5">
						{#each dashboard.upcoming_tasks.slice(0, 6) as task}
							<div class="flex items-center gap-2 py-1">
								<div class="w-1.5 h-1.5 rounded-full bg-emerald-400 flex-shrink-0"></div>
								<span class="text-xs text-[var(--text-secondary)] flex-1 truncate">{task.label || jobLabel(task.task_name)}</span>
								<span class="text-xs text-[var(--text-disabled)] font-mono">
									{#if task.run_at}{task.run_at}{/if}
									{#if task.interval_hours <= 24}daily{:else if task.interval_hours <= 48}2d{:else}weekly{/if}
								</span>
							</div>
						{/each}
					</div>
				</Card>
			{/if}
		</div>
	{/if}
</div>
