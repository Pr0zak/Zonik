<script>
	import { onMount, onDestroy } from 'svelte';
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
	let insights = $state(null);
	let attentionSummary = $state('');

	function summarise(a) {
		const c = a?.counts || {};
		const parts = [];
		if (c.critical) parts.push(`${c.critical} problem${c.critical === 1 ? '' : 's'}`);
		if (c.warning) parts.push(`${c.warning} to review`);
		attentionSummary = parts.length ? parts.join(' · ') : 'All clear';
	}

	const unsubTransfers = activeTransfers.subscribe(v => { transfers = v; });
	onDestroy(unsubTransfers);

	let added30 = $derived(dashboard?.growth?.reduce((s, d) => s + d.count, 0) || 0);

	const JOB_LABELS = {
		library_scan: 'Library Scan',
		download: 'Download',
		bulk_download: 'Bulk Download',
		audio_analysis: 'Audio Analysis',
		enrichment: 'Enrichment',

		recommendation_refresh: 'AI Recommendations',
		lastfm_top_tracks: 'Top Charts',
		discover_similar: 'Similar Tracks',
		lastfm_sync: 'Last.fm Sync',
		upgrade_scan: 'Upgrade Scan',
	};

	function jobLabel(type) {
		return JOB_LABELS[type] || type;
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

	// Quick actions
	async function quickScan() {
		try {
			await api.scanLibrary();
			addToast('Library scan started', 'success');
		} catch { addToast('Failed to start scan', 'error'); }
	}

	async function quickRefreshRecs() {
		try {
			await fetch('/api/recommendations/refresh', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ limit: 100 }) });
			addToast('Generating recommendations...', 'success');
		} catch { addToast('Failed to start', 'error'); }
	}

	async function quickAnalysis() {
		try {
			await fetch('/api/schedule/audio_analysis/run', { method: 'POST' });
			addToast('Audio analysis started', 'success');
		} catch { addToast('Failed to start', 'error'); }
	}

	async function quickCharts() {
		try {
			await fetch('/api/schedule/lastfm_top_tracks/run', { method: 'POST' });
			addToast('Chart check started', 'success');
		} catch { addToast('Failed to start', 'error'); }
	}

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
		// Load AI insights separately (may be slow)
		api.getInsights().then(d => insights = d).catch(() => {});
	});
</script>

<div class="max-w-6xl">
	<PageHeader title="Dashboard" icon={LayoutDashboard} color="var(--color-dashboard)" subtitle={attentionSummary} />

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
		<!-- Row 1: Stat cards -->
		<div class="grid grid-cols-2 md:grid-cols-4 gap-4 mb-6">
			<StatTile label="Tracks" value={stats.tracks.toLocaleString()} color="var(--color-library)"
				href="/library" detail={added30 ? `+${added30.toLocaleString()} in 30 days` : ''} />
			<StatTile label="Artists" value={stats.artists.toLocaleString()} color="var(--color-discover)" href="/library" />
			<StatTile label="Albums" value={stats.albums.toLocaleString()} color="var(--color-playlists)" href="/library" />
			<StatTile label="Total size" value={formatSize(stats.total_size_bytes)} color="var(--color-stats)" href="/stats"
				detail={dashboard?.quality?.pct_lossless != null ? `${dashboard.quality.pct_lossless}% lossless` : ''} />
		</div>

		<!-- Row 2: Quick Actions + Quality Score -->
		<div class="grid grid-cols-1 md:grid-cols-3 gap-4 mb-6">
			<!-- Quick Actions -->
			<Card padding="p-4" class="md:col-span-2 flex flex-col justify-between">
				<div class="flex items-center justify-between mb-3">
					<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Quick Actions</h2>
					<span class="text-[11px] text-[var(--text-disabled)] font-mono">One-click tasks</span>
				</div>
				<div class="grid grid-cols-2 md:grid-cols-4 gap-2.5 flex-1">
					<button onclick={quickScan}
						class="group flex flex-col items-start gap-2.5 p-3.5 rounded-xl bg-[var(--surface-container-high)] hover:bg-[var(--surface-container-highest)] ghost-border transition-all text-left">
						<div class="w-9 h-9 rounded-lg flex items-center justify-center transition-transform group-hover:scale-105"
							style="background: color-mix(in srgb, var(--color-library) 16%, transparent);">
							<RefreshCw class="w-4 h-4 text-[var(--color-library)]" />
						</div>
						<div>
							<p class="text-xs font-semibold text-[var(--text-primary)]">Scan Library</p>
							<p class="text-[11px] text-[var(--text-muted)] mt-0.5">Index new files</p>
						</div>
					</button>
					<button onclick={quickRefreshRecs}
						class="group flex flex-col items-start gap-2.5 p-3.5 rounded-xl bg-[var(--surface-container-high)] hover:bg-[var(--surface-container-highest)] ghost-border transition-all text-left">
						<div class="w-9 h-9 rounded-lg flex items-center justify-center transition-transform group-hover:scale-105"
							style="background: color-mix(in srgb, var(--color-discover) 16%, transparent);">
							<Sparkles class="w-4 h-4 text-[var(--color-discover)]" />
						</div>
						<div>
							<p class="text-xs font-semibold text-[var(--text-primary)]">Refresh Recs</p>
							<p class="text-[11px] text-[var(--text-muted)] mt-0.5">AI taste match</p>
						</div>
					</button>
					<button onclick={quickCharts}
						class="group flex flex-col items-start gap-2.5 p-3.5 rounded-xl bg-[var(--surface-container-high)] hover:bg-[var(--surface-container-highest)] ghost-border transition-all text-left">
						<div class="w-9 h-9 rounded-lg flex items-center justify-center transition-transform group-hover:scale-105"
							style="background: color-mix(in srgb, var(--color-downloads) 16%, transparent);">
							<TrendingUp class="w-4 h-4 text-[var(--color-downloads)]" />
						</div>
						<div>
							<p class="text-xs font-semibold text-[var(--text-primary)]">Check Charts</p>
							<p class="text-[11px] text-[var(--text-muted)] mt-0.5">Last.fm top tracks</p>
						</div>
					</button>
					<button onclick={quickAnalysis}
						class="group flex flex-col items-start gap-2.5 p-3.5 rounded-xl bg-[var(--surface-container-high)] hover:bg-[var(--surface-container-highest)] ghost-border transition-all text-left">
						<div class="w-9 h-9 rounded-lg flex items-center justify-center transition-transform group-hover:scale-105"
							style="background: color-mix(in srgb, var(--color-analysis) 16%, transparent);">
							<AudioWaveform class="w-4 h-4 text-[var(--color-analysis)]" />
						</div>
						<div>
							<p class="text-xs font-semibold text-[var(--text-primary)]">Run Analysis</p>
							<p class="text-[11px] text-[var(--text-muted)] mt-0.5">BPM &amp; CLAP vibes</p>
						</div>
					</button>
				</div>
			</Card>

			<!-- Quality Health Score -->
			{#if dashboard?.quality}
				{@const q = dashboard.quality}
				<Card padding="p-4">
					<div class="flex items-center justify-between mb-3">
						<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Library Quality</h2>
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
		</div>

		<!-- Row 3: Library Growth + Storage Usage -->
		<div class="grid grid-cols-1 md:grid-cols-2 gap-4 mb-6">
			<!-- Library Growth Chart -->
			{#if dashboard?.growth?.length}
				<Card padding="p-4">
					<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)] mb-3">Library Growth (30 days)</h2>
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

			<!-- Storage Usage -->
			{#if dashboard?.storage}
				{@const storage = dashboard.storage}
				<Card padding="p-4">
					<div class="flex items-center justify-between mb-3">
						<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Storage Usage</h2>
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

		<!-- Row 4: Active Transfers + Recent Activity -->
		<div class="grid grid-cols-1 md:grid-cols-2 gap-4 mb-6">
			<!-- Active Transfers -->
			<Card padding="p-4">
				<div class="flex items-center justify-between mb-3">
					<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Active Transfers</h2>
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
						<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Recent Activity</h2>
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

		<!-- Row 5: Favorites + Duplicates Alert + Scheduled Tasks -->
		<div class="grid grid-cols-1 md:grid-cols-3 gap-4 mb-6">
			<!-- Favorites -->
			{#if dashboard?.favorites}
				<Card padding="p-4">
					<div class="flex items-center justify-between mb-3">
						<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Favorites</h2>
						<button onclick={() => goto('/favorites')} class="text-xs text-blue-400 hover:underline">View all →</button>
					</div>
					<div class="flex items-center gap-3 mb-3">
						<Heart class="w-5 h-5 text-red-400" fill="currentColor" />
						<span class="text-2xl font-bold text-[var(--text-primary)]">{dashboard.favorites.count}</span>
						<span class="text-xs text-[var(--text-muted)]">starred tracks</span>
					</div>
					{#if dashboard.favorites.recent.length}
						<div class="space-y-1">
							{#each dashboard.favorites.recent as fav}
								<div class="flex items-center gap-2 py-0.5">
									<Heart class="w-3 h-3 text-red-400/50 flex-shrink-0" fill="currentColor" />
									<span class="text-xs text-[var(--text-secondary)] truncate">{fav.title}</span>
									<span class="text-xs text-[var(--text-disabled)] truncate">{fav.artist}</span>
								</div>
							{/each}
						</div>
					{/if}
				</Card>
			{/if}

			<!-- Duplicate Alert -->
			{#if dashboard?.duplicates}
				<Card padding="p-4">
					<div class="flex items-center justify-between mb-3">
						<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Duplicates</h2>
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
						<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Scheduled Tasks</h2>
						<button onclick={() => goto('/schedule')} class="text-xs text-blue-400 hover:underline">Manage →</button>
					</div>
					<div class="space-y-1.5">
						{#each dashboard.upcoming_tasks.slice(0, 6) as task}
							<div class="flex items-center gap-2 py-1">
								<div class="w-1.5 h-1.5 rounded-full bg-emerald-400 flex-shrink-0"></div>
								<span class="text-xs text-[var(--text-secondary)] flex-1 truncate">{jobLabel(task.task_name)}</span>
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

		<!-- AI Insights (warm gradient card) -->
		{#if insights && !insights.error && insights.summary}
			<div class="relative mb-6 rounded-lg overflow-hidden p-4" style="background: linear-gradient(135deg, rgba(255,183,131,.08), rgba(192,193,255,.05))">
				<!-- Decorative glow orb -->
				<div class="absolute top-0 right-0 w-32 h-32 rounded-full opacity-20 blur-3xl" style="background: radial-gradient(circle, #ffb783, transparent 70%)"></div>
				<div class="relative">
					<div class="flex items-center justify-between mb-3">
						<div class="flex items-center gap-2">
							<Sparkles class="w-4 h-4 text-amber-400" />
							<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">Weekly Insights</h2>
						</div>
						{#if insights.play_count}
							<Badge>{insights.play_count} plays this week</Badge>
						{/if}
					</div>
					<p class="text-sm text-[var(--text-body)] mb-3">{insights.summary}</p>
					{#if insights.highlights?.length}
						<div class="grid grid-cols-1 md:grid-cols-2 gap-2">
							{#each insights.highlights as highlight}
								<div class="flex items-start gap-2 py-1">
									<Sparkles class="w-3 h-3 text-amber-400/60 mt-0.5 shrink-0" />
									<span class="text-xs text-[var(--text-secondary)]">{highlight}</span>
								</div>
							{/each}
						</div>
					{/if}
				</div>
			</div>
		{/if}

		<!-- Row 6: Soulseek P2P + System Health + Version/Scan -->
		<div class="grid grid-cols-1 md:grid-cols-2 gap-4 mb-6">
			{#if slsk}
				<Card padding="p-4">
					<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)] mb-3">Soulseek P2P</h2>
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
							<h2 class="text-xs font-mono font-bold uppercase tracking-wider text-[var(--text-muted)]">System Health</h2>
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

	{/if}
</div>
