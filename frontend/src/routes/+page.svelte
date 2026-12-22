<script>
	/**
	 * Dashboard, layout A (chosen 2026-12-01): sections tinted by where their data comes from.
	 * Needs you first (never more optimistic than the system), then Soulseek, the scheduler and
	 * the library. Phone: one column. Desktop: two columns.
	 */
	import { onMount, onDestroy, tick } from 'svelte';
	import { currentUser, isAdmin } from '$lib/auth.js';
	import { api } from '$lib/api.js';
	import { formatSize, formatRelativeTime, formatCountdown, formatWhen, coverUrl, realVersion, soulseekState } from '$lib/utils.js';
	import { activeTransfers, addToast } from '$lib/stores.js';
	import {
		RefreshCw, ChevronDown, Download, CalendarClock, Library, Disc3, Clock, CheckCircle2,
		TriangleAlert, Loader2, Music, Share2, ArrowUpCircle, Copy, Users,
	} from 'lucide-svelte';
	import AttentionList from '../components/AttentionList.svelte';
	import Section from '../components/ui/Section.svelte';

	let stats = $state(null);
	let health = $state(null);
	let version = $state(null);
	let lastScan = $state(undefined); // undefined while loading, null when there is none
	let slsk = $state(null);
	let dashboard = $state(null);
	let jobs = $state(null);
	let loading = $state(true);
	let loadFailed = $state(false);
	let transfers = $state([]);
	let showRunMenu = $state(false);

	let admin = $derived(isAdmin($currentUser));

	const unsubTransfers = activeTransfers.subscribe(v => { transfers = v; });
	onDestroy(unsubTransfers);

	// Next up: the enabled tasks soonest first, by the same next-run rule as the Schedule page.
	let nextUp = $derived((dashboard?.upcoming_tasks || [])
		.filter(t => t.next_run)
		.sort((a, b) => a.next_run.localeCompare(b.next_run))
		.slice(0, 4));
	// With the task queue (Redis) down nothing scheduled can run, so Next up must not count down as if it would.
	let queueDown = $derived(health?.services?.redis?.status === 'error');
	let ran24 = $derived(jobs ? { total: jobs.total_24h ?? 0, failed: jobs.status_counts?.failed ?? 0 } : null);

	let storage = $derived.by(() => {
		const s = dashboard?.storage;
		if (!s?.by_format?.length) return null;
		const total = Math.max(s.total_size, 1);
		return s.by_format.filter(f => f.size / total > 0.005).map(f => ({ ...f, pct: (f.size / total) * 100 }));
	});
	// Format shares on the library tint: lossless formats in the library ink, lossy greyed.
	const LOSSLESS = new Set(['flac', 'wav', 'alac', 'aiff']);

	function transferPct(t) {
		return t.total_bytes ? Math.min(100, Math.round((t.received_bytes / t.total_bytes) * 100)) : (t.progress || 0);
	}
	function eta(s) {
		if (!s) return '';
		return s < 60 ? `${s} s left` : s < 3600 ? `${Math.round(s / 60)} min left` : `${Math.round(s / 3600)} h left`;
	}

	// Quick actions. Names match the Schedule page, so a task is called the same everywhere.
	async function startTask(url, label, body = null) {
		try {
			const res = await fetch(url, { method: 'POST', ...(body ? { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) } : {}) });
			if (!res.ok) throw new Error(res.status === 403 ? 'needs an admin' : `server answered ${res.status}`);
			addToast(`${label} started`, 'success');
		} catch (e) {
			addToast(`Couldn't start ${label}: ${e.message || 'no answer from the server'}`, 'error');
		}
	}
	async function quickScan() {
		try {
			await api.scanLibrary();
			addToast('Library scan started', 'success');
		} catch (e) { addToast(`Couldn't start the library scan: ${e.message || 'no answer from the server'}`, 'error'); }
	}
	const RUN_TASKS = [
		{ label: 'Recommendation refresh', hint: 'Score new music against your taste', run: () => startTask('/api/recommendations/refresh', 'Recommendation refresh', { limit: 100 }) },
		{ label: 'Top charts sync', hint: "Chart tracks you don't have yet", run: () => startTask('/api/schedule/top_charts/run', 'Top charts sync') },
		{ label: 'Audio analysis', hint: 'Tempo, key and sound of new tracks', run: () => startTask('/api/schedule/audio_analysis/run', 'Audio analysis') },
	];
	let runMenuEl = $state(null);
	let runMenuButton = $state(null);
	function runMenuKey(e) {
		const items = [...(runMenuEl?.querySelectorAll('[role="menuitem"]') || [])];
		const i = items.indexOf(document.activeElement);
		if (e.key === 'Escape') { e.preventDefault(); showRunMenu = false; runMenuButton?.focus(); }
		else if (e.key === 'ArrowDown') { e.preventDefault(); items[(i + 1) % items.length]?.focus(); }
		else if (e.key === 'ArrowUp') { e.preventDefault(); items[(i - 1 + items.length) % items.length]?.focus(); }
		else if (e.key === 'Tab') { showRunMenu = false; }
	}
	$effect(() => {
		if (showRunMenu) tick().then(() => runMenuEl?.querySelector('[role="menuitem"]')?.focus());
	});

	const getJson = (url) => fetch(url).then(r => (r.ok ? r.json() : null)).catch(() => null);

	async function load() {
		loading = true;
		loadFailed = false;
		// Each block fills in as its own data arrives, so one slow answer doesn't hold up the page.
		// Some of these are admin-only: a 403 body must read as "no data", not as data.
		getJson('/api/config/health').then(d => { health = d; });
		getJson('/api/config/version').then(d => { version = d; });
		getJson('/api/jobs?type=library_scan&status=completed&limit=1').then(d => { lastScan = (d?.items || d)?.[0] ?? null; });
		getJson('/api/download/soulseek-stats').then(d => { slsk = d; });
		getJson('/api/library/stats/dashboard').then(d => { dashboard = d; });
		getJson('/api/jobs/dashboard').then(d => { jobs = d; });
		try {
			stats = await api.getStats();
		} catch (e) {
			console.error('Failed to load dashboard:', e);
			loadFailed = true;
		} finally {
			loading = false;
		}
	}
	onMount(load);
</script>

<svelte:head><title>Dashboard · Zonik</title></svelte:head>

<div class="dash">
	<header class="ptitle">
		<h1>Dashboard</h1>
		{#if admin}
			<div class="relative sm:static flex items-center gap-2">
				<button class="zb pri" onclick={quickScan}><RefreshCw class="w-4 h-4" />Scan library</button>
				<div class="sm:relative">
					<button class="zb" bind:this={runMenuButton} onclick={() => showRunMenu = !showRunMenu} aria-expanded={showRunMenu} aria-haspopup="menu">
						Run a task <ChevronDown class="w-4 h-4" />
					</button>
					{#if showRunMenu}
						<!-- svelte-ignore a11y_click_events_have_key_events -->
						<!-- svelte-ignore a11y_no_static_element_interactions -->
						<div class="fixed inset-0 z-30" onclick={() => showRunMenu = false}></div>
						<div bind:this={runMenuEl} role="menu" tabindex="-1" onkeydown={runMenuKey}
							class="absolute left-0 sm:left-auto sm:right-0 top-full mt-1 z-40 w-72 max-w-[calc(100vw-2rem)] rounded-xl glass shadow-float p-1">
							{#each RUN_TASKS as item}
								<button role="menuitem" onclick={() => { showRunMenu = false; item.run(); }}
									class="w-full text-left px-3 py-2.5 rounded-lg hover:bg-[var(--grid)]">
									<span class="block text-sm font-semibold text-[var(--ink)]">{item.label}</span>
									<span class="block text-[13px] text-[var(--muted)]">{item.hint}</span>
								</button>
							{/each}
							<a href="/schedule" role="menuitem" class="block px-3 py-2.5 rounded-lg text-sm text-[var(--s1)] hover:bg-[var(--grid)]">All tasks on the Schedule page</a>
						</div>
					{/if}
				</div>
			</div>
		{/if}
	</header>

	<div class="cols">
		<div class="col">
			<AttentionList {health} {slsk} />

			<!-- Soulseek -->
			<Section source="slsk" icon={Users} from="From Soulseek" title="Downloading now" href="/downloads"
				aside={transfers.length ? `${transfers.length} active` : ''}>
				{#if transfers.length}
					{#each transfers.slice(0, 4) as t}
						{@const pct = transferPct(t)}
						<div class="zrow">
							<span class="ic acc"><Loader2 class="w-5 h-5 animate-spin" /></span>
							<span class="tx">
								<b class="truncate">{t.filename?.split(/[\\/]/).pop() || 'Unknown file'}</b>
								<span>{t.username || 'Peer'}{t.speed ? `, ${formatSize(t.speed)}/s` : ''}{t.eta_seconds ? `, ${eta(t.eta_seconds)}` : ''}</span>
								<span class="bar" role="progressbar" aria-valuenow={pct} aria-valuemin="0" aria-valuemax="100"><i style="width:{pct}%"></i></span>
							</span>
							<span class="num pct">{pct}%</span>
						</div>
					{/each}
					{#if transfers.length > 4}
						<a href="/downloads" class="zlink">{transfers.length - 4} more on Downloads</a>
					{/if}
				{:else}
					<div class="zrow">
						<span class="ic mute"><Download class="w-5 h-5" /></span>
						<span class="tx">
							<b>Nothing downloading</b>
							<span>
								{#if slsk && !slsk.connected}Soulseek is {soulseekState(slsk).toLowerCase()}.
								{:else if slsk}{slsk.completed_transfers ?? 0} finished and {slsk.failed_transfers ?? 0} failed since the last restart.
								{:else}Downloads wait here while they run.{/if}
							</span>
						</span>
					</div>
				{/if}
				{#if slsk?.uploads && (slsk.uploads.active || slsk.uploads.queued)}
					<div class="zrow">
						<span class="ic acc"><Share2 class="w-5 h-5" /></span>
						<span class="tx">
							<b>Sharing: {slsk.uploads.active} uploading, {slsk.uploads.queued} queued</b>
							<span>{formatSize(slsk.uploads.bytes_sent)} sent from {slsk.shared_files?.toLocaleString() ?? 0} shared files</span>
						</span>
					</div>
				{/if}
			</Section>

			<!-- Library -->
			<Section source="lib" icon={Library} from="From your library" title="Library" href="/library">
				{#if loading && !stats}
					<div class="h-20 rounded-lg bg-[var(--surface-2)] animate-pulse"></div>
				{:else if stats}
					<p class="libline">
						<b class="num">{stats.tracks.toLocaleString()}</b> tracks by <b class="num">{stats.artists.toLocaleString()}</b> artists
						on <b class="num">{stats.albums.toLocaleString()}</b> albums, <b class="num">{formatSize(stats.total_size_bytes)}</b> on disk.
					</p>
					{#if storage}
						<div class="fbar" role="img" aria-label="Space by format: {storage.map(f => `${f.format.toUpperCase()} ${Math.round(f.pct)}%`).join(', ')}">
							{#each storage as f}
								<i style="width:{f.pct}%" class={LOSSLESS.has(f.format) ? 'll' : 'ly'} title="{f.format.toUpperCase()}: {formatSize(f.size)}, {f.count.toLocaleString()} tracks"></i>
							{/each}
						</div>
						<p class="barl">
							<span><span class="key ll"></span>Lossless{#if dashboard?.quality?.pct_lossless != null} <span class="num">{dashboard.quality.pct_lossless}%</span>{/if}</span>
							<span><span class="key ly"></span>Lossy</span>
						</p>
					{/if}
					{#if dashboard?.quality?.low_quality_count > 0}
						<a href="/upgrades" class="zrow">
							<span class="ic warn"><ArrowUpCircle class="w-5 h-5" /></span>
							<span class="tx"><b><span class="num">{dashboard.quality.low_quality_count.toLocaleString()}</span> tracks below 256 kbps</b><span>Upgrades looks for better copies on Soulseek</span></span>
						</a>
					{/if}
					{#if dashboard?.duplicates?.groups > 0}
						<a href="/duplicates" class="zrow">
							<span class="ic warn"><Copy class="w-5 h-5" /></span>
							<span class="tx"><b><span class="num">{dashboard.duplicates.groups.toLocaleString()}</span> sets of duplicates</b><span>About {formatSize(dashboard.duplicates.reclaimable_bytes)} to reclaim</span></span>
						</a>
					{/if}
					<div class="zrow">
						<span class="ic mute"><Clock class="w-5 h-5" /></span>
						<span class="tx">
							<b>{lastScan ? `Scanned ${formatRelativeTime(lastScan.finished_at)}` : lastScan === undefined ? 'Checking the last scan' : 'No finished scan yet'}</b>
							<span>{lastScan ? formatWhen(lastScan.finished_at) : 'Scan library reads new files from the music folder'}{realVersion(version?.version) ? `; server ${version.version}` : ''}</span>
						</span>
					</div>
				{:else if loadFailed}
					<p class="libline">The library figures didn't load. <button class="underline" onclick={load}>Try again</button></p>
				{/if}
			</Section>
		</div>

		<div class="col">
			<!-- Added this week -->
			<Section source="lib" icon={Disc3} from="From your library" title="Added this week" href="/library"
				aside={dashboard?.added_7d ? `${dashboard.added_7d.toLocaleString()} tracks` : ''}>
				{#if dashboard?.recent_albums?.length}
					<ul class="rail" aria-label="Albums with tracks added in the last 7 days">
						{#each dashboard.recent_albums as al (al.id)}
							<li class="it">
								<a class="al" href="/library?tab=tracks&album={encodeURIComponent(al.id)}&album_name={encodeURIComponent(al.title)}" aria-label="{al.title} by {al.artist || 'unknown artist'}, open in Library">
								<div class="cv">
									<img src={coverUrl(al.cover_art, 240)} alt="" loading="lazy"
										onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
									<Music class="w-7 h-7" />
								</div>
								<span class="t">{al.title}</span>
								<span class="s">{al.artist || 'Unknown artist'}</span>
								<span class="s zsrc-ink num">{al.tracks_added} {al.tracks_added === 1 ? 'track' : 'tracks'}, {formatWhen(al.added_at)}</span>
								</a>
							</li>
						{/each}
					</ul>
				{:else if dashboard}
					<div class="zrow">
						<span class="ic mute"><Disc3 class="w-5 h-5" /></span>
						<span class="tx"><b>Nothing added in the last 7 days</b><span>New downloads and scanned files show here.</span></span>
					</div>
				{:else}
					<div class="h-40 rounded-lg bg-[var(--surface-2)] animate-pulse"></div>
				{/if}
			</Section>

			<!-- Scheduler -->
			{#if dashboard?.upcoming_tasks}
				<Section source="sched" icon={CalendarClock} from="From the scheduler" title="Next up" href={admin ? '/schedule' : ''}>
					{#each nextUp as task (task.task_name)}
						<div class="zrow">
							<span class="ic {queueDown ? 'mute' : 'acc'}"><CalendarClock class="w-5 h-5" /></span>
							<span class="tx">
								<b>{task.label}</b>
								{#if queueDown}
									<span class="font-semibold" style="color: var(--warn-ink)">Won't run while Redis is down; due {formatWhen(task.next_run)}</span>
								{:else}
									<span class="zsrc-ink num font-semibold">{formatCountdown(task.next_run)}</span>
								{/if}
							</span>
						</div>
					{:else}
						<svelte:element this={admin ? 'a' : 'div'} href={admin ? '/schedule' : undefined} class="zrow">
							<span class="ic mute"><CalendarClock class="w-5 h-5" /></span>
							<span class="tx"><b>No scheduled tasks are on</b><span>{admin ? 'Switch tasks on in Schedule.' : 'An admin can switch tasks on in Schedule.'}</span></span>
						</svelte:element>
					{/each}
					{#if ran24}
						<a href={admin ? '/logs' : '/downloads'} class="zrow">
							<!-- A tick only when jobs actually ran and none failed; zero jobs is not good news. -->
							<span class="ic {ran24.failed ? 'crit' : ran24.total ? 'good' : 'mute'}">
								{#if ran24.failed}<TriangleAlert class="w-5 h-5" />{:else if ran24.total}<CheckCircle2 class="w-5 h-5" />{:else}<Clock class="w-5 h-5" />{/if}
							</span>
							<span class="tx">
								{#if ran24.total}
									<b><span class="num">{ran24.total.toLocaleString()}</span> {ran24.total === 1 ? 'job' : 'jobs'} ran in the last 24 h</b>
									<span>{ran24.failed ? `${ran24.failed} failed; Job history has the reasons` : 'None failed'}</span>
								{:else}
									<b>No jobs ran in the last 24 h</b>
									<span>{queueDown ? 'Nothing can run while Redis is down.' : 'Scheduled tasks and downloads show here once they run.'}</span>
								{/if}
							</span>
						</a>
					{/if}
					{#if admin}<a href="/schedule" class="zlink">Full schedule</a>{/if}
				</Section>
			{/if}
		</div>
	</div>
</div>

<style>
	.dash { max-width: 1320px; }
	.ptitle { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; margin: 0 0 14px; }
	.ptitle h1 { font-size: 28px; font-weight: 700; color: var(--ink); letter-spacing: -0.015em; line-height: 1.1; margin: 0; }
	.cols { display: grid; gap: 14px; }
	.col { display: flex; flex-direction: column; gap: 14px; min-width: 0; }
	@media (min-width: 1024px) { .cols { grid-template-columns: minmax(0, 1.1fr) minmax(0, 1fr); align-items: start; } }

	.zb {
		display: inline-flex; align-items: center; gap: 6px; min-height: 40px; padding: 0 14px; border-radius: 10px;
		font-size: 14px; font-weight: 600; background: var(--surface-2); color: var(--ink); border: 1px solid var(--grid); white-space: nowrap;
	}
	.zb:hover { background: var(--grid); }
	.zb.pri { background: var(--s1-fill); border-color: var(--s1-fill); color: #fff; }
	.zb.pri:hover { background: var(--color-accent-hover); }

	.zrow { color: inherit; text-decoration: none; }
	a.zrow:hover .tx b { text-decoration: underline; text-underline-offset: 3px; }
	.tx { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 1px; }
	.tx b { font-size: 15px; font-weight: 600; color: var(--ink); }
	.tx > span { font-size: 13px; color: var(--muted); }
	.ic { width: 34px; height: 34px; border-radius: 10px; display: grid; place-items: center; flex: 0 0 auto; }
	.ic.good { color: var(--good); background: color-mix(in srgb, var(--good) 14%, transparent); }
	.ic.warn { color: var(--warn-ink); background: color-mix(in srgb, var(--warn-ink) 14%, transparent); }
	.ic.crit { color: var(--crit-ink); background: color-mix(in srgb, var(--crit) 22%, transparent); }
	.ic.mute { color: var(--muted); background: var(--surface-2); }
	.ic.acc { color: color-mix(in srgb, var(--src) 70%, #fff); background: color-mix(in srgb, var(--src) 18%, transparent); }
	.pct { font-size: 14px; font-weight: 600; color: var(--ink); }
	.bar { display: block; height: 4px; border-radius: 2px; background: var(--surface-2); overflow: hidden; margin-top: 5px; }
	.bar i { display: block; height: 100%; background: color-mix(in srgb, var(--src) 80%, #fff); }

	.libline { font-size: 15px; color: var(--ink-2); line-height: 1.45; margin: 0 0 2px; }
	.libline b { color: var(--ink); font-weight: 700; }
	.fbar { display: flex; gap: 2px; height: 8px; border-radius: 4px; overflow: hidden; background: var(--surface-2); margin: 10px 0 6px; }
	.fbar i { display: block; height: 100%; }
	.ll { background: color-mix(in srgb, var(--src) 80%, #fff); }
	.ly { background: #6f6d66; }
	.barl { display: flex; gap: 16px; font-size: 12px; color: var(--muted); margin: 0 0 6px; }
	.key { display: inline-block; width: 8px; height: 8px; border-radius: 2px; margin-right: 6px; vertical-align: 0; }

	.rail { display: flex; gap: 12px; overflow-x: auto; scroll-snap-type: x mandatory; margin: 0 -14px 0 0; padding: 0 14px 6px 0; list-style: none; scrollbar-width: thin; }
	.it { flex: 0 0 auto; width: 128px; display: flex; flex-direction: column; gap: 2px; scroll-snap-align: start; }
	.cv {
		width: 100%; aspect-ratio: 1; border-radius: 10px; position: relative; overflow: hidden; display: grid; place-items: center;
		background: color-mix(in srgb, var(--src) 18%, var(--surface-2)); color: color-mix(in srgb, var(--src) 55%, #fff); margin-bottom: 5px;
	}
	.cv img { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: cover; z-index: 1; }
	.it .t { font-size: 13px; font-weight: 600; color: var(--ink); line-height: 1.25; overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
	.it .s { font-size: 12px; color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
	.it .s.zsrc-ink { color: color-mix(in srgb, var(--src) 70%, #fff); }
	.al { display: flex; flex-direction: column; gap: 2px; color: inherit; text-decoration: none; border-radius: 10px; }
	.al:hover .t { text-decoration: underline; text-underline-offset: 3px; }
</style>
