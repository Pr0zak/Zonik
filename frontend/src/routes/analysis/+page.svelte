<script>
	import ScheduleLink from '../../components/ui/ScheduleLink.svelte';
	import { onMount } from 'svelte';
	import { addToast, activeJobs } from '$lib/stores.js';
	import { AudioWaveform, Sparkles, Database, Search, Loader2 } from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import FormInput from '../../components/ui/FormInput.svelte';

	let stats = $state(null);
	let loading = $state(true);
	let vibeQuery = $state('');
	let vibeResults = $state([]);
	let searching = $state(false);
	let startingAnalysis = $state(false);
	let startingEmbeddings = $state(false);
	let startingEnrichment = $state(false);

	let analysisJob = $derived($activeJobs.find(j => j.type === 'audio_analysis'));
	let embeddingsJob = $derived($activeJobs.find(j => j.type === 'vibe_embeddings'));
	let enrichmentJob = $derived($activeJobs.find(j => j.type === 'enrichment'));

	let prevAnalysis = $state(false);
	let prevEmbeddings = $state(false);
	let prevEnrichment = $state(false);

	$effect(() => {
		if (prevAnalysis && !analysisJob) { refreshStats(); addToast('Audio analysis finished', 'success'); }
		prevAnalysis = !!analysisJob;
	});
	$effect(() => {
		if (prevEmbeddings && !embeddingsJob) { refreshStats(); addToast('Sound-alike data finished', 'success'); }
		prevEmbeddings = !!embeddingsJob;
	});
	$effect(() => {
		if (prevEnrichment && !enrichmentJob) { refreshStats(); addToast('Metadata enrichment finished', 'success'); }
		prevEnrichment = !!enrichmentJob;
	});

	async function refreshStats() {
		try { stats = await fetch('/api/analysis/stats').then(r => r.json()); } catch (e) { console.error('Stats refresh failed:', e); }
	}

	onMount(async () => {
		try {
			stats = await fetch('/api/analysis/stats').then(r => r.json());
		} catch (e) {
			console.error('Failed to load stats:', e);
		} finally {
			loading = false;
		}
	});

	async function pollForJob(type, timeout = 10000) {
		const start = Date.now();
		while (Date.now() - start < timeout) {
			await new Promise(r => setTimeout(r, 1000));
			try {
				const jobs = await fetch('/api/jobs/active').then(r => r.json());
				const found = jobs.find(j => j.type === type);
				if (found) {
					activeJobs.update(current => {
						if (!current.find(j => j.id === found.id)) current.push(found);
						return current;
					});
					return;
				}
			} catch {}
		}
	}

	async function startAnalysis() {
		startingAnalysis = true;
		try {
			await fetch('/api/analysis/start', { method: 'POST' }).then(r => r.json());
			addToast('Audio analysis started', 'success');
			pollForJob('audio_analysis');
		} catch (e) {
			addToast(`Couldn't start the audio analysis: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			setTimeout(() => startingAnalysis = false, 3000);
		}
	}

	async function startEmbeddings() {
		startingEmbeddings = true;
		try {
			await fetch('/api/analysis/embeddings/start', { method: 'POST' }).then(r => r.json());
			addToast('Sound-alike data started', 'success');
			pollForJob('vibe_embeddings');
		} catch (e) {
			addToast(`Couldn't start the sound-alike data: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			setTimeout(() => startingEmbeddings = false, 3000);
		}
	}

	async function startEnrichment() {
		startingEnrichment = true;
		try {
			await fetch('/api/analysis/enrich', { method: 'POST' }).then(r => r.json());
			addToast('Metadata enrichment started', 'success');
			pollForJob('enrichment');
		} catch (e) {
			addToast(`Couldn't start metadata enrichment: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			setTimeout(() => startingEnrichment = false, 3000);
		}
	}

	async function vibeSearch() {
		if (!vibeQuery.trim()) return;
		searching = true;
		try {
			const data = await fetch('/api/analysis/vibe-search', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ query: vibeQuery.trim() })
			}).then(r => r.json());
			vibeResults = data.results || [];
			if (!vibeResults.length) addToast('No tracks match that description', 'warning');
		} catch (e) {
			addToast(`Couldn't search by sound: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			searching = false;
		}
	}


	function progressPct(job) {
		if (!job || !job.total) return 0;
		return Math.round((job.progress / job.total) * 100);
	}

	function analysisProgress(job) {
		if (!job) return { done: 0, total: 0, pct: 0 };
		const done = job.progress || 0;
		const total = job.total || 0;
		return { done, total, pct: total > 0 ? Math.round(done / total * 100) : 0 };
	}
	function embeddingsProgress(job) {
		if (!job) return { done: 0, total: 0, pct: 0 };
		const done = job.progress || 0;
		const total = job.total || 0;
		return { done, total, pct: total > 0 ? Math.round(done / total * 100) : 0 };
	}
</script>

{#snippet running(label, done, total, pct)}
	<!-- A running job: spinner plus a word and its count, then a thin bar. No pulsing text. -->
	<div class="mt-3">
		<div class="flex items-center justify-between mb-1">
			<span class="inline-flex items-center gap-1.5 text-xs font-semibold text-[var(--s1)]"><Loader2 class="w-3.5 h-3.5 animate-spin" />{label}</span>
			<span class="text-xs text-[var(--muted)] tabular-nums">{(done ?? 0).toLocaleString()} of {(total ?? 0).toLocaleString()}</span>
		</div>
		<div class="h-1.5 bg-[var(--surface-2)] rounded-full overflow-hidden">
			<div class="h-full bg-[var(--s1)] rounded-full transition-[width]" style="width: {pct}%"></div>
		</div>
	</div>
{/snippet}

<div class="page-w">
	<PageHeader title="Analysis" />

	<ScheduleLink tasks={['audio_analysis', 'vibe_embeddings', 'enrichment']} anchor="analysis" class="mb-4" />

	{#if loading}
		<div class="grid grid-cols-1 lg:grid-cols-3 gap-4 mb-4">
			<Skeleton variant="card" count={3} />
		</div>
	{:else if stats}
		<!-- Three jobs, three sections: the same neutral secondary button on each (no rainbow buttons or pills). -->
		<div class="grid grid-cols-1 lg:grid-cols-3 gap-4 mb-4 items-start">
			<Section source="an" icon={AudioWaveform} title="Audio analysis"
				aside="{stats.analyzable ? (stats.analyzed / stats.analyzable * 100).toFixed(1) : stats.analysis_pct}% done">
				<p class="text-2xl font-bold text-[var(--ink)] tabular-nums">{stats.analyzed.toLocaleString()} <span class="text-sm text-[var(--muted)] font-normal">of {(stats.analyzable ?? stats.total_tracks).toLocaleString()} tracks</span></p>
				<div class="mt-2.5 h-1.5 bg-[var(--surface-2)] rounded-full overflow-hidden flex">
					<div class="h-full bg-[var(--src-an)] transition-[width]" style="width: {stats.analyzable ? (stats.analyzed / stats.analyzable * 100) : stats.analysis_pct}%"></div>
					{#if stats.skipped > 0}
						<div class="h-full transition-[width]" style="background: color-mix(in srgb, var(--warn-ink) 55%, transparent); width: {stats.analyzable ? (stats.skipped / stats.total_tracks * 100) : 0}%"></div>
					{/if}
				</div>
				{#if stats.skipped > 0}
					<p class="text-xs text-[var(--warn-ink)] mt-1.5 tabular-nums" title={Object.entries(stats.skipped_by_format || {}).map(([f, c]) => `${c} ${f}`).join(', ')}>
						{stats.skipped.toLocaleString()} skipped, format not supported ({Object.keys(stats.skipped_by_format || {}).join(', ')})
					</p>
				{/if}
				{#if analysisJob}
					{@const ap = analysisProgress(analysisJob)}
					{@render running('Analyzing', ap.done, ap.total, ap.pct)}
				{:else}
					<Button variant="secondary" size="sm" class="mt-4 w-full" onclick={startAnalysis} loading={startingAnalysis}>
						<AudioWaveform class="w-3.5 h-3.5" />
						{startingAnalysis ? 'Starting...' : 'Run analysis'}
					</Button>
				{/if}
			</Section>

			<Section source="an" icon={Sparkles} title="Sound-alike data" aside="{stats.embedding_pct}% done">
				{#if embeddingsJob}
					{@const ep = embeddingsProgress(embeddingsJob)}
					<p class="text-2xl font-bold text-[var(--ink)] tabular-nums">{ep.done.toLocaleString()} <span class="text-sm text-[var(--muted)] font-normal">of {ep.total.toLocaleString()} tracks</span></p>
					{@render running('Building', ep.done, ep.total, ep.pct)}
				{:else}
					<p class="text-2xl font-bold text-[var(--ink)] tabular-nums">{stats.with_embeddings.toLocaleString()} <span class="text-sm text-[var(--muted)] font-normal">of {stats.total_tracks.toLocaleString()} tracks</span></p>
					<div class="mt-2.5 h-1.5 bg-[var(--surface-2)] rounded-full overflow-hidden">
						<div class="h-full bg-[var(--src-an)] rounded-full transition-[width]" style="width: {stats.embedding_pct}%"></div>
					</div>
					<p class="text-xs text-[var(--muted)] mt-1.5">Sound-alike data from an audio-similarity model, used to find tracks that sound alike</p>
					<Button variant="secondary" size="sm" class="mt-4 w-full" onclick={startEmbeddings} loading={startingEmbeddings}>
						<Sparkles class="w-3.5 h-3.5" />
						{startingEmbeddings ? 'Starting...' : 'Build sound-alike data'}
					</Button>
				{/if}
			</Section>

			<Section source="an" icon={Database} title="Tags and artwork" aside="From online sources">
				<p class="text-[13px] text-[var(--ink-2)] leading-relaxed">Fill missing genres, release years, and album cover art from MusicBrainz, Deezer and iTunes.</p>
				{#if enrichmentJob}
					{@render running('Enriching', enrichmentJob.progress, enrichmentJob.total, progressPct(enrichmentJob))}
				{:else}
					<Button variant="secondary" size="sm" class="mt-4 w-full" onclick={startEnrichment} loading={startingEnrichment}>
						<Database class="w-3.5 h-3.5" />
						{startingEnrichment ? 'Starting...' : 'Enrich metadata'}
					</Button>
				{/if}
			</Section>
		</div>
	{/if}

	<div class="grid grid-cols-1 lg:grid-cols-2 gap-4 items-start">
		<Section source="an" icon={Search} title="Search by sound">
			<p class="text-[13px] text-[var(--ink-2)] mb-3">Describe a sound in plain words and find the tracks in your library that sound like it.</p>
			<div class="flex gap-3">
				<FormInput
					type="text"
					bind:value={vibeQuery}
					placeholder="e.g., chill ambient beats, energetic dance music..."
					aria-label="Describe a sound"
					onkeydown={(e) => { if (e.key === 'Enter') vibeSearch(); }}
					class="flex-1"
				/>
				<!-- The page's one blue primary button. -->
				<Button variant="primary" loading={searching} disabled={!vibeQuery} onclick={vibeSearch}>
					<Sparkles class="w-3.5 h-3.5" />
					Search
				</Button>
			</div>
			<!-- Sample queries: subtle text buttons, not pills. -->
			<div class="flex items-center gap-x-1 flex-wrap mt-2">
				<span class="text-xs text-[var(--muted)] mr-1">Try</span>
				{#each ['late night synthwave', 'warm acoustic guitar', 'driving bassline techno', 'melancholic piano'] as sample}
					<button onclick={() => { vibeQuery = sample; vibeSearch(); }}
						class="text-xs px-1.5 min-h-[44px] md:min-h-[28px] rounded text-[var(--ink-2)] hover:text-[var(--ink)] underline decoration-[var(--grid)] underline-offset-4 hover:decoration-[var(--muted)] transition-colors">
						{sample}
					</button>
				{/each}
			</div>

			{#if vibeResults.length}
				<div class="mt-3">
					{#each vibeResults as r}
						<div class="zrow">
							<div class="flex-1 min-w-0">
								<div class="text-[15px] font-semibold text-[var(--ink)] truncate">{r.title}</div>
								<div class="text-[13px] text-[var(--muted)] truncate">{r.artist || ''}</div>
							</div>
							<span class="text-xs text-[var(--ink-2)] tabular-nums flex-shrink-0">{(r.similarity * 100).toFixed(1)}% match</span>
						</div>
					{/each}
				</div>
			{/if}
		</Section>

		<!-- Where the data is used: plain rows with their links inside, not cards that look clickable. -->
		<Section source="an" icon={AudioWaveform} title="Where it is used">
			<div class="zrow !items-start !py-3">
				<div class="min-w-0">
					<div class="text-[15px] font-semibold text-[var(--ink)]">Echo Match</div>
					<p class="text-[13px] text-[var(--muted)] leading-relaxed">Find tracks with similar sonic textures to any track in your library. Choose "Echo Match" on any track in the <a href="/library" class="text-[var(--s1)] hover:underline">Library</a> to explore acoustic neighbors.</p>
				</div>
			</div>
			<div class="zrow !items-start !py-3">
				<div class="min-w-0">
					<div class="text-[15px] font-semibold text-[var(--ink)]">Steady Vibes</div>
					<p class="text-[13px] text-[var(--muted)] leading-relaxed">Generate a seamless mix that maintains consistent energy and mood from a seed track, or build a gradual sonic bridge in the <a href="/map?tab=journey" class="text-[var(--s1)] hover:underline">Music Map Journey</a>.</p>
				</div>
			</div>
		</Section>
	</div>
</div>
