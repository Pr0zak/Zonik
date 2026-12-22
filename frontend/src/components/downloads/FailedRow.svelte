<script>
	/**
	 * One failed download: title, artist, what happened, how often it has failed and when it is
	 * tried again. Try now and Search sit beside it; the details also hold Block and Remove.
	 *
	 * job        list item or failed-tracks item merged with its last job (DC-7, DC-20)
	 * now        ms (the next try is relative)
	 * stopped    true once this song was blocked from the page
	 * onSearch / onRetry: (job) => void (a missing handler hides its button)
	 * onOpen     (jobId) => void
	 *
	 * Search is hidden for rows that were not the song's fault (cancelled, restart, outage).
	 */
	import { Search, TriangleAlert, FileX2, Equal, Unplug, Ban } from 'lucide-svelte';
	import TrackRow from './TrackRow.svelte';
	import Button from '../ui/Button.svelte';
	import { failureClass, failureSentence, nextTry, firstTrack, sourceLabel } from '$lib/downloads/stage.js';

	let {
		job,
		now = Date.now(),
		selected = false,
		stopped = false,
		onSearch = null,
		onRetry = null,
		onOpen = null,
	} = $props();

	const NOT_TRACKS_FAULT = new Set(['cancelled', 'infra', 'orphan']);
	const STATE = {
		not_found: { icon: Search, tone: 'mute', word: 'Not found' },
		no_better: { icon: Equal, tone: 'mute', word: 'Nothing better' },
		peer: { icon: TriangleAlert, tone: 'warn', word: 'Not sent' },
		rejected: { icon: FileX2, tone: 'warn', word: 'Not kept' },
		cancelled: { icon: Ban, tone: 'mute', word: 'Cancelled' },
		infra: { icon: Unplug, tone: 'warn', word: 'Interrupted' },
		orphan: { icon: Unplug, tone: 'warn', word: 'Interrupted' },
	};

	/**
	 * A failed-tracks item (DC-20: no `status`, the job facts under `last_job`) is
	 * reshaped into the list-item shape stage.js reads; a list item passes through.
	 */
	function asJob(j) {
		if (!j || j.status || !j.last_job) return j;
		const lj = j.last_job || {};
		return {
			...j,
			id: lj.id ?? j.id ?? j.attempt_key,
			status: 'failed',
			failure_class: j.failure_class ?? j.class ?? null,
			finished_at: lj.finished_at ?? null,
			source_errors: lj.source_errors ?? null,
			search: lj.search ?? null,
			result: JSON.stringify({ message: lj.message ?? '', source_errors: lj.source_errors ?? [], search: lj.search ?? null }),
			tracks: JSON.stringify([{ artist: j.artist, track: j.track }]),
		};
	}

	let row = $derived(asJob(job));
	let t0 = $derived(firstTrack(row));
	let cls = $derived(failureClass(row) || row?.class || 'peer');
	let notFault = $derived(NOT_TRACKS_FAULT.has(cls));
	let title = $derived.by(() => {
		if (t0.artist && t0.track) return t0.track;
		const d = (row?.description || '').replace(/^Queued( for slot)?:\s*/i, '').replace(/\s*\(attempt\s+\d+.*?\)/i, '');
		const parts = d.split(' — ').filter(Boolean);
		if (parts.length >= 2) return `${parts[0]} — ${parts[1]}`;
		return d.trim() || 'Unknown track';
	});
	let sentence = $derived(failureSentence(row) || 'Failed');
	let artist = $derived(t0.artist && t0.track ? t0.artist : '');
	let state = $derived(STATE[cls] || STATE.peer);
	let times = $derived(notFault ? 0 : Number(row?.times_failed_30d) || 0);
	let note = $derived([
		stopped ? 'Blocked: not tried again' : nextTry(row, now),
		times > 1 ? `failed ${times} times in 30 days` : '',
		sourceLabel(row?.card),
	].filter(Boolean).join(', '));
	let canSearch = $derived(!!onSearch && !notFault);
</script>

<TrackRow {title} {artist} icon={state.icon} tone={state.tone} word={state.word} detail={sentence} {note} {selected} stackActions
	onOpen={onOpen && row?.id ? () => onOpen(row.id) : null}>
	{#snippet actions()}
		{#if onRetry && !stopped}<Button variant="secondary" size="sm" aria-label="Try {title} now" onclick={() => onRetry(job)}>Try now</Button>{/if}
		{#if canSearch}<Button variant="secondary" size="sm" aria-label="Search Soulseek for {title}" onclick={() => onSearch(job)}>Search</Button>{/if}
	{/snippet}
</TrackRow>
