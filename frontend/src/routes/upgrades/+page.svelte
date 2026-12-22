<script>
	import { onMount } from 'svelte';
	import { addToast, confirmAction } from '$lib/stores.js';
	import { jobTypeLabel, formatSize } from '$lib/utils.js';
	import { api } from '$lib/api.js';
	import FormatBadge from '../../components/ui/FormatBadge.svelte';
	import {
		ArrowUpCircle, Search, Play, SkipForward, RotateCcw, Trash2,
		Loader2, ArrowRight
	} from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import ScheduleLink from '../../components/ui/ScheduleLink.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import Pagination from '../../components/ui/Pagination.svelte';
	import Section from '../../components/ui/Section.svelte';
	import FilterPills from '../../components/ui/FilterPills.svelte';
	import DataTable from '../../components/ui/DataTable.svelte';
	import Toolbar from '../../components/ui/Toolbar.svelte';
	import Badge from '../../components/ui/Badge.svelte';

	let stats = $state(null);
	let scanning = $state(false);

	let upgrades = $state([]);
	let total = $state(0);
	let loading = $state(true);
	let activeFilter = $state(null);
	let activeReason = $state(null);
	let sortCol = $state('created_at');
	let sortOrder = $state('desc');
	let offset = $state(0);
	let perPage = $state(25);
	let starting = $state(false);
	let selected = $state(new Set());

	const reasonLabels = {
		low_bitrate: 'Low bitrate',
		lossy_to_lossless: 'Lossy → lossless',
		opus_to_flac: 'Opus → FLAC',
		all_lossy: 'All lossy',
	};

	const statusVariants = {
		pending: 'default',
		queued: 'info',
		downloading: 'info',
		completed: 'success',
		failed: 'error',
		skipped: 'warning',
	};

	// The completed upgrades' net size change, said once as a sentence (the number strip that
	// carried it is gone, DESIGN.md rule 5; the counts live in the status chips).
	const sizeSentence = $derived.by(() => {
		const d = stats?.size_delta;
		if (!d || !stats?.completed) return '';
		const n = stats.completed.toLocaleString();
		return d > 0
			? `${n} completed upgrades added ${formatSize(d)} to the library.`
			: `${n} completed upgrades freed ${formatSize(-d)}.`;
	});

	const statusOptions = $derived([
		{ value: null, label: 'All', color: 'upgrades', count: stats?.total },
		{ value: 'pending', label: 'Pending', color: 'upgrades', count: stats?.pending },
		{ value: 'queued', label: 'Queued', color: 'upgrades', count: stats?.queued },
		{ value: 'downloading', label: 'Downloading', color: 'upgrades', count: stats?.downloading },
		{ value: 'completed', label: 'Completed', color: 'upgrades', count: stats?.completed },
		{ value: 'failed', label: 'Failed', color: 'upgrades', count: stats?.failed },
		{ value: 'skipped', label: 'Skipped', color: 'upgrades', count: stats?.skipped },
	// Empty states are hidden (a zero count needs no chip); seven pills wrapped onto a
	// second line. The active filter always stays visible.
	].filter(o => o.value === null || o.value === activeFilter || (o.count || 0) > 0));

	const reasonOptions = [
		{ value: null, label: 'All reasons', color: 'upgrades' },
		{ value: 'low_bitrate', label: 'Low bitrate', color: 'upgrades' },
		{ value: 'lossy_to_lossless', label: 'Lossy → lossless', color: 'upgrades' },
		{ value: 'opus_to_flac', label: 'Opus → FLAC', color: 'upgrades' },
		{ value: 'all_lossy', label: 'All lossy', color: 'upgrades' },
	];

	let allPendingSelected = $derived.by(() => {
		const pending = upgrades.filter(u => u.status === 'pending');
		return pending.length > 0 && pending.every(u => selected.has(u.id));
	});

	async function loadStats() {
		try { stats = await api.getUpgradeStats(); } catch { /* ignore */ }
	}

	async function loadUpgrades() {
		loading = true;
		try {
			const params = { offset, limit: perPage, sort: sortCol, order: sortOrder };
			if (activeFilter) params.status = activeFilter;
			if (activeReason) params.reason = activeReason;
			const data = await api.getUpgrades(params);
			upgrades = data.items;
			total = data.total;
		} catch (e) {
			addToast(`Couldn't load the upgrades: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			loading = false;
		}
	}

	async function scanLibrary() {
		scanning = true;
		try {
			const result = await api.scanUpgrades({ modes: ['low_bitrate', 'all_lossy'], max_bitrate: 256, limit: 500 });
			addToast(`Found ${result.created} tracks to upgrade`, 'success');
			await loadStats();
			await loadUpgrades();
		} catch (e) {
			addToast(`Couldn't look for upgrades: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			scanning = false;
		}
	}

	async function startAll() {
		const n = stats?.pending || 0;
		if (!(await confirmAction({
			title: `Start ${n.toLocaleString()} upgrade${n !== 1 ? 's' : ''}?`,
			body: 'Every pending upgrade is searched for and downloaded, including the ones the current filter hides. Each better copy replaces the file in the library.',
			confirm: 'Start all', danger: false,
		}))) return;
		starting = true;
		try {
			const result = await api.startUpgrades({});
			addToast(`Started ${result.started} upgrades`, 'success');
			await loadStats();
			await loadUpgrades();
		} catch (e) {
			addToast(`Couldn't start the upgrades: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			starting = false;
		}
	}

	async function startSelected() {
		if (!selected.size) return;
		starting = true;
		try {
			const result = await api.startUpgrades({ ids: [...selected] });
			addToast(`Started ${result.started} upgrades`, 'success');
			selected = new Set();
			await loadStats();
			await loadUpgrades();
		} catch (e) {
			addToast(`Couldn't start the upgrades: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			starting = false;
		}
	}

	async function skipUpgrade(id) {
		try {
			await api.skipUpgrade(id);
			await loadStats();
			await loadUpgrades();
		} catch (e) {
			addToast(`Couldn't skip the upgrade: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	async function retryUpgrade(id) {
		try {
			await api.retryUpgrade(id);
			await loadStats();
			await loadUpgrades();
		} catch (e) {
			addToast(`Couldn't retry the upgrade: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	async function clearByStatus(status) {
		const n = stats?.[status] || 0;
		if (!(await confirmAction({
			title: `Clear ${n.toLocaleString()} ${status} upgrade${n !== 1 ? 's' : ''}?`,
			body: 'They are removed from this list. Music files are not touched.'
				+ (status === 'failed' ? ' Their failed attempts are forgotten, so the next scan can try these tracks again.' : ''),
			confirm: `Clear ${status}`,
		}))) return;
		try {
			const result = await api.clearUpgrades(status);
			addToast(`Cleared ${result.deleted} ${status} upgrades`, 'success');
			await loadStats();
			await loadUpgrades();
		} catch (e) {
			addToast(`Couldn't clear the upgrades: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	function setFilter(f) {
		activeFilter = f;
		offset = 0;
		selected = new Set();
		loadUpgrades();
	}

	function setReason(r) {
		activeReason = r;
		offset = 0;
		selected = new Set();
		loadUpgrades();
	}

	function handleSort(key, dir) {
		if (key === null) {
			sortCol = 'created_at';
			sortOrder = 'desc';
		} else {
			sortCol = key;
			sortOrder = dir;
		}
		offset = 0;
		loadUpgrades();
	}

	function handlePageChange(newOffset, newLimit) {
		offset = newOffset;
		perPage = newLimit;
		selected = new Set();
		loadUpgrades();
	}

	function toggleSelect(id) {
		const s = new Set(selected);
		if (s.has(id)) s.delete(id);
		else s.add(id);
		selected = s;
	}

	function toggleSelectAll() {
		const pending = upgrades.filter(u => u.status === 'pending').map(u => u.id);
		if (pending.every(id => selected.has(id))) {
			const s = new Set(selected);
			pending.forEach(id => s.delete(id));
			selected = s;
		} else {
			selected = new Set([...selected, ...pending]);
		}
	}

	function formatBitrate(bps) {
		if (!bps) return '—';
		return Math.round(bps / 1000) + 'k';
	}

	onMount(() => {
		// Deep link from the dashboard, e.g. /upgrades?status=failed
		const wantStatus = new URLSearchParams(window.location.search).get('status');
		if (wantStatus) activeFilter = wantStatus;
		loadStats();
		loadUpgrades();
	});
</script>

<div class="page-w space-y-6">
	<PageHeader title="Upgrades" icon={ArrowUpCircle} color="var(--color-upgrades)" />
	<ScheduleLink tasks={['upgrade_scan']} anchor="library" class="mb-4" />

	<Section source="slsk" icon={ArrowUpCircle} title="Upgrades"
		aside={stats ? `${(stats.total ?? 0).toLocaleString()} tracks` : ''}>
	{#if sizeSentence}
		<p class="text-sm text-[var(--muted)] tabular-nums">{sizeSentence}</p>
	{/if}
	<!-- Still sticky, painted in the section's surface so it doesn't band across the card. -->
	<Toolbar class="!mt-0 !bg-[var(--surface)]">
		{#snippet row1Left()}
			<FilterPills options={statusOptions} value={activeFilter} onchange={setFilter} variant="outline" />
		{/snippet}
		{#snippet row1Right()}
			<FilterPills options={reasonOptions} value={activeReason} onchange={setReason} variant="outline" />
		{/snippet}
		{#snippet row2Left()}
			<span class="text-[var(--ink-2)] font-medium tabular-nums">{selected.size} selected</span>
		{/snippet}
		{#snippet row2Right()}
			<Button variant="secondary" size="sm" onclick={scanLibrary} disabled={scanning} loading={scanning}>
				<Search class="w-3.5 h-3.5" />
				Find upgrades
			</Button>
			<Button variant="primary" size="sm" onclick={startAll} disabled={starting || !stats?.pending} loading={starting}>
				<Play class="w-3.5 h-3.5" />
				Start all
			</Button>
			{#if selected.size > 0}
				<Button variant="secondary" size="sm" onclick={startSelected} disabled={starting}>
					<Play class="w-3.5 h-3.5" />
					Start selected ({selected.size})
				</Button>
			{/if}
			{#if stats?.failed}
				<Button variant="ghost" size="sm" onclick={() => clearByStatus('failed')}>
					<Trash2 class="w-3.5 h-3.5" /> Clear failed
				</Button>
			{/if}
			{#if stats?.completed}
				<Button variant="ghost" size="sm" onclick={() => clearByStatus('completed')}>
					<Trash2 class="w-3.5 h-3.5" /> Clear completed
				</Button>
			{/if}
			{#if stats?.skipped}
				<Button variant="ghost" size="sm" onclick={() => clearByStatus('skipped')}>
					<Trash2 class="w-3.5 h-3.5" /> Clear skipped
				</Button>
			{/if}
		{/snippet}
	</Toolbar>

	{#if loading}
		<Skeleton variant="table-row" count={5} />
	{:else if upgrades.length === 0 && !activeFilter && !activeReason}
		<EmptyState title="No upgrades found" description="Look through your library for tracks that a better copy could replace.">
			{#snippet icon()}<ArrowUpCircle class="w-12 h-12" />{/snippet}
			{#snippet action()}
				<Button variant="secondary" size="sm" onclick={scanLibrary} disabled={scanning} loading={scanning}>
					<Search class="w-3.5 h-3.5" /> Find upgrades
				</Button>
			{/snippet}
		</EmptyState>
	{:else}
		{@const tableColumns = [
			{ key: '__select', label: '', width: '32px' },
			{ key: 'created_at', label: 'Track', sortable: true },
			{ key: 'original_format', label: 'Current', sortable: true },
			{ key: '__result', label: 'Result', headerClass: 'hidden md:table-cell' },
			{ key: 'status', label: 'Status', sortable: true },
			{ key: 'reason', label: 'Reason', sortable: true, headerClass: 'hidden lg:table-cell' },
			{ key: 'attempts', label: 'Tries', sortable: true, align: 'center', headerClass: 'hidden sm:table-cell' },
			{ key: '__actions', label: 'Actions', align: 'right' },
		]}
		<!-- Desktop: the table. Below md, stacked rows (further down) so titles are not cut
		     to a few letters. -->
		<DataTable
			class="hidden md:block"
			columns={tableColumns}
			rows={upgrades}
			sortKey={sortCol}
			sortDir={sortOrder}
			onsort={handleSort}>
			{#snippet header()}
				<th class="px-3 py-2.5 w-8">
					<input type="checkbox" onchange={toggleSelectAll} aria-label="Select all pending upgrades"
						checked={allPendingSelected}
						class="rounded accent-emerald-500" />
				</th>
				{#each tableColumns.slice(1) as col}
					<th class="px-3 py-2.5 font-medium text-xs whitespace-nowrap {col.align === 'right' ? 'text-right' : col.align === 'center' ? 'text-center' : 'text-left'} {col.headerClass || ''}">
						{#if col.sortable}
							<button onclick={() => {
								if (sortCol === col.key) {
									if (sortOrder === 'asc') handleSort(col.key, 'desc');
									else if (sortOrder === 'desc') handleSort(null, null);
									else handleSort(col.key, 'asc');
								} else handleSort(col.key, 'asc');
							}} class="hover:text-[var(--text-primary)] transition-colors">
								{col.label}{sortCol === col.key ? (sortOrder === 'asc' ? ' ↑' : ' ↓') : ''}
							</button>
						{:else}
							{col.label}
						{/if}
					</th>
				{/each}
			{/snippet}
			{#snippet row(u)}
				<td class="px-3 py-2">
					{#if u.status === 'pending'}
						<input type="checkbox" checked={selected.has(u.id)} onchange={() => toggleSelect(u.id)} aria-label="Select {u.title || 'this track'}"
							class="rounded accent-emerald-500" />
					{/if}
				</td>
				<!-- max-w-0 + w-full lets the title truncate; long titles used to push the
				     Tries and Actions columns off the right edge. -->
				<td class="px-3 py-2 max-w-0 w-full">
					<div class="flex items-center gap-3 min-w-0">
						<div class="relative w-8 h-8 rounded-md overflow-hidden flex-shrink-0 bg-[var(--surface-container-high)] flex items-center justify-center ghost-border">
							<ArrowUpCircle class="w-3.5 h-3.5 text-[var(--color-upgrades)]/50" />
							{#if u.album_id}
								<img src="/rest/getCoverArt?id={u.album_id}&size=40" alt=""
									class="absolute inset-0 w-full h-full object-cover"
									onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
							{/if}
						</div>
						<div class="min-w-0">
							<p class="text-[var(--text-primary)] font-medium truncate">{u.title || 'Unknown'}</p>
							<p class="text-xs text-[var(--text-muted)] truncate">{u.artist || 'Unknown'}</p>
						</div>
					</div>
				</td>
				<td class="px-3 py-2">
					<div class="flex items-center gap-2">
						<FormatBadge format={u.original_format} />
						<span class="text-xs text-[var(--muted)] tabular-nums">{formatBitrate(u.original_bitrate)}</span>
					</div>
				</td>
				<td class="px-3 py-2 hidden md:table-cell">
					{#if u.status === 'completed' && u.upgraded_format}
						<div class="flex items-center gap-2">
							<ArrowRight class="w-3 h-3 text-emerald-400" />
							<FormatBadge format={u.upgraded_format} />
							<span class="text-xs text-[var(--text-muted)]">{formatBitrate(u.upgraded_bitrate)}</span>
						</div>
					{:else if u.error_message}
						<span class="text-xs text-red-400 truncate max-w-[200px] block" title={u.error_message}>{u.error_message}</span>
					{:else}
						<span class="text-xs text-[var(--text-disabled)]">—</span>
					{/if}
				</td>
				<td class="px-3 py-2 whitespace-nowrap">
					<Badge variant={statusVariants[u.status] || 'default'}>{jobTypeLabel(u.status)}</Badge>
					{#if u.status === 'downloading'}
						<Loader2 class="w-3 h-3 text-indigo-400 animate-spin inline ml-1" />
					{/if}
				</td>
				<td class="px-3 py-2 hidden lg:table-cell whitespace-nowrap">
					<span class="text-xs text-[var(--muted)]">{reasonLabels[u.reason] || u.reason}</span>
				</td>
				<td class="px-3 py-2 text-center hidden sm:table-cell">
					<span class="text-xs text-[var(--muted)] tabular-nums">{u.attempts}/{u.max_attempts}</span>
				</td>
				<td class="px-3 py-2 text-right">
					<div class="flex items-center gap-1 justify-end">
						{#if u.status === 'pending'}
							<button onclick={() => skipUpgrade(u.id)} class="p-2 min-w-[44px] min-h-[44px] flex items-center justify-center text-[var(--text-muted)] hover:text-amber-400 transition-colors" title="Skip" aria-label="Skip this upgrade">
								<SkipForward class="w-4 h-4" />
							</button>
						{:else if u.status === 'failed'}
							<button onclick={() => retryUpgrade(u.id)} class="p-2 min-w-[44px] min-h-[44px] flex items-center justify-center text-[var(--text-muted)] hover:text-blue-400 transition-colors" title="Retry" aria-label="Retry this upgrade">
								<RotateCcw class="w-4 h-4" />
							</button>
						{/if}
					</div>
				</td>
			{/snippet}
		</DataTable>

		<!-- Phone: one stacked row per upgrade. Title and artist on top, formats, status and
		     reason on a muted line, the checkbox at the left and Skip or Retry at the right. -->
		<div class="md:hidden">
			{#if upgrades.some(u => u.status === 'pending')}
				<label class="zrow text-sm text-[var(--ink-2)]">
					<input type="checkbox" onchange={toggleSelectAll} checked={allPendingSelected}
						class="rounded accent-emerald-500 w-5 h-5" />
					Select all pending
				</label>
			{/if}
			{#each upgrades as u (u.id)}
				<div class="zrow">
					{#if u.status === 'pending'}
						<input type="checkbox" checked={selected.has(u.id)} onchange={() => toggleSelect(u.id)} aria-label="Select {u.title || 'this track'}"
							class="rounded accent-emerald-500 w-5 h-5 flex-shrink-0" />
					{/if}
					<div class="relative w-10 h-10 rounded-md overflow-hidden flex-shrink-0 bg-[var(--surface-2)] flex items-center justify-center">
						<ArrowUpCircle class="w-4 h-4 text-[var(--muted)]" />
						{#if u.album_id}
							<img src="/rest/getCoverArt?id={u.album_id}&size=40" alt=""
								class="absolute inset-0 w-full h-full object-cover"
								onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
						{/if}
					</div>
					<div class="flex-1 min-w-0">
						<p class="text-[15px] font-semibold text-[var(--ink)] truncate">{u.title || 'Unknown'}</p>
						<p class="text-xs text-[var(--muted)] truncate">{u.artist || 'Unknown'}</p>
						<div class="flex items-center gap-x-2 gap-y-0.5 flex-wrap text-xs text-[var(--muted)] tabular-nums mt-0.5">
							<FormatBadge format={u.original_format} />
							<span>{formatBitrate(u.original_bitrate)}</span>
							{#if u.status === 'completed' && u.upgraded_format}
								<ArrowRight class="w-3 h-3 text-[var(--good)]" />
								<FormatBadge format={u.upgraded_format} />
								<span>{formatBitrate(u.upgraded_bitrate)}</span>
							{/if}
							<Badge variant={statusVariants[u.status] || 'default'} size="sm">{jobTypeLabel(u.status)}</Badge>
							{#if u.status === 'downloading'}<Loader2 class="w-3 h-3 text-[var(--s1)] animate-spin" />{/if}
							<span class="whitespace-nowrap">{reasonLabels[u.reason] || u.reason}</span>
						</div>
						{#if u.error_message}
							<p class="text-xs text-[var(--crit-ink)] break-words mt-0.5">{u.error_message}</p>
						{/if}
					</div>
					{#if u.status === 'pending'}
						<button onclick={() => skipUpgrade(u.id)} class="min-w-[44px] min-h-[44px] flex items-center justify-center text-[var(--muted)] hover:text-amber-400 transition-colors flex-shrink-0" title="Skip" aria-label="Skip this upgrade">
							<SkipForward class="w-4 h-4" />
						</button>
					{:else if u.status === 'failed'}
						<button onclick={() => retryUpgrade(u.id)} class="min-w-[44px] min-h-[44px] flex items-center justify-center text-[var(--muted)] hover:text-blue-400 transition-colors flex-shrink-0" title="Retry" aria-label="Retry this upgrade">
							<RotateCcw class="w-4 h-4" />
						</button>
					{/if}
				</div>
			{/each}
		</div>

		<Pagination {total} {offset} limit={perPage} onchange={handlePageChange} />
	{/if}
	</Section>
</div>
