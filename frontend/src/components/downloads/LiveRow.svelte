<script>
	/**
	 * One live download: cover placeholder, title, artist, the stage as icon and word with its
	 * detail, then the figure that matters (speed, place in the queue, time left), the file size
	 * and the peer. Everything it says comes from stage.js `resolveStage` (DC-18).
	 *
	 * job        list item / WS-merged job (DC-1, DC-7), or a groups.js backlog row
	 *            ({backlog: true, title, card, pending, next_titles})
	 * transfer   matching transfer_progress entry (DC-4) | null
	 * limits     DC-12 limits; pacer DC-12 pacer; medianSpeed bytes/s
	 * now        the page's 1 s tick (ms)
	 * cancelling true between the cancel click and the next job_update
	 * onCancel   (job) => void;  onOpen (jobId) => void
	 */
	import { Download, Search, Clock, FolderInput } from 'lucide-svelte';
	import Button from '../ui/Button.svelte';
	import TrackRow from './TrackRow.svelte';
	import { formatSize, parseUTC } from '$lib/utils.js';
	import { resolveStage, firstTrack, jobResult, sourceLabel, formatDurationWords } from '$lib/downloads/stage.js';

	let {
		job = null,
		transfer = null,
		limits = null,
		pacer = null,
		medianSpeed = 0,
		now = Date.now(),
		selected = false,
		cancelling = false,
		onCancel = null,
		onOpen = null,
	} = $props();

	const KNOWN_EXTENSIONS = new Set(['flac', 'mp3', 'wav', 'alac', 'm4a', 'ogg', 'opus', 'aiff', 'ape']);
	function extOf(name) {
		if (!name || typeof name !== 'string' || !name.includes('.')) return '';
		const ext = name.split('.').pop()?.toLowerCase().trim() || '';
		return KNOWN_EXTENSIONS.has(ext) ? ext : '';
	}
	function baseName(p) {
		return typeof p === 'string' ? p.split(/[/\\]/).pop() : '';
	}

	const TONE = { sky: 'acc', indigo: 'acc', amber: 'warn', emerald: 'good', rose: 'crit', muted: 'mute' };
	const ICON = { transferring: Download, searching: Search, importing: FolderInput };

	let bl = $derived.by(() => {
		const b = job?.backlog ? job : null;
		if (!b) return null;
		return {
			title: b.title,
			card: b.card,
			count: Number(b.count ?? b.pending) || 0,
			titles: Array.isArray(b.titles) ? b.titles : Array.isArray(b.next_titles) ? b.next_titles : [],
		};
	});
	let t0 = $derived(bl ? {} : firstTrack(job));
	let result = $derived(bl ? null : jobResult(job));
	let st = $derived(job && !bl ? resolveStage(job, transfer, limits, now, { pacer, medianSpeed }) : null);

	let title = $derived.by(() => {
		if (t0.artist && t0.track) return t0.track;
		const d = (job?.description || '').replace(/^Queued( for slot)?:\s*/i, '').replace(/\s*\(attempt\s+\d+.*?\)/i, '');
		const parts = d.split(' — ').filter(Boolean);
		if (parts.length >= 2) return `${parts[0]} — ${parts[1]}`;
		return d.trim() || 'Unknown track';
	});
	let fname = $derived(baseName(t0.filename) || baseName(result?.filename) || baseName(transfer?.filename) || '');
	let ext = $derived(extOf(fname));
	let size = $derived(Number(t0.file_size) || Number(transfer?.total_bytes) || Number(result?.file_size) || 0);
	let peer = $derived(transfer?.username || t0.username || result?.username || '');
	let artist = $derived(t0.artist && t0.track ? t0.artist : '');
	let note = $derived([
		st?.big, st?.small,
		[ext ? ext.toUpperCase() : '', size > 0 && st?.stage !== 'transferring' ? formatSize(size) : ''].filter(Boolean).join(' '),
		peer ? `from ${peer}` : '',
	].filter(Boolean).join(', '));

	let ageHint = $derived.by(() => {
		const started = parseUTC(job?.started_at);
		const bits = [];
		if (st?.elapsedS != null) bits.push(`${formatDurationWords(st.elapsedS)} in this stage`);
		if (started && !Number.isNaN(started.getTime())) bits.push(`created ${formatDurationWords((now - started.getTime()) / 1000)} ago`);
		return bits.join(', ');
	});

	let showTitles = $state(false);

</script>

{#if bl}
	<TrackRow title={bl.title ? `${bl.title}: ${bl.count} more ${bl.count === 1 ? 'song' : 'songs'}` : `${bl.count} more ${bl.count === 1 ? 'song' : 'songs'}`}
		icon={Clock} word="Not started yet"
		detail={bl.titles.length && !showTitles ? `Next: ${bl.titles.slice(0, 3).join(', ')}${bl.count > 3 ? ', …' : ''}` : ''}
		note={showTitles ? bl.titles.join(', ') + (bl.count > bl.titles.length ? ', …' : '') : ''}>
		{#snippet actions()}
			{#if bl.titles.length > 3}
				<Button variant="ghost" size="sm" aria-expanded={showTitles} onclick={() => (showTitles = !showTitles)}>{showTitles ? 'Show fewer' : 'Show next'}</Button>
			{/if}
		{/snippet}
	</TrackRow>
{:else if job && st}
	<TrackRow {title} {artist} icon={ICON[st.stage] || Clock} tone={cancelling ? 'mute' : st.amber ? 'warn' : TONE[st.colour] || 'mute'}
		word={cancelling ? 'Cancelling…' : st.word} detail={st.detail} {note} hint={ageHint}
		progress={st.stage === 'transferring' ? st.progress : null} {selected}
		onOpen={onOpen && job.id ? () => onOpen(job.id) : null}>
		{#snippet actions()}
			{#if onCancel}
				<Button variant="ghost" size="sm" disabled={cancelling} aria-label="Cancel {title}" onclick={() => onCancel(job)}>Cancel</Button>
			{/if}
		{/snippet}
	</TrackRow>
{/if}
