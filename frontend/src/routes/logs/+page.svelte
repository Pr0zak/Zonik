<script>
	import ErrorState from '../../components/ui/ErrorState.svelte';
	import { onMount, onDestroy } from 'svelte';
	import { page } from '$app/stores';
	import { api } from '$lib/api.js';
	import { ScrollText, ChevronDown, ChevronRight, RotateCcw, XCircle, Smartphone, Trash2, CheckCircle2, AlertTriangle, Loader2, Clock, Ban, CircleMinus } from 'lucide-svelte';
	import { addToast, activeJobs } from '$lib/stores.js';
	import { formatDateTime, formatSize, jobTypeLabel } from '$lib/utils.js';

	// A download's progress and total are bytes; other jobs count items.
	function progressText(j) {
		if (j?.type === 'download') return `${formatSize(j.progress ?? 0)} of ${formatSize(j.total ?? 0)}`;
		return `${(j?.progress ?? 0).toLocaleString()} of ${(j?.total ?? 0).toLocaleString()}`;
	}
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Segmented from '../../components/ui/Segmented.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import Pagination from '../../components/ui/Pagination.svelte';
	import FilterPills from '../../components/ui/FilterPills.svelte';
	import DataTable from '../../components/ui/DataTable.svelte';

	// --- View mode: 'jobs' or 'app' ---
	let viewMode = $state('jobs');

	// --- Jobs state ---
	let jobs = $state([]);
	let total = $state(0);
	let offset = $state(0);
	let limit = $state(25);
	let loading = $state(true);
	let expandedJob = $state(null);
	let jobDetail = $state(null);
	let retrying = $state(false);
	let categoryFilter = $state('all');
	let unsubJobs;
	let refreshInterval;

	const categories = [
		{ key: 'all', label: 'All' },
		{ key: 'downloads', label: 'Downloads', types: ['download', 'bulk_download'] },
		{ key: 'library', label: 'Library', types: ['library_scan'] },
		{ key: 'analysis', label: 'Analysis', types: ['audio_analysis', 'enrichment'] },
		{ key: 'discovery', label: 'Discovery', types: ['top_charts', 'discover_similar', 'discover_artists'] },
		{ key: 'playlists', label: 'Playlists', types: ['playlist_weekly_top', 'playlist_weekly_discover', 'playlist_favorites'] },
	];

	// --- App logs state ---
	let appLogs = $state([]);
	let appTotal = $state(0);
	let appOffset = $state(0);
	let appLimit = $state(25);
	let appLoading = $state(false);
	let expandedLog = $state(null);
	let logDetail = $state(null);

	let jobsError = $state(false);
	let appError = $state(false);
	async function loadJobs() {
		loading = true;
		jobsError = false;
		try {
			const params = { limit, offset };
			const cat = categories.find(c => c.key === categoryFilter);
			if (cat?.types) params.type = cat.types.join(',');
			const data = await api.getJobs(params);
			jobs = data.items || data;
			total = data.total ?? jobs.length;
		} catch (e) {
			console.error('Failed to load jobs:', e);
			jobsError = true;
		} finally {
			loading = false;
		}
	}

	async function loadAppLogs() {
		appLoading = true;
		appError = false;
		try {
			const data = await api.getAppLogs({ offset: appOffset, limit: appLimit });
			appLogs = data.items || [];
			appTotal = data.total ?? 0;
		} catch (e) {
			console.error('Failed to load app logs:', e);
			appError = true;
		} finally {
			appLoading = false;
		}
	}

	onMount(async () => {
		await loadJobs();

		// Auto-expand job from URL param (?job=<id>)
		const jobParam = new URLSearchParams(window.location.search).get('job');
		if (jobParam) {
			expandedJob = jobParam;
			try { jobDetail = await api.getJob(jobParam); } catch {}
			window.history.replaceState({}, '', '/logs');
		}

		unsubJobs = activeJobs.subscribe(active => {
			if (!active.length) return;
			for (const aj of active) {
				const idx = jobs.findIndex(j => j.id === aj.id);
				if (idx >= 0) {
					jobs[idx] = { ...jobs[idx], ...aj };
				} else if (offset === 0) {
					jobs = [{ ...aj, started_at: new Date().toISOString() }, ...jobs];
				}
			}
		});

		refreshInterval = setInterval(async () => {
			if (viewMode === 'jobs' && offset === 0) {
				try {
					const params = { limit, offset: 0 };
					const cat = categories.find(c => c.key === categoryFilter);
					if (cat?.types) params.type = cat.types.join(',');
					const data = await api.getJobs(params);
					const newJobs = data.items || data;
					const newTotal = data.total ?? newJobs.length;
					if (JSON.stringify(newJobs.map(j => j.id + j.status)) !== JSON.stringify(jobs.map(j => j.id + j.status))) {
						jobs = newJobs;
						total = newTotal;
					}
				} catch {}
			}
		}, 30000);
	});

	onDestroy(() => {
		if (unsubJobs) unsubJobs();
		if (refreshInterval) clearInterval(refreshInterval);
	});

	function switchView(mode) {
		viewMode = mode;
		if (mode === 'app' && !appLogs.length) loadAppLogs();
	}

	function changeCategory(key) {
		categoryFilter = key;
		offset = 0;
		loadJobs();
	}

	function handlePageChange(newOffset, newLimit) {
		offset = newOffset;
		limit = newLimit;
		loadJobs();
	}

	function handleAppPageChange(newOffset, newLimit) {
		appOffset = newOffset;
		appLimit = newLimit;
		loadAppLogs();
	}

	async function toggleExpand(job) {
		if (expandedJob === job.id) {
			expandedJob = null;
			jobDetail = null;
			return;
		}
		expandedJob = job.id;
		try {
			jobDetail = await api.getJob(job.id);
		} catch (e) {
			jobDetail = null;
		}
	}

	async function toggleLogExpand(log) {
		if (expandedLog === log.id) {
			expandedLog = null;
			logDetail = null;
			return;
		}
		expandedLog = log.id;
		try {
			logDetail = await api.getAppLog(log.id);
		} catch (e) {
			logDetail = null;
		}
	}

	async function deleteLog(logId) {
		try {
			await api.deleteAppLog(logId);
			addToast('Log deleted', 'success');
			if (expandedLog === logId) { expandedLog = null; logDetail = null; }
			await loadAppLogs();
		} catch (e) { addToast(`Couldn't delete the log: ${e.message || 'no answer from the server'}`, 'error'); }
	}

	async function cancelJob(jobId) {
		try {
			const result = await api.cancelJob(jobId);
			if (result.error) {
				addToast(result.error, 'error');
			} else {
				addToast('Job cancelled', 'success');
				await loadJobs();
			}
		} catch (e) { addToast(`Couldn't cancel the job: ${e.message || 'no answer from the server'}`, 'error'); }
	}

	async function retryJob(jobId) {
		retrying = true;
		try {
			const result = await api.retryJob(jobId);
			if (result.error) {
				addToast(result.error, 'error');
			} else {
				addToast('Retry job started', 'success');
				expandedJob = null;
				jobDetail = null;
				await loadJobs();
			}
		} catch (e) {
			addToast(`Couldn't retry the job: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			retrying = false;
		}
	}

	// A state is an icon plus a word (DESIGN.md rule 1), coloured only when it means something.
	function statusLook(status) {
		switch (status) {
			case 'completed': case 'downloaded': return { icon: CheckCircle2, cls: 'text-[var(--good)]' };
			case 'failed': return { icon: AlertTriangle, cls: 'text-[var(--crit-ink)]' };
			case 'running': return { icon: Loader2, cls: 'text-[var(--s1)]', spin: true };
			case 'skipped': return { icon: CircleMinus, cls: 'text-[var(--warn-ink)]' };
			case 'cancelled': return { icon: Ban, cls: 'text-[var(--muted)]' };
			default: return { icon: Clock, cls: 'text-[var(--muted)]' };
		}
	}

	function formatJobDuration(start, end) {
		if (!start || !end) return '-';
		const ms = new Date(end) - new Date(start);
		const s = Math.floor(ms / 1000);
		if (s < 60) return `${s}s`;
		return `${Math.floor(s / 60)}m ${s % 60}s`;
	}

</script>

{#snippet jobStatus(status)}
	{@const look = statusLook(status)}
	<span class="inline-flex items-center gap-1.5 text-xs font-semibold whitespace-nowrap {look.cls}">
		<look.icon class="w-3.5 h-3.5 flex-shrink-0 {look.spin ? 'animate-spin' : ''}" />{jobTypeLabel(status)}
	</span>
{/snippet}

{#snippet cancelButton(job)}
	<button onclick={(e) => { e.stopPropagation(); cancelJob(job.id); }}
		class="w-11 h-11 -my-2 grid place-items-center rounded-full text-[var(--muted)] hover:text-[var(--crit-ink)] transition-colors" title="Cancel job" aria-label="Cancel job">
		<XCircle class="w-4 h-4" />
	</button>
{/snippet}

<div class="page-w">
	<!-- The sidebar calls this page Logs; the title matches it in both views. -->
	<PageHeader title="Logs">
		{#snippet actions()}
			{#if viewMode === 'jobs' && $activeJobs.length > 0}
				<!-- One dot plus the word, no pill (rule 1). -->
				<span class="inline-flex items-center gap-1.5 text-sm font-semibold text-[var(--good)]">
					<span class="inline-block w-2 h-2 rounded-full bg-current animate-pulse"></span>Live
				</span>
			{/if}
		{/snippet}
	</PageHeader>

	<!-- Jobs / App logs: the shared segmented control, not a coloured fill. -->
	<Segmented class="mb-4" label="Log type" value={viewMode} onchange={switchView}
		options={[{ value: 'jobs', label: 'Jobs' }, { value: 'app', label: 'App logs', count: appTotal > 0 ? appTotal : null }]} />

	{#if viewMode === 'jobs'}
		<Section source="sched" icon={ScrollText} title="Job history" aside={!loading && total ? `${total.toLocaleString()} jobs` : ''}>
			<!-- Category filters -->
			<FilterPills
				options={categories.map(c => ({ value: c.key, label: c.label, color: 'logs' }))}
				value={categoryFilter}
				onchange={changeCategory}
				class="mb-3 overflow-x-auto pb-1"
			/>

			{#if jobsError && !loading}
				<ErrorState title="Couldn't load the job history" onretry={loadJobs} />
			{:else if loading}
				<Skeleton variant="table-row" count={8} />
			{:else if jobs.length}
				{@const jobColumns = [
					{ key: 'type', label: 'Type' },
					{ key: 'status', label: 'Status', headerClass: 'hidden md:table-cell' },
					{ key: 'progress', label: 'Progress', headerClass: 'hidden md:table-cell' },
					{ key: 'duration', label: 'Duration', headerClass: 'hidden md:table-cell' },
					{ key: 'started_at', label: 'Started', headerClass: 'hidden md:table-cell' },
				]}
				<!-- Below md each row stacks: the job name with its status beside it on top, progress and
				     start time on a muted second line. The other columns show from md up. -->
				<DataTable columns={jobColumns} rows={jobs} rowKey={(j) => j.id} onrowclick={toggleExpand}>
					{#snippet header()}
						<th class="px-3 py-2.5 font-medium text-xs">Type</th>
						<th class="px-3 py-2.5 font-medium text-xs hidden md:table-cell">Status</th>
						<th class="px-3 py-2.5 font-medium text-xs hidden md:table-cell">Progress</th>
						<th class="px-3 py-2.5 font-medium text-xs hidden md:table-cell">Duration</th>
						<th class="px-3 py-2.5 font-medium text-xs hidden md:table-cell">Started</th>
					{/snippet}
					{#snippet row(job)}
						<td class="px-3 py-3">
							<div class="flex items-center gap-2.5">
								{#if expandedJob === job.id}
									<ChevronDown class="w-3.5 h-3.5 text-[var(--muted)] flex-shrink-0" />
								{:else}
									<ChevronRight class="w-3.5 h-3.5 text-[var(--muted)] flex-shrink-0" />
								{/if}
								<div class="min-w-0 flex-1">
									<!-- Friendly name only; the raw snake_case type chip is gone. -->
									<div class="flex items-center gap-x-3 gap-y-0.5 flex-wrap">
										<p class="font-semibold text-sm text-[var(--ink)]">{jobTypeLabel(job.type)}</p>
										<span class="md:hidden">{@render jobStatus(job.status)}</span>
									</div>
									{#if job.description}
										<p class="text-xs text-[var(--muted)] truncate max-w-xs mt-0.5">{job.description}</p>
									{/if}
									<p class="text-xs text-[var(--muted)] tabular-nums md:hidden">
										{#if job.total}{progressText(job)}{job.started_at ? ', ' : ''}{/if}{job.started_at ? `started ${formatDateTime(job.started_at)}` : ''}
									</p>
								</div>
								{#if job.status === 'running'}<span class="md:hidden">{@render cancelButton(job)}</span>{/if}
							</div>
						</td>
						<td class="px-3 py-3 hidden md:table-cell">
							<div class="flex items-center gap-1">
								{@render jobStatus(job.status)}
								{#if job.status === 'running'}{@render cancelButton(job)}{/if}
							</div>
						</td>
						<td class="px-3 py-3 text-[var(--ink-2)] tabular-nums text-xs whitespace-nowrap hidden md:table-cell">
							{#if job.total}
								{progressText(job)}
							{:else}
								-
							{/if}
						</td>
						<td class="px-3 py-3 text-[var(--muted)] tabular-nums text-xs whitespace-nowrap hidden md:table-cell">
							{formatJobDuration(job.started_at, job.finished_at)}
						</td>
						<td class="px-3 py-3 text-[var(--muted)] text-xs tabular-nums whitespace-nowrap hidden md:table-cell">
							{job.started_at ? formatDateTime(job.started_at) : '-'}
						</td>
					{/snippet}
					{#snippet expandRow(job)}
						{#if expandedJob === job.id && jobDetail}
							<tr>
								<td colspan="5" class="px-3 py-3 bg-[var(--surface-2)]">
									<div class="space-y-2 text-xs animate-fade-slide-in">
										<div class="grid grid-cols-2 sm:grid-cols-4 gap-2">
											<div class="bg-[var(--plane)] p-2 rounded-md">
												<span class="text-[var(--muted)] text-xs">Job ID</span>
												<p class="text-[var(--ink-2)] font-code text-xs truncate">{jobDetail.id}</p>
											</div>
											<div class="bg-[var(--plane)] p-2 rounded-md">
												<span class="text-[var(--muted)] text-xs">Progress</span>
												<p class="text-[var(--ink-2)] tabular-nums font-bold">{progressText(jobDetail)}</p>
											</div>
											{#if jobDetail.started_at}
												<div class="bg-[var(--plane)] p-2 rounded-md">
													<span class="text-[var(--muted)] text-xs">Started</span>
													<p class="text-[var(--ink-2)] tabular-nums text-xs">{formatDateTime(jobDetail.started_at)}</p>
												</div>
											{/if}
											{#if jobDetail.finished_at}
												<div class="bg-[var(--plane)] p-2 rounded-md">
													<span class="text-[var(--muted)] text-xs">Finished</span>
													<p class="text-[var(--ink-2)] tabular-nums text-xs">{formatDateTime(jobDetail.finished_at)}</p>
												</div>
											{/if}
										</div>

										{#if jobDetail.result}
											{@const parsed = (() => { try { return JSON.parse(jobDetail.result); } catch { return null; } })()}
											<div>
												<span class="text-[var(--muted)]">Result</span>
												{#if parsed && typeof parsed === 'object' && !parsed.error}
													<div class="mt-1 grid grid-cols-2 sm:grid-cols-4 gap-2">
														{#each Object.entries(parsed) as [key, value]}
															<div class="bg-[var(--plane)] p-2 rounded-md">
																<span class="text-[var(--muted)] text-xs">{key}</span>
																<p class="text-[var(--ink-2)] tabular-nums font-bold break-words">{typeof value === 'number' ? value.toLocaleString() : value}</p>
															</div>
														{/each}
													</div>
												{:else}
													<pre class="mt-1 bg-[var(--plane)] text-[var(--ink-2)] p-3 rounded-md overflow-x-auto font-code">{jobDetail.result}</pre>
												{/if}
											</div>
										{:else if !jobDetail.tracks}
											<p class="text-[var(--muted)] italic">No result data — job may have been interrupted by a restart.</p>
										{/if}
										{#if jobDetail.tracks}
											{@const trackList = (() => { try { return JSON.parse(jobDetail.tracks); } catch { return null; } })()}
											<div>
												<span class="text-[var(--muted)]">Tracks</span>
												{#if Array.isArray(trackList)}
													<div class="mt-1 space-y-1 max-h-48 overflow-y-auto">
														{#each trackList as t}
															<div class="flex items-center gap-2 bg-[var(--plane)] px-2 py-1.5 rounded-md flex-wrap">
																{@render jobStatus(t.status)}
																<span class="text-[var(--ink-2)] truncate">{t.artist} — {t.track}</span>
																{#if t.username}
																	<span class="text-[var(--muted)] text-xs">from {t.username}</span>
																{/if}
																{#if t.error}
																	<span class="text-[var(--crit-ink)] text-xs ml-auto" title={t.error}>{t.error}</span>
																{:else if t.reason}
																	<span class="text-[var(--warn-ink)] text-xs ml-auto">{t.reason}</span>
																{/if}
															</div>
														{/each}
													</div>
												{:else}
													<pre class="mt-1 bg-[var(--plane)] text-[var(--ink-2)] p-3 rounded-md overflow-x-auto max-h-48 overflow-y-auto font-code">{jobDetail.tracks}</pre>
												{/if}
											</div>
										{/if}
										{#if job.status === 'failed' && (job.type === 'download' || job.type === 'bulk_download')}
											<div class="pt-2">
												<Button variant="primary" size="sm" loading={retrying} onclick={() => retryJob(job.id)}>
													<RotateCcw class="w-3.5 h-3.5" />
													Retry failed tracks
												</Button>
											</div>
										{/if}
									</div>
								</td>
							</tr>
						{/if}
					{/snippet}
				</DataTable>
			{:else}
				<EmptyState
					title="No job history yet"
					description="Jobs appear here when you scan your library, download tracks or run analysis."
				>
					{#snippet icon()}<ScrollText class="w-10 h-10" />{/snippet}
					{#snippet action()}<a href="/schedule" class="text-sm font-medium text-[var(--ink-2)] hover:text-[var(--ink)] underline underline-offset-2">Open Schedule</a>{/snippet}
				</EmptyState>
			{/if}
		</Section>

		<Pagination {total} {offset} {limit} onchange={handlePageChange} />

	{:else}
		<!-- App Logs view: sent up by the phone app to the server, so it sits under the server source. -->
		<Section source="sys" icon={Smartphone} title="App logs" aside={!appLoading && appTotal ? `${appTotal.toLocaleString()} logs` : ''}>
			{#if appError && !appLoading}
				<ErrorState title="Couldn't load the app logs" onretry={loadAppLogs} />
			{:else if appLoading}
				<Skeleton variant="table-row" count={5} />
			{:else if appLogs.length}
				{@const appLogColumns = [
					{ key: 'device', label: 'Device' },
					{ key: 'version', label: 'Version', headerClass: 'hidden md:table-cell' },
					{ key: 'user', label: 'User', headerClass: 'hidden md:table-cell' },
					{ key: 'size', label: 'Size', headerClass: 'hidden md:table-cell' },
					{ key: 'received', label: 'Received', headerClass: 'hidden md:table-cell' },
					{ key: 'actions', label: '' },
				]}
				<DataTable columns={appLogColumns} rows={appLogs} rowKey={(l) => l.id} onrowclick={toggleLogExpand}>
					{#snippet header()}
						<th class="px-3 py-2.5 font-medium text-xs">Device</th>
						<th class="px-3 py-2.5 font-medium text-xs hidden md:table-cell">Version</th>
						<th class="px-3 py-2.5 font-medium text-xs hidden md:table-cell">User</th>
						<th class="px-3 py-2.5 font-medium text-xs hidden md:table-cell">Size</th>
						<th class="px-3 py-2.5 font-medium text-xs hidden md:table-cell">Received</th>
						<th class="px-3 py-2.5 font-medium text-xs w-12"></th>
					{/snippet}
					{#snippet row(log)}
						<td class="px-3 py-3">
							<div class="flex items-center gap-2">
								{#if expandedLog === log.id}
									<ChevronDown class="w-3.5 h-3.5 text-[var(--muted)] flex-shrink-0" />
								{:else}
									<ChevronRight class="w-3.5 h-3.5 text-[var(--muted)] flex-shrink-0" />
								{/if}
								<div class="min-w-0">
									<p class="font-semibold text-[var(--ink)] truncate">{log.device}</p>
									<p class="text-xs text-[var(--muted)] tabular-nums md:hidden">
										v{log.app_version}{log.username ? `, ${log.username}` : ''}{log.created_at ? `, received ${formatDateTime(log.created_at)}` : ''}
									</p>
								</div>
							</div>
						</td>
						<td class="px-3 py-3 text-[var(--ink-2)] text-xs tabular-nums hidden md:table-cell">
							{log.app_version}
						</td>
						<td class="px-3 py-3 text-[var(--ink-2)] text-xs hidden md:table-cell">
							{log.username || '-'}
						</td>
						<td class="px-3 py-3 text-[var(--muted)] tabular-nums text-xs whitespace-nowrap hidden md:table-cell">
							{formatSize(log.log_size)}
						</td>
						<td class="px-3 py-3 text-[var(--muted)] text-xs tabular-nums whitespace-nowrap hidden md:table-cell">
							{log.created_at ? formatDateTime(log.created_at) : '-'}
						</td>
						<td class="px-1 py-1">
							<button onclick={(e) => { e.stopPropagation(); deleteLog(log.id); }}
								class="w-11 h-11 grid place-items-center rounded-full text-[var(--muted)] hover:text-[var(--crit-ink)] transition-colors" title="Delete log" aria-label="Delete log">
								<Trash2 class="w-3.5 h-3.5" />
							</button>
						</td>
					{/snippet}
					{#snippet expandRow(log)}
						{#if expandedLog === log.id && logDetail}
							<tr>
								<td colspan="6" class="px-3 py-3 bg-[var(--surface-2)]">
									<div class="space-y-2 text-xs animate-fade-slide-in">
										<div class="grid grid-cols-2 sm:grid-cols-4 gap-2">
											<div class="bg-[var(--plane)] p-2 rounded-md">
												<span class="text-[var(--muted)] text-xs">Device</span>
												<p class="text-[var(--ink-2)] text-xs">{logDetail.device}</p>
											</div>
											<div class="bg-[var(--plane)] p-2 rounded-md">
												<span class="text-[var(--muted)] text-xs">App version</span>
												<p class="text-[var(--ink-2)] tabular-nums font-bold">{logDetail.app_version}</p>
											</div>
											<div class="bg-[var(--plane)] p-2 rounded-md">
												<span class="text-[var(--muted)] text-xs">Timestamp</span>
												<p class="text-[var(--ink-2)] tabular-nums text-xs">{formatDateTime(logDetail.timestamp)}</p>
											</div>
											{#if logDetail.username}
												<div class="bg-[var(--plane)] p-2 rounded-md">
													<span class="text-[var(--muted)] text-xs">User</span>
													<p class="text-[var(--ink-2)]">{logDetail.username}</p>
												</div>
											{/if}
										</div>
										<div>
											<span class="text-[var(--muted)]">Log output</span>
											<pre class="mt-1 bg-[var(--plane)] text-[var(--ink-2)] p-3 rounded-md overflow-x-auto max-h-96 overflow-y-auto font-code text-xs whitespace-pre-wrap break-all">{logDetail.logs}</pre>
										</div>
									</div>
								</td>
							</tr>
						{/if}
					{/snippet}
				</DataTable>
			{:else}
				<EmptyState
					title="No app logs yet"
					description="Logs sent from the Zonik phone app appear here."
				>
					{#snippet icon()}<Smartphone class="w-10 h-10" />{/snippet}
				</EmptyState>
			{/if}
		</Section>

		<Pagination total={appTotal} offset={appOffset} limit={appLimit} onchange={handleAppPageChange} />
	{/if}
</div>

