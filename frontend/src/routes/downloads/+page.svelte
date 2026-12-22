<script>
	import { onMount, onDestroy, untrack, tick as svelteTick } from 'svelte';
	import { page } from '$app/state';
	import { replaceState } from '$app/navigation';
	import { api } from '$lib/api.js';
	import { addToast, activeTransfers, activeUploads, wsState, confirmAction } from '$lib/stores.js';
	import { currentUser, can, isAdmin } from '$lib/auth.js';
	import { onJobUpdate } from '$lib/websocket.js';
	import { formatSize, formatSpeed, formatETA, parseUTC, soulseekState } from '$lib/utils.js';
	import { setParams, openOverlay, closeOverlay, overlayOpen } from '$lib/urlstate.js';
	import { Download, Search, Zap, ShieldBan, Trash2, ChevronLeft, ChevronRight, RotateCcw, Eraser, CircleCheck, Wifi, Upload, ListOrdered, Pause, Ban, Clock, Disc3, ArrowLeft, Rows3 } from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Badge from '../../components/ui/Badge.svelte';
	import FilterPills from '../../components/ui/FilterPills.svelte';
	import Segmented from '../../components/ui/Segmented.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import DataTable from '../../components/ui/DataTable.svelte';
	import Modal from '../../components/ui/Modal.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import Pagination from '../../components/ui/Pagination.svelte';
	import SoulseekStatus from '../../components/downloads/SoulseekStatus.svelte';
	import IncidentBanner from '../../components/downloads/IncidentBanner.svelte';
	import GroupedList from '../../components/downloads/GroupedList.svelte';
	import LiveRow from '../../components/downloads/LiveRow.svelte';
	import FailedRow from '../../components/downloads/FailedRow.svelte';
	import DoneRow from '../../components/downloads/DoneRow.svelte';
	import BatchLine from '../../components/downloads/BatchLine.svelte';
	import NotAdded from '../../components/downloads/NotAdded.svelte';
	import RunRow from '../../components/downloads/RunRow.svelte';
	import JobDrawer from '../../components/downloads/JobDrawer.svelte';
	import { sourceLabel, clockTime, dayTime, afterFailure, shortDate, firstTrack, failureClass, doneOutcome, plural } from '$lib/downloads/stage.js';
	import { groups, runTotals, runDuration } from '$lib/downloads/groups.js';

	// Search state
	let searchQuery = $state('');
	let results = $state([]);
	let resultCount = $state(0);
	let resultUsers = $state(0);
	let searching = $state(false);
	let downloading = $state({});
	let searchDone = $state(false);
	let sortCol = $state('quality');
	let sortAsc = $state(false);
	let resultsPerPage = $state(50);

	// View state in the URL (DESIGN.md rule 7): the lane, period, filters, page and the search
	// query live in query params, so Back steps back through them and a reload keeps them.
	//   status = done | failed (absent: the overview, which holds what is live; the dashboard's
	//            active/completed still read)
	//   run    = a run's id: only that run's songs
	//   scope  = week | month (absent: 24 hours)   stage = transferring | searching (overview)
	//   reason = a failed bucket (Failed)          outcome = new | replaced | already_had | played (Done)
	//   offset = page offset of Live or Done       q = the Soulseek search
	//   fmt = flac | 320 | 256 (results filter)    rp = results page (from 1)
	const sp = $derived(page.url.searchParams);
	const FORMATS = ['all', 'flac', '320', '256'];
	let formatFilter = $derived(FORMATS.includes(sp.get('fmt')) ? sp.get('fmt') : 'all');
	let resultsPage = $derived(Math.max(0, (parseInt(sp.get('rp') || '1', 10) || 1) - 1));
	function setFormatFilter(v) { setParams({ fmt: v === 'all' ? null : v, rp: null }, { push: false }); }
	function setResultsPage(p) { setParams({ rp: p > 0 ? p + 1 : null }, { push: false }); }

	// Per-result inline download status: key = username+filename → { status, jobId }
	// status: 'queued' | 'searching' | 'downloading' | 'completed' | 'failed'
	let resultStatuses = $state({});
	// Set when /download/search refused the query: the blacklist reason replaces "No results".
	let searchBlacklisted = $state(null);
	const FORMAT_ORDER = { flac: 0, wav: 1, alac: 1, mp3: 2, m4a: 3, ogg: 3, opus: 3 };

	function sortResults(list) {
		return [...list].sort((a, b) => {
			let cmp = 0;
			if (sortCol === 'quality') {
				// Format → slots_free → size
				cmp = (FORMAT_ORDER[a.extension] ?? 9) - (FORMAT_ORDER[b.extension] ?? 9);
				if (cmp === 0) cmp = (b.slots_free ? 1 : 0) - (a.slots_free ? 1 : 0);
				if (cmp === 0) cmp = b.size - a.size;
			} else if (sortCol === 'format') {
				cmp = (FORMAT_ORDER[a.extension] ?? 9) - (FORMAT_ORDER[b.extension] ?? 9);
			} else if (sortCol === 'bitrate') {
				cmp = (b.bitrate || 0) - (a.bitrate || 0);
			} else if (sortCol === 'size') {
				cmp = b.size - a.size;
			} else if (sortCol === 'user') {
				cmp = a.username.localeCompare(b.username);
			}
			return sortAsc ? -cmp : cmp;
		});
	}

	function toggleSort(col) {
		if (sortCol === col) { sortAsc = !sortAsc; }
		else { sortCol = col; sortAsc = false; }
	}

	let allFilteredResults = $derived(
		sortResults(
			formatFilter === 'all' ? results :
			formatFilter === 'flac' ? results.filter(r => r.extension === 'flac') :
			formatFilter === '320' ? results.filter(r => r.bitrate >= 320 || r.extension === 'flac') :
			formatFilter === '256' ? results.filter(r => r.bitrate >= 256 || r.extension === 'flac') :
			results
		)
	);

	let filteredResults = $derived(
		allFilteredResults.slice(resultsPage * resultsPerPage, (resultsPage + 1) * resultsPerPage)
	);

	let totalResultPages = $derived(Math.ceil(allFilteredResults.length / resultsPerPage));

	let formatCounts = $derived({
		all: results.length,
		flac: results.filter(r => r.extension === 'flac').length,
		high: results.filter(r => r.bitrate >= 320 || r.extension === 'flac').length,
		mid: results.filter(r => r.bitrate >= 256 || r.extension === 'flac').length,
	});

	// Blacklist state
	let blacklist = $state([]);
	let blArtist = $state('');
	let blTrack = $state('');
	let blReason = $state('');
	let showBlacklist = $state(false);
	let blSearch = $state('');
	let blSearching = $state(false);
	let blSearchResults = $state([]);
	let blFilter = $state('');
	let filteredBlacklist = $derived(
		blFilter.trim()
			? blacklist.filter(e =>
				e.artist.toLowerCase().includes(blFilter.toLowerCase()) ||
				(e.track && e.track.toLowerCase().includes(blFilter.toLowerCase())))
			: blacklist
	);

	// --- Overview and lists --------------------------------------------------------------
	// The overview shows what is running, the finished runs, what was not added and what just
	// was. Done, Failed and one run open as a full list in its place. One period drives them
	// all: it is sent as `since` in UTC. Live rows are never scoped.
	const SCOPES = [
		{ value: 'day', label: '24 hours', days: 1, phrase: 'in the last 24 hours' },
		{ value: 'week', label: '7 days', days: 7, phrase: 'in the last 7 days' },
		{ value: 'month', label: '30 days', days: 30, phrase: 'in the last 30 days' },
	];
	const STATUS_QUERY = { live: 'pending,running', completed: 'completed', failed: 'failed' };
	const LIVE_LIMIT = 200; // live rows per request; more than this pages
	const DONE_PAGE = 200; // Done rows per request ("Show all" past this pages)
	const GROUP_LIMIT = 8; // live rows per group before "Show N more"
	const RUNS_SHOWN = 8; // runs on the overview before "Show all"
	const RECENT_SHOWN = 5; // songs under "Just added"
	// 1 s clock: relative times, chip ages, elapsed cells.
	let tick = $state(Date.now());
	let scope = $derived(SCOPES.some(x => x.value === sp.get('scope')) ? sp.get('scope') : 'day');
	let scopeInfo = $derived(SCOPES.find(x => x.value === scope) || SCOPES[0]);
	// Moves in steps of ten minutes, so replies to one load all carry the same period.
	let sinceISO = $derived(new Date(Math.floor(tick / 600000) * 600000 - scopeInfo.days * 86400000).toISOString());

	const BUCKET_OF_CLASS = { not_found: 'not_found', no_better: 'no_better', rejected: 'rejected', peer: 'peer', cancelled: 'infra', infra: 'infra', orphan: 'infra' };
	const LANE_OF = { live: 'live', active: 'live', done: 'completed', completed: 'completed', failed: 'failed' };
	const LANE_PARAM = { live: null, completed: 'done', failed: 'failed' };
	const OUTCOMES = ['new', 'replaced', 'already_had', 'played'];
	let jobStatusFilter = $derived(LANE_OF[sp.get('status')] || 'live'); // 'live' | 'completed' | 'failed'
	let runId = $derived(jobStatusFilter === 'live' ? sp.get('run') : null);
	let view = $derived(runId ? 'run' : jobStatusFilter); // what the page shows: 'live' is the overview
	// Live narrowed from a Soulseek status row: 'transferring' | 'searching'
	let stageFilter = $derived(jobStatusFilter === 'live' && ['transferring', 'searching'].includes(sp.get('stage')) ? sp.get('stage') : null);
	let pageOffset = $derived(Math.max(0, parseInt(sp.get('offset') || '0', 10) || 0));
	let liveJobs = $state([]);
	let liveOffset = $derived(jobStatusFilter === 'live' ? pageOffset : 0);
	let doneJobs = $state([]);
	let doneLimit = $state(25);
	let doneOffset = $derived(jobStatusFilter === 'completed' ? pageOffset : 0);
	let doneOutcomeFilter = $derived(jobStatusFilter === 'completed' && OUTCOMES.includes(sp.get('outcome')) ? sp.get('outcome') : 'all');
	let failedItems = $state([]); // GET /jobs/failed-tracks items reshaped as list items (one per track)
	// Failed pill: a bucket key or null (all); the dashboard links with a raw class (?reason=not_found).
	let failedClass = $derived(jobStatusFilter === 'failed' ? (BUCKET_OF_CLASS[sp.get('reason')] || null) : null);
	let failureGroups = $state([]); // GET /jobs/failures: [{reason, label, count}] (job rows per bucket)
	let failedWeekCount = $state(null);
	let loadedTabs = $state({});
	let apiRuns = $state(null); // GET /jobs/runs items | null (not loaded / older server)
	let runsFrom = $state(null); // the runs list starts here: older rows of the period were left out
	let allRuns = $state(false);
	let runDetail = $state(null); // GET /jobs/runs/items { run, items } of ?run=
	let recentJobs = $state([]); // newest songs added, for the overview

	// Server-side counts (independent of paging), scoped by `since`.
	let jobStatusCounts = $state({ active: 0, completed: 0, failed: 0 });

	const n = (v) => (Number.isFinite(Number(v)) ? Number(v) : 0);
	const nowNaiveISO = () => new Date().toISOString().replace('Z', '');

	function parseJobResult(job) {
		if (!job?.result) return null;
		if (typeof job.result === 'object') return job.result;
		try { return JSON.parse(job.result); } catch { return null; }
	}

	function parseJobTracks(job) {
		if (!job?.tracks) return null;
		if (Array.isArray(job.tracks)) return job.tracks;
		try { return JSON.parse(job.tracks); } catch { return null; }
	}

	const KNOWN_EXTENSIONS = new Set(['flac', 'mp3', 'wav', 'alac', 'm4a', 'ogg', 'opus', 'aiff', 'ape']);
	function fileExtension(filename) {
		if (!filename || typeof filename !== 'string' || !filename.includes('.')) return '';
		const ext = filename.split('.').pop()?.toLowerCase().trim() || '';
		return KNOWN_EXTENSIONS.has(ext) ? ext : '';
	}

	/** "Artist — Track" from tracks[0], else the description's first two " — " parts. */
	function jobTitle(job, fallback = 'Unknown track') {
		const t = firstTrack(job);
		if (t.artist && t.track) return `${t.artist} — ${t.track}`;
		const d = (job?.description || '').replace(/^Queued( for slot)?:\s*/i, '').replace(/\s*\(attempt\s+\d+.*?\)/i, '');
		const parts = d.split(' — ').filter(Boolean);
		if (parts.length >= 2) return `${parts[0]} — ${parts[1]}`;
		return d.trim() || fallback;
	}

	/** "HH:MM" today, "HH:MM tomorrow", else "Oct 17 HH:MM". */
	function whenLong(iso) {
		const d = parseUTC(iso);
		if (!d || Number.isNaN(d.getTime())) return '';
		if (d.toDateString() === new Date(tick).toDateString()) return clockTime(iso);
		if (d.toDateString() === new Date(tick + 86400000).toDateString()) return `${clockTime(iso)} tomorrow`;
		return `${shortDate(iso)} ${clockTime(iso)}`;
	}

	// --- Live status (GET /api/download/status, DC-12) ----------------------------------
	// Limits from settings, stage counts over every active job, the pacer and the Soulseek
	// connection. Polled every 5 s while anything is live, every 30 s otherwise; it also
	// seeds the transfer/upload stores the WebSocket keeps live, and refreshes the batches.
	let status = $state(null);
	let limits = $derived(status?.limits ?? null);
	let stages = $derived(status?.stages ?? null);
	let pacer = $derived(status?.pacer ?? null);
	// Soulseek in one set of words; sharing only works while it is connected.
	let slskState = $derived(status ? soulseekState(status.soulseek) : null);
	let batches = $state([]); // GET /download/batches items | null (older server: backlog not counted)
	let statusTimer;
	let tickTimer;
	let lastFallbackAt = 0;
	let statusKickAt = 0;
	let destroyed = false;

	async function loadStatus() {
		try {
			const data = await api.getDownloadStatus();
			status = data;
			// With the socket down the poll is the only source, so an empty list must clear too.
			if (data.downloads?.length || !$wsState.connected) activeTransfers.set(data.downloads || []);
			activeUploads.set(data.uploads || []);
		} catch {}
		try { batches = (await api.getDownloadBatches())?.items || []; } catch { batches = null; }
	}

	function scheduleStatus() {
		clearTimeout(statusTimer);
		if (destroyed) return;
		statusTimer = setTimeout(async () => {
			await loadStatus();
			scheduleStatus();
		}, (stages?.live ?? 0) > 0 ? 5000 : 30000);
	}

	// Tab-title badge: files moving bytes right now.
	let transferringCount = $derived(stages?.transferring ?? $activeTransfers.filter(t => t.state === 'transferring').length);
	let wsAgeS = $derived($wsState.lastMessageAt ? Math.max(0, Math.round((tick - $wsState.lastMessageAt) / 1000)) : null);

	// --- Counts, summary, quiet-state facts ---------------------------------------------
	// Scoped loads drop a reply that arrives after the scope changed, so a quick
	// Today → 7 days toggle never leaves one tab's numbers on the other scope.
	async function loadJobCounts() {
		const s = sinceISO;
		try {
			const c = await api.getJobCounts('download,bulk_download', s);
			if (s !== sinceISO) return;
			jobStatusCounts = {
				active: c.active ?? ((c.pending || 0) + (c.running || 0)),
				// Older servers lack the scoped keys: fall back to the all-time ones.
				completed: c.completed_since ?? c.completed ?? 0,
				failed: c.failed_since ?? c.failed ?? 0,
			};
		} catch {}
		loadSummary();
	}

	// A burst of job_update frames (one per stage change) refreshes the counts at most twice a second.
	let countsTimer;
	function refreshCountsSoon() {
		if (countsTimer) return;
		countsTimer = setTimeout(() => { countsTimer = null; loadJobCounts(); }, 500);
	}

	// GET /api/jobs/summary (DC-9): outcomes, failed buckets, next, last finished.
	let summary = $state(null);
	let summaryLoadedAt = 0;
	async function loadSummary(force = false) {
		if (!force && Date.now() - summaryLoadedAt < 10000) return;
		summaryLoadedAt = Date.now();
		const s = sinceISO;
		try {
			const d = await api.getJobsSummary(s);
			if (s === sinceISO) summary = d;
		} catch {}
	}

	// Backoff ledger summary: next scheduled runs (Queue tile, quiet state) and retries due today.
	let attemptsSummary = $state(null);
	let firstDueAt = $state(null);
	let quietLoadedAt = 0;
	let localEndOfDayISO = $derived.by(() => {
		const d = new Date(tick);
		d.setHours(23, 59, 59, 999);
		return d.toISOString();
	});

	async function loadQuiet(force = false) {
		if (!force && Date.now() - quietLoadedAt < 30000) return;
		quietLoadedAt = Date.now();
		const eod = localEndOfDayISO;
		const [sum, due] = await Promise.allSettled([api.getAttemptsSummary(eod), api.getDownloadAttempts(eod, 1)]);
		if (sum.status === 'fulfilled') attemptsSummary = sum.value;
		firstDueAt = due.status === 'fulfilled' ? due.value?.items?.[0]?.next_retry_at || null : null;
		loadSummary(force);
	}

	let nextRun = $derived.by(() => {
		const r = attemptsSummary?.next_runs?.[0];
		return r?.next_run_at ? { at: r.next_run_at, label: r.label } : null;
	});

	let quietText = $derived.by(() => {
		const parts = [];
		const lf = summary?.last_finished;
		if (lf?.finished_at) {
			const what = [lf.artist, lf.track].filter(Boolean).join(' — ');
			parts.push(`Last job finished ${whenLong(lf.finished_at)}: ${sourceLabel(lf.card)}${what ? `, ${what}` : ''}.`);
		}
		const next = attemptsSummary?.next_runs || [];
		if (next.length) {
			parts.push(`Next scheduled runs: ${next.slice(0, 4).map(r => `${r.label} ${whenLong(r.next_run_at)}`).join(', ')}.`);
		}
		const dueNow = attemptsSummary?.due_now || 0;
		const dueToday = attemptsSummary?.due_before || 0;
		if (dueNow) parts.push(`${plural(dueNow, 'song')} ${dueNow === 1 ? 'is' : 'are'} due to be tried again now.`);
		else if (dueToday) parts.push(`${plural(dueToday, 'song')} ${dueToday === 1 ? 'is' : 'are'} tried again today${firstDueAt ? `, the first at ${clockTime(firstDueAt)}` : ''}.`);
		return parts.join(' ');
	});

	// The backoff list is a sheet over the page: a history entry, so Back closes it.
	let backoffOpen = $derived(overlayOpen('backoff'));
	let backoffRows = $state([]);
	let backoffLoading = $state(false);
	function openBackoffList() {
		openOverlay('backoff');
	}
	async function loadBackoffList() {
		backoffLoading = true;
		try { backoffRows = (await api.getDownloadAttempts(null, 200))?.items || []; } catch { backoffRows = []; }
		finally { backoffLoading = false; }
	}
	// Loads whenever the sheet opens, also when Forward reopens it.
	$effect(() => { if (backoffOpen) untrack(loadBackoffList); });

	let runningRetries = $state(false);
	async function runRetriesNow() {
		runningRetries = true;
		try {
			const r = await api.runDueRetries(localEndOfDayISO);
			const q = r?.queued ?? 0;
			addToast(q ? `Queued ${plural(q, 'retry', 'retries')}` : 'Nothing was due; no retries queued', q ? 'success' : 'info');
			loadQuiet(true);
		} catch (e) {
			addToast(`Couldn't queue the retries: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			runningRetries = false;
		}
	}

	// --- Incidents (DC-17): one banner for restart / outage waves ------------------------
	let incidents = $state([]);
	let incidentBusy = $state(false);
	let incidentsAt = 0;
	async function loadIncidents() {
		incidentsAt = Date.now();
		// Server default window (7 days): yesterday's restart still shows on Today.
		try { incidents = (await api.getIncidents())?.items || []; } catch {}
	}

	async function retryIncident(inc) {
		incidentBusy = inc.id;
		try {
			const r = await api.retryIncident(inc.id);
			if (r?.error) throw new Error(r.error);
			const t = r?.tracks ?? 0;
			addToast(t ? `Re-queued ${plural(t, 'download')} from the incident` : 'Nothing left to retry in this incident', t ? 'success' : 'info');
			await loadIncidents();
			loadJobs();
		} catch (e) {
			addToast(`Couldn't retry: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			incidentBusy = false;
		}
	}

	async function dismissIncident(inc) {
		incidentBusy = inc.id;
		try {
			const r = await api.dismissIncident(inc.id);
			if (r?.error) throw new Error(r.error);
			const d = r?.dismissed ?? 0;
			if (d) {
				incidents = incidents.map(i => (i.id === inc.id ? { ...i, dismissed: true } : i));
				addToast(`Dismissed: ${plural(d, 'row')} marked on the server`, 'success');
			} else {
				addToast('Not dismissed: the server found no rows for this incident', 'warning');
			}
			loadIncidents();
		} catch (e) {
			addToast(`Couldn't dismiss it: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			incidentBusy = false;
		}
	}

	/** "yesterday's 142 are in the banner" for the infra group's reason clause. */
	let incidentNote = $derived.by(() => {
		const inc = incidents.find(i => i && !i.dismissed);
		if (!inc) return '';
		const d = parseUTC(inc.start);
		const c = n(inc.count);
		const verb = c === 1 ? 'is' : 'are';
		if (!d || Number.isNaN(d.getTime())) return `${c} more ${verb} in the banner`;
		const today = new Date(tick);
		const yesterday = new Date(tick - 86400000);
		if (d.toDateString() === today.toDateString()) return `today's ${c} ${verb} in the banner`;
		if (d.toDateString() === yesterday.toDateString()) return `yesterday's ${c} ${verb} in the banner`;
		return `the ${c} from ${shortDate(inc.start)} ${verb} in the banner`;
	});

	// --- Tabs, scope, strip filters -------------------------------------------------------
	const LIST_TITLE = { completed: 'Added and already had', failed: 'Not added' };
	let runTitle = $derived(runDetail?.run ? runDetail.run.label || sourceLabel(runDetail.run.card) : 'Run');

	// Lane and period changes are history entries (push); the loads follow the URL in the
	// effect below, so Back and a reload land on the same lists.
	const LANE_RESET = { run: null, stage: null, reason: null, outcome: null, offset: null };
	function setJobFilter(v) {
		if (!STATUS_QUERY[v]) return;
		if (v === jobStatusFilter) return;
		setParams({ status: LANE_PARAM[v], ...LANE_RESET });
	}

	function setScope(v) {
		if (v === scope) return;
		setParams({ scope: v === 'day' ? null : v, offset: null });
	}

	/** The query string with these params changed (null removes one), for links. */
	function hrefWith(params) {
		const url = new URL(page.url);
		for (const [k, v] of Object.entries(params)) {
			if (v == null || v === '') url.searchParams.delete(k);
			else url.searchParams.set(k, String(v));
		}
		return url.pathname + url.search;
	}

	// The Soulseek status rows link to the lane they describe: a second tap on an active
	// stage filter shows the whole Live list again.
	let activeTile = $derived(
		stageFilter
	);
	function tileHref(key) {
		if (key === 'added') return hrefWith({ status: 'done', ...LANE_RESET });
		if (key === 'transferring' || key === 'searching') {
			return hrefWith({ status: null, ...LANE_RESET, stage: stageFilter === key ? null : key });
		}
		return hrefWith({ status: null, ...LANE_RESET });
	}

	let lastScope = null;
	let lastView = null;
	let lastOffset = null;
	$effect(() => {
		const sc = scope;
		const v = runId ? `run:${runId}` : view;
		const off = pageOffset;
		untrack(() => {
			if (lastScope === null) { lastScope = sc; lastView = v; lastOffset = off; return; } // onMount loads the first view
			const scopeChanged = sc !== lastScope;
			const viewChanged = v !== lastView;
			const offChanged = off !== lastOffset;
			lastScope = sc; lastView = v; lastOffset = off;
			if (viewChanged && runId) { runDetail = null; loadedTabs = { ...loadedTabs, run: false }; }
			if (scopeChanged) {
				doneLimit = 25;
				apiRuns = null;
				allRuns = false;
				failedWeekCount = null;
				summaryLoadedAt = 0;
				runsLoadedAt = 0;
				loadJobs();
			} else if (viewChanged || offChanged) {
				loadJobs(false);
			}
		});
	});

	// --- Loading --------------------------------------------------------------------------
	let loadSeq = 0;
	async function loadJobs(withCounts = true) {
		if (withCounts) loadJobCounts();
		const tab = view;
		const seq = ++loadSeq;
		try {
			if (tab === 'failed') {
				loadFailureGroups();
				loadSummary();
				if (scope === 'day' && failedWeekCount == null) loadFailedWeek();
				await loadFailedTracks(seq);
			} else if (tab === 'completed') {
				const data = await api.getDownloadHistory(doneOffset, Math.min(Math.max(25, doneLimit), DONE_PAGE), STATUS_QUERY.completed, null, null, sinceISO);
				if (seq !== loadSeq) return;
				doneJobs = data.items || data;
				loadSummary();
			} else if (tab === 'run') {
				const d = await api.getDownloadRunItems(runId);
				if (seq !== loadSeq) return;
				runDetail = d;
			} else {
				loadRuns();
				loadRecent();
				loadFailureGroups();
				loadSummary();
				const data = await api.getDownloadHistory(liveOffset, LIVE_LIMIT, STATUS_QUERY.live);
				if (seq !== loadSeq) return;
				liveJobs = data.items || data;
				if (!liveJobs.length) loadQuiet();
			}
		} catch (e) {
			console.error('Download list load failed:', e);
		}
		if (seq === loadSeq) loadedTabs = { ...loadedTabs, [tab]: true };
	}

	async function loadFailureGroups() {
		const s = sinceISO;
		let d = [];
		try { d = await api.getDownloadFailures(s); } catch {}
		if (s === sinceISO) failureGroups = d;
	}

	async function loadFailedWeek() {
		try {
			const c = await api.getJobCounts('download,bulk_download', new Date(Date.now() - 7 * 86400000).toISOString());
			failedWeekCount = c.failed_since ?? null;
		} catch {}
	}

	/** A failed-tracks item (DC-20) in the list-item shape the rows and groups read. */
	function failedItemToJob(it) {
		const lj = it.last_job || {};
		return {
			...it,
			id: lj.id ?? it.attempt_key,
			status: 'failed',
			failure_class: it.class ?? null,
			finished_at: lj.finished_at ?? null,
			source_errors: lj.source_errors ?? [],
			search: lj.search ?? null,
			result: JSON.stringify({ message: lj.message ?? '', source_errors: lj.source_errors ?? [], search: lj.search ?? null }),
			tracks: JSON.stringify([{ artist: it.artist, track: it.track }]),
		};
	}

	async function loadFailedTracks(seq) {
		try {
			const d = await api.getFailedTracks(sinceISO);
			if (seq !== loadSeq) return;
			failedItems = (d?.items || []).map(failedItemToJob);
		} catch {
			// Older server: the plain failed list, one row per job.
			const d = await api.getDownloadHistory(0, 200, STATUS_QUERY.failed, null, null, sinceISO);
			if (seq !== loadSeq) return;
			failedItems = d.items || d;
		}
	}

	// The runs are counted over up to a thousand rows: at most one request every 15 s, unless forced.
	let runsLoadedAt = 0;
	let runsTimer;
	async function loadRuns(force = false) {
		clearTimeout(runsTimer);
		const wait = runsLoadedAt + 15000 - Date.now();
		if (!force && wait > 0) {
			// The last change of a run still lands: ask again when the wait is over.
			runsTimer = setTimeout(() => { if (!destroyed && view === 'live') loadRuns(); }, wait + 100);
			return;
		}
		runsLoadedAt = Date.now();
		const s = sinceISO;
		try {
			const d = await api.getDownloadRuns(s);
			if (s !== sinceISO) return;
			apiRuns = d?.items || [];
			runsFrom = d?.listed_from || null;
		} catch {
			if (s === sinceISO && apiRuns === null) apiRuns = [];
		}
	}

	async function loadRecent() {
		const s = sinceISO;
		try {
			const d = await api.getDownloadHistory(0, 25, STATUS_QUERY.completed, null, null, s);
			if (s === sinceISO) recentJobs = (d.items || d).filter(j => doneOutcome(j)?.kind !== 'already_had').slice(0, RECENT_SHOWN);
		} catch {}
	}

	// --- Transfers ------------------------------------------------------------------------
	function getTransferForJob(job) {
		if (!job || job.status !== 'running') return null;
		const direct = $activeTransfers.find(tr => tr.job_id === job.id);
		if (direct) return direct;
		// Legacy transfers that pre-date the job_id link: match tracks[0] peer + file.
		const t = firstTrack(job);
		if (!t.username || !t.filename) return null;
		return $activeTransfers.find(tr =>
			tr.username === t.username &&
			(tr.filename?.endsWith(t.filename) || tr.filename?.split(/[/\\]/).pop() === t.filename)
		) || null;
	}

	// Session median speed of the running transfers: a row under 10 % of it reads "slow".
	let medianSpeed = $derived.by(() => {
		const v = $activeTransfers.filter(tr => tr.state === 'transferring').map(tr => Number(tr.speed) || 0).filter(x => x > 0).sort((a, b) => a - b);
		if (!v.length) return 0;
		const m = Math.floor(v.length / 2);
		return v.length % 2 ? v[m] : (v[m - 1] + v[m]) / 2;
	});

	// --- Live tab -------------------------------------------------------------------------
	const STAGE_FILTER_GROUPS = { transferring: ['transferring'], searching: ['searching', 'queue_search'] };
	const STAGE_FILTER_LABEL = { transferring: 'transferring', searching: 'searching and waiting to search' };

	let liveRowCount = $derived(liveJobs.filter(j => j.status === 'pending' || j.status === 'running').length);
	let liveGroupList = $derived.by(() => {
		const all = groups(liveJobs, 'live', {
			limits, nowMs: tick, transferFor: getTransferForJob, pacer, medianSpeed, batches: batches || [],
		});
		const keep = stageFilter ? STAGE_FILTER_GROUPS[stageFilter] : null;
		return keep ? all.filter(g => keep.includes(g.key)) : all;
	});
	// One list on the overview: each row says its own stage, closest to done first.
	let liveFlat = $derived.by(() => {
		const rows = liveGroupList.flatMap(g => g.rows);
		return rows.length ? [{ key: 'live', name: '', rows }] : [];
	});
	let backlogCount = $derived(batches == null ? null : batches.reduce((s, b) => s + (b && !b.cancelled ? n(b.pending) : 0), 0));
	let showQuiet = $derived(!!loadedTabs.live && liveRowCount === 0 && !(backlogCount > 0));

	// What is running: the imports this server hands out (they can be cancelled), then the other
	// runs with live rows, such as the scheduled scans.
	let runningRuns = $derived.by(() => {
		const byId = new Map((apiRuns || []).map(r => [String(r.id), r]));
		const out = [];
		for (const b of batches || []) {
			if (!b || b.cancelled || !(n(b.live) > 0 || n(b.pending) > 0)) continue;
			out.push({ key: String(b.id), batch: b, run: byId.get(String(b.id)) || null });
		}
		const seen = new Set(out.map(o => o.key));
		if (liveRowCount > 0) {
			for (const r of apiRuns || []) {
				if (n(r?.counts?.live) > 0 && !seen.has(String(r.id))) out.push({ key: String(r.id), batch: null, run: r });
			}
		}
		return out;
	});
	let finishedRuns = $derived.by(() => {
		const running = new Set(runningRuns.map(x => x.key));
		return (apiRuns || []).filter(r => r && !running.has(String(r.id)));
	});

	let cancellingIds = $state(new Set());
	let cancellingBatch = $state(null);

	async function cancelBatch(batch) {
		cancellingBatch = batch.id;
		try {
			const r = await api.cancelBatch(batch.id);
			if (r?.cancelled) {
				const rem = r.remaining ?? 0;
				addToast(`Import cancelled: ${plural(rem, 'track')} will not be submitted; live downloads keep going`, 'success');
			} else {
				addToast(`Not cancelled: ${r?.error || r?.detail || 'the server did not confirm'}`, 'warning');
			}
		} catch (e) {
			addToast(`Couldn't cancel: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			cancellingBatch = null;
			loadStatus();
		}
	}

	// --- Done tab -------------------------------------------------------------------------
	function playedSince(job) {
		const tr = job?.track;
		if (!tr || !(Number(tr.play_count) > 0)) return false;
		const last = parseUTC(tr.last_played_at);
		const fin = parseUTC(job.finished_at);
		return !!last && (!fin || last >= fin);
	}

	let doneFiltered = $derived(
		doneOutcomeFilter === 'all' ? doneJobs
			: doneOutcomeFilter === 'played' ? doneJobs.filter(playedSince)
				: doneJobs.filter(j => doneOutcome(j)?.kind === doneOutcomeFilter)
	);
	let doneGroupList = $derived(groups(doneFiltered.slice(0, doneLimit), 'done'));
	let doneTotal = $derived.by(() => {
		const o = summary?.outcomes || {};
		if (doneOutcomeFilter === 'new') return n(o.new);
		if (doneOutcomeFilter === 'replaced') return n(o.replaced);
		if (doneOutcomeFilter === 'already_had') return n(o.already_had);
		if (doneOutcomeFilter === 'played') return n(summary?.played_since);
		return jobStatusCounts.completed;
	});
	let doneShown = $derived(Math.min(doneFiltered.length, doneLimit));
	let donePills = $derived.by(() => {
		const o = summary?.outcomes || {};
		return [
			{ value: 'all', label: 'All', count: jobStatusCounts.completed },
			{ value: 'new', label: 'New', count: n(o.new) },
			{ value: 'replaced', label: 'Replaced', count: n(o.replaced) },
			{ value: 'already_had', label: 'Already had', count: n(o.already_had) },
			{ value: 'played', label: 'Played since', count: n(summary?.played_since) },
		].map(p => ({ ...p, color: 'downloads' }));
	});

	let doneTotals = $derived.by(() => {
		const o = summary?.outcomes;
		if (!o) return null;
		const added = n(o.new) + n(o.replaced);
		const fin = added + n(o.already_had);
		if (!fin) return null;
		const extra = [];
		if (summary.bytes_added) extra.push(formatSize(summary.bytes_added));
		if (summary.pct_lossless != null && added) extra.push(`${summary.pct_lossless} % FLAC`);
		const rest = [`${added.toLocaleString()} added${extra.length ? ` (${extra.join(', ')})` : ''}`];
		if (n(o.already_had)) rest.push(`${n(o.already_had).toLocaleString()} already had`);
		return { head: `${fin.toLocaleString()} finished ${scopeInfo.phrase}`, rest: rest.join(', ') };
	});

	function showMoreDone(step) {
		const total = doneTotal;
		doneLimit = step === 'all' ? Math.min(Math.max(total, 25), DONE_PAGE) : Math.min(doneLimit + step, DONE_PAGE);
		loadJobs(false);
	}

	let clearingCompleted = $state(false);
	async function askClearCompleted() {
		const ok = await confirmAction({
			title: `Delete the ${jobStatusCounts.completed.toLocaleString()} completed download records from ${scopeInfo.phrase} on the server?`,
			body: 'Only the download log rows go. Files in your music library stay.',
			confirm: 'Clear history',
		});
		if (ok) handleClearCompleted();
	}
	async function handleClearCompleted() {
		clearingCompleted = true;
		try {
			const r = await api.clearDownloadHistory('completed', null, sinceISO);
			const d = r?.deleted ?? 0;
			addToast(d ? `Deleted ${d} completed download record${d === 1 ? '' : 's'} on the server` : 'Nothing to clear', d ? 'success' : 'info');
			runsLoadedAt = 0;
			await loadJobs();
		} catch (e) {
			addToast(`Couldn't clear the history: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			clearingCompleted = false;
		}
	}

	// --- Failed tab -----------------------------------------------------------------------
	const FAILED_PILLS = [
		{ value: 'not_found', label: 'Not found', always: true },
		{ value: 'peer', label: 'Found, not sent', always: true },
		{ value: 'rejected', label: 'Not kept' },
		{ value: 'no_better', label: 'Nothing better' },
		{ value: 'infra', label: 'Interrupted', always: true },
	];

	/** Server row count of one bucket (GET /jobs/failures): what retry-failed?reason= re-queues. */
	function bucketCount(reason) {
		return n(failureGroups.find(g => g.reason === reason)?.count);
	}

	// An item stands for `count` failed rows of one track and its newest row decides the
	// class. Pills and groups both count rows per item bucket, so pills = groups = footer
	// even when one track failed in two classes within the scope.
	const itemBucket = (j) => BUCKET_OF_CLASS[failureClass(j) || 'orphan'] || 'infra';
	const itemRows = (j) => n(j.count) || 1;
	let failedBucketRows = $derived.by(() => {
		const t = {};
		for (const j of failedItems) t[itemBucket(j)] = (t[itemBucket(j)] || 0) + itemRows(j);
		return t;
	});
	let failedRowsListed = $derived(failedItems.reduce((s, j) => s + itemRows(j), 0));

	let failedPills = $derived([
		{ value: 'all', label: 'All', count: jobStatusCounts.failed, color: 'downloads' },
		...FAILED_PILLS.filter(p => p.always || n(failedBucketRows[p.value]) > 0)
			.map(p => ({ value: p.value, label: p.label, count: n(failedBucketRows[p.value]), color: 'downloads' })),
	]);

	let failedFiltered = $derived(failedClass ? failedItems.filter(j => itemBucket(j) === failedClass) : failedItems);
	let failedGroupList = $derived(
		groups(failedFiltered, 'failed', { incidentNote }).map(g => ({ ...g, count: g.rows.reduce((s, r) => s + itemRows(r), 0) }))
	);
	let failedNext = $derived.by(() => {
		const x = summary?.next;
		if (x) return { retry: n(x.retry), retired: n(x.retired), none: n(x.none) };
		const t = { retry: 0, retired: 0, none: 0 };
		for (const j of failedItems) {
			const k = j.next?.kind;
			if (k === 'retry') t.retry += 1; else if (k === 'retired') t.retired += 1; else t.none += 1;
		}
		return t;
	});
	let peerCount = $derived(bucketCount('peer'));

	// Jobs whose track was blacklisted from this page ("Stop trying"): NEXT reads "blacklisted".
	let stoppedIds = $state(new Set());
	let retiredRows = $derived(failedItems.filter(j => j.next?.kind === 'retired' && !stoppedIds.has(j.id)));

	const RETRY_NOTE = {
		not_found: "These weren't found last time.",
		no_better: "No better source was found last time.",
		infra: 'These stopped for reasons outside the track: cancelled, a restart or an outage.',
		rejected: "These downloaded but weren't kept: already in the library, no better, or the wrong song.",
	};
	let retrying = $state(false);
	async function askRetryFailed(reason, label, count) {
		const ok = await confirmAction({
			title: `Re-queue ${plural(count, 'failed download')} (${label.toLowerCase()})?`,
			body: `Each one is searched for again and gets a new entry; the failed entry it replaces is removed.${RETRY_NOTE[reason] ? ` ${RETRY_NOTE[reason]}` : ''}`,
			confirm: 'Retry',
			danger: false,
		});
		if (ok) retryFailed(reason);
	}
	async function retryFailed(reason) {
		retrying = true;
		try {
			const r = await api.retryFailedDownloads(reason, sinceISO);
			if (r?.error) throw new Error(r.error);
			const t = r?.tracks ?? 0;
			addToast(t ? `Re-queued ${t} download${t === 1 ? '' : 's'}` : 'Nothing to retry in this period', t ? 'success' : 'info');
			await loadJobs();
		} catch (e) {
			addToast(`Couldn't retry: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			retrying = false;
		}
	}

	// Stop trying: blacklist the track, drop its retry schedule, skip pending upgrades (DC-11).
	let stopping = $state(false);
	async function confirmStopTrying(id, title) {
		stopping = true;
		try {
			const r = await api.stopTrying(id);
			if (r?.error) {
				addToast(`Not blocked: ${r.error}`, 'warning');
			} else {
				stoppedIds = new Set([...stoppedIds, id]);
				const bits = [];
				if (r?.attempt_deleted) bits.push('retry schedule removed');
				if (r?.upgrades_skipped) bits.push(`${r.upgrades_skipped} upgrade${r.upgrades_skipped === 1 ? '' : 's'} skipped`);
				addToast(`Blocked ${title}${bits.length ? `, ${bits.join(', ')}` : ''}`, 'success');
				loadBlacklist();
			}
		} catch (e) {
			addToast(`Couldn't block it: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			stopping = false;
		}
	}

	// Stop retrying every retired track in the scope (one blacklist row each).
	let stoppingRetired = $state(false);
	async function askStopRetired() {
		const c = retiredRows.length;
		const ok = await confirmAction({
			title: `Block the ${plural(c, 'song given up on', 'songs given up on')} ${scopeInfo.phrase}?`,
			body: 'Each is blocked and loses its retry schedule, so scheduler, bulk and playlist runs stop picking it again. You can unblock any of them under Blocked downloads on the Downloads page.',
			confirm: 'Block',
		});
		if (ok) stopRetired();
	}
	async function stopRetired() {
		stoppingRetired = true;
		const rows = [...retiredRows];
		let ok = 0;
		const done = new Set(stoppedIds);
		for (const j of rows) {
			try {
				const r = await api.stopTrying(j.id);
				if (!r?.error) { ok += 1; done.add(j.id); }
			} catch {}
		}
		stoppedIds = done;
		addToast(ok === rows.length ? `Blocked ${plural(ok, 'song')}` : `Blocked ${ok} of ${plural(rows.length, 'song')}`, ok ? 'success' : 'warning');
		stoppingRetired = false;
		loadBlacklist();
		loadJobs();
	}

	// --- Row actions (honest: toast only what the server confirmed) -----------------------
	function searchByHand(q) {
		if (!q) return;
		searchQuery = q;
		searchSoulseek();
		// The search card moves into view once the results section is on the page.
		svelteTick().then(() => searchSection?.scrollIntoView({ behavior: 'smooth', block: 'start' }));
	}

	let wideScreen = $state(false);
	$effect(() => {
		const mq = window.matchMedia('(min-width: 1024px)');
		const on = () => (wideScreen = mq.matches);
		on();
		mq.addEventListener('change', on);
		return () => mq.removeEventListener('change', on);
	});

	let searchSection = $state(null);
	let searchInput = $state(null);
	/** The header's Search button: on a phone the search sits under the lists. */
	function jumpToSearch() {
		searchSection?.scrollIntoView({ behavior: 'smooth', block: 'start' });
		searchInput?.focus({ preventScroll: true });
	}

	function searchByHandFor(job) {
		const t = firstTrack(job);
		searchByHand(t.artist && t.track ? `${t.artist} - ${t.track}` : jobTitle(job, '').replace(/\s*—\s*/, ' - '));
	}

	/** Drop a row locally (the server already removed or replaced it). */
	function dropJobLocally(jobId) {
		liveJobs = liveJobs.filter(j => j.id !== jobId);
		doneJobs = doneJobs.filter(j => j.id !== jobId);
		failedItems = failedItems.filter(j => j.id !== jobId);
		recentJobs = recentJobs.filter(j => j.id !== jobId);
		if (runDetail) runDetail = { ...runDetail, items: runDetail.items.filter(j => j.id !== jobId) };
		if (selectedJobId === jobId) closeJob();
	}

	async function retryJob(jobId) {
		try {
			const r = await api.retryJob(jobId);
			if (r?.error) {
				addToast(`Not retried: ${r.error}`, 'warning');
				return;
			}
			addToast(`Retry started${r?.total > 1 ? ` (${r.total} tracks)` : ''}`, 'success');
			dropJobLocally(r?.replaced_job_id || jobId);
			await loadJobs();
		} catch (e) { addToast(`Couldn't retry: ${e.message || 'no answer from the server'}`, 'error'); }
	}

	async function cancelJob(jobId) {
		cancellingIds = new Set([...cancellingIds, jobId]);
		try {
			const r = await api.cancelJob(jobId);
			if (r?.error) {
				addToast(r.error === 'Job not cancellable' ? 'Not cancelled: it already finished' : `Not cancelled: ${r.error}`, 'warning');
				cancellingIds = new Set([...cancellingIds].filter(x => x !== jobId));
				await loadJobs();
				return;
			}
			addToast('Download cancelled', 'success');
		} catch (e) {
			cancellingIds = new Set([...cancellingIds].filter(x => x !== jobId));
			addToast(`Couldn't cancel: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	// Remove = delete the row on the server, behind a confirm.
	let removing = $state(false);
	async function askRemove(job) {
		const count = n(job.count) || 1;
		const what = count > 1
			? `This deletes its newest failed row on the server; the other ${plural(count - 1, 'failed row')} of this track in the period stay listed.`
			: 'This deletes the row on the server.';
		const ok = await confirmAction({
			title: `Remove ${jobTitle(job)} from the download history?`,
			body: `${what} Files in your library and the track's retry schedule are not touched.`,
			confirm: 'Remove',
		});
		if (ok) await confirmRemove(job.id, job.status);
	}
	async function confirmRemove(id, wasStatus) {
		removing = true;
		try {
			const r = await api.deleteJob(id);
			if (r?.error) {
				addToast(r.error === 'Job is active' ? 'Not removed: it is still running' : `Not removed: ${r.error}`, 'warning');
			} else {
				addToast('Removed on the server', 'success');
				dropJobLocally(id);
				loadJobCounts();
				if (wasStatus === 'failed') loadJobs(false);
			}
		} catch (e) {
			addToast(`Couldn't remove it: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			removing = false;
		}
	}

	async function askStop(job) {
		const title = jobTitle(job);
		const ok = await confirmAction({
			title: `Block ${title}?`,
			body: 'This also removes its retry schedule; scheduler, bulk and playlist runs skip it from now on. You can unblock it under Blocked downloads on the Downloads page.',
			confirm: 'Block',
		});
		if (ok) await confirmStopTrying(job.id, title);
	}

	// --- One run ---------------------------------------------------------------------------
	let runGroups = $derived.by(() => {
		const items = runDetail?.items || [];
		const of = (status) => items.filter(j => status.includes(j.status));
		return [
			{ key: 'live', name: 'In progress', rows: of(['pending', 'running']) },
			{ key: 'failed', name: 'Not added', rows: of(['failed']) },
			{ key: 'added', name: 'Added', rows: of(['completed']).filter(j => doneOutcome(j)?.kind !== 'already_had') },
			{ key: 'had', name: 'Already had', rows: of(['completed']).filter(j => doneOutcome(j)?.kind === 'already_had') },
		].filter(g => g.rows.length);
	});
	let runLine = $derived.by(() => {
		const r = runDetail?.run;
		if (!r) return '';
		const c = runTotals(r.counts);
		return [dayTime(r.start, tick), runDuration(r), `${c.added.toLocaleString()} added`, c.had ? `${c.had.toLocaleString()} already had` : '',
			c.missed ? `${c.missed.toLocaleString()} not added` : ''].filter(Boolean).join(', ');
	});

	// --- Drawer (R2-E1) -------------------------------------------------------------------
	// Opened as a shallow history entry (openOverlay), so the phone's Back closes it.
	let selectedJobId = $derived(overlayOpen('job') ? (page.state?.jobId ?? null) : null);
	let detailVersion = $state(0);
	let detailBumpAt = 0;
	let detailBumpTimer;

	function openRow(id) {
		if (selectedJobId === id) { closeJob(); return; }
		// Another row while the column is open: swap it in place, one entry for the drawer.
		if (selectedJobId) replaceState('', { ...page.state, overlay: 'job', jobId: id });
		else openOverlay('job', { jobId: id });
	}

	// Close the drawer once (history.back) and resolve when the entry is gone, so a navigation
	// that follows (a search from the drawer) never races the Back.
	let closing = null;
	function closeJob() {
		if (!overlayOpen('job')) return Promise.resolve();
		if (closing) return closing;
		closing = new Promise((resolve) => {
			const done = () => {
				window.removeEventListener('popstate', done);
				clearTimeout(timer);
				closing = null;
				svelteTick().then(resolve);
			};
			const timer = setTimeout(done, 500);
			window.addEventListener('popstate', done);
			closeOverlay('job');
		});
		return closing;
	}

	/** Refetch the drawer's detail on a job_update for it, at most every 2 s. */
	function bumpDetailSoon() {
		const wait = Math.max(0, 2000 - (Date.now() - detailBumpAt));
		clearTimeout(detailBumpTimer);
		detailBumpTimer = setTimeout(() => { detailBumpAt = Date.now(); detailVersion += 1; }, wait);
	}

	let selectedRow = $derived(
		selectedJobId
			? liveJobs.find(j => j.id === selectedJobId) || failedItems.find(j => j.id === selectedJobId)
				|| doneJobs.find(j => j.id === selectedJobId) || recentJobs.find(j => j.id === selectedJobId)
				|| runDetail?.items?.find(j => j.id === selectedJobId) || null
			: null
	);
	// Declared before drawerActions reads it: reading a $derived above its `let` throws on load.
	// Blacklist editing, bulk clear/retry and row deletion are admin-only on the server too.
	let isDlAdmin = $derived(can($currentUser, 'downloads.admin'));

	let drawerActions = $derived({
		cancel: (job) => cancelJob(job.id),
		retry: async (job) => { await retryJob(job.id); closeJob(); },
		stopTrying: isDlAdmin ? (job) => askStop(job) : undefined,
		remove: isDlAdmin ? (job) => askRemove(job) : undefined,
		// Same "Artist - Track" query as the row button, so the search's blacklist check applies.
		searchByHand: async (q, job) => { await closeJob(); if (job) searchByHandFor(job); else searchByHand(q); },
	});

	// Escape on a confirm opened from the drawer closes only the confirm (the drawer skips
	// keys while another aria-modal element is open).
	function closeDrawer() {
		closeJob();
	}

	function getResultInlineStatus(r) {
		const key = r.username + r.filename;
		// Check active transfers first for live progress
		const transfer = $activeTransfers.find(tr =>
			tr.username === r.username &&
			(tr.filename === r.filename || tr.filename?.endsWith(r.filename.split(/[/\\]/).pop()))
		);
		if (transfer) {
			const s = transfer.state;
			if (s === 'transferring' || s === 'connected') {
				return { status: 'downloading', progress: transfer.progress || 0, speed: transfer.speed, eta: transfer.eta_seconds, received: transfer.received_bytes, total: transfer.total_bytes };
			}
			if (s === 'completed') return { status: 'completed' };
			if (s === 'failed' || s === 'denied') return { status: 'failed' };
			return { status: 'queued' };
		}
		// Fall back to tracked status
		const tracked = resultStatuses[key];
		if (tracked) return tracked;
		return null;
	}

	function shortFilename(filename) {
		return filename?.split(/[/\\]/).pop() || filename;
	}

	function extractArtistFromPath(filename) {
		const parts = filename?.split(/[/\\]/) || [];
		if (parts.length >= 3) return parts[parts.length - 3];
		if (parts.length >= 2) return parts[parts.length - 2];
		return '';
	}

	function formatBitrate(br) {
		if (!br) return '';
		return `${br}k`;
	}

	/**
	 * Toast what a /api/download/trigger reply actually says. Returns the job id when a
	 * download was queued (or one was already running), else null. `key` resets the
	 * inline status of a search-result row that did not start.
	 */
	function handleTriggerReply(resp, key = null, startedLabel = 'Download started') {
		const reset = () => { if (key) delete resultStatuses[key]; };
		if (!resp || typeof resp !== 'object') {
			reset();
			addToast('Download not started: no reply from the server', 'warning');
			return null;
		}
		if (resp.error === 'blacklisted' || resp.blacklisted) {
			reset();
			addToast(`Not downloaded: it is blocked${resp.reason ? ` (${resp.reason})` : ''}`, 'warning');
			return null;
		}
		if (resp.status === 'in_library') {
			reset();
			addToast('Already in your library', 'info', 6000,
				resp.track_id ? { href: `/library?track=${encodeURIComponent(resp.track_id)}`, label: 'Open track' } : null);
			return null;
		}
		if (resp.status === 'already_downloading') {
			if (key) resultStatuses[key] = { status: 'searching', jobId: resp.job_id };
			addToast('Already downloading', 'info');
			return resp.job_id || null;
		}
		if (resp.status === 'skipped') {
			reset();
			addToast(`Skipped: ${resp.reason || 'not downloaded'}`, 'warning');
			return null;
		}
		if (resp.job_id) {
			if (key) resultStatuses[key] = { status: 'searching', jobId: resp.job_id };
			addToast(startedLabel, 'success');
			return resp.job_id;
		}
		reset();
		addToast(`Not downloaded: ${resp.error || resp.detail || 'the server did not queue it'}`, 'warning');
		return null;
	}

	async function postTrigger(body) {
		const r = await fetch('/api/download/trigger', {
			method: 'POST',
			headers: { 'Content-Type': 'application/json' },
			body: JSON.stringify(body),
		});
		let data = null;
		try { data = await r.json(); } catch {}
		if (!r.ok) {
			const d = data?.detail;
			throw new Error(typeof d === 'string' ? d : `API error: ${r.status}`);
		}
		return data;
	}

	// Blacklist
	async function searchLibraryForBlacklist() {
		if (!blSearch.trim()) return;
		blSearching = true;
		try {
			const data = await api.getArtists({ search: blSearch.trim(), limit: 20 });
			const artists = (data.artists || data || []).map(a => a.name).filter(Boolean);
			blSearchResults = artists;
			if (!artists.length) addToast('No matching artists found', 'warning');
		} catch (e) { addToast(`Couldn't search the library: ${e.message || 'no answer from the server'}`, 'error'); }
		finally { blSearching = false; }
	}

	async function loadBlacklist() {
		try {
			const r = await fetch('/api/download/blacklist');
			if (r.ok) blacklist = await r.json();
		} catch (e) { console.error(e); }
	}

	async function addBlacklistEntry() {
		if (!blArtist.trim()) return;
		try {
			await fetch('/api/download/blacklist', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({
					artist: blArtist.trim(),
					track: blTrack.trim() || null,
					reason: blReason.trim() || null,
				})
			});
			blArtist = ''; blTrack = ''; blReason = '';
			await loadBlacklist();
			addToast('Blocked', 'success');
		} catch (e) { addToast(`Couldn't block it: ${e.message || 'no answer from the server'}`, 'error'); }
	}

	async function removeBlacklistEntry(id) {
		try {
			await fetch(`/api/download/blacklist/${id}`, { method: 'DELETE' });
			await loadBlacklist();
		} catch (e) { addToast(`Couldn't unblock it: ${e.message || 'no answer from the server'}`, 'error'); }
	}

	// Soulseek Search
	// keepView: a reload or Back restoring ?q= keeps its format filter and results page.
	async function searchSoulseek({ keepView = false } = {}) {
		if (!searchQuery.trim()) return;
		searching = true;
		results = [];
		searchDone = false;
		// The query goes in the URL with replace: a reload repeats the search, Back leaves the page.
		setParams(keepView ? { q: searchQuery.trim() } : { q: searchQuery.trim(), fmt: null, rp: null }, { push: false });
		resultStatuses = {};
		searchBlacklisted = null;
		try {
			// Try to split "Artist - Track" for blacklist check, otherwise send as query
			const q = searchQuery.trim();
			const parts = q.split(/\s*[-–—]\s*/);
			// ai: this page shows the AI download advisor's pick (the server skips it otherwise)
			const body = parts.length >= 2
				? { artist: parts[0], track: parts.slice(1).join(' '), ai: true }
				: { query: q, ai: true };
			const data = await fetch('/api/download/search', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify(body)
			}).then(r => r.json());
			results = data.results || [];
			resultCount = data.count || 0;
			resultUsers = data.users || 0;
			searchDone = true;
			if (data.blacklisted) searchBlacklisted = { reason: data.reason || '' };
			else if (!results.length) addToast('No results found', 'warning');
		} catch (e) {
			addToast(`Couldn't search Soulseek: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			searching = false;
		}
	}

	function parseQuery() {
		const q = searchQuery.trim();
		const parts = q.split(/\s*[-–—]\s*/);
		if (parts.length >= 2) return { artist: parts[0], track: parts.slice(1).join(' ') };
		return { artist: q, track: q };
	}

	async function downloadFile(result) {
		const key = result.username + result.filename;
		downloading[key] = true;
		resultStatuses[key] = { status: 'queued' };
		try {
			const { artist, track } = parseQuery();
			const resp = await postTrigger({
				artist, track,
				username: result.username,
				filename: result.filename,
				source: 'manual',
			});
			handleTriggerReply(resp, key);
		} catch (e) {
			resultStatuses[key] = { status: 'failed' };
			addToast(`Couldn't start the download: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			downloading[key] = false;
		}
	}

	async function autoDownload() {
		try {
			const { artist, track } = parseQuery();
			const resp = await postTrigger({ artist, track, source: 'manual' });
			handleTriggerReply(resp, null, 'Auto-download started');
		} catch (e) {
			addToast(`Couldn't start the download: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	// The top bar's search sends /downloads?search=… or ?artist=…&track=… (also while this
	// page is open): turn it into ?q= and run it.
	$effect(() => {
		const a = sp.get('artist');
		const t = sp.get('track');
		const s = sp.get('search');
		if (!(a && t) && !s) return;
		untrack(() => {
			searchQuery = a && t ? `${a} - ${t}` : s;
			setParams({ artist: null, track: null, search: null }, { push: false }).then(() => searchSoulseek());
		});
	});

	// Uploads: files peers pulled from our shared library. Live via the WebSocket
	// `upload_progress` message; `sharing` mirrors the share_library setting.
	let sharing = $state(false);
	const UPLOAD_RANK = { transferring: 0, connected: 0, requested: 1, queued: 2, completed: 3, failed: 4, denied: 4 };
	const UPLOAD_BADGE = { transferring: 'info', connected: 'info', requested: 'default', queued: 'default', completed: 'success', failed: 'error', denied: 'warning' };
	const UPLOAD_LABEL = { transferring: 'Sending', connected: 'Connecting', requested: 'Requested', queued: 'Queued', completed: 'Done', failed: 'Failed', denied: 'Denied' };

	// Queue order is list order; the place counts only files still waiting for a slot.
	let uploadRows = $derived.by(() => {
		let place = 0;
		const rows = $activeUploads.map(u => ({ ...u, place: u.state === 'queued' ? ++place : 0 }));
		return rows
			.map((u, i) => [u, i])
			.sort((a, b) => (UPLOAD_RANK[a[0].state] ?? 5) - (UPLOAD_RANK[b[0].state] ?? 5) || a[1] - b[1])
			.map(([u]) => u);
	});
	let uploadSending = $derived($activeUploads.filter(u => u.state === 'transferring' || u.state === 'connected').length);
	let uploadSpeed = $derived($activeUploads.reduce((n, u) => n + (u.state === 'transferring' ? (u.speed || 0) : 0), 0));
	const baseName = (path) => (path || '').split(/[\\/]/).filter(Boolean).pop() || path;

	// WS job_update keys copied onto the list row (DC-3; final frame adds the outcome keys).
	const WS_MERGE_KEYS = ['tracks', 'card', 'stage', 'stage_since', 'attempt', 'of', 'username', 'queue_place', 'search',
		'failure_class', 'source_errors', 'track_id', 'already_in_library', 'failed_sources', 'error'];
	// Completion toasts only for downloads someone started by hand, and only when a file was added.
	const TOAST_CARDS = new Set(['dl:manual', 'dl:search', 'dl']);
	const toastedJobs = new Set();

	function maybeCompletionToast(wsJob, prev) {
		if (wsJob.already_in_library || toastedJobs.has(wsJob.id)) return;
		const card = wsJob.card ?? prev?.card;
		if (!TOAST_CARDS.has(card)) return;
		toastedJobs.add(wsJob.id);
		const t = parseJobTracks(prev || {})?.[0] || parseJobTracks(wsJob)?.[0] || {};
		let artist = t.artist, track = t.track;
		if (!artist || !track) {
			const parts = (wsJob.description || prev?.description || '').split(' — ');
			artist = artist || parts[0] || '';
			track = track || parts[1] || '';
		}
		const result = (prev && parseJobResult(prev)) || {};
		const fname = t.filename || result.filename || '';
		const fmt = fileExtension(fname.split(/[/\\]/).pop()).toUpperCase();
		const size = t.file_size || result.file_size || 0;
		const tail = [fmt, size ? formatSize(size) : ''].filter(Boolean).join(' ');
		const title = [artist, track].filter(Boolean).join(' — ') || 'download';
		addToast(`Added ${title}${tail ? `, ${tail}` : ''}`, 'success', 7000,
			wsJob.track_id ? { href: `/library?track=${encodeURIComponent(wsJob.track_id)}`, label: 'Open track' } : null);
	}

	let unsubJobUpdate;
	let loadJobsTimer;

	function mergeWs(row, wsJob) {
		const merged = {
			...row, status: wsJob.status, progress: wsJob.progress, total: wsJob.total,
			description: wsJob.description || row.description, result: wsJob.result || row.result,
			finished_at: wsJob.finished_at || row.finished_at,
		};
		for (const k of WS_MERGE_KEYS) {
			if (wsJob[k] !== undefined && wsJob[k] !== null) merged[k] = wsJob[k];
		}
		return merged;
	}

	function onDownloadUpdate(wsJob) {
		// Inline result statuses of the search results
		for (const [key, rs] of Object.entries(resultStatuses)) {
			if (rs.jobId === wsJob.id) {
				if (wsJob.status === 'completed') resultStatuses[key] = { status: 'completed', jobId: wsJob.id, trackId: wsJob.track_id || null };
				else if (wsJob.status === 'failed') resultStatuses[key] = { status: 'failed', jobId: wsJob.id };
				else if (wsJob.status === 'running' && ['connecting', 'queued_at_peer', 'transferring'].includes(wsJob.stage)) {
					resultStatuses[key] = { status: 'downloading', jobId: wsJob.id };
				}
			}
		}
		const live = wsJob.status === 'running' || wsJob.status === 'pending';
		const idx = liveJobs.findIndex(j => j.id === wsJob.id);
		const prev = idx >= 0 ? liveJobs[idx] : null;
		if (idx >= 0) {
			liveJobs[idx] = mergeWs(liveJobs[idx], wsJob);
		} else if (live && view === 'live') {
			// Optimistic insert: a job the list has not loaded yet shows at once.
			liveJobs = [mergeWs({ id: wsJob.id, type: wsJob.type, started_at: nowNaiveISO() }, wsJob), ...liveJobs];
		}
		if (cancellingIds.has(wsJob.id)) cancellingIds = new Set([...cancellingIds].filter(x => x !== wsJob.id));
		if (wsJob.status === 'completed') {
			maybeCompletionToast(wsJob, prev);
		}
		if (wsJob.id === selectedJobId) bumpDetailSoon();
		// A finished job lifts the summary's 10 s throttle; the debounced counts refresh
		// reloads it, so a burst of terminal frames costs one summary request, not one each.
		if (!live) {
			summaryLoadedAt = 0;
			const i = runDetail?.items?.findIndex(j => j.id === wsJob.id) ?? -1;
			if (i >= 0) runDetail.items[i] = mergeWs(runDetail.items[i], wsJob);
		}
		refreshCountsSoon();
		// Something went live while the status poll sleeps 30 s: refresh it now (at most every 3 s).
		if (live && !((stages?.live ?? 0) > 0) && Date.now() - statusKickAt > 3000) {
			statusKickAt = Date.now();
			loadStatus().then(scheduleStatus);
		}
		// Debounced reload — longer when many jobs are active, to spare the API.
		clearTimeout(loadJobsTimer);
		const activeCount = liveJobs.filter(j => j.status === 'running' || j.status === 'pending').length;
		loadJobsTimer = setTimeout(() => loadJobs(false), activeCount > 20 ? 10000 : activeCount > 5 ? 5000 : 2000);
	}

	onMount(() => {
		if (isDlAdmin) loadBlacklist();
		// The lane, period and filters come from the URL (deep links such as the dashboard's
		// /downloads?status=failed&reason=not_found read the same way).
		loadJobs();
		loadStatus().then(scheduleStatus);
		loadIncidents();
		loadQuiet();
		api.getServices().then(d => { sharing = !!d.slsk_share_library; }).catch(() => {});
		unsubJobUpdate = onJobUpdate((wsJob) => {
			if (wsJob.type === 'download' || wsJob.type === 'bulk_download') onDownloadUpdate(wsJob);
		});
		lastFallbackAt = Date.now();
		tickTimer = setInterval(() => {
			tick = Date.now();
			if (tick - incidentsAt >= 60000) loadIncidents();
			// Socket down: missed job_update/transfer_progress frames are recovered by polling.
			if (!$wsState.connected && tick - lastFallbackAt >= 10000) {
				lastFallbackAt = tick;
				loadJobs();
				loadStatus();
			}
		}, 1000);

		// A reload with ?q= repeats the search (the top bar's ?search= is handled by an effect).
		const q = sp.get('q');
		if (q && !sp.get('search') && !(sp.get('artist') && sp.get('track'))) {
			searchQuery = q;
			searchSoulseek({ keepView: true });
		}
	});

	onDestroy(() => {
		if (unsubJobUpdate) unsubJobUpdate();
		destroyed = true;
		clearInterval(tickTimer);
		clearTimeout(statusTimer);
		clearTimeout(loadJobsTimer);
		clearTimeout(countsTimer);
		clearTimeout(runsTimer);
		clearTimeout(detailBumpTimer);
	});
</script>

<svelte:head>
	<title>{transferringCount ? `(${transferringCount}) ` : ''}Downloads · Zonik</title>
</svelte:head>

<div class="dl page-w">
	<PageHeader title="Downloads" docTitle={false}>
		{#snippet actions()}
			<!-- The page's live feed (WebSocket), not Soulseek, whose state is in the Soulseek section. -->
			{#if !$wsState.connected}
				<span class="paused" role="status"><Clock class="w-4 h-4" />Live updates paused{wsAgeS != null ? `, last one ${wsAgeS} s ago` : ''}</span>
			{/if}
			<Segmented options={SCOPES} value={scope} onchange={setScope} label="Period" />
			{#if view === 'live'}
				<!-- On a phone the search sits under the lists. -->
				<Button variant="secondary" size="sm" class="lg:hidden max-md:min-h-[44px]" onclick={jumpToSearch}>
					<Search class="w-3.5 h-3.5" />Search
				</Button>
			{/if}
		{/snippet}
	</PageHeader>

	<!-- Incident banner only while an un-dismissed restart/outage wave exists. -->
	<IncidentBanner {incidents} onRetry={isDlAdmin ? retryIncident : null} onDismiss={isDlAdmin ? dismissIncident : null} busy={incidentBusy} now={tick} class="mb-3.5" />

	{#if view !== 'live'}
		<!-- One full list in place of the overview. Back returns to it, and so does this link. -->
		<a href={hrefWith({ status: null, ...LANE_RESET })} class="back" data-sveltekit-noscroll><ArrowLeft class="w-4 h-4" />All downloads</a>
		{#if searching || searchDone || sp.get('q')}
			<div class="stack mb-3.5" bind:this={searchSection}>{@render searchCard()}{#if searching || searchDone}{@render searchResults()}{/if}</div>
		{/if}
		<Section source={view === 'completed' ? 'lib' : 'slsk'} icon={view === 'completed' ? Disc3 : view === 'failed' ? Search : Rows3}
			title={view === 'run' ? runTitle : LIST_TITLE[view]}>
			{#if !loadedTabs[view]}
				<Skeleton variant="list-item" tone="high" count={5} />
			{:else if view === 'run'}
				{#if !runDetail?.run}
					<EmptyState compact title="This run is no longer listed">
						{#snippet icon()}<Rows3 class="w-6 h-6" />{/snippet}
					</EmptyState>
				{:else}
					<p class="text-[13px] text-[var(--text-muted)]">{runLine}</p>
					<GroupedList groups={runGroups}>
						{#snippet row(job)}
							{#if job.status === 'completed'}
								<DoneRow {job} now={tick} selected={selectedJobId === job.id} onOpen={openRow} />
							{:else if job.status === 'failed'}
								<FailedRow {job} now={tick} selected={selectedJobId === job.id} stopped={stoppedIds.has(job.id)}
									onSearch={searchByHandFor} onRetry={(j) => retryJob(j.id)} onOpen={openRow} />
							{:else}
								<LiveRow {job} transfer={getTransferForJob(job)} {limits} {pacer} {medianSpeed} now={tick}
									selected={selectedJobId === job.id} cancelling={cancellingIds.has(job.id)} onCancel={(j) => cancelJob(j.id)} onOpen={openRow} />
							{/if}
						{/snippet}
					</GroupedList>
				{/if}
			{:else if view === 'completed'}
				<div class="flex items-center justify-between flex-wrap gap-x-4 gap-y-2 mb-3">
					<FilterPills class="tap44" variant="outline" options={donePills} value={doneOutcomeFilter} onchange={(v) => setParams({ outcome: v === 'all' ? null : v })} />
					{#if doneTotals}
						<p class="text-[13px] text-[var(--text-muted)]"><b class="font-semibold text-[var(--text-primary)]">{doneTotals.head}</b>: {doneTotals.rest}.</p>
					{/if}
				</div>

				<GroupedList groups={doneGroupList}>
					{#snippet row(job)}
						<DoneRow {job} now={tick} selected={selectedJobId === job.id} onOpen={openRow} />
					{/snippet}
					{#snippet empty()}
						<EmptyState compact title={doneOutcomeFilter === 'all' ? 'No downloads finished in this period' : 'No rows match this filter'}>
							{#snippet icon()}<Download class="w-6 h-6" />{/snippet}
							{#snippet action()}
								{#if doneOutcomeFilter !== 'all'}
									<Button variant="secondary" size="sm" onclick={() => setParams({ outcome: null })}>Show all finished</Button>
								{:else if scope === 'day'}
									<Button variant="secondary" size="sm" onclick={() => setScope('week')}>Show the last 7 days</Button>
								{/if}
							{/snippet}
						</EmptyState>
					{/snippet}
					{#snippet footer()}
						<span>Showing {doneShown.toLocaleString()} of {doneTotal.toLocaleString()}, newest first</span>
						<span class="flex items-center gap-3 flex-wrap">
							{#if doneTotal > doneShown && doneLimit < DONE_PAGE}
								<button type="button" class="max-md:min-h-[44px] text-sky-400 hover:text-sky-300 font-medium transition-colors" onclick={() => showMoreDone(25)}>Show 25 more</button>
								<button type="button" class="max-md:min-h-[44px] text-sky-400 hover:text-sky-300 font-medium transition-colors" onclick={() => showMoreDone('all')}>Show all {doneTotal.toLocaleString()}</button>
							{/if}
							{#if isDlAdmin}
							<button type="button" class="inline-flex items-center gap-1 max-md:min-h-[44px] hover:text-rose-400 transition-colors disabled:text-[var(--disabled-ink)]" disabled={!jobStatusCounts.completed || clearingCompleted}
								onclick={askClearCompleted}>
								<Eraser class="w-3.5 h-3.5" />Clear completed history on the server
							</button>
							{/if}
						</span>
					{/snippet}
				</GroupedList>
				{#if doneLimit >= DONE_PAGE && jobStatusCounts.completed > DONE_PAGE}
					<Pagination total={jobStatusCounts.completed} offset={doneOffset} limit={DONE_PAGE} limitOptions={[]}
						onchange={(o) => setParams({ offset: o || null }, { push: false })} />
				{/if}

			{:else}
				<div class="flex items-center justify-between flex-wrap gap-x-4 gap-y-2 mb-2">
					<FilterPills class="tap44" variant="outline" options={failedPills} value={failedClass ?? 'all'} onchange={(v) => setParams({ reason: v === 'all' ? null : v })} />
					<div class="flex items-center gap-2 flex-wrap">
						{#if isDlAdmin && peerCount > 0}
							<!-- Peer problems only: never resurrects cancelled or infra rows -->
							<Button variant="secondary" size="sm" loading={retrying} onclick={() => askRetryFailed('peer', 'Found, but not sent', peerCount)}>
								<RotateCcw class="w-3.5 h-3.5" />Try the {peerCount.toLocaleString()} not sent now
							</Button>
						{/if}
						{#if isDlAdmin && retiredRows.length}
							<Button variant="ghost" size="sm" class="!text-rose-400" loading={stoppingRetired} onclick={askStopRetired}>
								<Ban class="w-3.5 h-3.5" />Block {plural(retiredRows.length, 'song given up on', 'songs given up on')}
							</Button>
						{/if}
					</div>
				</div>
				<p class="text-[13px] text-[var(--text-muted)] mb-1">
					<b class="font-semibold text-[var(--text-primary)]">{jobStatusCounts.failed.toLocaleString()} not added {scopeInfo.phrase}.</b> {afterFailure(failedNext)}
				</p>

				<GroupedList groups={failedGroupList}>
					{#snippet row(job)}
						<FailedRow {job} now={tick} selected={selectedJobId === job.id} stopped={stoppedIds.has(job.id)}
							onSearch={searchByHandFor} onRetry={(j) => retryJob(j.id)} onOpen={openRow} />
					{/snippet}
					{#snippet empty()}
						<EmptyState compact title={failedClass ? 'Nothing of this kind failed in this period' : 'Nothing failed in this period'}>
							{#snippet icon()}<CircleCheck class="w-6 h-6" />{/snippet}
						</EmptyState>
					{/snippet}
					{#snippet footer()}
						<span>{#if failedRowsListed < jobStatusCounts.failed}The newest {failedRowsListed.toLocaleString()} of {jobStatusCounts.failed.toLocaleString()} are listed.{/if}</span>
						{#if scope === 'day' && failedWeekCount != null}
							<button type="button" class="max-md:min-h-[44px] text-sky-400 hover:text-sky-300 font-medium transition-colors" onclick={() => setScope('week')}>
								Not added in 7 days ({failedWeekCount.toLocaleString()})
							</button>
						{/if}
					{/snippet}
				</GroupedList>

			{/if}
		</Section>
	{:else}
	<!-- Overview. Desktop: two independent columns. Phone: one column in the order set by .o1 to .o9. -->
	{#if searching || searchDone}
		<!-- Full width above the columns on desktop, under the search card on a phone. -->
		{#if wideScreen}<div class="mb-3.5">{@render searchResults()}</div>{/if}
	{/if}
	<div class="cols">
	<div class="col wide">
		<div class="o1">
		<Section source="slsk" icon={Download} title="Running now">
			{#if !loadedTabs.live}
				<Skeleton variant="list-item" tone="high" count={4} />
			{:else if showQuiet}
				{@const dueToday = attemptsSummary?.due_before || 0}
				{@const backoffTotal = attemptsSummary?.total || 0}
				<div class="flex items-start gap-4 flex-wrap pb-2">
					<div class="w-11 h-11 rounded-2xl bg-[var(--surface-container-high)] flex items-center justify-center flex-shrink-0 text-[var(--text-disabled)]">
						<Pause class="w-5 h-5" />
					</div>
					<div class="flex-1 min-w-[14rem]">
						<h3 class="text-[15px] font-semibold text-[var(--text-primary)] mb-1">Nothing is downloading</h3>
						{#if quietText}<p class="text-[13px] text-[var(--text-muted)] leading-[18px]">{quietText}</p>{/if}
					</div>
					{#if backoffTotal || dueToday}
						<div class="flex items-center gap-2 flex-wrap self-center">
							{#if backoffTotal}
								<Button variant="secondary" size="sm" onclick={openBackoffList}>
									<ListOrdered class="w-3.5 h-3.5" />Waiting to be tried again ({backoffTotal.toLocaleString()})
								</Button>
							{/if}
							{#if dueToday && isDlAdmin}
								<Button variant="secondary" size="sm" loading={runningRetries} onclick={runRetriesNow}>
									<RotateCcw class="w-3.5 h-3.5" />Run the {dueToday.toLocaleString()} {dueToday === 1 ? 'retry' : 'retries'} now
								</Button>
							{/if}
						</div>
					{/if}
				</div>

			{:else}
				{#each runningRuns as x (x.key)}
					<BatchLine batch={x.batch} run={x.run} now={tick} cancelling={!!x.batch && cancellingBatch === x.batch.id} onCancel={x.batch ? cancelBatch : null} />
				{/each}
				{#if stageFilter}
					<p class="text-[13px] text-[var(--text-muted)]">
						Showing only {STAGE_FILTER_LABEL[stageFilter]}.
						<a href={hrefWith({ stage: null })} data-sveltekit-noscroll class="inline-flex items-center max-md:min-h-[44px] text-[var(--s1)] hover:underline font-semibold">Show everything running</a>
					</p>
				{/if}
				<GroupedList groups={liveFlat} groupLimit={GROUP_LIMIT}>
					{#snippet row(job)}
						<LiveRow {job} transfer={job.backlog ? null : getTransferForJob(job)} {limits} {pacer} {medianSpeed} now={tick}
							selected={selectedJobId === job.id} cancelling={cancellingIds.has(job.id)}
							onCancel={(j) => cancelJob(j.id)} onOpen={openRow} />
					{/snippet}
					{#snippet empty()}
						<p class="py-3 text-[13px] text-[var(--text-muted)]">Nothing is in this stage right now.</p>
					{/snippet}
				</GroupedList>
				{#if jobStatusCounts.active > LIVE_LIMIT}
					<Pagination total={jobStatusCounts.active} offset={liveOffset} limit={LIVE_LIMIT} limitOptions={[]}
						onchange={(o) => setParams({ offset: o || null }, { push: false })} />
				{/if}
			{/if}
		</Section>
		</div>

		<div class="o3">
		<Section source="sched" icon={Clock} title={runningRuns.length ? 'Earlier runs' : 'Runs'} aside={finishedRuns.length ? plural(finishedRuns.length, 'run') : ''}>
			{#if apiRuns === null}
				<Skeleton variant="list-item" tone="high" count={3} />
			{:else if !finishedRuns.length}
				<p class="pb-2 text-[13px] text-[var(--text-muted)]">No run finished {scopeInfo.phrase}.</p>
			{:else}
				<div>
					{#each allRuns ? finishedRuns : finishedRuns.slice(0, RUNS_SHOWN) as run (run.id)}
						<RunRow {run} now={tick} href={hrefWith({ status: null, ...LANE_RESET, run: run.id })} />
					{/each}
				</div>
				{#if finishedRuns.length > RUNS_SHOWN}
					<button type="button" class="zlink w-full" onclick={() => (allRuns = !allRuns)}>{allRuns ? 'Show fewer' : `Show all ${finishedRuns.length} runs`}</button>
				{/if}
				{#if runsFrom && (allRuns || finishedRuns.length <= RUNS_SHOWN)}
					<p class="py-1 text-[13px] text-[var(--text-muted)]">Runs before {dayTime(runsFrom, tick)} are not listed.</p>
				{/if}
			{/if}
		</Section>
		</div>
	</div>

	<div class="col side">
		<div class="o2">
		<Section source="slsk" icon={Search} title="Not added" href={jobStatusCounts.failed ? hrefWith({ ...LANE_RESET, status: 'failed' }) : ''}>
			<NotAdded failed={summary?.failed} next={summary?.next} phrase={scopeInfo.phrase}
				hrefFor={(reason) => hrefWith({ ...LANE_RESET, status: 'failed', reason })}>
				{#snippet action()}
					{#if isDlAdmin && peerCount > 0}
						<Button variant="secondary" class="max-md:min-h-[44px]" loading={retrying} onclick={() => askRetryFailed('peer', 'Found, but not sent', peerCount)}>
							{#if !retrying}<RotateCcw class="w-4 h-4" />{/if}Try the {peerCount.toLocaleString()} not sent now
						</Button>
					{/if}
				{/snippet}
			</NotAdded>
		</Section>
		</div>

		<div class="o4">
		<Section source="lib" icon={Disc3} title="Just added" href={jobStatusCounts.completed ? hrefWith({ ...LANE_RESET, status: 'done' }) : ''}>
			{#if recentJobs.length}
				<div>{#each recentJobs as job (job.id)}<DoneRow {job} brief now={tick} selected={selectedJobId === job.id} onOpen={openRow} />{/each}</div>
				<a class="zlink" href={hrefWith({ ...LANE_RESET, status: 'done' })} data-sveltekit-noscroll>Show all {jobStatusCounts.completed.toLocaleString()}</a>
			{:else}
				<p class="pb-2 text-[13px] text-[var(--text-muted)]">Nothing was added {scopeInfo.phrase}.</p>
			{/if}
		</Section>
		</div>

		<div class="o5">
		<SoulseekStatus {status} {summary} backlog={backlogCount} {nextRun} scopePhrase={scopeInfo.phrase}
			active={activeTile} hrefFor={tileHref} admin={isAdmin($currentUser)} now={tick} />
		</div>

		<div class="o6 scroll-mt-16" bind:this={searchSection}>{@render searchCard()}</div>
		{#if (searching || searchDone) && !wideScreen}<div class="o7">{@render searchResults()}</div>{/if}

	<!-- Uploads: shared library files peers are pulling from us -->
	{#if uploadRows.length || sharing}
	<div class="o8">
		<Section source="slsk" icon={Upload} title="Sharing"
			aside={uploadSending > 0 ? `${uploadSending} sending${uploadSpeed > 0 ? ` at ${formatSpeed(uploadSpeed)}` : ''}` : uploadRows.length ? plural(uploadRows.length, 'upload') : ''}>
			{#if uploadRows.length}
				<div class="space-y-2">
					{#each uploadRows as up (up.username + '\u0000' + up.filename)}
						<div class="bg-[var(--surface-container)] rounded-lg overflow-hidden">
							<div class="flex items-center gap-3 px-3 py-2.5">
								<div class="flex-1 min-w-0">
									<p class="text-sm text-[var(--text-primary)] truncate" title={up.filename}>{baseName(up.filename)}</p>
									<div class="flex items-center gap-3 text-xs text-[var(--text-muted)] mt-0.5 flex-wrap">
										<span>to {up.username}</span>
										{#if up.state === 'queued' && up.place > 0}
											<span class="font-mono">place {up.place} in queue</span>
										{/if}
										{#if up.state === 'transferring' && up.speed > 0}
											<span class="font-mono">{formatSpeed(up.speed)}</span>
										{/if}
										{#if up.state === 'transferring' && up.eta_seconds > 0}
											<span class="font-mono">{formatETA(up.eta_seconds)}</span>
										{/if}
										{#if up.total_bytes > 0 && up.state !== 'queued' && up.state !== 'requested'}
											<span class="font-mono">{formatSize((up.offset || 0) + (up.sent_bytes ?? up.received_bytes ?? 0))} / {formatSize(up.total_bytes)}</span>
										{:else if up.total_bytes > 0}
											<span class="font-mono">{formatSize(up.total_bytes)}</span>
										{/if}
										{#if up.error && (up.state === 'failed' || up.state === 'denied')}
											<span class="text-red-400 truncate max-w-[240px]" title={up.error}>{up.error}</span>
										{/if}
									</div>
								</div>
								<Badge variant={UPLOAD_BADGE[up.state] || 'default'}>{UPLOAD_LABEL[up.state] || up.state}</Badge>
							</div>
							{#if up.state === 'transferring' || up.state === 'connected'}
								<div class="h-1 bg-[var(--border-interactive)]">
									<div class="h-full bg-[var(--color-downloads)] transition-all duration-300"
										style="width: {up.progress || 0}%"></div>
								</div>
							{/if}
						</div>
					{/each}
				</div>
			{:else}
				<p class="text-sm text-[var(--text-muted)]">
					{#if slskState && slskState !== 'Connected'}Sharing is paused: Soulseek is {slskState === 'Connecting' ? 'connecting' : slskState === 'Not set up' ? 'not set up' : 'disconnected'}.
					{:else}Sharing is on. Nobody is downloading from you right now.{/if}
				</p>
			{/if}
		</Section>
	</div>
	{/if}

	<!-- Blacklist (admins only) -->
	{#if isDlAdmin}
	<div class="o9">
	<Section source="slsk" icon={ShieldBan} title="Blocked downloads">
	<button onclick={() => showBlacklist = !showBlacklist} aria-expanded={showBlacklist} class="zrow w-full text-left">
		<span class="tx"><b>{blacklist.length ? plural(blacklist.length, 'blocked artist or track', 'blocked artists or tracks') : 'Nothing is blocked'}</b>
			<span>Blocked artists and tracks are not downloaded.</span></span>
		<span class="act">{showBlacklist ? 'Hide' : 'Show'}</span>
	</button>

		{#if showBlacklist}
			<!-- Search library to blacklist -->
			<div class="mb-4 animate-fade-slide-in">
				<div class="flex flex-col sm:flex-row gap-2 mb-2">
					<input type="text" placeholder="Search the library for an artist to block…" aria-label="Search the library for an artist to block" bind:value={blSearch}
						onkeydown={(e) => e.key === 'Enter' && searchLibraryForBlacklist()}
						class="flex-1 bg-[var(--surface-lowest)] ghost-border rounded-md px-3 py-1.5 text-sm text-[var(--text-body)]
							placeholder-[var(--text-disabled)] focus:outline-none focus:ring-1 focus:border-[color:color-mix(in_srgb,var(--color-accent)_50%,transparent)] focus:ring-[color:color-mix(in_srgb,var(--color-accent)_20%,transparent)]" />
					<Button variant="secondary" size="sm" disabled={!blSearch.trim() || blSearching} onclick={searchLibraryForBlacklist}>
						<Search class="w-3 h-3" />
						Find
					</Button>
				</div>
				{#if blSearchResults.length}
					<div class="space-y-1 mb-3 max-h-48 overflow-y-auto">
						{#each blSearchResults as artist}
							<div class="flex items-center justify-between px-3 py-1.5 bg-[var(--surface-container)] rounded-md text-sm hover:bg-[var(--surface-container-high)] transition-colors">
								<span class="text-[var(--text-primary)]">{artist}</span>
								<button onclick={async () => {
									try {
										await fetch('/api/download/blacklist', {
											method: 'POST',
											headers: { 'Content-Type': 'application/json' },
											body: JSON.stringify({ artist })
										});
										await loadBlacklist();
										blSearchResults = blSearchResults.filter(a => a !== artist);
										addToast(`Blocked ${artist}`, 'success');
									} catch (e) { addToast(`Couldn't block ${artist}: ${e.message || 'no answer from the server'}`, 'error'); }
								}} class="flex items-center gap-1 max-md:min-h-[44px] px-2 text-xs text-orange-400 hover:text-orange-300 transition-colors">
									<ShieldBan class="w-3 h-3" /> Block
								</button>
							</div>
						{/each}
					</div>
				{/if}
			</div>
			<!-- Manual add -->
			<div class="flex flex-col sm:flex-row gap-2 mb-4 animate-fade-slide-in">
				<input type="text" placeholder="Artist (required)" aria-label="Artist to block" bind:value={blArtist}
					class="flex-1 bg-[var(--surface-lowest)] ghost-border rounded-md px-3 py-1.5 text-sm text-[var(--text-body)]
						placeholder-[var(--text-disabled)] focus:outline-none focus:ring-1 focus:border-[color:color-mix(in_srgb,var(--color-accent)_50%,transparent)] focus:ring-[color:color-mix(in_srgb,var(--color-accent)_20%,transparent)]" />
				<input type="text" placeholder="Track (leave empty for all tracks)" aria-label="Track to block, empty for all tracks" bind:value={blTrack}
					class="flex-1 bg-[var(--surface-lowest)] ghost-border rounded-md px-3 py-1.5 text-sm text-[var(--text-body)]
						placeholder-[var(--text-disabled)] focus:outline-none focus:ring-1 focus:border-[color:color-mix(in_srgb,var(--color-accent)_50%,transparent)] focus:ring-[color:color-mix(in_srgb,var(--color-accent)_20%,transparent)]" />
				<input type="text" placeholder="Reason" aria-label="Reason" bind:value={blReason}
					class="w-48 bg-[var(--surface-lowest)] ghost-border rounded-md px-3 py-1.5 text-sm text-[var(--text-body)]
						placeholder-[var(--text-disabled)] focus:outline-none focus:ring-1 focus:border-[color:color-mix(in_srgb,var(--color-accent)_50%,transparent)] focus:ring-[color:color-mix(in_srgb,var(--color-accent)_20%,transparent)]" />
				<Button variant="danger" size="sm" disabled={!blArtist.trim()} onclick={addBlacklistEntry}>
					<ShieldBan class="w-3 h-3" />
					Block
				</Button>
			</div>

			{#if blacklist.length > 3}
				<div class="mb-2">
					<input type="text" placeholder="Filter blocked items…" aria-label="Filter blocked items" bind:value={blFilter}
						class="w-full sm:w-64 bg-[var(--surface-lowest)] ghost-border rounded-md px-3 py-1.5 text-sm text-[var(--text-body)]
							placeholder-[var(--text-disabled)] focus:outline-none focus:ring-1 focus:border-[color:color-mix(in_srgb,var(--color-accent)_50%,transparent)] focus:ring-[color:color-mix(in_srgb,var(--color-accent)_20%,transparent)]" />
				</div>
			{/if}
			{#if filteredBlacklist.length}
				<div class="space-y-1 animate-fade-slide-in">
					{#each filteredBlacklist as entry}
						<div class="flex items-center justify-between px-3 py-2 bg-[var(--surface-container)] rounded-md text-sm hover:bg-[var(--surface-container-high)] transition-colors">
							<div>
								<span class="font-medium text-[var(--text-primary)]">{entry.artist}</span>
								{#if entry.track}
									<span class="text-[var(--text-secondary)]"> - {entry.track}</span>
								{:else}
									<Badge variant="error" class="ml-2">all tracks</Badge>
								{/if}
								{#if entry.reason}
									<span class="text-[var(--text-muted)] text-xs ml-2">({entry.reason})</span>
								{/if}
							</div>
							<button aria-label="Unblock {entry.artist}{entry.track ? ` - ${entry.track}` : ''}" title="Unblock" onclick={() => removeBlacklistEntry(entry.id)}
								class="flex-shrink-0 w-9 h-9 max-md:w-11 max-md:h-11 inline-flex items-center justify-center rounded-md text-[var(--muted)] hover:text-red-400 transition-colors">
								<Trash2 class="w-3.5 h-3.5" />
							</button>
						</div>
					{/each}
				</div>
			{:else}
				<p class="text-[var(--text-muted)] text-sm">{blFilter ? 'No matching entries.' : 'Nothing is blocked.'}</p>
			{/if}
		{/if}
	</Section>
	</div>
	{/if}
	</div>
	</div>
	{/if}

	{#if selectedJobId}
		<JobDrawer jobId={selectedJobId} row={selectedRow} {limits} now={tick} version={detailVersion}
			transfer={getTransferForJob(selectedRow)} sheet onclose={closeDrawer} actions={drawerActions} />
	{/if}
</div>

{#snippet searchCard()}
	<Section source="slsk" icon={Search} title="Search Soulseek">
	<form class="flex flex-wrap gap-2" role="search" onsubmit={(e) => { e.preventDefault(); searchSoulseek(); }}>
		<div class="flex-1 relative min-w-[min(15rem,100%)]">
			<Search class="absolute left-3.5 top-1/2 -translate-y-1/2 w-4 h-4 text-[var(--text-disabled)]" />
			<input type="text" placeholder="Search Soulseek, for example Artist - Track" aria-label="Search Soulseek" bind:value={searchQuery} bind:this={searchInput} enterkeyhint="search"
				class="w-full bg-[var(--surface-base)] ghost-border rounded-lg pl-10 pr-4 py-2.5 min-h-[44px] text-base md:text-sm text-[var(--text-body)]
					placeholder-[var(--text-disabled)] focus:outline-none focus:ring-1 focus:border-[color:color-mix(in_srgb,var(--color-downloads)_50%,transparent)] focus:ring-[color:color-mix(in_srgb,var(--color-downloads)_20%,transparent)]" />
		</div>
		<Button type="submit" variant="primary" class="min-h-[44px]" loading={searching} disabled={!searchQuery.trim()} aria-label="Search">
			<Search class="w-3.5 h-3.5" />
			<span class="max-sm:sr-only">Search</span>
		</Button>
		<Button variant="default" class="min-h-[44px] min-w-[44px]" disabled={!searchQuery.trim()} onclick={autoDownload} title="Pick the best match and download it" aria-label="Download best match">
			<Zap class="w-3.5 h-3.5" />
			<span class="hidden sm:inline">Download best match</span>
		</Button>
	</form>
	</Section>
{/snippet}

{#snippet searchResults()}
	<Section source="slsk" icon={Search} title={searching ? 'Searching Soulseek' : 'Search results'}>
	{#if searching}
			<div class="flex flex-col items-center gap-3 py-4" role="status">
				<div class="w-6 h-6 border-2 border-[var(--color-downloads)] border-t-transparent rounded-full animate-spin"></div>
				<p class="text-sm text-[var(--text-muted)]">Searching Soulseek…</p>
			</div>
	{:else}
			<!-- Results header -->
			<div class="pb-3">
				<div class="flex items-center justify-between flex-wrap gap-2">
					<p class="text-xs text-[var(--text-muted)]">
						{resultCount} results from {resultUsers} users
						{#if allFilteredResults.length !== results.length}
							, {allFilteredResults.length} shown
						{/if}
					</p>
					<div class="flex items-center gap-3">
						<FilterPills class="tap44"
							options={[
								{ value: 'all', label: 'All', count: formatCounts.all, color: 'downloads' },
								{ value: 'flac', label: 'FLAC', count: formatCounts.flac, color: 'downloads' },
								{ value: '320', label: '320+', count: formatCounts.high, color: 'downloads' },
								{ value: '256', label: '256+', count: formatCounts.mid, color: 'downloads' },
							]}
							value={formatFilter}
							onchange={setFormatFilter}
						/>
						<!-- Per page selector -->
						<select bind:value={resultsPerPage} onchange={() => setResultsPage(0)} aria-label="Results per page"
							class="bg-[var(--surface-lowest)] ghost-border rounded-md px-2 py-1 max-md:min-h-[44px] text-xs text-[var(--text-muted)]">
							{#each [25, 50, 100] as n}
								<option value={n}>{n} per page</option>
							{/each}
						</select>
					</div>
				</div>
			</div>

			{#if filteredResults.length}
				{@const resultColumns = [
					{ key: 'quality', label: '' },
					{ key: 'title', label: 'Title' },
					{ key: 'user', label: 'User' },
					{ key: 'format', label: 'Format' },
					{ key: 'bitrate', label: 'Bitrate' },
					{ key: 'size', label: 'Size' },
					{ key: 'actions', label: '' },
				]}
				<DataTable
					columns={resultColumns}
					rows={filteredResults}
					rowKey={(r) => r.username + r.filename}
					minWidth="600px"
					rowClass={(r) => {
						const inline = getResultInlineStatus(r);
						if (inline?.status === 'completed') return 'bg-green-500/5 group';
						if (inline?.status === 'failed') return 'bg-red-500/5 group';
						if (inline?.status === 'downloading') return 'bg-blue-500/5 group';
						return 'group';
					}}>
					{#snippet header()}
						<th class="px-4 py-2 w-5">
							<button onclick={() => toggleSort('quality')} class="font-medium text-xs whitespace-nowrap hover:text-[var(--text-primary)] transition-colors"
								title="Sort by quality" aria-label="Sort by quality">
								{sortCol === 'quality' ? (sortAsc ? '↑' : '↓') : '◆'}
							</button>
						</th>
						<th class="px-4 py-2 font-medium text-xs">Title</th>
						<th class="px-4 py-2 hidden md:table-cell">
							<button onclick={() => toggleSort('user')} class="font-medium text-xs whitespace-nowrap hover:text-[var(--text-primary)] transition-colors">
								User {sortCol === 'user' ? (sortAsc ? '↑' : '↓') : ''}
							</button>
						</th>
						<th class="px-4 py-2">
							<button onclick={() => toggleSort('format')} class="font-medium text-xs whitespace-nowrap hover:text-[var(--text-primary)] transition-colors">
								Format {sortCol === 'format' ? (sortAsc ? '↑' : '↓') : ''}
							</button>
						</th>
						<th class="px-4 py-2 hidden sm:table-cell">
							<button onclick={() => toggleSort('bitrate')} class="font-medium text-xs whitespace-nowrap hover:text-[var(--text-primary)] transition-colors">
								Bitrate {sortCol === 'bitrate' ? (sortAsc ? '↑' : '↓') : ''}
							</button>
						</th>
						<th class="px-4 py-2">
							<button onclick={() => toggleSort('size')} class="font-medium text-xs whitespace-nowrap hover:text-[var(--text-primary)] transition-colors">
								Size {sortCol === 'size' ? (sortAsc ? '↑' : '↓') : ''}
							</button>
						</th>
						<th class="px-4 py-2"></th>
					{/snippet}
					{#snippet row(r)}
						{@const key = r.username + r.filename}
						{@const fname = shortFilename(r.filename)}
						{@const pathArtist = extractArtistFromPath(r.filename)}
						{@const inline = getResultInlineStatus(r)}
						<td class="px-4 py-2">
							{#if r.slots_free}
								<Wifi class="w-3.5 h-3.5 text-green-400" />
							{:else}
								<Wifi class="w-3.5 h-3.5 text-[var(--text-disabled)]" />
							{/if}
						</td>
						<td class="px-4 py-2 max-w-xs">
							<p class="text-[var(--text-body)] truncate" title={r.filename}>{fname}</p>
							{#if inline?.status === 'downloading' && inline.progress > 0}
								<div class="mt-1 flex items-center gap-2">
									<div class="flex-1 h-1 bg-[var(--border-interactive)] rounded-full overflow-hidden">
										<div class="h-full bg-[var(--color-downloads)] rounded-full transition-all duration-300"
											style="width: {inline.progress}%"></div>
									</div>
									<span class="text-xs text-[var(--text-muted)] font-mono whitespace-nowrap">
										{inline.speed > 0 ? formatSpeed(inline.speed) : `${Math.round(inline.progress)}%`}
									</span>
								</div>
							{:else if pathArtist}
								<p class="text-xs text-[var(--text-muted)] truncate">{pathArtist}</p>
							{/if}
						</td>
						<td class="px-4 py-2 text-[var(--text-secondary)] hidden md:table-cell">
							<span class="truncate block max-w-[120px]" title={r.username}>
								{r.username}
							</span>
						</td>
						<td class="px-4 py-2">
							<div class="flex items-center gap-1">
								<Badge variant={r.extension === 'flac' ? 'success' : r.extension === 'mp3' ? 'default' : 'warning'}>
									{r.extension.toUpperCase()}
								</Badge>
								{#if r.ai_pick}
									<Badge variant="warning">AI pick</Badge>
								{/if}
							</div>
						</td>
						<td class="px-4 py-2 text-[var(--text-muted)] font-mono text-xs hidden sm:table-cell">
							{formatBitrate(r.bitrate) || '—'}
						</td>
						<td class="px-4 py-2 text-[var(--text-muted)] font-mono text-xs">
							{formatSize(r.size)}
						</td>
						<td class="px-4 py-2">
							{#if inline?.status === 'completed'}
								{#if inline.trackId}
									<a href="/library?track={encodeURIComponent(inline.trackId)}" title="Open track" aria-label="Done, open the track">
										<Badge variant="success">
											<CircleCheck class="w-3 h-3 mr-0.5" />
											Done
										</Badge>
									</a>
								{:else}
									<Badge variant="success">
										<CircleCheck class="w-3 h-3 mr-0.5" />
										Done
									</Badge>
								{/if}
							{:else if inline?.status === 'failed'}
								<div class="flex items-center gap-1">
									<Badge variant="error">Failed</Badge>
									<button onclick={() => downloadFile(r)} class="p-1 max-md:w-11 max-md:h-11 inline-flex items-center justify-center text-[var(--text-muted)] hover:text-[var(--color-downloads)] transition-colors" title="Retry" aria-label="Retry download">
										<RotateCcw class="w-3 h-3" />
									</button>
								</div>
							{:else if inline?.status === 'downloading'}
								<Badge variant="info">
									<span class="inline-block w-1.5 h-1.5 rounded-full bg-current animate-pulse mr-1"></span>
									{inline.progress > 0 ? `${Math.round(inline.progress)}%` : 'Downloading'}
								</Badge>
							{:else if inline?.status === 'searching' || inline?.status === 'queued'}
								<Badge variant="default">
									<span class="inline-block w-1.5 h-1.5 rounded-full bg-current animate-pulse mr-1"></span>
									{inline.status === 'searching' ? 'Searching' : 'Queued'}
								</Badge>
							{:else}
								<Button variant="success" size="sm" class="max-md:min-w-[44px] max-md:min-h-[44px]" loading={downloading[key]} onclick={() => downloadFile(r)} aria-label="Download {fname}" title="Download">
									<Download class="w-3 h-3" />
								</Button>
							{/if}
						</td>
					{/snippet}
				</DataTable>
				<!-- Results pagination -->
				{#if totalResultPages > 1}
					<div class="flex items-center justify-between pt-2">
						<Button variant="ghost" size="sm" disabled={resultsPage === 0}
							onclick={() => setResultsPage(resultsPage - 1)}>
							<ChevronLeft class="w-3.5 h-3.5" /> Previous
						</Button>
						<span class="text-xs text-[var(--text-muted)]">
							Page {resultsPage + 1} of {totalResultPages}
						</span>
						<Button variant="ghost" size="sm" disabled={resultsPage >= totalResultPages - 1}
							onclick={() => setResultsPage(resultsPage + 1)}>
							Next <ChevronRight class="w-3.5 h-3.5" />
						</Button>
					</div>
				{/if}
			{:else}
				{#if searchBlacklisted}
					<EmptyState title="Blocked" description={`Not searched: this artist or track is blocked from downloads${searchBlacklisted.reason ? ` (${searchBlacklisted.reason})` : ''}.`}>
						{#snippet icon()}<ShieldBan class="w-10 h-10" />{/snippet}
					</EmptyState>
				{:else}
					<EmptyState title="No results" description={formatFilter !== 'all' ? 'No Soulseek results match the current filter.' : 'Soulseek returned nothing for this search.'}>
						{#snippet icon()}<Search class="w-10 h-10" />{/snippet}
						{#snippet action()}
							{#if formatFilter !== 'all'}
								<Button variant="secondary" size="sm" onclick={() => setFormatFilter('all')}>Show all formats</Button>
							{/if}
						{/snippet}
					</EmptyState>
				{/if}
			{/if}
	{/if}
	</Section>
{/snippet}

{#if backoffOpen}
	<Modal title="Waiting to be tried again" onclose={() => closeOverlay('backoff')} maxWidth="max-w-xl">
		{#snippet children()}
			<p class="text-xs text-[var(--text-muted)] mb-3">Songs the automatic runs did not find, the next one to be tried first.</p>
			{#if backoffLoading}
				<Skeleton variant="list-item" count={4} />
			{:else if !backoffRows.length}
				<p class="text-sm text-[var(--text-muted)]">Nothing is waiting.</p>
			{:else}
				<div class="space-y-1">
					{#each backoffRows as row (row.key)}
						<div class="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-3 px-3 py-2 rounded-lg bg-[var(--surface-container-high)] text-xs">
							<div class="min-w-0">
								<p class="font-medium text-[var(--text-primary)] truncate">{row.artist} — {row.track}</p>
								<p class="text-[11px] text-[var(--text-muted)] truncate" title={row.last_error || ''}>
									{sourceLabel(row.source ? `dl:${row.source}` : null)} · {plural(row.attempts || 0, 'attempt')}{row.last_error ? ` · ${row.last_error}` : ''}
								</p>
							</div>
							<span class="font-mono text-[11px] whitespace-nowrap {row.retired ? 'text-rose-400' : 'text-[var(--text-secondary)]'}">
								{row.retired ? 'retired' : row.next_retry_at ? whenLong(row.next_retry_at) : '—'}
							</span>
						</div>
					{/each}
				</div>
			{/if}
		{/snippet}
	</Modal>
{/if}

<style>
	.cols, .col, .stack { display: flex; flex-direction: column; gap: 14px; min-width: 0; }
	.cols > .col > * { min-width: 0; }
	@media (max-width: 1023px) {
		.col { display: contents; }
		.o1 { order: 1; } .o2 { order: 2; } .o3 { order: 3; } .o4 { order: 4; } .o5 { order: 5; }
		.o6 { order: 6; } .o7 { order: 7; } .o8 { order: 8; } .o9 { order: 9; }
	}
	@media (min-width: 1024px) {
		.cols { flex-direction: row; align-items: flex-start; }
		.wide { flex: 1 1 0; }
		.side { flex: 0 0 38%; max-width: 460px; }
	}
	.paused { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; font-weight: 600; color: var(--warn-ink); }
	.back { display: inline-flex; align-items: center; gap: 8px; min-height: 44px; margin: -12px 0 6px; font-size: 14px; font-weight: 600; color: var(--s1); text-decoration: none; }
	.back:hover { text-decoration: underline; text-underline-offset: 3px; }
	/* 44 px targets on phones for the filter pills (FilterPills stops at 36). */
	@media (max-width: 767px) {
		.dl :global(.tap44 button) { min-height: 44px; }
	}
	/* Rows in the Blocked downloads section, on the Section look. */
	.dl :global(.zrow .tx) { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 1px; }
	.dl :global(.zrow .tx b) { font-size: 15px; font-weight: 600; color: var(--ink); }
	.dl :global(.zrow .tx > span) { font-size: 13px; color: var(--muted); }
	.dl :global(.zrow .act) { flex: 0 0 auto; font-size: 13px; font-weight: 600; color: var(--muted); }
</style>
