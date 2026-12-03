<script>
	import ScheduleLink from '../../components/ui/ScheduleLink.svelte';
	import { onMount, onDestroy, untrack, tick } from 'svelte';
	import { page } from '$app/state';
	import { setParams } from '$lib/urlstate.js';
	import { addToast, discoverTrackStatus } from '$lib/stores.js';
	import { parseUTC, formatRelativeTime, jobTypeLabel } from '$lib/utils.js';
	import { Download, TrendingUp, Users, Music, Check, Loader2, RefreshCw, ListMusic, Search, Sparkles, ThumbsUp, ThumbsDown, ChevronDown, ChevronUp, Play, Pause, Disc3, HelpCircle, Library } from 'lucide-svelte';
	import { api } from '$lib/api.js';
	import { createScheduleHelpers } from '$lib/schedule.js';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Badge from '../../components/ui/Badge.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import DataTable from '../../components/ui/DataTable.svelte';
	import PlaylistDiscoveryTab from './PlaylistDiscoveryTab.svelte';
	import NewReleasesTab from './NewReleasesTab.svelte';
	import WeeklyRadarTab from './WeeklyRadarTab.svelte';
	import { Compass, Rocket, Radar } from 'lucide-svelte';

	// AbortController for in-flight fetches — cancelled on destroy
	let _abortCtrl = new AbortController();

	// View state lives in the URL (DESIGN.md rule 7): ?tab= is pushed so Back steps through the
	// tabs; the per-tab filters (?src, ?missing, ?rsrc, ?rtype, ?q) replace the current entry.
	const qparam = (name) => page.url.searchParams.get(name);

	// Top Tracks state
	let topTracks = $state([]);
	let topLoading = $state(false);
	let topLimit = $state(100);
	let topLastScanned = $state(null);

	// Similar Tracks state
	let similarTracks = $state([]);
	let similarLoading = $state(false);
	let similarLimit = $state(50);
	let similarLastScanned = $state(null);

	// Similar Artists state
	let similarArtists = $state([]);
	let artistsLoading = $state(false);

	// Remixes state
	let remixes = $state([]);
	let remixLoading = $state(false);
	const remixSources = [{ key: 'popular', label: 'Popular' }, { key: 'favorites', label: 'Favorites' }, { key: 'random', label: 'Random' }];
	let remixSource = $derived(remixSources.some((s) => s.key === qparam('rsrc')) ? qparam('rsrc') : 'popular');
	let remixTypeFilter = $derived(qparam('rtype') || 'all');
	let remixLoadedFor = null;
	let remixReq = 0;


	// For You state
	let recommendations = $state([]);
	let recLoading = $state(false);
	let recRefreshing = $state(false);
	let aiRefreshing = $state(false);
	let tasteProfile = $state(null);
	let profileExpanded = $state(false);
	let recTotal = $state(0);
	let recProfileComputedAt = $state(null);
	let expandedScoreId = $state(null);
	let recFilter = $derived(qparam('src') || 'all');
	function setRecFilter(key) { setParams({ src: key === 'all' ? null : key }, { push: false }); }
	let previewAudio = $state(null);
	let previewKey = $state(null);
	let recStats = $state(null);
	let showBulkMenu = $state(false);
	let bulkBtnWrap = $state(null);
	let bulkMenuEl = $state(null);
	// The Download menu: focus moves to its first item, arrows move inside it, Escape closes it and
	// returns focus to the button.
	async function toggleBulkMenu() {
		showBulkMenu = !showBulkMenu;
		if (showBulkMenu) { await tick(); bulkMenuEl?.querySelector('button')?.focus(); }
	}
	function closeBulkMenu(refocus = true) {
		showBulkMenu = false;
		if (refocus) bulkBtnWrap?.querySelector('button')?.focus();
	}
	function bulkMenuKey(e) {
		if (e.key === 'Escape') { e.preventDefault(); closeBulkMenu(); return; }
		if (e.key === 'Tab') { closeBulkMenu(false); return; }
		if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return;
		e.preventDefault();
		const items = [...bulkMenuEl.querySelectorAll('button')];
		const i = items.indexOf(document.activeElement);
		items[(i + (e.key === 'ArrowDown' ? 1 : -1) + items.length) % items.length]?.focus();
	}
	let explainId = $state(null);
	let explainData = $state(null);
	let explainLoading = $state(false);

	async function explainRec(rec) {
		if (explainId === rec.id) { explainId = null; return; }
		explainId = rec.id;
		explainLoading = true;
		try {
			explainData = await api.explainRecommendation(rec.id);
		} catch { explainData = { error: 'Failed to get explanation' }; }
		finally { explainLoading = false; }
	}

	const sourceFilters = [
		{ key: 'all', label: 'All' },
		{ key: 'similar_track', label: 'From similar tracks' },
		{ key: 'similar_artist', label: 'From similar artists' },
		{ key: 'tag', label: 'Genre match' },
		{ key: 'trending', label: 'Trending' },
		{ key: 'claude', label: 'AI picks' },
	];

	// Readable names for recommendation sources; the raw keys (similar_track, …) were shown as-is.
	const sourceLabels = {
		similar_track: 'Similar track',
		similar_artist: 'Similar artist',
		tag: 'Genre match',
		trending: 'Trending',
		claude: 'AI pick',
	};
	function sourceLabel(source) {
		return sourceLabels[source] || (source || '').replace(/_/g, ' ');
	}

	let filteredRecs = $derived(
		recFilter === 'all' ? recommendations : recommendations.filter(r => r.source === recFilter)
	);

	function sourceFilterCount(key) {
		if (key === 'all') return recommendations.length;
		return recommendations.filter(r => r.source === key).length;
	}

	function playPreview(url, key) {
		if (!url) return;
		if (previewKey === key) {
			if (previewAudio) { previewAudio.pause(); previewAudio = null; }
			previewKey = null;
			return;
		}
		if (previewAudio) { previewAudio.pause(); }
		previewAudio = new Audio(url);
		previewKey = key;
		previewAudio.play();
		previewAudio.onended = () => { previewKey = null; previewAudio = null; };
	}

	function togglePreview(rec) {
		playPreview(rec.preview_url, rec.id);
	}

	// Search state
	let searchQuery = $state('');
	let searchResults = $state([]);
	let searchLoading = $state(false);
	let searchDone = $state(false);
	let showOnlyMissing = $derived(qparam('missing') === '1');
	let urlQuery = $derived(qparam('q') || '');
	let searchedQuery = '';

	// Sort state
	let sortColumn = $state(null);
	let sortDir = $state(null);

	// Artwork cache — fetches from iTunes Search API
	let artworkCache = $state({});
	const artworkQueued = new Set(); // non-reactive, tracks what's been requested
	let artworkQueue = [];
	let artworkFlushTimer = null;

	async function flushArtworkQueue() {
		if (!artworkQueue.length) return;
		const batch = artworkQueue.splice(0, 100);
		try {
			const resp = await fetch('/api/discovery/artwork/batch', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ items: batch.map(b => ({ artist: b.artist, track: b.track })) }),
				signal: _abortCtrl.signal,
			}).then(r => r.json());
			if (resp.results) {
				artworkCache = { ...artworkCache, ...resp.results };
			}
		} catch {
			const failed = {};
			for (const b of batch) failed[b.key] = { image: null, preview: null };
			artworkCache = { ...artworkCache, ...failed };
		}
		if (artworkQueue.length) flushArtworkQueue();
	}

	function getArtwork(artist, track) {
		const key = `${artist}::${track}`.toLowerCase();
		if (artworkCache[key]) return artworkCache[key];
		if (!artworkQueued.has(key)) {
			artworkQueued.add(key);
			artworkQueue.push({ artist, track, key });
			clearTimeout(artworkFlushTimer);
			artworkFlushTimer = setTimeout(() => flushArtworkQueue(), 50);
		}
		return null;
	}

	// Shared
	let bulkDownloading = $state(false);
	let trackStatus = $state({...$discoverTrackStatus});
	// Sync track statuses to store for persistence across navigation
	$effect(() => {
		discoverTrackStatus.set({...trackStatus});
	});
	let schedTasks = $state({});
	let schedRunning = $state({});
	let schedExpanded = $state(false);

	// Three places to look: what Zonik picked for you, what's new, and sources to dig through.
	// Each section remembers its last sub-tab.
	const sections = [
		{ key: 'foryou', label: 'For you', icon: Sparkles, tabs: [] },
		{ key: 'releases', label: 'Releases', icon: Rocket, tabs: [
			{ key: 'newreleases', label: 'New releases', icon: Rocket },
			{ key: 'weeklyradar', label: 'Weekly radar', icon: Radar },
		] },
		{ key: 'explore', label: 'Explore', icon: Compass, tabs: [
			{ key: 'top', label: 'Charts', title: 'Top tracks from the charts', icon: TrendingUp },
			{ key: 'similar', label: 'Similar tracks', title: 'Tracks similar to your library', icon: Music },
			{ key: 'artists', label: 'Similar artists', title: 'Artists similar to yours', icon: Users },
			{ key: 'remixes', label: 'Remixes', icon: Disc3 },
			{ key: 'playlists', label: 'Playlists', icon: ListMusic },
			{ key: 'search', label: 'Search', icon: Search },
		] },
	];
	const allTabs = ['foryou', ...sections.flatMap((sec) => sec.tabs.map((t) => t.key))];
	let activeTab = $derived(allTabs.includes(qparam('tab')) ? qparam('tab') : 'foryou');
	const sectionOf = (tab) => sections.find((sec) => sec.key === tab || sec.tabs.some((t) => t.key === tab))?.key || 'foryou';
	let activeSection = $derived(sectionOf(activeTab));
	let lastTab = { releases: 'newreleases', explore: 'top' };
	function openSection(key) {
		if (key === activeSection) return;
		switchTab(key === 'foryou' ? 'foryou' : lastTab[key]);
	}
	// Arrow keys move along a row of switcher buttons (Home/End jump to the ends).
	function arrowNav(e) {
		const keys = ['ArrowLeft', 'ArrowRight', 'Home', 'End'];
		if (!keys.includes(e.key)) return;
		const btns = [...e.currentTarget.querySelectorAll('button')];
		const i = btns.indexOf(document.activeElement);
		if (i < 0) return;
		e.preventDefault();
		const next = e.key === 'Home' ? 0 : e.key === 'End' ? btns.length - 1 : (i + (e.key === 'ArrowRight' ? 1 : -1) + btns.length) % btns.length;
		btns[next].focus();
	}

	let newReleasesLoaded = $state(false);
	let weeklyRadarLoaded = $state(false);

	function trackKey(t) {
		return `${t.artist}::${t.name}`.toLowerCase();
	}

	function getStatus(t) {
		return trackStatus[trackKey(t)] || null;
	}

	function currentTracks() {
		return activeTab === 'top' ? topTracks : activeTab === 'similar' ? similarTracks : activeTab === 'search' ? searchResults : [];
	}

	let filteredSearchResults = $derived(
		showOnlyMissing ? searchResults.filter(t => !t.in_library) : searchResults
	);

	// --- Sort logic ---

	function toggleSort(column) {
		if (sortColumn === column) {
			if (sortDir === 'asc') {
				sortDir = 'desc';
			} else if (sortDir === 'desc') {
				sortColumn = null;
				sortDir = null;
			}
		} else {
			sortColumn = column;
			sortDir = 'asc';
		}
	}

	function sortTracks(tracks) {
		if (!sortColumn || !sortDir) return tracks;
		const sorted = [...tracks];
		const dir = sortDir === 'asc' ? 1 : -1;
		sorted.sort((a, b) => {
			let va, vb;
			if (sortColumn === 'name') {
				va = (a.name || '').toLowerCase();
				vb = (b.name || '').toLowerCase();
			} else if (sortColumn === 'artist') {
				va = (a.artist || '').toLowerCase();
				vb = (b.artist || '').toLowerCase();
			} else if (sortColumn === 'listeners') {
				va = a.listeners || 0;
				vb = b.listeners || 0;
				return (va - vb) * dir;
			} else if (sortColumn === 'status') {
				// in_library first, then by download status
				const statusOrder = (t) => {
					if (t.in_library) return 0;
					const s = getStatus(t);
					if (s === 'completed') return 1;
					if (s === 'downloading' || s === 'queued') return 2;
					if (s === 'failed') return 3;
					return 4;
				};
				va = statusOrder(a);
				vb = statusOrder(b);
				return (va - vb) * dir;
			} else if (sortColumn === 'source_artist') {
				va = (a.source_artist || '').toLowerCase();
				vb = (b.source_artist || '').toLowerCase();
			} else if (sortColumn === 'version_type') {
				va = (a.version_type || '').toLowerCase();
				vb = (b.version_type || '').toLowerCase();
			} else {
				return 0;
			}
			if (va < vb) return -1 * dir;
			if (va > vb) return 1 * dir;
			return 0;
		});
		return sorted;
	}

	// A tab change is a history entry; the effects below load what the tab shows, so Back and a
	// reload land on the same view.
	function switchTab(tab) {
		setParams({ tab: tab === 'foryou' ? null : tab });
	}

	// The schedule config sets the chart and similar-track sizes, so those scans wait for it.
	let schedReady = $state(false);

	// Clear sort when the tab changes.
	$effect(() => {
		activeTab;
		untrack(() => { sortColumn = null; sortDir = null; });
	});

	$effect(() => {
		const tab = activeTab;
		const ready = schedReady;
		untrack(() => {
			const sec = sectionOf(tab);
			if (sec !== 'foryou') lastTab[sec] = tab;
			if (tab === 'foryou' && !recommendations.length && !recLoading) loadRecommendations();
			if (tab === 'newreleases') newReleasesLoaded = true;
			if (tab === 'weeklyradar') weeklyRadarLoaded = true;
			if (ready && tab === 'top' && !topTracks.length && !topLoading) scanTopTracks();
			if (ready && tab === 'similar' && !similarTracks.length && !similarLoading) scanSimilarTracks();
			if (tab === 'artists' && !similarArtists.length && !artistsLoading) scanSimilarArtists();
		});
	});

	// Remixes reload when their source (?rsrc) changes, or the first time the tab opens.
	$effect(() => {
		const tab = activeTab;
		const src = remixSource;
		untrack(() => {
			if (tab !== 'remixes') return;
			if (remixLoadedFor !== src || (!remixes.length && !remixLoading)) loadRemixes();
		});
	});

	// The catalog search (Deezer) follows ?q, so Back and a reload show the same results.
	$effect(() => {
		const tab = activeTab;
		const q = urlQuery;
		untrack(() => {
			if (tab !== 'search' || !q || q === searchedQuery) return;
			searchQuery = q;
			runSearch(q);
		});
	});

	let sortedTopTracks = $derived(sortTracks(topTracks));
	let sortedSimilarTracks = $derived(sortTracks(similarTracks));
	let sortedSearchResults = $derived(sortTracks(filteredSearchResults));
	let filteredRemixes = $derived(remixTypeFilter === 'all' ? remixes : remixes.filter(r => r.version_type === remixTypeFilter));
	let sortedRemixes = $derived(sortTracks(filteredRemixes));
	let remixTypeCounts = $derived(() => {
		const counts = { all: remixes.length };
		for (const r of remixes) {
			if (r.version_type) {
				counts[r.version_type] = (counts[r.version_type] || 0) + 1;
			}
		}
		return counts;
	});

	function discoverSearch() {
		const q = searchQuery.trim();
		if (!q) return;
		if (q === urlQuery) runSearch(q);
		else setParams({ q }, { push: false });
	}

	async function runSearch(q) {
		searchedQuery = q;
		searchLoading = true;
		searchDone = false;
		searchResults = [];
		try {
			const data = await fetch(`/api/discovery/search?q=${encodeURIComponent(q)}&limit=50`).then(r => r.json());
			searchResults = data.tracks || [];
			searchDone = true;
			await syncDownloadStatuses(searchResults);
			if (!searchResults.length) addToast('No results found on Deezer', 'warning');
		} catch (e) {
			addToast(`Couldn't search Deezer: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			searchLoading = false;
		}
	}

	let missingCount = $derived(
		currentTracks().filter(t => !t.in_library && !getStatus(t)).length
	);
	let inLibraryCount = $derived(
		currentTracks().filter(t => t.in_library).length
	);

	// --- Load from cache (last job result) ---

	async function loadCachedResults(taskType, setter, limitSetter, lastScannedSetter) {
		try {
			const res = await fetch(`/api/jobs?type=${taskType}&limit=1`);
			const data = await res.json();
			const jobs = data.items || data;
			if (!jobs.length) return false;

			const detail = await fetch(`/api/jobs/${jobs[0].id}`).then(r => r.json());
			if (!detail.tracks) return false;

			const trackList = JSON.parse(detail.tracks);
			if (!Array.isArray(trackList) || !trackList.length) return false;

			// Parse result for stats
			let result = {};
			try { result = JSON.parse(detail.result); } catch (e) { console.error('Parse result failed:', e); }

			// Convert job track format to display format
			const displayTracks = trackList.map(t => ({
				name: t.track || t.name,
				artist: t.artist,
				in_library: false,
				source_artist: t.source?.split(' — ')[0] || '',
				source_track: t.source?.split(' — ')[1] || '',
			}));

			setter(displayTracks);
			lastScannedSetter(detail.finished_at);
			return true;
		} catch {
			return false;
		}
	}

	// --- Live scan (API call) ---

	async function syncDownloadStatuses(tracks) {
		// Check recent download jobs to mark tracks that were already downloaded
		try {
			const data = await fetch('/api/jobs?type=download,bulk_download&status=completed&limit=50').then(r => r.json());
			const jobs = data.items || [];
			for (const job of jobs) {
				if (!job.tracks) continue;
				try {
					const jt = JSON.parse(job.tracks);
					for (const t of jt) {
						if (t.status === 'downloaded' || t.status === 'downloading') {
							const key = `${t.artist}::${t.track}`.toLowerCase();
							if (!trackStatus[key]) trackStatus[key] = 'completed';
						}
					}
				} catch {}
			}
		} catch {}
	}

	async function scanTopTracks() {
		topLoading = true;
		try {
			const data = await fetch(`/api/discovery/top-tracks?limit=${topLimit}`).then(r => r.json());
			topTracks = data.tracks || [];
			topLastScanned = new Date().toISOString();
			await syncDownloadStatuses(topTracks);
		} catch (e) {
			addToast(`Couldn't load top tracks: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			topLoading = false;
		}
	}

	async function scanSimilarTracks() {
		similarLoading = true;
		try {
			const data = await fetch(`/api/discovery/similar-tracks?limit=${similarLimit}`).then(r => r.json());
			similarTracks = data.tracks || [];
			similarLastScanned = new Date().toISOString();
			await syncDownloadStatuses(similarTracks);
		} catch (e) {
			addToast(`Couldn't load similar tracks: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			similarLoading = false;
		}
	}

	async function scanSimilarArtists() {
		artistsLoading = true;
		try {
			const data = await fetch('/api/discovery/similar-artists?limit=30').then(r => r.json());
			similarArtists = data.artists || [];
		} catch (e) {
			addToast(`Couldn't load similar artists: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			artistsLoading = false;
		}
	}

	async function downloadAllRemixes() {
		const missing = remixes.filter(r => !r.in_library && !trackStatus[`${r.artist}::${r.name}`.toLowerCase()]);
		if (!missing.length) return;
		for (const r of missing) trackStatus[`${r.artist}::${r.name}`.toLowerCase()] = 'queued';
		for (const r of missing) {
			try {
				await fetch('/api/download/trigger', {
					method: 'POST',
					headers: { 'Content-Type': 'application/json' },
					body: JSON.stringify({ artist: r.artist, track: r.name, source: 'remix', bulk: true }),
					signal: _abortCtrl.signal,
				});
				trackStatus[`${r.artist}::${r.name}`.toLowerCase()] = 'downloading';
			} catch (e) {
				if (e.name === 'AbortError') return;
				trackStatus[`${r.artist}::${r.name}`.toLowerCase()] = 'failed';
			}
		}
		addToast(`Started downloading ${missing.length} remixes`, 'success');
	}

	function setRemixSource(key) {
		setParams({ rsrc: key === 'popular' ? null : key, rtype: null }, { push: false });
	}

	async function loadRemixes() {
		const req = ++remixReq;
		remixLoadedFor = remixSource;
		remixLoading = true;
		try {
			const data = await api.getRemixSuggestions({ source: remixSource, tracks_to_scan: 20, limit: 50 });
			if (req !== remixReq) return;
			remixes = data.remixes || [];
			// Sync download statuses
			for (const r of remixes) {
				if (r.in_library) {
					trackStatus[`${r.artist}::${r.name}`.toLowerCase()] = 'completed';
				}
			}
		} catch (e) {
			addToast(`Couldn't load remix suggestions: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			if (req === remixReq) remixLoading = false;
		}
	}


	// --- Actions ---

	async function downloadTrack(t) {
		const key = trackKey(t);
		trackStatus[key] = 'downloading';
		try {
			const res = await fetch('/api/download/trigger', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ artist: t.artist, track: t.name, source: 'discovery' }),
				signal: _abortCtrl.signal,
			});
			const data = await res.json();
			if (data.error) {
				trackStatus[key] = 'failed';
				return;
			}
			trackStatus[key] = 'queued';
			pollJob(data.job_id, key);
		} catch {
			trackStatus[key] = 'failed';
		}
	}

	async function pollJob(jobId, key) {
		for (let i = 0; i < 180; i++) {
			if (_destroyed) return;
			await new Promise(r => setTimeout(r, 2000));
			if (_destroyed) return;
			try {
				const job = await fetch(`/api/jobs/${jobId}`).then(r => r.json());
				if (job.status === 'completed') { trackStatus[key] = 'completed'; return; }
				if (job.status === 'failed') { trackStatus[key] = 'failed'; return; }
			} catch {}
		}
		trackStatus[key] = 'failed';
	}

	async function downloadAllMissing() {
		const items = currentTracks();
		const missing = items.filter(t => !t.in_library && !getStatus(t));
		if (!missing.length) return;

		bulkDownloading = true;
		for (const t of missing) trackStatus[trackKey(t)] = 'queued';

		let started = 0;
		for (const t of missing) {
			try {
				await fetch('/api/download/trigger', {
					method: 'POST',
					headers: { 'Content-Type': 'application/json' },
					body: JSON.stringify({ artist: t.artist, track: t.name, source: 'discovery', bulk: true }),
					signal: _abortCtrl.signal,
				});
				trackStatus[trackKey(t)] = 'downloading';
				started++;
			} catch (e) {
				if (e.name === 'AbortError') return;
				trackStatus[trackKey(t)] = 'failed';
			}
		}
		addToast(`Queued ${started} individual downloads`, 'success');
		bulkDownloading = false;
	}

	function formatAge(iso) {
		if (!iso) return '';
		const ms = Date.now() - parseUTC(iso).getTime();
		const h = Math.floor(ms / 3600000);
		if (h < 1) return 'just now';
		if (h < 24) return `${h}h ago`;
		const d = Math.floor(h / 24);
		return `${d}d ago`;
	}

	// --- Schedule helpers ---
	const _sched = createScheduleHelpers(
		() => schedTasks,
		(name, val) => { schedTasks[name] = val; },
		addToast
	);
	const { toggleSched, updateSched, toggleAutoDownload, updateSchedConfig } = _sched;

	async function runSched(name) {
		schedRunning[name] = true;
		try {
			const res = await fetch(`/api/schedule/${name}/run`, { method: 'POST' });
			const data = await res.json();
			addToast('Task started — check Logs for progress', 'success');
			if (data.job_id) {
				pollSchedJob(name, data.job_id);
			}
		} catch (e) { addToast(`Couldn't run the task: ${e.message || 'no answer from the server'}`, 'error'); schedRunning[name] = false; }
	}

	// Shared job polling — batches all pending job IDs into a single timer
	let _pollingJobs = $state({});  // { jobId: { name, type, onComplete, onFail } }
	let _pollTimer = null;

	function startPollingJob(jobId, name, { onComplete, onFail } = {}) {
		_pollingJobs[jobId] = { name, onComplete, onFail, attempts: 0 };
		if (!_pollTimer) {
			_pollTimer = setInterval(pollAllJobs, 5000);  // Single 5s timer for all jobs
		}
	}

	async function pollAllJobs() {
		const entries = Object.entries(_pollingJobs);
		if (!entries.length) {
			clearInterval(_pollTimer);
			_pollTimer = null;
			return;
		}
		// Poll sequentially to avoid rate limit bursts
		for (const [jobId, info] of entries) {
			info.attempts++;
			if (info.attempts > 200) {
				delete _pollingJobs[jobId];
				if (info.name) schedRunning[info.name] = false;
				continue;
			}
			try {
				const res = await fetch(`/api/jobs/${jobId}`);
				if (res.status === 429) continue;  // Skip this cycle, retry next
				const job = await res.json();
				if (job.status === 'completed') {
					delete _pollingJobs[jobId];
					if (info.name) {
						schedRunning[info.name] = false;
						schedTasks[info.name] = { ...schedTasks[info.name], last_run_at: new Date().toISOString() };
					}
					if (info.onComplete) await info.onComplete();
				} else if (job.status === 'failed') {
					delete _pollingJobs[jobId];
					if (info.name) schedRunning[info.name] = false;
					if (info.onFail) info.onFail();
				}
			} catch {}
		}
	}

	async function pollSchedJob(name, jobId) {
		startPollingJob(jobId, name, {
			onComplete: async () => {
				addToast(`${jobTypeLabel(name)} finished`, 'success');
				if (name === 'lastfm_top_tracks') scanTopTracks();
				else if (name === 'discover_similar') scanSimilarTracks();
				else if (name === 'discover_artists') scanSimilarArtists();
				else if (name === 'recommendation_refresh') loadRecommendations();
			},
			onFail: () => addToast(`${jobTypeLabel(name)} failed. Logs has the reason.`, 'error'),
		});
	}

	// --- For You ---
	async function loadRecommendations() {
		recLoading = true;
		try {
			const [recData, profileData, statsData] = await Promise.all([
				api.getRecommendations({ status: 'pending', limit: 50 }),
				api.getTasteProfile(),
				fetch('/api/recommendations/stats').then(r => r.json()).catch(() => null),
			]);
			recommendations = recData.items || [];
			recTotal = recData.total || 0;
			recProfileComputedAt = recData.profile_computed_at;
			tasteProfile = profileData.exists ? profileData : null;
			recStats = statsData;
		} catch (e) {
			addToast(`Couldn't load recommendations: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			recLoading = false;
		}
	}

	async function refreshRecs() {
		recRefreshing = true;
		try {
			const data = await api.refreshRecommendations(100);
			addToast('Generating recommendations — check Logs for progress', 'success');
			if (data.job_id) {
				startPollingJob(data.job_id, null, {
					onComplete: async () => {
						recRefreshing = false;
						addToast('Recommendations ready', 'success');
						await loadRecommendations();
					},
					onFail: () => {
						recRefreshing = false;
						addToast("Couldn't refresh recommendations: the job failed. Logs has the reason.", 'error');
					},
				});
			} else {
				recRefreshing = false;
			}
		} catch (e) {
			addToast(`Couldn't start the refresh: ${e.message || 'no answer from the server'}`, 'error');
			recRefreshing = false;
		}
	}

	async function refreshRecsAI() {
		aiRefreshing = true;
		try {
			const data = await api.refreshRecommendations(100, true);
			addToast('Getting AI suggestions — check Logs for progress', 'success');
			if (data.job_id) {
				startPollingJob(data.job_id, null, {
					onComplete: async () => {
						aiRefreshing = false;
						addToast('AI recommendations ready', 'success');
						await loadRecommendations();
					},
					onFail: () => {
						aiRefreshing = false;
						addToast("Couldn't refresh AI recommendations: the job failed. Logs has the reason.", 'error');
					},
				});
			} else {
				aiRefreshing = false;
			}
		} catch (e) {
			addToast(`Couldn't start the AI refresh: ${e.message || 'no answer from the server'}`, 'error');
			aiRefreshing = false;
		}
	}

	async function recFeedback(rec, action) {
		try {
			await api.submitFeedback(rec.id, action);
			if (action === 'thumbs_down' || action === 'dismiss') {
				recommendations = recommendations.filter(r => r.id !== rec.id);
			} else if (action === 'thumbs_up') {
				recommendations = recommendations.map(r =>
					r.id === rec.id ? { ...r, feedback: 'thumbs_up', status: 'accepted' } : r
				);
			}
		} catch (e) {
			addToast(`Couldn't send your feedback: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	async function bulkDownloadRecs(mode, count = 20, minScore = 0.7) {
		bulkDownloading = true;
		showBulkMenu = false;
		try {
			const resp = await fetch('/api/recommendations/bulk-download', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ mode, count, min_score: minScore }),
			});
			const data = await resp.json();
			if (data.ok) {
				addToast(`Downloading ${data.count} recommendations`, 'success');
			} else {
				addToast(data.error || 'No recommendations to download', 'warning');
			}
		} catch (e) {
			addToast(`Couldn't start the downloads: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			setTimeout(() => bulkDownloading = false, 3000);
		}
	}

	async function downloadRec(rec) {
		const key = `${rec.artist}::${rec.track}`.toLowerCase();
		trackStatus[key] = 'downloading';
		try {
			const res = await fetch('/api/download/trigger', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ artist: rec.artist, track: rec.track, source: 'recommendation' }),
				signal: _abortCtrl.signal,
			});
			const data = await res.json();
			if (data.error) { trackStatus[key] = 'failed'; return; }
			trackStatus[key] = 'queued';
			await api.submitFeedback(rec.id, 'download');
			recommendations = recommendations.map(r =>
				r.id === rec.id ? { ...r, status: 'downloaded' } : r
			);
			pollJob(data.job_id, key);
		} catch {
			trackStatus[key] = 'failed';
		}
	}

	function scoreColor(score) {
		if (score >= 0.7) return 'sc-good';
		if (score >= 0.4) return 'sc-warn';
		return 'sc-crit';
	}

	onMount(async () => {
		// Load scheduled task configs
		try {
			const res = await fetch('/api/schedule');
			const tasks = res.ok ? await res.json() : [];
			for (const t of tasks) schedTasks[t.task_name] = t;
			if (schedTasks.lastfm_top_tracks?.count) topLimit = schedTasks.lastfm_top_tracks.count;
			if (schedTasks.discover_similar?.count) similarLimit = schedTasks.discover_similar.count;
		} catch {}
		// The tab effect loads whatever the URL's tab shows (For you by default).
		schedReady = true;
	});

	let _destroyed = false;

	onDestroy(() => {
		_destroyed = true;
		if (_pollTimer) clearInterval(_pollTimer);
		if (artworkFlushTimer) clearTimeout(artworkFlushTimer);
		if (previewAudio) { previewAudio.pause(); previewAudio = null; }
		_abortCtrl.abort();
	});
</script>

{#snippet sortTh(col, label, cls = '')}
	<th class="px-3 py-1 font-medium text-xs whitespace-nowrap {cls}"
		aria-sort={sortColumn === col ? (sortDir === 'asc' ? 'ascending' : 'descending') : undefined}>
		<button class="sortbtn {sortColumn === col ? 'on' : ''}" onclick={() => toggleSort(col)}>
			{label}
			{#if sortColumn === col}
				{#if sortDir === 'asc'}<ChevronUp class="w-3.5 h-3.5" aria-hidden="true" />{:else}<ChevronDown class="w-3.5 h-3.5" aria-hidden="true" />{/if}
			{/if}
		</button>
	</th>
{/snippet}

{#snippet previewCover(art, key)}
	<button onclick={() => playPreview(art?.preview, key)} aria-label={previewKey === key ? 'Stop preview' : 'Play preview'}
		class="cover pvbtn" disabled={!art?.preview}>
		<Music class="w-4 h-4" aria-hidden="true" />
		{#if art?.image}
			<img src={art.image} alt="" onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
		{/if}
		{#if art?.preview}
			<span class="pv {previewKey === key ? 'on' : ''}" aria-hidden="true">
				{#if previewKey === key}<Pause class="w-4 h-4" />{:else}<Play class="w-4 h-4" />{/if}
			</span>
		{/if}
	</button>
{/snippet}

{#snippet statusCell(t, status)}
	{#if t.in_library}
		<Badge variant="success">In library</Badge>
	{:else if status === 'completed'}
		<Badge variant="success">Downloaded</Badge>
	{:else if status === 'failed'}
		<span class="inline-flex items-center gap-1">
			<Badge variant="error">Failed</Badge>
			<button onclick={() => downloadTrack(t)} class="txtbtn" aria-label="Retry download of {t.name}">Retry</button>
		</span>
	{:else if status === 'downloading' || status === 'queued'}
		<span class="busy"><Loader2 class="w-3.5 h-3.5 animate-spin" aria-hidden="true" />{status === 'queued' ? 'Queued' : 'Downloading'}</span>
	{:else}
		<button onclick={() => downloadTrack(t)} class="ibtn dl" title="Download" aria-label="Download {t.name}">
			<Download class="w-4 h-4" aria-hidden="true" />
		</button>
	{/if}
{/snippet}

{#snippet tableSkeleton(n = 8)}
	<div class="space-y-1" aria-hidden="true">
		{#each Array(n) as _}
			<div class="py-2.5 flex items-center gap-3">
				<Skeleton class="h-10 w-10 rounded-lg" />
				<div class="flex-1 space-y-1.5">
					<Skeleton class="h-4 w-40 max-w-full" />
					<Skeleton class="h-3 w-28" />
				</div>
				<Skeleton class="h-5 w-16 rounded-full" />
			</div>
		{/each}
	</div>
{/snippet}

<!-- Count, last check and the bulk action for a track list (charts, similar, search). -->
{#snippet listActions(tracks, lastScanned, isLoading, scanFn, scanLabel)}
	<div class="dhead">
		{#if tracks.length}
			<p class="dline">
				<b>{missingCount.toLocaleString()}</b> missing and <b>{inLibraryCount.toLocaleString()}</b> in your library, out of {tracks.length.toLocaleString()}{lastScanned ? `, checked ${formatAge(lastScanned)}` : ''}.
			</p>
		{/if}
		<div class="dacts">
			{#if scanFn}
				<Button variant="default" size="sm" onclick={scanFn} loading={isLoading}>
					<RefreshCw class="w-3.5 h-3.5" />
					{scanLabel}
				</Button>
			{/if}
			{#if missingCount > 0}
				<Button variant="success" size="sm" onclick={downloadAllMissing} loading={bulkDownloading}>
					<Download class="w-3.5 h-3.5" />
					Download {missingCount}
				</Button>
			{/if}
		</div>
	</div>
{/snippet}

<div class="disc max-w-6xl">
	<PageHeader title="Discover" />

	<ScheduleLink tasks={['recommendation_refresh', 'lastfm_top_tracks', 'discover_similar', 'discover_artists', 'remix_discovery']} anchor="discover" class="mb-4" />

	<!-- Where to look: three places, then the views of the open one. Plain buttons with
	     aria-current (the view is in ?tab=, so Back steps back through them); arrow keys move along a row. -->
	<nav aria-label="Discover" class="mb-4">
		<!-- svelte-ignore a11y_no_static_element_interactions -->
		<div class="dtabs" onkeydown={arrowNav}>
			{#each sections as sec}
				{@const Icon = sec.icon}
				{@const isActive = activeSection === sec.key}
				<button class="dtab" onclick={() => openSection(sec.key)} aria-current={isActive ? 'true' : undefined} aria-controls="discover-view">
					<Icon class="w-4 h-4" aria-hidden="true" />
					{sec.label}
				</button>
			{/each}
		</div>
		{#each sections as sec}
			{#if sec.key === activeSection && sec.tabs.length}
				<!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
				<div class="dsubs" role="group" aria-label="{sec.label} views" onkeydown={arrowNav}>
					{#each sec.tabs as tab}
						{@const Icon = tab.icon}
						{@const isActive = activeTab === tab.key}
						<button class="dsub" onclick={() => switchTab(tab.key)} aria-current={isActive ? 'true' : undefined} aria-controls="discover-view" title={tab.title || undefined}>
							<Icon class="w-4 h-4" aria-hidden="true" />
							{tab.label}
						</button>
					{/each}
				</div>
			{/if}
		{/each}
	</nav>

	<div id="discover-view">
		{#if activeTab === 'foryou'}
			<div class="foryou">
				<!-- Taste profile: what the recommendations are built from -->
				{#if tasteProfile}
					<Section source="lib" icon={Library} from="From your library" title="Your taste profile" class="fy-side"
						aside={recProfileComputedAt ? `Built ${formatAge(recProfileComputedAt)}` : ''}>
						<p class="dline">
							Built from <b>{tasteProfile.track_count.toLocaleString()}</b> tracks and <b>{tasteProfile.favorite_count.toLocaleString()}</b> favorites.
						</p>
						<button onclick={() => profileExpanded = !profileExpanded} aria-expanded={profileExpanded} aria-controls="taste-detail" class="zlink w-full">
							{profileExpanded ? 'Hide the details' : 'Show genres, artists and sound'}
						</button>
						{#if profileExpanded}
							<div id="taste-detail" class="taste">
								<div>
									<h3 class="mini">Top genres</h3>
									<div class="space-y-1.5">
										{#each Object.entries(tasteProfile.genre_distribution || {}).slice(0, 8) as [genre, pct]}
											<div class="flex items-center gap-2">
												<span class="text-[13px] text-[var(--ink-2)] w-28 truncate">{genre}</span>
												<div class="flex-1 h-1.5 bg-[var(--surface-2)] rounded-full overflow-hidden">
													<div class="h-full rounded-full bar-src" style="width: {Math.round(pct * 100)}%"></div>
												</div>
												<span class="text-xs text-[var(--muted)] tabular-nums w-9 text-right">{Math.round(pct * 100)}%</span>
											</div>
										{/each}
									</div>
								</div>
								<div>
									<h3 class="mini">Top artists</h3>
									<div class="space-y-1">
										{#each (tasteProfile.top_artists || []).slice(0, 8) as artist}
											<div class="flex items-center justify-between gap-2">
												<span class="text-[13px] text-[var(--ink-2)] truncate">{artist.name}</span>
												<span class="text-xs text-[var(--muted)] tabular-nums whitespace-nowrap">{artist.plays} plays</span>
											</div>
										{/each}
									</div>
								</div>
								<div>
									<h3 class="mini">Sound</h3>
									<div class="space-y-1.5 text-[13px]">
										{#if tasteProfile.audio?.avg_bpm}
											<div class="flex justify-between"><span class="text-[var(--ink-2)]">Average BPM</span><span class="text-[var(--ink)] tabular-nums">{tasteProfile.audio.avg_bpm}{tasteProfile.audio.bpm_std ? ` ±${tasteProfile.audio.bpm_std}` : ''}</span></div>
										{/if}
										{#if tasteProfile.audio?.avg_energy != null}
											<div class="flex justify-between"><span class="text-[var(--ink-2)]">Average energy</span><span class="text-[var(--ink)] tabular-nums">{(tasteProfile.audio.avg_energy * 100).toFixed(0)}%</span></div>
										{/if}
										{#if tasteProfile.audio?.avg_danceability != null}
											<div class="flex justify-between"><span class="text-[var(--ink-2)]">Average danceability</span><span class="text-[var(--ink)] tabular-nums">{(tasteProfile.audio.avg_danceability * 100).toFixed(0)}%</span></div>
										{/if}
										<div class="flex justify-between"><span class="text-[var(--ink-2)]">Analyzed</span><span class="text-[var(--ink)] tabular-nums">{tasteProfile.analyzed_count} tracks</span></div>
										{#if tasteProfile.has_clap_centroid}
											<p class="flex items-start gap-1.5 text-[var(--good)]">
												<Check class="w-3.5 h-3.5 mt-0.5 shrink-0" aria-hidden="true" /> Sound-alike matching on (uses how your favorites sound)
											</p>
										{/if}
									</div>
								</div>
							</div>
						{/if}
					</Section>
				{/if}

				<!-- Recommendations -->
				<Section source="fm" icon={Sparkles} from="From ListenBrainz and your taste" title="For you" class="fy-main"
					aside={recTotal > 0 ? `${recTotal.toLocaleString()} to review` : ''}>
					<div class="dhead">
						{#if (recommendations.length && recommendations[0].created_at) || (recStats && recStats.total > 0)}
							<p class="dline">
								{#if recommendations.length && recommendations[0].created_at}Updated {formatRelativeTime(recommendations[0].created_at)}.{/if}
								{#if recStats && recStats.total > 0}
									<b>{recStats.total}</b> recommended so far: {recStats.downloaded} downloaded, {recStats.thumbs_up} liked{recStats.thumbs_down > 0 ? `, ${recStats.thumbs_down} not for you` : ''}.
								{/if}
							</p>
						{/if}
						<div class="dacts">
							<!-- With nothing to show, the empty state below carries this button. -->
							{#if recommendations.length || recLoading}
								<Button variant="primary" size="sm" onclick={refreshRecs} loading={recRefreshing}
									title="Refresh recommendations (rule-based scoring)">
									<RefreshCw class="w-3.5 h-3.5" />
									Refresh recommendations
								</Button>
							{/if}
							{#if tasteProfile?.has_claude_key}
								<Button variant="default" size="sm" onclick={refreshRecsAI} loading={aiRefreshing}
									title="Ask Claude to re-rank the top 50 and suggest more (about $0.01-0.03)">
									<Sparkles class="w-3.5 h-3.5" />
									Re-rank with Claude
								</Button>
							{/if}
							{#if recommendations.length}
								<div class="relative" bind:this={bulkBtnWrap}>
									<Button variant="default" size="sm" onclick={toggleBulkMenu} loading={bulkDownloading} aria-expanded={showBulkMenu} aria-haspopup="menu" aria-controls="bulk-menu">
										<Download class="w-3.5 h-3.5" />
										Download
										<ChevronDown class="w-3 h-3" />
									</Button>
									{#if showBulkMenu}
										<!-- svelte-ignore a11y_click_events_have_key_events -->
										<!-- svelte-ignore a11y_no_static_element_interactions -->
										<div class="fixed inset-0 z-40" onclick={() => closeBulkMenu(false)}></div>
										<!-- svelte-ignore a11y_interactive_supports_focus -->
										<div id="bulk-menu" role="menu" aria-label="Download recommendations" tabindex="-1" bind:this={bulkMenuEl} onkeydown={bulkMenuKey}
											class="bulkmenu">
											<button role="menuitem" onclick={() => bulkDownloadRecs('top', 10)}>Top 10</button>
											<button role="menuitem" onclick={() => bulkDownloadRecs('top', 20)}>Top 20</button>
											<button role="menuitem" onclick={() => bulkDownloadRecs('above_score', 0, 0.7)}>Score above 70%</button>
											<button role="menuitem" onclick={() => bulkDownloadRecs('above_score', 0, 0.5)}>Score above 50%</button>
										</div>
									{/if}
								</div>
							{/if}
						</div>
					</div>

					<!-- Source filter (?src=) -->
					{#if recommendations.length}
						<div class="chips" role="group" aria-label="Show recommendations from">
							{#each sourceFilters as sf}
								{@const count = sourceFilterCount(sf.key)}
								{#if count > 0 || sf.key === 'all'}
									<button class="chip" onclick={() => setRecFilter(sf.key)} aria-pressed={recFilter === sf.key}>
										{sf.label}
										<span class="n">{count}</span>
									</button>
								{/if}
							{/each}
						</div>
					{/if}

					{#if recLoading && !recommendations.length}
						{@render tableSkeleton(8)}
					{:else if filteredRecs.length}
						<div class="reclist">
							{#each filteredRecs as rec (rec.id)}
								{@const recKey = `${rec.artist}::${rec.track}`.toLowerCase()}
								{@const dlStatus = trackStatus[recKey] || null}
								<div class="zrow rec {rec.status === 'downloaded' || rec.feedback === 'thumbs_up' ? 'done' : ''}">
									<!-- Cover; the preview control shows on touch screens, on hover and on keyboard focus. -->
									<div class="cover big">
										<Music class="w-4 h-4" aria-hidden="true" />
										{#if rec.image_url}
											<img src={rec.image_url} alt="" loading="lazy" onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
										{/if}
										{#if rec.preview_url}
											<button aria-label={previewKey === rec.id ? `Stop preview of ${rec.track}` : `Play preview of ${rec.track}`} onclick={() => togglePreview(rec)}
												class="pv pvfill {previewKey === rec.id ? 'on' : ''}">
												{#if previewKey === rec.id}<Pause class="w-4 h-4" />{:else}<Play class="w-4 h-4" />{/if}
											</button>
										{/if}
									</div>

									<!-- Score (desktop column) -->
									<div class="hidden sm:block flex-shrink-0 w-14 text-center">
										<button onclick={() => expandedScoreId = expandedScoreId === rec.id ? null : rec.id}
											class="score {scoreColor(rec.score)}"
											title="Match score out of 100; select for the breakdown" aria-label="Match score {Math.round(rec.score * 100)} out of 100, show the breakdown" aria-expanded={expandedScoreId === rec.id}>
											{Math.round(rec.score * 100)}%
										</button>
									</div>

									<!-- Track info -->
									<div class="flex-1 min-w-0">
										<div class="flex items-baseline gap-2 min-w-0">
											<span class="rt truncate">{rec.track}</span>
											<span class="hidden sm:inline text-xs font-semibold zsrc-ink whitespace-nowrap">{sourceLabel(rec.source)}</span>
										</div>
										<div class="flex items-center gap-2 min-w-0">
											<span class="rs truncate">{rec.artist}</span>
											{#if rec.score_breakdown?.popularity}
												<span class="hidden sm:inline text-xs text-[var(--muted)] tabular-nums whitespace-nowrap" title="Popularity score used in ranking (from Deezer rank or ListenBrainz listener count)">{Math.round(rec.score_breakdown.popularity * 100)}% popular</span>
											{/if}
										</div>
										<!-- Phones: score, source and "Why?" share one line under the artist. -->
										<div class="sm:hidden flex items-center gap-3 mt-1 text-xs min-w-0">
											<button onclick={() => expandedScoreId = expandedScoreId === rec.id ? null : rec.id}
												class="score sm-score zbtn-hit {scoreColor(rec.score)}"
												aria-label="Match score {Math.round(rec.score * 100)} out of 100, show the breakdown" aria-expanded={expandedScoreId === rec.id}>{Math.round(rec.score * 100)}%</button>
											<span class="zsrc-ink font-semibold truncate">{sourceLabel(rec.source)}</span>
										</div>
										{#if rec.explanation}
											<p class="text-xs text-[var(--muted)] mt-0.5 truncate">{rec.explanation}</p>
										{/if}
										{#if expandedScoreId === rec.id && rec.score_breakdown}
											<div class="mt-2 space-y-1">
												{#each Object.entries(rec.score_breakdown) as [signal, value]}
													<div class="flex items-center gap-2">
														<span class="text-xs text-[var(--muted)] w-28 truncate first-letter:uppercase">{signal.replace(/_/g, ' ')}</span>
														<div class="flex-1 h-1.5 bg-[var(--surface-2)] rounded-full overflow-hidden max-w-[100px]">
															<div class="h-full rounded-full {value > 0.6 ? 'bg-[var(--good)]' : value > 0.3 ? 'bg-[var(--warn-ink)]' : 'bg-[var(--crit)]'}"
																style="width: {Math.round(Math.min(1, value) * 100)}%"></div>
														</div>
														<span class="text-xs text-[var(--muted)] tabular-nums w-8 text-right">{typeof value === 'number' ? (value * 100).toFixed(0) : value}</span>
													</div>
												{/each}
											</div>
										{/if}
									</div>

									<!-- Actions -->
									<div class="racts flex items-center gap-0.5 sm:gap-1 flex-shrink-0">
										{#if rec.status === 'downloaded' || dlStatus === 'completed'}
											<span class="state good"><Check class="w-4 h-4" aria-hidden="true" /><span class="hidden sm:inline">Downloaded</span><span class="sr-only sm:hidden">Downloaded</span></span>
										{:else if dlStatus === 'downloading' || dlStatus === 'queued'}
											<span class="state busy"><Loader2 class="w-4 h-4 animate-spin" aria-hidden="true" /><span class="hidden sm:inline">{dlStatus === 'queued' ? 'Queued' : 'Downloading'}</span><span class="sr-only sm:hidden">{dlStatus === 'queued' ? 'Queued' : 'Downloading'}</span></span>
										{:else if dlStatus === 'failed'}
											<button onclick={() => downloadRec(rec)} class="txtbtn crit" aria-label="Retry download of {rec.track}">Retry</button>
										{:else}
											<button onclick={() => downloadRec(rec)} class="ibtn dl wide" title="Download track" aria-label="Download {rec.track}">
												<Download class="w-4 h-4" aria-hidden="true" />
												<span class="hidden md:inline">Download</span>
											</button>
										{/if}
										<button onclick={() => explainRec(rec)} class="ibtn" title="Why this?"
											aria-expanded={explainId === rec.id} aria-label="Why was {rec.track} recommended?">
											<HelpCircle class="w-4 h-4" aria-hidden="true" />
										</button>
										{#if rec.feedback === 'thumbs_up'}
											<span class="ibtn text-[var(--good)]" role="img" aria-label="Liked"><ThumbsUp class="w-4 h-4" aria-hidden="true" /></span>
										{:else if rec.feedback !== 'thumbs_down'}
											<button onclick={() => recFeedback(rec, 'thumbs_up')} class="ibtn like" title="Like" aria-label="Like {rec.track}">
												<ThumbsUp class="w-4 h-4" aria-hidden="true" />
											</button>
											<button onclick={() => recFeedback(rec, 'thumbs_down')} class="ibtn nope" title="Not for me" aria-label="Not for me: {rec.track}">
												<ThumbsDown class="w-4 h-4" aria-hidden="true" />
											</button>
										{/if}
									</div>
								</div>
								{#if explainId === rec.id}
									<div class="pb-3 pl-14 animate-fade-slide-in" aria-live="polite">
										{#if explainLoading}
											<div class="flex items-center gap-2 text-xs text-[var(--muted)]">
												<Loader2 class="w-3 h-3 animate-spin" /> Working out why…
											</div>
										{:else if explainData?.error}
											<p class="text-xs text-[var(--crit-ink)]">{explainData.error}</p>
										{:else if explainData}
											<div class="bg-[var(--surface-2)] rounded-lg p-3 text-sm">
												<p class="text-[var(--ink-2)] mb-2">{explainData.explanation}</p>
												{#if explainData.factors?.length}
													<ul class="space-y-0.5">
														{#each explainData.factors as factor}
															<li class="text-xs text-[var(--muted)] flex items-start gap-1.5">
																<Sparkles class="w-3 h-3 zsrc-ink mt-0.5 shrink-0" aria-hidden="true" />
																{factor}
															</li>
														{/each}
													</ul>
												{/if}
											</div>
										{/if}
									</div>
								{/if}
							{/each}
						</div>
					{:else if recommendations.length && !filteredRecs.length}
						<EmptyState compact title="No matching recommendations" description="No recommendations match this source.">
							{#snippet action()}<Button variant="secondary" size="sm" onclick={() => setRecFilter('all')}>Show all sources</Button>{/snippet}
						</EmptyState>
					{:else}
						<EmptyState compact title="No recommendations yet" description="Refreshing builds your taste profile and finds recommendations from ListenBrainz.">
							{#snippet action()}
								<Button variant="primary" size="sm" onclick={refreshRecs} loading={recRefreshing}>
									<RefreshCw class="w-3.5 h-3.5" />
									Refresh recommendations
								</Button>
							{/snippet}
						</EmptyState>
					{/if}
				</Section>
			</div>

		{:else if activeTab === 'top'}
			<Section source="fm" icon={TrendingUp} from="Charts from Deezer and Apple Music" title="Top tracks from the charts"
				aside={topTracks.length ? `${missingCount.toLocaleString()} missing` : ''}>
				{#if topTracks.length || topLoading}
					{@render listActions(topTracks, topLastScanned, topLoading, scanTopTracks, 'Check the chart')}
				{/if}
				{#if topLoading && !topTracks.length}
					{@render tableSkeleton(10)}
				{:else if topTracks.length}
					<DataTable columns={[]} rows={sortedTopTracks} class="dtable"
						rowKey={(t) => `${t.artist}::${t.name}`.toLowerCase()}
						rowClass={(t) => { const s = getStatus(t); return s === 'completed' ? 'row-done' : s === 'failed' ? 'row-fail' : ''; }}>
						{#snippet header()}
							<th class="px-3 py-1 w-8 font-medium text-xs text-[var(--muted)]">#</th>
							{@render sortTh('name', 'Track')}
							{@render sortTh('artist', 'Artist', 'hidden sm:table-cell')}
							{@render sortTh('listeners', 'Listeners', 'hidden md:table-cell')}
							{@render sortTh('status', 'Status', 'text-right')}
						{/snippet}
						{#snippet row(t, i)}
							{@const art = getArtwork(t.artist, t.name)}
							<td class="px-3 py-2 text-[var(--muted)] tabular-nums text-xs">{i + 1}</td>
							<td class="px-3 py-2">
								<div class="flex items-center gap-3">
									{@render previewCover(art, `${t.artist}::${t.name}`.toLowerCase())}
									<div class="min-w-0">
										<span class="rt truncate block">{t.name}</span>
										<span class="rs truncate block sm:hidden">{t.artist}</span>
									</div>
								</div>
							</td>
							<td class="px-3 py-2 text-[var(--ink-2)] hidden sm:table-cell">{t.artist}</td>
							<td class="px-3 py-2 text-[var(--muted)] tabular-nums text-xs hidden md:table-cell">{t.listeners?.toLocaleString() || ''}</td>
							<td class="px-3 py-2 text-right">{@render statusCell(t, getStatus(t))}</td>
						{/snippet}
					</DataTable>
				{:else}
					<EmptyState compact title="No chart yet" description="Pull the current Deezer and Apple Music charts and see which tracks you're missing.">
						{#snippet action()}
							<Button variant="primary" size="sm" onclick={scanTopTracks} loading={topLoading}><TrendingUp class="w-3.5 h-3.5" /> Check the chart</Button>
						{/snippet}
					</EmptyState>
				{/if}
			</Section>

		{:else if activeTab === 'similar'}
			<Section source="fm" icon={Music} from="From ListenBrainz" title="Tracks similar to your library"
				aside={similarTracks.length ? `${missingCount.toLocaleString()} missing` : ''}>
				{#if similarTracks.length || similarLoading}
					{@render listActions(similarTracks, similarLastScanned, similarLoading, scanSimilarTracks, 'Find similar tracks')}
				{/if}
				{#if similarLoading && !similarTracks.length}
					{@render tableSkeleton(10)}
				{:else if similarTracks.length}
					<DataTable columns={[]} rows={sortedSimilarTracks} class="dtable"
						rowKey={(t) => `${t.artist}::${t.name}`.toLowerCase()}
						rowClass={(t) => { const s = getStatus(t); return s === 'completed' ? 'row-done' : s === 'failed' ? 'row-fail' : ''; }}>
						{#snippet header()}
							{@render sortTh('name', 'Track')}
							{@render sortTh('artist', 'Artist', 'hidden sm:table-cell')}
							{@render sortTh('source_artist', 'Similar to', 'hidden md:table-cell')}
							{@render sortTh('status', 'Status', 'text-right')}
						{/snippet}
						{#snippet row(t)}
							{@const art = getArtwork(t.artist, t.name)}
							<td class="px-3 py-2">
								<div class="flex items-center gap-3">
									{@render previewCover(art, `${t.artist}::${t.name}`.toLowerCase())}
									<div class="min-w-0">
										<span class="rt truncate block">{t.name}</span>
										<span class="rs truncate block sm:hidden">{t.artist}</span>
									</div>
								</div>
							</td>
							<td class="px-3 py-2 text-[var(--ink-2)] hidden sm:table-cell">{t.artist}</td>
							<td class="px-3 py-2 text-[var(--muted)] text-xs hidden md:table-cell">
								{#if t.source_artist}{t.source_artist}, {t.source_track}{/if}
							</td>
							<td class="px-3 py-2 text-right">{@render statusCell(t, getStatus(t))}</td>
						{/snippet}
					</DataTable>
				{:else}
					<EmptyState compact title="No similar tracks yet" description="Find tracks similar to your favorites. Star some tracks first if you have none.">
						{#snippet action()}
							<Button variant="primary" size="sm" onclick={scanSimilarTracks} loading={similarLoading}><Music class="w-3.5 h-3.5" /> Find similar tracks</Button>
						{/snippet}
					</EmptyState>
				{/if}
			</Section>

		{:else if activeTab === 'search'}
			<Section source="fm" icon={Search} from="From Deezer" title="Search"
				aside={searchResults.length ? `${searchResults.length} found` : ''}>
				<form class="flex gap-2 mb-3" role="search" onsubmit={(e) => { e.preventDefault(); discoverSearch(); }}>
					<div class="flex-1 relative min-w-0">
						<Search class="absolute left-3 top-1/2 -translate-y-1/2 w-4 h-4 text-[var(--muted)]" aria-hidden="true" />
						<input type="search" placeholder="Search Deezer for tracks or artists…" aria-label="Search Deezer for tracks or artists" bind:value={searchQuery}
							enterkeyhint="search" class="dsearch" />
					</div>
					<Button type="submit" variant="primary" loading={searchLoading} disabled={!searchQuery.trim()}>
						<Search class="w-3.5 h-3.5" />
						Search
					</Button>
				</form>
				{#if searchResults.length}
					<div class="dhead">
						<p class="dline"><b>{missingCount.toLocaleString()}</b> missing and <b>{inLibraryCount.toLocaleString()}</b> in your library, out of {searchResults.length}.</p>
						<div class="dacts">
							<label class="chk">
								<input type="checkbox" checked={showOnlyMissing} onchange={(e) => setParams({ missing: e.currentTarget.checked ? '1' : null }, { push: false })} />
								Only missing
							</label>
							{#if missingCount > 0}
								<Button variant="success" size="sm" onclick={downloadAllMissing} loading={bulkDownloading}>
									<Download class="w-3.5 h-3.5" />
									Download {missingCount}
								</Button>
							{/if}
						</div>
					</div>
				{/if}
				{#if searchLoading && !searchResults.length}
					{@render tableSkeleton(8)}
				{:else if sortedSearchResults.length}
					<DataTable columns={[]} rows={sortedSearchResults} class="dtable"
						rowKey={(t, i) => `${t.artist}::${t.name}::${i}`.toLowerCase()}
						rowClass={(t) => { const s = getStatus(t); return s === 'completed' ? 'row-done' : s === 'failed' ? 'row-fail' : ''; }}>
						{#snippet header()}
							{@render sortTh('name', 'Track')}
							{@render sortTh('artist', 'Artist', 'hidden sm:table-cell')}
							{@render sortTh('listeners', 'Listeners', 'hidden md:table-cell')}
							<th class="px-3 py-1 font-medium text-xs text-right text-[var(--muted)]">Status</th>
						{/snippet}
						{#snippet row(t)}
							<td class="px-3 py-2">
								<span class="rt block">{t.name}</span>
								<span class="rs truncate block sm:hidden">{t.artist}</span>
							</td>
							<td class="px-3 py-2 text-[var(--ink-2)] hidden sm:table-cell">{t.artist}</td>
							<td class="px-3 py-2 text-[var(--muted)] tabular-nums text-xs hidden md:table-cell">{t.listeners?.toLocaleString() || ''}</td>
							<td class="px-3 py-2 text-right">{@render statusCell(t, getStatus(t))}</td>
						{/snippet}
					</DataTable>
				{:else if searchDone && searchResults.length}
					<EmptyState compact title="Nothing missing" description="Every result is already in your library.">
						{#snippet action()}<Button variant="secondary" size="sm" onclick={() => setParams({ missing: null }, { push: false })}>Show all results</Button>{/snippet}
					</EmptyState>
				{:else if searchDone}
					<EmptyState compact title="No results" description="Try a different search term." />
				{:else}
					<EmptyState compact title="Search Deezer" description="Search for tracks or artists to find music not in your library." />
				{/if}
			</Section>

		{:else if activeTab === 'artists'}
			<Section source="fm" icon={Users} from="From ListenBrainz and Deezer" title="Artists similar to yours"
				aside={similarArtists.length ? `${similarArtists.filter((a) => !a.in_library).length} new to you` : ''}>
				{#if artistsLoading}
					{@render tableSkeleton(10)}
				{:else if similarArtists.length}
					<div class="dacts mb-1">
						<Button variant="default" size="sm" onclick={scanSimilarArtists} loading={artistsLoading}>
							<RefreshCw class="w-3.5 h-3.5" /> Find similar artists
						</Button>
					</div>
					<div class="grid md:grid-cols-2 md:gap-x-6">
						{#each similarArtists as a}
							<div class="zrow">
								<div class="cover round">
									<Users class="w-4 h-4" aria-hidden="true" />
									{#if a.image_url || a.image || a.cover_url || a.cover_art}
										<img src={a.image_url || a.image || a.cover_url || a.cover_art} alt="" loading="lazy"
											onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
									{/if}
								</div>
								<div class="flex-1 min-w-0">
									<span class="rt truncate block">{a.name}</span>
									<span class="rs truncate block">Similar to {a.source_artist}</span>
								</div>
								{#if a.in_library}
									<Badge variant="success">In library</Badge>
								{:else}
									<Badge variant="info">New</Badge>
								{/if}
							</div>
						{/each}
					</div>
				{:else}
					<EmptyState compact title="No similar artists yet" description="Find artists similar to the ones you star. Star some tracks first if you have none.">
						{#snippet action()}
							<Button variant="primary" size="sm" onclick={scanSimilarArtists} loading={artistsLoading}><Users class="w-3.5 h-3.5" /> Find similar artists</Button>
						{/snippet}
					</EmptyState>
				{/if}
			</Section>

		{:else if activeTab === 'remixes'}
			{@const missingRemixes = remixes.filter(r => !r.in_library).length}
			<Section source="fm" icon={Disc3} from="From Deezer and iTunes" title="Remixes"
				aside={remixes.length ? `${missingRemixes} missing` : ''}>
				<div class="dhead">
					<p class="dline">Other versions of tracks you play: remixes, edits, live and extended cuts.</p>
					<div class="chips" role="group" aria-label="Look through">
						{#each remixSources as src}
							<button class="chip" onclick={() => setRemixSource(src.key)} aria-pressed={remixSource === src.key}>{src.label}</button>
						{/each}
					</div>
					<!-- With nothing found, the empty state below carries Refresh. -->
					<div class="dacts">
						{#if remixes.length || remixLoading}
							<Button variant="default" size="sm" onclick={loadRemixes} loading={remixLoading}>
								{#if !remixLoading}<RefreshCw class="w-3.5 h-3.5" />{/if}
								Refresh
							</Button>
						{/if}
						{#if missingRemixes > 0}
							<Button variant="success" size="sm" onclick={downloadAllRemixes}>
								<Download class="w-3.5 h-3.5" />
								Download all missing ({missingRemixes})
							</Button>
						{/if}
					</div>
				</div>

				{#if remixes.length > 0}
					{@const counts = remixTypeCounts()}
					<div class="chips" role="group" aria-label="Version type">
						<button class="chip" onclick={() => setParams({ rtype: null }, { push: false })} aria-pressed={remixTypeFilter === 'all'}>
							All <span class="n">{counts.all || 0}</span>
						</button>
						{#each Object.entries(counts).filter(([k]) => k !== 'all').sort((a, b) => b[1] - a[1]) as [type, count]}
							<button class="chip" onclick={() => setParams({ rtype: type }, { push: false })} aria-pressed={remixTypeFilter === type}>
								<span class="first-letter:uppercase">{type}</span> <span class="n">{count}</span>
							</button>
						{/each}
					</div>
				{/if}

				{#if remixLoading}
					{@render tableSkeleton(10)}
				{:else if remixes.length}
					<DataTable columns={[]} rows={sortedRemixes} class="dtable"
						rowKey={(r) => `${r.artist}::${r.name}`.toLowerCase()}
						rowClass={(r) => { const s = trackStatus[`${r.artist}::${r.name}`.toLowerCase()]; return s === 'completed' ? 'row-done' : s === 'failed' ? 'row-fail' : ''; }}>
						{#snippet header()}
							{@render sortTh('name', 'Track')}
							{@render sortTh('artist', 'Artist', 'hidden sm:table-cell')}
							{@render sortTh('version_type', 'Type', 'hidden md:table-cell')}
							{@render sortTh('source_artist', 'Version of', 'hidden lg:table-cell')}
							{@render sortTh('listeners', 'Listeners', 'hidden md:table-cell')}
							{@render sortTh('status', 'Status', 'text-right')}
						{/snippet}
						{#snippet row(r)}
							{@const key = `${r.artist}::${r.name}`.toLowerCase()}
							{@const art = getArtwork(r.artist, r.name)}
							<td class="px-3 py-2">
								<div class="flex items-center gap-3">
									{@render previewCover(art, key)}
									<div class="min-w-0">
										<span class="rt block">{r.name}</span>
										<span class="rs truncate block sm:hidden">{r.artist}{r.version_type ? `, ${r.version_type}` : ''}</span>
									</div>
								</div>
							</td>
							<td class="px-3 py-2 text-[var(--ink-2)] hidden sm:table-cell">{r.artist}</td>
							<td class="px-3 py-2 hidden md:table-cell text-xs text-[var(--ink-2)] first-letter:uppercase">{r.version_type || ''}</td>
							<td class="px-3 py-2 hidden lg:table-cell text-xs text-[var(--muted)]">
								{#if r.source_track}{r.source_artist}, {r.source_track}{/if}
							</td>
							<td class="px-3 py-2 text-[var(--muted)] tabular-nums text-xs hidden md:table-cell">{r.listeners ? Number(r.listeners).toLocaleString() : ''}</td>
							<td class="px-3 py-2 text-right">{@render statusCell({ ...r, in_library: r.in_library || trackStatus[key] === 'completed' }, trackStatus[key])}</td>
						{/snippet}
					</DataTable>
				{:else}
					<EmptyState compact title="No remixes found" description="Try a different source above, or play more tracks to build history.">
						{#snippet icon()}<Disc3 class="w-12 h-12" />{/snippet}
						{#snippet action()}
							<Button variant="secondary" size="sm" onclick={loadRemixes} loading={remixLoading}><RefreshCw class="w-3.5 h-3.5" /> Refresh</Button>
						{/snippet}
					</EmptyState>
				{/if}
			</Section>

		{:else if activeTab === 'newreleases'}
			{#if newReleasesLoaded}
				<NewReleasesTab bind:trackStatus />
			{/if}

		{:else if activeTab === 'weeklyradar'}
			{#if weeklyRadarLoaded}
				<WeeklyRadarTab bind:trackStatus />
			{/if}

		{:else if activeTab === 'playlists'}
			<PlaylistDiscoveryTab {getArtwork} {playPreview} {previewKey} />
		{/if}
	</div>
</div>

<style>
	/* Shared by this page and its tab components (they render inside .disc). */
	.disc :global(.dtabs) {
		display: flex; gap: 4px; padding: 4px; border-radius: 14px; background: var(--surface); border: 1px solid var(--grid);
		max-width: 100%; width: fit-content;
	}
	@media (max-width: 767px) { .disc :global(.dtabs) { width: 100%; } }
	.disc :global(.dtab) {
		display: inline-flex; align-items: center; justify-content: center; gap: 8px; min-height: 44px; padding: 0 16px;
		border-radius: 10px; font-size: 14px; font-weight: 600; color: var(--muted); white-space: nowrap; flex: 1 1 auto;
	}
	.disc :global(.dtab:hover) { color: var(--ink); background: var(--surface-2); }
	.disc :global(.dtab[aria-current]) {
		color: var(--ink); background: color-mix(in srgb, var(--src-fm) 30%, var(--surface));
		box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--src-fm) 60%, transparent);
	}
	.disc :global(.dsubs) { display: flex; flex-wrap: wrap; gap: 4px; margin-top: 8px; }
	.disc :global(.dsub) {
		display: inline-flex; align-items: center; gap: 6px; min-height: 44px; padding: 0 12px; border-radius: 10px;
		font-size: 13px; font-weight: 500; color: var(--muted); white-space: nowrap;
	}
	.disc :global(.dsub:hover) { color: var(--ink); background: var(--surface-2); }
	.disc :global(.dsub[aria-current]) { color: var(--ink); font-weight: 600; background: var(--surface-2); box-shadow: inset 0 -2px 0 var(--src-fm); }
	.disc :global(.dsub[aria-current] svg) { color: color-mix(in srgb, var(--src-fm) 70%, #fff); }
	@media (min-width: 768px) {
		.disc :global(.dsub) { min-height: 36px; }
	}

	/* Section innards */
	.disc :global(.dhead) { display: flex; flex-direction: column; gap: 10px; margin: 0 0 10px; }
	.disc :global(.dline) { font-size: 13px; line-height: 1.5; color: var(--muted); margin: 0; }
	.disc :global(.dline b) { color: var(--ink); font-weight: 700; font-variant-numeric: tabular-nums; }
	.disc :global(.dacts) { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
	.disc :global(.mini) { font-size: 12px; font-weight: 600; color: var(--muted); margin: 0 0 8px; }
	.disc :global(.rt) { font-size: 15px; font-weight: 600; color: var(--ink); }
	.disc :global(.rs) { font-size: 13px; color: var(--muted); }

	/* Filter pills: 44 px tall on phones, 32 px on desktop. */
	.disc :global(.chips) { display: flex; flex-wrap: wrap; gap: 6px; margin: 0 0 10px; }
	.disc :global(.chip) {
		display: inline-flex; align-items: center; gap: 6px; min-height: 44px; padding: 0 12px; border-radius: 10px;
		font-size: 13px; font-weight: 500; color: var(--ink-2); background: var(--surface-2); border: 1px solid var(--grid); white-space: nowrap;
	}
	.disc :global(.chip:hover) { color: var(--ink); border-color: var(--control-edge); }
	.disc :global(.chip[aria-pressed='true']) {
		color: var(--ink); font-weight: 600; background: color-mix(in srgb, var(--src-fm) 26%, var(--surface));
		border-color: color-mix(in srgb, var(--src-fm) 70%, transparent);
	}
	.disc :global(.chip .n) { font-size: 12px; color: var(--muted); font-variant-numeric: tabular-nums; }
	.disc :global(.chip[aria-pressed='true'] .n) { color: var(--ink-2); }
	@media (min-width: 768px) { .disc :global(.chip) { min-height: 32px; } }

	/* Icon buttons in rows: 44 px square on phones, 32 px on desktop. */
	.disc :global(.ibtn) {
		display: inline-flex; align-items: center; justify-content: center; gap: 6px; width: 44px; height: 44px; border-radius: 10px;
		color: var(--muted); flex: 0 0 auto;
	}
	.disc :global(.ibtn:hover) { color: var(--ink); background: var(--surface-2); }
	.disc :global(.ibtn.dl) { color: var(--good); }
	.disc :global(.ibtn.dl:hover) { background: color-mix(in srgb, var(--good) 14%, transparent); }
	.disc :global(.ibtn.like:hover) { color: var(--good); }
	.disc :global(.ibtn.nope:hover) { color: var(--crit-ink); }
	@media (min-width: 768px) {
		.disc :global(.ibtn) { width: 32px; height: 32px; }
		.disc :global(.ibtn.wide) { width: auto; padding: 0 10px; font-size: 12px; font-weight: 600; background: var(--surface-2); }
	}
	/* Small text buttons (Retry, Why?): a 44 px hit area on phones. */
	.disc :global(.txtbtn) {
		display: inline-flex; align-items: center; min-height: 44px; padding: 0 8px; font-size: 12px; font-weight: 600;
		color: var(--s1); text-decoration: underline; text-underline-offset: 3px;
	}
	.disc :global(.txtbtn.crit) { color: var(--crit-ink); }
	@media (min-width: 768px) { .disc :global(.txtbtn) { min-height: 28px; } }
	.disc :global(.state) { display: inline-flex; align-items: center; gap: 4px; font-size: 12px; font-weight: 600; padding: 0 8px; min-height: 32px; }
	.disc :global(.state.good) { color: var(--good); }
	.disc :global(.busy) { display: inline-flex; align-items: center; gap: 4px; font-size: 12px; font-weight: 600; color: var(--s1); white-space: nowrap; }

	/* Covers and the preview control. The play/pause overlay shows on hover, on keyboard focus,
	   while playing, and always on touch screens (no hover there). */
	.disc :global(.cover) {
		position: relative; width: 40px; height: 40px; flex: 0 0 auto; border-radius: 10px; overflow: hidden;
		display: grid; place-items: center; color: color-mix(in srgb, var(--src-fm) 55%, #fff);
		background: color-mix(in srgb, var(--src-fm) 18%, var(--surface-2));
	}
	.disc :global(.cover.round) { border-radius: 50%; }
	.disc :global(.cover img) { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: cover; }
	.disc :global(button.cover) { cursor: pointer; }
	.disc :global(button.cover:disabled) { cursor: default; }
	@media (max-width: 767px) { .disc :global(.cover.big), .disc :global(button.cover) { width: 44px; height: 44px; } }
	.disc :global(.pv) {
		position: absolute; inset: 0; display: grid; place-items: center; color: #fff; background: rgb(0 0 0 / 0.55); opacity: 0;
	}
	.disc :global(.pvfill) { width: 100%; height: 100%; }
	.disc :global(.cover:hover .pv), .disc :global(.pv:focus-visible), .disc :global(.pvbtn:focus-visible .pv), .disc :global(.pv.on) { opacity: 1; }
	@media (hover: none) { .disc :global(.pv) { opacity: 1; background: rgb(0 0 0 / 0.38); } }

	.disc :global(.score) {
		display: inline-flex; align-items: center; justify-content: center; min-width: 44px; min-height: 30px; padding: 0 6px; border-radius: 8px;
		font-size: 12px; font-weight: 700; font-variant-numeric: tabular-nums; background: var(--surface-2); border: 1px solid var(--grid);
	}
	.disc :global(.score:hover) { border-color: var(--control-edge); }
	.disc :global(.sm-score) { min-height: 24px; min-width: 0; padding: 0 6px; }
	.disc :global(.sc-good) { color: var(--good); }
	.disc :global(.sc-warn) { color: var(--warn-ink); }
	.disc :global(.sc-crit) { color: var(--crit-ink); }

	/* Rows done or failed get a faint wash of their state colour. */
	.disc :global(.row-done), .disc :global(.zrow.done) { background: color-mix(in srgb, var(--good) 6%, transparent); }
	.disc :global(.row-fail) { background: color-mix(in srgb, var(--crit) 8%, transparent); }

	/* Tables inside a tinted section: no own surface, rules in the section's tint. */
	.disc :global(.dtable) { margin: 0 -6px; }
	.disc :global(.dtable tbody tr) { border-top: 1px solid color-mix(in srgb, var(--src-fm) 14%, var(--grid)); }
	.disc :global(.dtable tbody tr:hover) { background: color-mix(in srgb, var(--src-fm) 6%, transparent); }
	.disc :global(.sortbtn) { display: inline-flex; align-items: center; gap: 4px; min-height: 36px; color: var(--muted); font-weight: 500; }
	.disc :global(.sortbtn:hover), .disc :global(.sortbtn.on) { color: var(--ink); }

	.disc :global(.dsearch) {
		width: 100%; min-height: 44px; padding: 0 12px 0 38px; border-radius: 10px; font-size: 16px; color: var(--ink);
		background: var(--surface-2); border: 1px solid var(--control-edge);
	}
	.disc :global(.dsearch::placeholder) { color: var(--muted); }
	.disc :global(.dsearch:focus) { border-color: var(--s1); outline: none; }
	@media (min-width: 768px) { .disc :global(.dsearch) { font-size: 14px; min-height: 40px; } }
	.disc :global(.chk) { display: inline-flex; align-items: center; gap: 8px; min-height: 44px; padding-right: 8px; font-size: 13px; color: var(--ink-2); cursor: pointer; }
	.disc :global(.chk input) { width: 18px; height: 18px; accent-color: var(--s1); }

	.bar-src { background: color-mix(in srgb, var(--src-lib) 80%, #fff); }
	.taste { display: grid; gap: 16px; margin-top: 8px; }

	.bulkmenu {
		position: absolute; right: 0; top: calc(100% + 4px); z-index: 50; width: 200px; padding: 4px; border-radius: 12px;
		background: var(--surface); border: 1px solid var(--grid); box-shadow: 0 12px 28px rgb(0 0 0 / 0.5);
	}
	.bulkmenu button { display: flex; align-items: center; width: 100%; min-height: 44px; padding: 0 12px; border-radius: 8px; font-size: 14px; color: var(--ink-2); text-align: left; }
	.bulkmenu button:hover, .bulkmenu button:focus-visible { background: var(--surface-2); color: var(--ink); }
	@media (min-width: 768px) { .bulkmenu button { min-height: 36px; } }

	/* For you: the list on the left, the taste profile beside it on wide screens. */
	.foryou { display: grid; gap: 14px; }
	@media (min-width: 1024px) {
		.foryou { grid-template-columns: minmax(0, 1fr) 300px; align-items: start; }
		.foryou :global(.fy-main) { grid-column: 1; grid-row: 1; }
		.foryou :global(.fy-side) { grid-column: 2; grid-row: 1; }
	}
	.reclist :global(.zrow.rec) { padding: 8px 0; }
	/* Phones: cover beside the text, and the row's buttons on a line of their own under it, so
	   the title keeps the width. */
	@media (max-width: 639px) {
		.reclist :global(.zrow.rec) { display: grid; grid-template-columns: 44px minmax(0, 1fr); column-gap: 12px; row-gap: 2px; align-items: start; }
		.reclist :global(.zrow.rec .racts) { grid-column: 2; margin-left: -12px; }
	}
	@media (max-width: 1023px) { .taste { grid-template-columns: 1fr; } }
	@media (min-width: 640px) and (max-width: 1023px) { .taste { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
</style>
