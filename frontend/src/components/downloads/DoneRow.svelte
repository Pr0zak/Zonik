<script>
	/**
	 * One finished download: cover, title, artist, what happened and when, then the file, where
	 * it came from and whether it was played. Selecting it opens the details, which hold Play,
	 * Open in library and Remove.
	 *
	 * job      completed list item (DC-7: outcome, upgrade, track, …)
	 * now      ms
	 * brief    leave out the source and played line (the short list on the overview)
	 * onOpen   (jobId) => void
	 */
	import { Check, CircleArrowUp } from 'lucide-svelte';
	import TrackRow from './TrackRow.svelte';
	import { formatSize, parseUTC } from '$lib/utils.js';
	import { doneOutcome, firstTrack, jobResult, sourceLabel, clockTime, dayTime, shortDate, ordinal, peerErrorClause } from '$lib/downloads/stage.js';

	let {
		job,
		now = Date.now(),
		selected = false,
		brief = false,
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
	function parseList(v) {
		if (Array.isArray(v)) return v;
		if (typeof v === 'string') { try { const x = JSON.parse(v); return Array.isArray(x) ? x : []; } catch { return []; } }
		return [];
	}
	function sameDay(a, b) {
		return a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() && a.getDate() === b.getDate();
	}
	/** "HH:MM" today, "Oct 17" before. */
	function whenShort(iso) {
		const d = parseUTC(iso);
		if (!d || Number.isNaN(d.getTime())) return '';
		return sameDay(d, new Date(now)) ? clockTime(iso) : shortDate(iso);
	}

	let t0 = $derived(firstTrack(job));
	let result = $derived(jobResult(job) || {});
	let outcome = $derived(doneOutcome(job));
	let muted = $derived(outcome?.kind === 'already_had');
	let title = $derived.by(() => {
		if (t0.artist && t0.track) return t0.track;
		const d = (job?.description || '').replace(/^Queued( for slot)?:\s*/i, '').replace(/\s*\(attempt\s+\d+.*?\)/i, '');
		const parts = d.split(' — ').filter(Boolean);
		if (parts.length >= 2) return `${parts[0]} — ${parts[1]}`;
		return d.trim() || 'Unknown track';
	});
	let fname = $derived(baseName(t0.filename) || baseName(result.filename) || '');
	let fmt = $derived(job?.track?.format || extOf(fname));
	let size = $derived(Number(job?.track?.file_size) || Number(t0.file_size) || Number(result.file_size) || 0);
	let peer = $derived(t0.username || result.username || '');
	let attempt = $derived(Number(job?.attempt ?? t0.attempt ?? result.attempt) || 0);
	let errors = $derived.by(() => {
		const fromJob = parseList(job?.source_errors);
		if (fromJob.length) return fromJob;
		const fromResult = parseList(result.source_errors);
		return fromResult.length ? fromResult : parseList(t0.source_errors);
	});
	// "2nd peer · NuagistTurtleize never answered in 120 s" when an earlier peer failed.
	let fromNote = $derived.by(() => {
		if (attempt <= 1 && !errors.length) return '';
		const clauses = errors.filter((e) => e && e.user !== peer).map((e) => peerErrorClause(e.user, e.error));
		const head = attempt > 1 ? `${ordinal(attempt)} peer` : '';
		return [head, ...clauses].filter(Boolean).join(', ');
	});
	let timeIso = $derived(job?.finished_at || job?.started_at || null);
	let trackId = $derived(job?.track_id || job?.track?.id || result.track_id || null);
	let played = $derived.by(() => {
		if (muted) return '';
		const tr = job?.track;
		if (!tr) return '';
		const n = Number(tr.play_count) || 0;
		if (!n) return 'not played yet';
		const last = parseUTC(tr.last_played_at);
		const fin = parseUTC(job?.finished_at);
		if (last && fin && last < fin) return `played ${n}× before`;
		return tr.last_played_at ? `played ${n}×, last ${whenShort(tr.last_played_at)}` : `played ${n}×`;
	});
	let artist = $derived(t0.artist && t0.track ? t0.artist : '');
	let state = $derived.by(() => {
		if (outcome?.kind === 'already_had') return { icon: Check, tone: 'mute', word: 'Already had it', extra: 'download discarded' };
		if (outcome?.kind === 'replaced') return { icon: CircleArrowUp, tone: 'good', word: 'Replaced', extra: outcome.label.replace(/^Replaced:?\s*/, '').replace(' → ', ' to ') };
		return { icon: Check, tone: 'good', word: 'Added', extra: '' };
	});
	let detail = $derived([dayTime(timeIso, now), state.extra, [fmt ? fmt.toUpperCase() : '', size > 0 ? formatSize(size) : ''].filter(Boolean).join(' ')].filter(Boolean).join(', '));
	let note = $derived(brief ? '' : [sourceLabel(job?.card), fromNote || (peer ? `from ${peer}` : ''), played].filter(Boolean).join(', '));
</script>

<TrackRow coverId={trackId} {title} {artist} icon={state.icon} tone={state.tone} word={state.word} {detail} {note} {selected}
	onOpen={onOpen && job?.id ? () => onOpen(job.id) : null} />
