<script>
	import { onMount } from 'svelte';
	import { page } from '$app/stores';
	import { Clock, Music, AudioWaveform, Compass, ListMusic, Radio, Trash2, ArrowRight, RotateCw } from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Card from '../../components/ui/Card.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Toggle from '../../components/ui/Toggle.svelte';
	import ScheduleControl from '../../components/ui/ScheduleControl.svelte';
	import { addToast, activeJobs } from '$lib/stores.js';
	import { createScheduleHelpers } from '$lib/schedule.js';

	// The one place where every background task is switched on/off and timed. Section pages only
	// link here (ScheduleLink); task-specific options live next to their task below.
	const GROUPS = [
		{ id: 'library', label: 'Library', icon: Music, href: '/library', color: 'var(--color-library)',
			tasks: ['library_scan', 'enrichment', 'upgrade_scan', 'lyrics_fetch'] },
		{ id: 'analysis', label: 'Analysis', icon: AudioWaveform, href: '/analysis', color: 'var(--color-analysis)',
			tasks: ['audio_analysis', 'vibe_embeddings'] },
		{ id: 'discover', label: 'Discover', icon: Compass, href: '/discover', color: 'var(--color-discover)',
			tasks: ['recommendation_refresh', 'lastfm_top_tracks', 'discover_similar', 'discover_artists', 'remix_discovery'] },
		{ id: 'playlists', label: 'Playlists', icon: ListMusic, href: '/playlists', color: 'var(--color-playlists)',
			tasks: ['playlist_weekly_top', 'playlist_weekly_discover', 'playlist_favorites', 'playlist_unfavorites'] },
		{ id: 'lastfm', label: 'Last.fm', link: 'Last.fm settings', icon: Radio, href: '/settings#lastfm', color: 'var(--color-settings)',
			tasks: ['lastfm_sync'] },
		{ id: 'housekeeping', label: 'Housekeeping', link: 'Logs', icon: Trash2, href: '/logs', color: 'var(--color-logs)',
			tasks: ['download_cleanup', 'job_cleanup'] },
	];

	// Tasks with a "download what's missing" switch, and what the count field means per task.
	const AUTO_DOWNLOAD = new Set(['upgrade_scan', 'recommendation_refresh', 'lastfm_top_tracks', 'discover_similar', 'remix_discovery']);
	const COUNT_LABEL = {
		lyrics_fetch: 'Tracks per run', audio_analysis: 'Tracks per run', vibe_embeddings: 'Tracks per run',
		lastfm_top_tracks: 'Chart size', upgrade_scan: 'Tracks per run',
		discover_similar: 'Tracks per run', discover_artists: 'Artists per run', remix_discovery: 'Tracks per run',
		playlist_weekly_top: 'Playlist length', playlist_weekly_discover: 'Playlist length',
	};
	// Tasks whose batch size the worker reads even when the stored count is empty, and its default.
	const COUNT_DEFAULT = { audio_analysis: 200 };

	let tasks = $state({});
	let loading = $state(true);
	let loadError = $state(false);
	let started = $state({});

	const { toggleSched, updateSched, runSched, toggleAutoDownload, updateSchedConfig } = createScheduleHelpers(
		() => tasks,
		(name, val) => { tasks[name] = val; },
		addToast,
	);

	// A task counts as running while a job of the same type is active, or briefly after Run.
	let runningTypes = $derived(new Set($activeJobs.map((j) => j.type)));
	const isRunning = (name) => runningTypes.has(name) || !!started[name];

	async function run(name) {
		started[name] = true;
		await runSched(name);
		setTimeout(() => { started[name] = false; }, 4000);
	}

	async function load() {
		loading = true;
		loadError = false;
		try {
			const res = await fetch('/api/schedule');
			if (!res.ok) throw new Error(res.status);
			const list = await res.json();
			tasks = Object.fromEntries(list.map((t) => [t.task_name, t]));
		} catch {
			loadError = true;
		} finally {
			loading = false;
		}
	}

	let enabledCount = $derived(Object.values(tasks).filter((t) => t.enabled).length);
	let total = $derived(Object.keys(tasks).length);
	// Tasks the server knows that no group lists yet (a new task), shown at the end.
	let ungrouped = $derived(Object.keys(tasks).filter((n) => !GROUPS.some((g) => g.tasks.includes(n))));

	onMount(async () => {
		await load();
		// Deep link from a section page: /schedule#discover
		const hash = $page.url.hash?.slice(1);
		if (hash) document.getElementById(hash)?.scrollIntoView({ block: 'start' });
	});
</script>

{#snippet taskRow(name)}
	{@const t = tasks[name]}
	{#if t}
		<div class="py-2.5">
			<ScheduleControl
				taskName={name}
				label={t.label || name}
				enabled={t.enabled}
				intervalHours={t.interval_hours}
				runAt={t.run_at}
				dayOfWeek={t.day_of_week}
				count={t.count ?? COUNT_DEFAULT[name] ?? null}
				countLabel={COUNT_LABEL[name] || 'Limit'}
				lastRunAt={t.last_run_at}
				running={isRunning(name)}
				autoDownload={AUTO_DOWNLOAD.has(name) ? !!t.config?.auto_download : null}
				onToggleAutoDownload={AUTO_DOWNLOAD.has(name) ? () => toggleAutoDownload(name) : null}
				onToggle={() => toggleSched(name)}
				onUpdate={(u) => updateSched(name, u)}
				onRun={() => run(name)} />
			{#if t.description}
				<p class="text-xs text-[var(--text-muted)] ml-11 -mt-1 max-w-prose">{t.description}</p>
			{/if}

			{#if name === 'upgrade_scan'}
				<div class="flex flex-wrap items-center gap-4 mt-2 ml-11 text-xs">
					<label class="flex items-center gap-1.5 text-[var(--text-muted)]">
						Mode
						<select value={t.config?.mode || 'low_bitrate'}
							onchange={(e) => updateSchedConfig(name, { mode: e.target.value })}
							class="bg-[var(--surface-lowest)] ghost-border rounded px-2 py-1 text-xs text-[var(--text-body)]">
							<option value="low_bitrate">Low bitrate</option>
							<option value="lossy_to_lossless">Lossy to lossless</option>
							<option value="all_lossy">All lossy</option>
							<option value="opus_to_flac">Opus to FLAC</option>
						</select>
					</label>
					{#if (t.config?.mode || 'low_bitrate') === 'low_bitrate'}
						<label class="flex items-center gap-1.5 text-[var(--text-muted)]">
							Upgrade under
							<input type="number" min="64" max="512" step="32"
								value={t.config?.max_bitrate || 256}
								onchange={(e) => updateSchedConfig(name, { max_bitrate: parseInt(e.target.value) || 256 })}
								class="w-20 bg-[var(--surface-lowest)] ghost-border rounded px-2 py-1 text-xs text-[var(--text-body)]" />
							kbps
						</label>
					{/if}
				</div>
			{/if}

			{#if name === 'recommendation_refresh'}
				<div class="flex flex-wrap items-center gap-4 mt-2 ml-11 text-xs text-[var(--text-muted)]">
					{#if t.config?.auto_download}
						<label class="flex items-center gap-1.5">
							Minimum score
							<input type="number" min="10" max="100" step="5"
								value={Math.round((t.config?.min_score ?? 0.5) * 100)}
								onchange={(e) => updateSchedConfig(name, { min_score: parseInt(e.target.value) / 100 })}
								class="w-16 bg-[var(--surface-lowest)] ghost-border rounded px-2 py-1 text-xs text-[var(--text-body)] text-center" />
						</label>
						<label class="flex items-center gap-1.5">
							Most downloads per run
							<input type="number" min="1" max="50" step="1"
								value={t.config?.max_downloads ?? 10}
								onchange={(e) => updateSchedConfig(name, { max_downloads: parseInt(e.target.value) })}
								class="w-16 bg-[var(--surface-lowest)] ghost-border rounded px-2 py-1 text-xs text-[var(--text-body)] text-center" />
						</label>
					{/if}
					<label class="flex items-center gap-1.5" title="Needs a Claude API key (Settings → AI assistant). About $0.01-0.03 per run.">
						<input type="checkbox"
							checked={t.config?.use_claude ?? true}
							onchange={(e) => updateSchedConfig(name, { use_claude: e.target.checked })} />
						Let Claude re-rank the results (needs an API key)
					</label>
				</div>
			{/if}

			{#if name === 'enrichment' || name === 'audio_analysis'}
				<div class="mt-2 ml-11">
					<Toggle size="sm" label="Also run after a library scan finds new tracks"
						checked={!!t.config?.auto_after_scan}
						onchange={() => updateSchedConfig(name, { auto_after_scan: !t.config?.auto_after_scan })} />
				</div>
			{/if}
		</div>
	{/if}
{/snippet}

<div class="max-w-5xl">
	<PageHeader
		title="Schedule"
		icon={Clock}
		subtitle={total ? `${enabledCount} of ${total} tasks on. Switch tasks on or off, set when they run, or run one now.` : 'Background tasks: when they run, and what they do.'}
		color="var(--color-schedule)" />

	{#if loading}
		<Skeleton variant="card" count={4} class="space-y-4" />
	{:else if loadError}
		<Card padding="p-6">
			<p class="text-sm text-[var(--text-primary)] mb-1">Couldn't load the schedule.</p>
			<p class="text-xs text-[var(--text-muted)] mb-3">The server didn't answer. Check that it's running, then try again.</p>
			<Button size="sm" onclick={load}><RotateCw class="w-3.5 h-3.5" /> Try again</Button>
		</Card>
	{:else if total}
		<div class="space-y-4">
			{#each GROUPS as group (group.id)}
				{@const present = group.tasks.filter((n) => tasks[n])}
				{#if present.length}
					{@const Icon = group.icon}
					<section id={group.id} class="scroll-mt-4">
						<Card padding="p-4">
							<div class="flex items-center gap-3 mb-1">
								<div class="w-8 h-8 rounded-lg flex items-center justify-center" style="background: color-mix(in srgb, {group.color} 15%, transparent)">
									<Icon class="w-4 h-4" style="color: {group.color}" />
								</div>
								<h2 class="text-sm font-semibold text-[var(--text-primary)] flex-1">{group.label}</h2>
								<a href={group.href} class="text-xs text-[var(--text-muted)] hover:text-[var(--text-primary)] inline-flex items-center gap-1 rounded">
									Open {group.link || group.label} <ArrowRight class="w-3 h-3" />
								</a>
							</div>
							<div class="divide-y divide-white/[0.04]">
								{#each present as name (name)}
									{@render taskRow(name)}
								{/each}
							</div>
						</Card>
					</section>
				{/if}
			{/each}
			{#if ungrouped.length}
				<section id="other">
					<Card padding="p-4">
						<h2 class="text-sm font-semibold text-[var(--text-primary)] mb-1">Other</h2>
						<div class="divide-y divide-white/[0.04]">
							{#each ungrouped as name (name)}
								{@render taskRow(name)}
							{/each}
						</div>
					</Card>
				</section>
			{/if}
		</div>
	{:else}
		<EmptyState title="No scheduled tasks" description="The server hasn't set up any background tasks yet.">
			{#snippet icon()}<Clock class="w-10 h-10" />{/snippet}
		</EmptyState>
	{/if}
</div>
