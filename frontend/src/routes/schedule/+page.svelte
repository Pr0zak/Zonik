<script>
	import ErrorState from '../../components/ui/ErrorState.svelte';
	import { onMount } from 'svelte';
	import { page } from '$app/state';
	import { Clock, Music, AudioWaveform, Compass, ListMusic, Trash2, CalendarClock } from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import Toggle from '../../components/ui/Toggle.svelte';
	import ScheduleControl from '../../components/ui/ScheduleControl.svelte';
	import { addToast, activeJobs } from '$lib/stores.js';
	import { createScheduleHelpers } from '$lib/schedule.js';

	// The one place where every background task is switched on/off and timed. Section pages only
	// link here (ScheduleLink); task-specific options live next to their task below.
	// Each group is a Section tinted by where its tasks get their data (DESIGN.md): the scheduler by
	// default, the group's own source where that is clearly a different one. `link` replaces the
	// header chevron with a named link when "Open <title>" would not say where it goes.
	const GROUPS = [
		{ id: 'library', label: 'Library', icon: Music, href: '/library', source: 'lib', from: 'From your library',
			tasks: ['library_scan', 'enrichment', 'upgrade_scan', 'lyrics_fetch'] },
		{ id: 'analysis', label: 'Analysis', icon: AudioWaveform, href: '/analysis', source: 'an', from: 'From the analyzer',
			tasks: ['audio_analysis', 'vibe_embeddings'] },
		{ id: 'discover', label: 'Discover', icon: Compass, href: '/discover', source: 'fm', from: 'From discovery',
			tasks: ['recommendation_refresh', 'top_charts', 'discover_similar', 'discover_artists', 'remix_discovery'] },
		{ id: 'playlists', label: 'Playlists', icon: ListMusic, href: '/playlists', source: 'sched', from: 'From the scheduler',
			tasks: ['playlist_weekly_top', 'playlist_weekly_discover', 'playlist_favorites', 'playlist_unfavorites'] },
		{ id: 'housekeeping', label: 'Housekeeping', link: 'Open logs', icon: Trash2, href: '/logs', source: 'sched', from: 'From the scheduler',
			tasks: ['download_cleanup', 'job_cleanup'] },
	];

	// Tasks with a "download what's missing" switch, and what the count field means per task.
	const AUTO_DOWNLOAD = new Set(['upgrade_scan', 'recommendation_refresh', 'top_charts', 'discover_similar', 'remix_discovery']);
	const COUNT_LABEL = {
		lyrics_fetch: 'Tracks per run', audio_analysis: 'Tracks per run', vibe_embeddings: 'Tracks per run',
		top_charts: 'Chart size', upgrade_scan: 'Tracks per run',
		discover_similar: 'Tracks per run', discover_artists: 'Artists per run', remix_discovery: 'Tracks per run',
		playlist_weekly_top: 'Playlist length', playlist_weekly_discover: 'Playlist length',
	};
	// Tasks whose batch size the worker reads even when the stored count is empty, and its default.
	const COUNT_DEFAULT = { audio_analysis: 200 };
	// Task-specific fields match ScheduleControl's: 44 px tall and 16 px text on phones.
	const FIELD = 'min-h-[44px] md:min-h-[32px] bg-[var(--surface-lowest)] border border-[var(--control-edge)] rounded-md px-2 text-base md:text-sm text-[var(--text-body)] focus:outline-none focus:border-[var(--s1)]';

	let tasks = $state({});
	let loading = $state(true);
	let loadError = $state(false);
	let started = $state({});
	let health = $state(null);

	const helpers = createScheduleHelpers(
		() => tasks,
		(name, val) => { tasks[name] = val; },
		addToast,
	);
	const { runSched, updateSchedConfig } = helpers;
	// After a change to when a task runs, fetch the list again so "Next" shows the server's new time.
	const toggleSched = async (name) => { await helpers.toggleSched(name); load(true); };
	const updateSched = async (name, u) => { await helpers.updateSched(name, u); load(true); };
	const toggleAutoDownload = (name) => helpers.toggleAutoDownload(name);

	// Nothing runs while the task queue (Redis) is down, whatever the schedule says.
	let queueDown = $derived(health?.services?.redis?.status === 'error');

	// A task counts as running while a job of the same type is active, or briefly after Run.
	let runningTypes = $derived(new Set($activeJobs.map((j) => j.type)));
	const isRunning = (name) => runningTypes.has(name) || !!started[name];

	async function run(name) {
		started[name] = true;
		await runSched(name);
		setTimeout(() => { started[name] = false; load(true); }, 4000);
	}

	// quiet: refresh in place (after a change, and every minute) without the skeleton or error page.
	async function load(quiet = false) {
		if (!quiet) { loading = true; loadError = false; }
		const healthReq = fetch('/api/config/health').then((r) => (r.ok ? r.json() : null)).catch(() => null);
		try {
			const res = await fetch('/api/schedule');
			if (!res.ok) throw new Error(res.status);
			const list = await res.json();
			tasks = Object.fromEntries(list.map((t) => [t.task_name, t]));
		} catch {
			if (!quiet) loadError = true;
		} finally {
			if (!quiet) loading = false;
		}
		health = (await healthReq) ?? health;
	}

	let enabledCount = $derived(Object.values(tasks).filter((t) => t.enabled).length);
	let total = $derived(Object.keys(tasks).length);
	// Tasks the server knows that no group lists yet (a new task), shown at the end.
	let ungrouped = $derived(Object.keys(tasks).filter((n) => !GROUPS.some((g) => g.tasks.includes(n))));

	onMount(() => {
		load().then(() => {
			// Deep link from a section page: /schedule#discover
			const hash = page.url.hash?.slice(1);
			if (hash) document.getElementById(hash)?.scrollIntoView({ block: 'start' });
		});
		// Countdowns and "Last" move on; refresh them each minute.
		const timer = setInterval(() => load(true), 60000);
		return () => clearInterval(timer);
	});
</script>

{#snippet taskRow(name)}
	{@const t = tasks[name]}
	{#if t}
		<div class="zrow"><div class="flex-1 min-w-0">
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
				nextRunAt={t.next_run_at ?? null}
				{queueDown}
				running={isRunning(name)}
				autoDownload={AUTO_DOWNLOAD.has(name) ? !!t.config?.auto_download : null}
				onToggleAutoDownload={AUTO_DOWNLOAD.has(name) ? () => toggleAutoDownload(name) : null}
				onToggle={() => toggleSched(name)}
				onUpdate={(u) => updateSched(name, u)}
				onRun={() => run(name)}>
				{#if t.description}
					<p class="text-[13px] text-[var(--muted)] max-w-prose">{t.description}</p>
				{/if}

				{#if name === 'upgrade_scan'}
					<div class="flex flex-wrap items-center gap-x-4 gap-y-2 mt-2 text-sm text-[var(--muted)]">
						<label class="flex items-center gap-2">
							Mode
							<select value={t.config?.mode || 'low_bitrate'}
								onchange={(e) => updateSchedConfig(name, { mode: e.target.value })}
								class={FIELD}>
								<option value="low_bitrate">Low bitrate</option>
								<option value="lossy_to_lossless">Lossy to lossless</option>
								<option value="all_lossy">All lossy</option>
								<option value="opus_to_flac">Opus to FLAC</option>
							</select>
						</label>
						{#if (t.config?.mode || 'low_bitrate') === 'low_bitrate'}
							<label class="flex items-center gap-2">
								Upgrade under
								<input type="number" min="64" max="512" step="32" inputmode="numeric"
									value={t.config?.max_bitrate || 256}
									onchange={(e) => updateSchedConfig(name, { max_bitrate: parseInt(e.target.value) || 256 })}
									class="{FIELD} w-20" />
								kbps
							</label>
						{/if}
					</div>
				{/if}

				{#if name === 'recommendation_refresh'}
					<div class="flex flex-wrap items-center gap-x-4 gap-y-2 mt-2 text-sm text-[var(--muted)]">
						{#if t.config?.auto_download}
							<label class="flex items-center gap-2">
								Minimum score
								<input type="number" min="10" max="100" step="5" inputmode="numeric"
									value={Math.round((t.config?.min_score ?? 0.5) * 100)}
									onchange={(e) => updateSchedConfig(name, { min_score: parseInt(e.target.value) / 100 })}
									class="{FIELD} w-20 text-center" />
							</label>
							<label class="flex items-center gap-2">
								Most downloads per run
								<input type="number" min="1" max="50" step="1" inputmode="numeric"
									value={t.config?.max_downloads ?? 10}
									onchange={(e) => updateSchedConfig(name, { max_downloads: parseInt(e.target.value) })}
									class="{FIELD} w-20 text-center" />
							</label>
						{/if}
						<label class="flex items-center gap-2 min-h-[44px] md:min-h-[32px] cursor-pointer" title="Needs a Claude API key (in Settings, under AI assistant). About $0.01-0.03 per run.">
							<input type="checkbox" class="w-5 h-5 md:w-4 md:h-4 flex-shrink-0"
								checked={t.config?.use_claude ?? true}
								onchange={(e) => updateSchedConfig(name, { use_claude: e.target.checked })} />
							Let Claude re-rank the results (needs an API key)
						</label>
					</div>
				{/if}

				{#if name === 'enrichment' || name === 'audio_analysis'}
					<div class="mt-1">
						<Toggle size="sm" label="Also run after a library scan finds new tracks"
							checked={!!t.config?.auto_after_scan}
							onchange={() => updateSchedConfig(name, { auto_after_scan: !t.config?.auto_after_scan })} />
					</div>
				{/if}
			</ScheduleControl>
		</div></div>
	{/if}
{/snippet}

<div class="page-w">
	<PageHeader
		title="Schedule"
		icon={Clock}
		subtitle={total ? `${enabledCount} of ${total} tasks on. Switch tasks on or off, set when they run, or run one now.` : 'Background tasks: when they run, and what they do.'}
		color="var(--color-schedule)" />

	{#if loading}
		<Skeleton variant="card" count={4} class="space-y-4" />
	{:else if loadError}
		<ErrorState title="Couldn't load the schedule" onretry={() => load()} />
	{:else if total}
		<!-- Desktop: the groups flow in two independent columns (no row gaps). -->
		<div class="sched-cols">
			{#each GROUPS as group (group.id)}
				{@const present = group.tasks.filter((n) => tasks[n])}
				{#if present.length}
					{@const on = present.filter((n) => tasks[n].enabled).length}
					<div id={group.id} class="scroll-mt-4">
						<Section source={group.source} icon={group.icon} from={group.from} title={group.label}
							href={group.link ? '' : group.href} aside="{on} of {present.length} on">
							{#each present as name (name)}
								{@render taskRow(name)}
							{/each}
							{#if group.link}
								<a href={group.href} class="zlink">{group.link}</a>
							{/if}
						</Section>
					</div>
				{/if}
			{/each}
			{#if ungrouped.length}
				<div id="other" class="scroll-mt-4">
					<Section source="sched" icon={CalendarClock} from="From the scheduler" title="Other"
						aside="{ungrouped.filter((n) => tasks[n].enabled).length} of {ungrouped.length} on">
						{#each ungrouped as name (name)}
							{@render taskRow(name)}
						{/each}
					</Section>
				</div>
			{/if}
		</div>
	{:else}
		<EmptyState title="No scheduled tasks" description="The server hasn't set up any background tasks yet.">
			{#snippet icon()}<Clock class="w-10 h-10" />{/snippet}
		</EmptyState>
	{/if}
</div>


<style>
	.sched-cols { display: flex; flex-direction: column; gap: 14px; }
	@media (min-width: 1024px) {
		.sched-cols { display: block; column-count: 2; column-gap: 14px; }
		.sched-cols > :global(*) { break-inside: avoid; margin-bottom: 14px; }
	}
</style>
