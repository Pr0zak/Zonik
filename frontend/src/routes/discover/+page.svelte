<script>
	import { onMount, onDestroy } from 'svelte';
	import { addToast, discoverTrackStatus } from '$lib/stores.js';
	import { parseUTC, formatRelativeTime } from '$lib/utils.js';
	import { Download, TrendingUp, Users, Music, Check, X, Loader2, RefreshCw, ListMusic, Search, Clock, ArrowUp, ArrowDown, Sparkles, ThumbsUp, ThumbsDown, Info, ChevronDown, ChevronUp, Play, Pause, Disc3, HelpCircle, ExternalLink } from 'lucide-svelte';
	import { api } from '$lib/api.js';
	import { createScheduleHelpers } from '$lib/schedule.js';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Card from '../../components/ui/Card.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Badge from '../../components/ui/Badge.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import ScheduleControl from '../../components/ui/ScheduleControl.svelte';
	import ScheduleSection from '../../components/ui/ScheduleSection.svelte';
	import DataTable from '../../components/ui/DataTable.svelte';
	import PlaylistDiscoveryTab from './PlaylistDiscoveryTab.svelte';
	import NewReleasesTab from './NewReleasesTab.svelte';
	import WeeklyRadarTab from './WeeklyRadarTab.svelte';
	import { Compass, Rocket, Radar } from 'lucide-svelte';

	// AbortController for in-flight fetches — cancelled on destroy
	let _abortCtrl = new AbortController();

	let activeTab = $state('foryou');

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
	let remixSource = $state('popular');
	let remixTypeFilter = $state('all');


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
	let recFilter = $state('all');
	let previewAudio = $state(null);
	let previewKey = $state(null);
	let recStats = $state(null);
	let showBulkMenu = $state(false);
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
		{ key: 'similar_track', label: 'Similar' },
		{ key: 'similar_artist', label: 'Artists' },
		{ key: 'tag', label: 'Genre' },
		{ key: 'trending', label: 'Trending' },
		{ key: 'claude', label: 'AI' },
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
	let showOnlyMissing = $state(false);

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

	const tabs = [
		{ key: 'foryou', label: 'For You', icon: Sparkles },
		{ key: 'newreleases', label: 'New Releases', icon: Rocket },
		{ key: 'weeklyradar', label: 'Radar', title: 'Weekly Radar', icon: Radar },
		{ key: 'top', label: 'Charts', title: 'Top tracks from the charts', icon: TrendingUp },
		{ key: 'similar', label: 'Similar', title: 'Tracks similar to your library', icon: Music },
		{ key: 'artists', label: 'Artists', title: 'Artists similar to yours', icon: Users },
		{ key: 'remixes', label: 'Remixes', icon: Disc3 },
		{ key: 'playlists', label: 'Playlists', icon: ListMusic },
		// Icon-only: the nine full labels overflowed the row even at 1440px.
		{ key: 'search', label: '', title: 'Search', icon: Search },
	];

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

	function sortIndicator(column) {
		if (sortColumn !== column) return '';
		return sortDir === 'asc' ? '↑' : '↓';
	}

	// Clear sort when switching tabs
	function switchTab(tab) {
		activeTab = tab;
		sortColumn = null;
		sortDir = null;
		if (tab === 'foryou' && !recommendations.length && !recLoading) loadRecommendations();
		if (tab === 'newreleases') newReleasesLoaded = true;
		if (tab === 'weeklyradar') weeklyRadarLoaded = true;
		if (tab === 'top' && !topTracks.length && !topLoading) scanTopTracks();
		if (tab === 'similar' && !similarTracks.length && !similarLoading) scanSimilarTracks();
		if (tab === 'artists' && !similarArtists.length && !artistsLoading) scanSimilarArtists();
		if (tab === 'remixes' && !remixes.length && !remixLoading) loadRemixes();
		if (tab === 'playlists' && !discPlaylists.length && !discPlaylistsLoading) loadDiscoverPlaylists();
	}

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

	async function discoverSearch() {
		if (!searchQuery.trim()) return;
		searchLoading = true;
		searchDone = false;
		searchResults = [];
		try {
			const data = await fetch(`/api/discovery/search?q=${encodeURIComponent(searchQuery.trim())}&limit=50`).then(r => r.json());
			searchResults = data.tracks || [];
			searchDone = true;
			await syncDownloadStatuses(searchResults);
			if (!searchResults.length) addToast('No results found on Last.fm', 'warning');
		} catch (e) {
			addToast('Search failed', 'error');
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
			addToast('Failed to load top tracks', 'error');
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
			addToast('Failed to load similar tracks', 'error');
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
			addToast('Failed to load similar artists', 'error');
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

	async function loadRemixes() {
		remixLoading = true;
		try {
			const data = await api.getRemixSuggestions({ source: remixSource, tracks_to_scan: 20, limit: 50 });
			remixes = data.remixes || [];
			// Sync download statuses
			for (const r of remixes) {
				if (r.in_library) {
					trackStatus[`${r.artist}::${r.name}`.toLowerCase()] = 'completed';
				}
			}
		} catch (e) {
			addToast('Failed to load remix suggestions', 'error');
		} finally {
			remixLoading = false;
		}
	}

	const versionTypeColors = {
		remix: 'bg-purple-500/20 text-purple-400',
		dub: 'bg-blue-500/20 text-blue-400',
		extended: 'bg-green-500/20 text-green-400',
		live: 'bg-red-500/20 text-red-400',
		acoustic: 'bg-amber-500/20 text-amber-400',
		instrumental: 'bg-slate-500/20 text-slate-400',
		edit: 'bg-cyan-500/20 text-cyan-400',
		radio: 'bg-pink-500/20 text-pink-400',
		club: 'bg-indigo-500/20 text-indigo-400',
		vip: 'bg-orange-500/20 text-orange-400',
		bootleg: 'bg-rose-500/20 text-rose-400',
		mashup: 'bg-teal-500/20 text-teal-400',
		rework: 'bg-violet-500/20 text-violet-400',
		remaster: 'bg-emerald-500/20 text-emerald-400',
	};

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
		} catch { addToast('Failed to run task', 'error'); schedRunning[name] = false; }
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
		const taskLabels = { lastfm_top_tracks: 'Top Charts', discover_similar: 'Similar Tracks', discover_artists: 'Similar Artists', recommendation_refresh: 'AI Recommendations' };
		startPollingJob(jobId, name, {
			onComplete: async () => {
				addToast(`${taskLabels[name] || name} completed`, 'success');
				if (name === 'lastfm_top_tracks') scanTopTracks();
				else if (name === 'discover_similar') scanSimilarTracks();
				else if (name === 'discover_artists') scanSimilarArtists();
				else if (name === 'recommendation_refresh') loadRecommendations();
			},
			onFail: () => addToast('Task failed', 'error'),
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
			addToast('Failed to load recommendations', 'error');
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
						addToast('Recommendations ready!', 'success');
						await loadRecommendations();
					},
					onFail: () => {
						recRefreshing = false;
						addToast('Recommendation refresh failed', 'error');
					},
				});
			} else {
				recRefreshing = false;
			}
		} catch {
			addToast('Failed to start refresh', 'error');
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
						addToast('AI recommendations ready!', 'success');
						await loadRecommendations();
					},
					onFail: () => {
						aiRefreshing = false;
						addToast('AI recommendation refresh failed', 'error');
					},
				});
			} else {
				aiRefreshing = false;
			}
		} catch {
			addToast('Failed to start AI refresh', 'error');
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
		} catch {
			addToast('Failed to submit feedback', 'error');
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
		} catch {
			addToast('Bulk download failed', 'error');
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
		if (score >= 0.7) return 'text-green-400';
		if (score >= 0.4) return 'text-yellow-400';
		return 'text-red-400';
	}

	function scoreBg(score) {
		if (score >= 0.7) return 'bg-green-500/20 border-green-500/30';
		if (score >= 0.4) return 'bg-yellow-500/20 border-yellow-500/30';
		return 'bg-red-500/20 border-red-500/30';
	}

	onMount(async () => {
		// Load scheduled task configs
		try {
			const tasks = await fetch('/api/schedule').then(r => r.json());
			for (const t of tasks) schedTasks[t.task_name] = t;
			if (schedTasks.lastfm_top_tracks?.count) topLimit = schedTasks.lastfm_top_tracks.count;
			if (schedTasks.discover_similar?.count) similarLimit = schedTasks.discover_similar.count;
		} catch {}

		// Load For You tab by default
		loadRecommendations();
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

<div class="max-w-6xl">
	<PageHeader title="Discover" icon={Compass} color="var(--color-discover)" />

	{#if schedTasks.lastfm_top_tracks || schedTasks.discover_similar || schedTasks.recommendation_refresh}
		<ScheduleSection bind:expanded={schedExpanded}>
				{#if schedTasks.recommendation_refresh}
					<ScheduleControl taskName="recommendation_refresh" label="Music Discovery AI" enabled={schedTasks.recommendation_refresh.enabled} intervalHours={schedTasks.recommendation_refresh.interval_hours} runAt={schedTasks.recommendation_refresh.run_at} lastRunAt={schedTasks.recommendation_refresh.last_run_at} running={schedRunning.recommendation_refresh} onToggle={() => toggleSched('recommendation_refresh')} onUpdate={(u) => updateSched('recommendation_refresh', u)} onRun={() => runSched('recommendation_refresh')} autoDownload={schedTasks.recommendation_refresh.config?.auto_download || false} onToggleAutoDownload={() => toggleAutoDownload('recommendation_refresh')} />
					{#if schedTasks.recommendation_refresh.config?.auto_download}
						<div class="flex items-center gap-4 ml-6 mt-1 mb-2">
							<label class="flex items-center gap-1.5 text-xs text-[var(--text-muted)]">
								Min Score
								<input type="number" min="10" max="100" step="5"
									value={Math.round((schedTasks.recommendation_refresh.config?.min_score ?? 0.5) * 100)}
									onchange={(e) => updateSchedConfig('recommendation_refresh', { min_score: parseInt(e.target.value) / 100 })}
									class="w-16 bg-[var(--surface-lowest)] ghost-border rounded px-2 py-0.5 text-xs text-[var(--text-body)] text-center" />
							</label>
							<label class="flex items-center gap-1.5 text-xs text-[var(--text-muted)]">
								Max Downloads
								<input type="number" min="1" max="50" step="1"
									value={schedTasks.recommendation_refresh.config?.max_downloads ?? 10}
									onchange={(e) => updateSchedConfig('recommendation_refresh', { max_downloads: parseInt(e.target.value) })}
									class="w-16 bg-[var(--surface-lowest)] ghost-border rounded px-2 py-0.5 text-xs text-[var(--text-body)] text-center" />
							</label>
						</div>
					{/if}
					{#if tasteProfile?.has_claude_key}
						<label class="flex items-center gap-1.5 ml-6 mt-1 text-xs text-[var(--text-muted)]"
							title="Each scheduled refresh asks Claude to re-rank the top 50 and suggest more tracks">
							<input type="checkbox"
								checked={schedTasks.recommendation_refresh.config?.use_claude ?? true}
								onchange={(e) => updateSchedConfig('recommendation_refresh', { use_claude: e.target.checked })} />
							AI re-ranking on scheduled runs
						</label>
						<div class="flex items-center gap-2 ml-6 mt-1 mb-2">
							<Button variant="default" size="sm" onclick={refreshRecsAI} loading={aiRefreshing}
								title="Run Claude AI re-ranking manually (~$0.01-0.03)">
								<Sparkles class="w-3.5 h-3.5" />
								Run AI Re-ranking Now
							</Button>
							<span class="text-xs text-[var(--text-disabled)]">~$0.01-0.03 per run</span>
						</div>
					{/if}
				{/if}
				{#if schedTasks.lastfm_top_tracks}
					<ScheduleControl taskName="lastfm_top_tracks" label="Top Charts Scan" enabled={schedTasks.lastfm_top_tracks.enabled} intervalHours={schedTasks.lastfm_top_tracks.interval_hours} runAt={schedTasks.lastfm_top_tracks.run_at} count={schedTasks.lastfm_top_tracks.count} lastRunAt={schedTasks.lastfm_top_tracks.last_run_at} running={schedRunning.lastfm_top_tracks} onToggle={() => toggleSched('lastfm_top_tracks')} onUpdate={(u) => updateSched('lastfm_top_tracks', u)} onRun={() => runSched('lastfm_top_tracks')} autoDownload={schedTasks.lastfm_top_tracks.config?.auto_download || false} onToggleAutoDownload={() => toggleAutoDownload('lastfm_top_tracks')} />
				{/if}
				{#if schedTasks.discover_similar}
					<ScheduleControl taskName="discover_similar" label="Similar Tracks Scan" enabled={schedTasks.discover_similar.enabled} intervalHours={schedTasks.discover_similar.interval_hours} runAt={schedTasks.discover_similar.run_at} count={schedTasks.discover_similar.count} lastRunAt={schedTasks.discover_similar.last_run_at} running={schedRunning.discover_similar} onToggle={() => toggleSched('discover_similar')} onUpdate={(u) => updateSched('discover_similar', u)} onRun={() => runSched('discover_similar')} autoDownload={schedTasks.discover_similar.config?.auto_download || false} onToggleAutoDownload={() => toggleAutoDownload('discover_similar')} />
				{/if}
				{#if schedTasks.discover_artists}
					<ScheduleControl taskName="discover_artists" label="Similar Artists Scan" enabled={schedTasks.discover_artists.enabled} intervalHours={schedTasks.discover_artists.interval_hours} runAt={schedTasks.discover_artists.run_at} count={schedTasks.discover_artists.count} lastRunAt={schedTasks.discover_artists.last_run_at} running={schedRunning.discover_artists} onToggle={() => toggleSched('discover_artists')} onUpdate={(u) => updateSched('discover_artists', u)} onRun={() => runSched('discover_artists')} />
				{/if}
		</ScheduleSection>
	{/if}

	<!-- Tabs -->
	<div class="inline-flex gap-1 mb-4 bg-[var(--surface-container-low)] p-1.5 rounded-xl ghost-border overflow-x-auto max-w-full">
		{#each tabs as tab}
			{@const Icon = tab.icon}
			{@const isActive = activeTab === tab.key}
			<button onclick={() => switchTab(tab.key)}
				title={tab.title || tab.label} aria-label={tab.title || tab.label}
				class="flex items-center gap-2 px-3.5 py-1.5 rounded-lg text-xs font-semibold transition-all whitespace-nowrap
					{isActive
						? 'bg-[var(--color-discover)] text-[var(--on-fill)] shadow-sm'
						: 'text-[var(--text-secondary)] hover:text-white hover:bg-[var(--surface-container-high)]'}">
				<Icon class="w-3.5 h-3.5" />
				{tab.label}
			</button>
		{/each}
	</div>

	<!-- Search tab: search bar -->
	{#if activeTab === 'search'}
		<div class="flex gap-3 mb-4">
			<div class="flex-1 relative">
				<Search class="absolute left-3 top-1/2 -translate-y-1/2 w-4 h-4 text-[var(--text-disabled)]" />
				<input type="text" placeholder="Search Last.fm for tracks or artists..." bind:value={searchQuery}
					onkeydown={(e) => e.key === 'Enter' && discoverSearch()}
					class="w-full bg-[var(--surface-base)] ghost-border rounded-lg pl-10 pr-4 py-2.5 text-sm text-[var(--text-body)]
						placeholder-[var(--text-disabled)] focus:outline-none focus:ring-1 focus:border-[var(--color-discover)]/50 focus:ring-[var(--color-discover)]/20" />
			</div>
			<Button variant="primary" loading={searchLoading} disabled={!searchQuery.trim()} onclick={discoverSearch}>
				<Search class="w-3.5 h-3.5" />
				Search
			</Button>
		</div>
	{/if}

	<!-- Summary bar + actions -->
	{#if activeTab === 'top' || activeTab === 'similar' || (activeTab === 'search' && searchResults.length)}
		{@const tracks = currentTracks()}
		{@const lastScanned = activeTab === 'top' ? topLastScanned : activeTab === 'similar' ? similarLastScanned : null}
		{@const isLoading = activeTab === 'top' ? topLoading : activeTab === 'similar' ? similarLoading : searchLoading}
		{@const scanFn = activeTab === 'top' ? scanTopTracks : activeTab === 'similar' ? scanSimilarTracks : null}

		{#if tracks.length || isLoading}
			<Card padding="p-4">
				<div class="flex flex-wrap items-center gap-3">
					<!-- Stats -->
					<div class="flex items-center gap-4 flex-1 min-w-0">
						{#if tracks.length}
							<div class="flex items-center gap-1.5">
								<span class="text-2xl font-bold text-[var(--text-primary)]">{missingCount}</span>
								<span class="text-xs text-[var(--text-muted)]">missing</span>
							</div>
							<div class="flex items-center gap-1.5">
								<span class="text-2xl font-bold text-green-400">{inLibraryCount}</span>
								<span class="text-xs text-[var(--text-muted)]">in library</span>
							</div>
							<div class="text-xs text-[var(--text-muted)] font-mono hidden sm:block">
								{tracks.length} total
								{#if lastScanned}
									<span class="mx-1">&middot;</span> scanned {formatAge(lastScanned)}
								{/if}
							</div>
							{#if activeTab === 'search'}
								<label class="flex items-center gap-1.5 text-xs text-[var(--text-muted)] cursor-pointer ml-2">
									<input type="checkbox" bind:checked={showOnlyMissing} class="rounded cursor-pointer" />
									Only missing
								</label>
							{/if}
						{/if}
					</div>

					<!-- Actions -->
					<div class="flex items-center gap-2">
						{#if scanFn}
							<Button variant="default" size="sm" onclick={scanFn} loading={isLoading}>
								<Search class="w-3.5 h-3.5" />
								{activeTab === 'top' ? 'Check Chart' : 'Discover'}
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
			</Card>
		{/if}
	{/if}

	<!-- Track lists -->
	<div class="mt-4">
		{#if activeTab === 'foryou'}
			<!-- Taste Profile Summary -->
			{#if tasteProfile}
				<Card padding="p-4" class="mb-4">
					<button onclick={() => profileExpanded = !profileExpanded}
						class="w-full flex items-center justify-between">
						<div class="flex items-center gap-3">
							<div class="w-7 h-7 rounded-lg flex items-center justify-center bg-[var(--color-discover)]/15">
								<Sparkles class="w-3.5 h-3.5 text-[var(--color-discover)]" />
							</div>
							<span class="text-sm font-semibold text-[var(--text-primary)]">Your Taste Profile</span>
							{#if recProfileComputedAt}
								<span class="text-xs text-[var(--text-muted)] font-mono">{formatAge(recProfileComputedAt)}</span>
							{/if}
						</div>
						<div class="flex items-center gap-2">
							<span class="hidden sm:inline-flex items-center px-2 py-0.5 rounded-full text-xs font-mono bg-[var(--surface-container-high)] text-[var(--text-secondary)]">
								{tasteProfile.track_count.toLocaleString()} tracks · {tasteProfile.favorite_count.toLocaleString()} ★
							</span>
							{#if profileExpanded}
								<ChevronUp class="w-4 h-4 text-[var(--text-muted)]" />
							{:else}
								<ChevronDown class="w-4 h-4 text-[var(--text-muted)]" />
							{/if}
						</div>
					</button>
					{#if profileExpanded}
						<div class="mt-3 pt-3  grid grid-cols-1 md:grid-cols-3 gap-4">
							<!-- Genres -->
							<div>
								<span class="text-xs text-[var(--text-muted)] uppercase tracking-wider font-medium">Top Genres</span>
								<div class="mt-2 space-y-1">
									{#each Object.entries(tasteProfile.genre_distribution || {}).slice(0, 8) as [genre, pct]}
										<div class="flex items-center gap-2">
											<div class="flex-1 h-1.5 bg-[var(--surface-container-high)] rounded-full overflow-hidden">
												<div class="h-full bg-[var(--color-discover)] rounded-full" style="width: {Math.round(pct * 100)}%"></div>
											</div>
											<span class="text-xs text-[var(--text-secondary)] w-24 truncate">{genre}</span>
											<span class="text-xs text-[var(--text-muted)] font-mono w-8 text-right">{Math.round(pct * 100)}%</span>
										</div>
									{/each}
								</div>
							</div>
							<!-- Top Artists -->
							<div>
								<span class="text-xs text-[var(--text-muted)] uppercase tracking-wider font-medium">Top Artists</span>
								<div class="mt-2 space-y-1">
									{#each (tasteProfile.top_artists || []).slice(0, 8) as artist}
										<div class="flex items-center justify-between">
											<span class="text-xs text-[var(--text-secondary)] truncate">{artist.name}</span>
											<span class="text-xs text-[var(--text-muted)] font-mono">{artist.plays} plays</span>
										</div>
									{/each}
								</div>
							</div>
							<!-- Audio Stats -->
							<div>
								<span class="text-xs text-[var(--text-muted)] uppercase tracking-wider font-medium">Audio Profile</span>
								<div class="mt-2 space-y-2">
									{#if tasteProfile.audio?.avg_bpm}
										<div class="flex justify-between text-xs">
											<span class="text-[var(--text-secondary)]">Avg BPM</span>
											<span class="text-[var(--text-primary)] font-mono">{tasteProfile.audio.avg_bpm}{tasteProfile.audio.bpm_std ? ` ±${tasteProfile.audio.bpm_std}` : ''}</span>
										</div>
									{/if}
									{#if tasteProfile.audio?.avg_energy != null}
										<div class="flex justify-between text-xs">
											<span class="text-[var(--text-secondary)]">Avg Energy</span>
											<span class="text-[var(--text-primary)] font-mono">{(tasteProfile.audio.avg_energy * 100).toFixed(0)}%</span>
										</div>
									{/if}
									{#if tasteProfile.audio?.avg_danceability != null}
										<div class="flex justify-between text-xs">
											<span class="text-[var(--text-secondary)]">Avg Danceability</span>
											<span class="text-[var(--text-primary)] font-mono">{(tasteProfile.audio.avg_danceability * 100).toFixed(0)}%</span>
										</div>
									{/if}
									<div class="flex justify-between text-xs">
										<span class="text-[var(--text-secondary)]">Analyzed</span>
										<span class="text-[var(--text-primary)] font-mono">{tasteProfile.analyzed_count} tracks</span>
									</div>
									{#if tasteProfile.has_clap_centroid}
										<div class="flex items-center gap-1 text-xs text-green-400">
											<Check class="w-3 h-3" /> CLAP vibe centroid active
										</div>
									{/if}
								</div>
							</div>
						</div>
					{/if}
				</Card>
			{/if}

			<!-- Actions bar -->
			<Card padding="p-4" class="mb-4">
				<div class="flex flex-wrap items-center justify-between gap-2 mb-3">
					<div class="flex items-center gap-4">
						<span class="text-2xl font-bold text-[var(--text-primary)] font-mono">{recTotal}</span>
						<div class="flex flex-col">
							<span class="text-xs text-[var(--text-muted)]">recommendations</span>
							{#if recommendations.length && recommendations[0].created_at}
								<span class="text-xs text-[var(--text-disabled)]">Updated {formatRelativeTime(recommendations[0].created_at)}</span>
							{/if}
						</div>
					</div>
					<div class="flex items-center gap-2 flex-wrap">
						<Button variant="primary" size="sm" onclick={refreshRecs} loading={recRefreshing}
							title="Refresh recommendations (rule-based scoring)">
							<RefreshCw class="w-3.5 h-3.5" />
							Refresh
						</Button>
						{#if recommendations.length}
							<div class="relative">
								<Button variant="default" size="sm" onclick={() => showBulkMenu = !showBulkMenu} loading={bulkDownloading}>
									<Download class="w-3.5 h-3.5" />
									Download
									<ChevronDown class="w-3 h-3" />
								</Button>
								{#if showBulkMenu}
									<!-- svelte-ignore a11y_click_events_have_key_events -->
									<!-- svelte-ignore a11y_no_static_element_interactions -->
									<div class="fixed inset-0 z-40" onclick={() => showBulkMenu = false}></div>
									<div class="absolute right-0 top-full mt-1 w-48 bg-[var(--surface-base)] ghost-border rounded-lg shadow-xl z-50 overflow-hidden">
										<button onclick={() => bulkDownloadRecs('top', 10)}
											class="w-full text-left px-3 py-2 text-sm hover:bg-[var(--surface-container-high)] text-[var(--text-body)]">Top 10</button>
										<button onclick={() => bulkDownloadRecs('top', 20)}
											class="w-full text-left px-3 py-2 text-sm hover:bg-[var(--surface-container-high)] text-[var(--text-body)]">Top 20</button>
										<button onclick={() => bulkDownloadRecs('above_score', 0, 0.7)}
											class="w-full text-left px-3 py-2 text-sm hover:bg-[var(--surface-container-high)] text-[var(--text-body)] ">Score &gt; 70%</button>
										<button onclick={() => bulkDownloadRecs('above_score', 0, 0.5)}
											class="w-full text-left px-3 py-2 text-sm hover:bg-[var(--surface-container-high)] text-[var(--text-body)]">Score &gt; 50%</button>
									</div>
								{/if}
							</div>
						{/if}
					</div>
				</div>
				<!-- Stats bar -->
				{#if recStats && recStats.total > 0}
					<div class="flex items-center gap-3 text-xs flex-wrap mb-3">
						<span class="text-[var(--text-muted)]">{recStats.total} recommended</span>
						<span class="text-[var(--text-disabled)]">→</span>
						<span class="text-[var(--color-downloads)]">{recStats.downloaded} downloaded</span>
						<span class="text-[var(--text-disabled)]">→</span>
						<span class="text-green-400">{recStats.thumbs_up} liked</span>
						{#if recStats.thumbs_down > 0}
							<span class="text-[var(--text-disabled)]">·</span>
							<span class="text-red-400">{recStats.thumbs_down} disliked</span>
						{/if}
					</div>
				{/if}
				<!-- Source filter pills -->
				{#if recommendations.length}
					<div class="flex gap-1.5 flex-wrap">
						{#each sourceFilters as sf}
							{@const count = sourceFilterCount(sf.key)}
							{#if count > 0 || sf.key === 'all'}
								<button onclick={() => recFilter = sf.key}
									class="px-3 py-1 rounded-lg text-xs font-medium transition-colors
										{recFilter === sf.key
											? 'bg-[var(--color-discover)] text-[var(--on-fill)] shadow-sm'
											: 'bg-[var(--surface-container-high)] text-[var(--text-secondary)] hover:text-white hover:bg-[var(--surface-container-highest)]'}">
									{sf.label}
									<span class="ml-1 font-mono opacity-75">{count}</span>
								</button>
							{/if}
						{/each}
					</div>
				{/if}
			</Card>

			<!-- Recommendation list -->
			{#if recLoading && !recommendations.length}
				<Card padding="p-0">
					<div class="space-y-0.5">
						{#each Array(8) as _}
							<div class="px-4 py-4 flex items-center gap-4">
								<Skeleton class="h-10 w-10 rounded" />
								<Skeleton class="h-8 w-12 rounded" />
								<div class="flex-1 space-y-1.5">
									<Skeleton class="h-4 w-40" />
									<Skeleton class="h-3 w-28" />
								</div>
								<Skeleton class="h-5 w-16 rounded-full" />
							</div>
						{/each}
					</div>
				</Card>
			{:else if filteredRecs.length}
				<Card padding="p-0">
					<div class="divide-y divide-white/[0.03]">
						{#each filteredRecs as rec}
							{@const recKey = `${rec.artist}::${rec.track}`.toLowerCase()}
							{@const dlStatus = trackStatus[recKey] || null}
							<div class="px-4 py-3 flex items-center gap-3 hover:bg-[var(--surface-container-high)] transition-colors
								{rec.status === 'downloaded' ? 'bg-green-500/5' : ''}
								{rec.feedback === 'thumbs_up' ? 'bg-green-500/5' : ''}">
								<!-- Cover art -->
								<div class="flex-shrink-0 w-10 h-10 rounded-lg overflow-hidden bg-[var(--surface-container-high)] relative group ghost-border">
									<div class="w-full h-full flex items-center justify-center"
										style="background: radial-gradient(circle at 30% 30%, #2d2338, #141317 75%);">
										<Music class="w-4 h-4 text-[var(--color-discover)]/60" />
									</div>
									{#if rec.image_url}
										<img src={rec.image_url} alt="" class="absolute inset-0 w-full h-full object-cover" loading="lazy"
											onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
									{/if}
									{#if rec.preview_url}
										<button aria-label={previewKey === rec.id ? 'Stop preview' : 'Play preview'} onclick={() => togglePreview(rec)}
											class="absolute inset-0 flex items-center justify-center bg-black/50 opacity-0 group-hover:opacity-100 transition-opacity">
											{#if previewKey === rec.id}
												<Pause class="w-4 h-4 text-white" />
											{:else}
												<Play class="w-4 h-4 text-white" />
											{/if}
										</button>
									{/if}
								</div>

								<!-- Score badge (clickable for breakdown). On phones it moves inline beside the
								     title so the track info keeps its width. -->
								<div class="hidden sm:block flex-shrink-0 w-14 text-center">
									<button onclick={() => expandedScoreId = expandedScoreId === rec.id ? null : rec.id}
										class="inline-flex items-center justify-center px-2 py-1 rounded-md text-xs font-mono font-bold border cursor-pointer hover:opacity-80 transition-opacity {scoreBg(rec.score)} {scoreColor(rec.score)}"
										title="Match score out of 100 — click for the breakdown">
										{Math.round(rec.score * 100)}%
									</button>
								</div>

								<!-- Track info -->
								<div class="flex-1 min-w-0">
									<div class="flex items-center gap-2 min-w-0">
										<span class="font-medium text-sm text-[var(--text-primary)] truncate">{rec.track}</span>
										<span class="hidden sm:inline text-[11px] text-[var(--text-secondary)] px-2 py-0.5 rounded-full bg-[var(--surface-container-high)] whitespace-nowrap">{sourceLabel(rec.source)}</span>
									</div>
									<div class="flex items-center gap-2 mt-0.5 min-w-0">
										<span class="text-xs text-[var(--text-secondary)] truncate">{rec.artist}</span>
										{#if rec.lastfm_listeners}
											<span class="hidden sm:inline text-xs text-[var(--text-muted)] font-mono whitespace-nowrap">· {rec.lastfm_listeners.toLocaleString()} listeners</span>
										{/if}
									</div>
									<!-- Phones: score and source share one compact line under the artist. -->
									<div class="sm:hidden flex items-center gap-2 mt-1 text-xs">
										<button onclick={() => expandedScoreId = expandedScoreId === rec.id ? null : rec.id}
											class="px-1.5 rounded font-mono font-bold border {scoreBg(rec.score)} {scoreColor(rec.score)}"
											title="Match score out of 100">{Math.round(rec.score * 100)}%</button>
										<span class="text-[var(--text-muted)] truncate">{sourceLabel(rec.source)}</span>
									</div>
									{#if rec.explanation}
										<p class="text-xs text-[var(--text-muted)] mt-0.5 truncate">{rec.explanation}</p>
									{/if}
									<!-- Score breakdown (expandable) -->
									{#if expandedScoreId === rec.id && rec.score_breakdown}
										<div class="mt-2 pt-2  space-y-1">
											{#each Object.entries(rec.score_breakdown) as [signal, value]}
												<div class="flex items-center gap-2">
													<span class="text-xs text-[var(--text-muted)] w-28 truncate capitalize">{signal.replace(/_/g, ' ')}</span>
													<div class="flex-1 h-1.5 bg-[var(--surface-container-high)] rounded-full overflow-hidden max-w-[100px]">
														<div class="h-full rounded-full transition-all {value > 0.6 ? 'bg-green-500' : value > 0.3 ? 'bg-yellow-500' : 'bg-red-500'}"
															style="width: {Math.round(Math.min(1, value) * 100)}%"></div>
													</div>
													<span class="text-xs text-[var(--text-muted)] font-mono w-8 text-right">{typeof value === 'number' ? (value * 100).toFixed(0) : value}</span>
												</div>
											{/each}
										</div>
									{/if}
								</div>

								<!-- Actions -->
								<div class="flex items-center gap-1 sm:gap-1.5 flex-shrink-0">
									{#if rec.status === 'downloaded' || dlStatus === 'completed'}
										<span class="text-xs text-green-400 flex items-center gap-1 px-2 py-1 rounded-md bg-green-500/10">
											<Check class="w-3.5 h-3.5" /> <span class="hidden sm:inline">Downloaded</span>
										</span>
									{:else if dlStatus === 'downloading' || dlStatus === 'queued'}
										<span class="text-xs text-blue-400 flex items-center gap-1 px-2 py-1 rounded-md bg-blue-500/10">
											<Loader2 class="w-3.5 h-3.5 animate-spin" />
											<span class="hidden sm:inline">{dlStatus === 'queued' ? 'Queued' : 'Downloading'}</span>
										</span>
									{:else if dlStatus === 'failed'}
										<button onclick={() => downloadRec(rec)} class="text-xs text-red-400 hover:text-red-300 underline px-2 py-1">retry</button>
									{:else}
										<button onclick={() => downloadRec(rec)}
											class="px-2.5 py-1.5 flex items-center gap-1.5 rounded-lg bg-[var(--surface-container-high)] hover:bg-emerald-500/20 text-[var(--text-secondary)] hover:text-emerald-400 text-xs font-medium transition-colors"
											title="Download track">
											<Download class="w-3.5 h-3.5" />
											<span class="hidden md:inline">Get</span>
										</button>
									{/if}

									<button onclick={() => explainRec(rec)}
										class="hidden sm:inline-flex p-1.5 rounded-lg hover:bg-amber-500/20 text-[var(--text-muted)] hover:text-amber-400 transition-colors"
										title="Why this?">
										<HelpCircle class="w-4 h-4" />
									</button>
									{#if rec.feedback === 'thumbs_up'}
										<span class="p-1.5 text-green-400"><ThumbsUp class="w-4 h-4" /></span>
									{:else if rec.feedback !== 'thumbs_down'}
										<button onclick={() => recFeedback(rec, 'thumbs_up')}
											class="p-1.5 rounded-lg hover:bg-green-500/20 text-[var(--text-muted)] hover:text-green-400 transition-colors"
											title="Like">
											<ThumbsUp class="w-4 h-4" />
										</button>
										<button onclick={() => recFeedback(rec, 'thumbs_down')}
											class="p-1.5 rounded-lg hover:bg-red-500/20 text-[var(--text-muted)] hover:text-red-400 transition-colors"
											title="Not for me">
											<ThumbsDown class="w-4 h-4" />
										</button>
									{/if}
								</div>
							</div>
							{#if explainId === rec.id}
								<div class="px-4 pb-3 animate-fade-slide-in">
									{#if explainLoading}
										<div class="flex items-center gap-2 text-xs text-[var(--text-muted)]">
											<Loader2 class="w-3 h-3 animate-spin" /> Analyzing...
										</div>
									{:else if explainData?.error}
										<p class="text-xs text-red-400">{explainData.error}</p>
									{:else if explainData}
										<div class="bg-[var(--surface-container)] rounded-lg p-3 text-sm">
											<p class="text-[var(--text-body)] mb-2">{explainData.explanation}</p>
											{#if explainData.factors?.length}
												<ul class="space-y-0.5">
													{#each explainData.factors as factor}
														<li class="text-xs text-[var(--text-muted)] flex items-start gap-1.5">
															<Sparkles class="w-3 h-3 text-amber-400 mt-0.5 shrink-0" />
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
				</Card>
			{:else if recommendations.length && !filteredRecs.length}
				<Card>
					<EmptyState title="No matching recommendations" description="No recommendations match this filter. Try a different source filter." />
				</Card>
			{:else}
				<Card>
					<EmptyState title="No recommendations yet" description="Click 'Refresh' to build your taste profile and generate personalized recommendations from Last.fm." />
				</Card>
			{/if}

		{:else if activeTab === 'top'}
			{#if topLoading && !topTracks.length}
				<Card padding="p-0">
					<div class="space-y-0.5">
						{#each Array(10) as _}
							<div class="px-4 py-3 flex items-center gap-4">
								<Skeleton class="h-4 w-8" />
								<Skeleton class="h-4 w-40" />
								<Skeleton class="h-4 w-28" />
								<Skeleton class="h-5 w-16 rounded-full" />
							</div>
						{/each}
					</div>
				</Card>
			{:else if topTracks.length}
				<Card padding="p-0">
					<DataTable
						columns={[]}
						rows={sortedTopTracks}
						rowKey={(t) => `${t.artist}::${t.name}`.toLowerCase()}
						rowClass={(t) => {
							const s = getStatus(t);
							if (s === 'completed') return 'bg-green-500/5';
							if (s === 'failed') return 'bg-red-500/5';
							return '';
						}}>
						{#snippet header()}
							<th class="px-4 py-3 w-8 font-medium text-xs uppercase tracking-wider text-[var(--text-muted)]">#</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider whitespace-nowrap cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'name' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('name')}>
								Track {sortIndicator('name')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider whitespace-nowrap cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors hidden sm:table-cell {sortColumn === 'artist' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('artist')}>
								Artist {sortIndicator('artist')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider hidden md:table-cell cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'listeners' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('listeners')}>
								Listeners {sortIndicator('listeners')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider text-right cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'status' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('status')}>
								Status {sortIndicator('status')}
							</th>
						{/snippet}
						{#snippet row(t, i)}
							{@const status = getStatus(t)}
							{@const art = getArtwork(t.artist, t.name)}
							{@const tKey = `${t.artist}::${t.name}`.toLowerCase()}
							<td class="px-4 py-3 text-[var(--text-muted)] font-mono text-xs">{i + 1}</td>
							<td class="px-4 py-3">
								<div class="flex items-center gap-3">
									<button onclick={() => playPreview(art?.preview, tKey)}
										class="relative w-8 h-8 rounded overflow-hidden flex-shrink-0 group" disabled={!art?.preview}>
										<div class="w-full h-full bg-[var(--surface-container)] flex items-center justify-center">
											<Music class="w-3.5 h-3.5 text-[var(--text-disabled)]" />
										</div>
										{#if art?.image}
											<img src={art.image} alt="" class="absolute inset-0 w-full h-full object-cover"
												onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
										{/if}
										{#if art?.preview}
											<div class="absolute inset-0 bg-black/50 flex items-center justify-center opacity-0 group-hover:opacity-100 transition-opacity {previewKey === tKey ? 'opacity-100' : ''}">
												{#if previewKey === tKey}
													<Pause class="w-3.5 h-3.5 text-white" />
												{:else}
													<Play class="w-3.5 h-3.5 text-white" />
												{/if}
											</div>
										{/if}
									</button>
									<div class="min-w-0">
										<span class="font-medium text-[var(--text-primary)] truncate block">{t.name}</span>
										<span class="text-xs text-[var(--text-muted)] truncate block sm:hidden">{t.artist}</span>
									</div>
								</div>
							</td>
							<td class="px-4 py-3 text-[var(--text-secondary)] hidden sm:table-cell">{t.artist}</td>
							<td class="px-4 py-3 text-[var(--text-muted)] font-mono text-xs hidden md:table-cell">{t.listeners?.toLocaleString() || ''}</td>
							<td class="px-4 py-3 text-right">
								{#if t.in_library}
									<Badge variant="success">In Library</Badge>
								{:else if status === 'completed'}
									<span class="inline-flex items-center gap-1 text-green-400 text-xs font-medium">
										<Check class="w-3.5 h-3.5" /> Downloaded
									</span>
								{:else if status === 'failed'}
									<span class="inline-flex items-center gap-2">
										<span class="text-red-400 text-xs font-medium inline-flex items-center gap-1">
											<X class="w-3.5 h-3.5" /> Failed
										</span>
										<button onclick={() => downloadTrack(t)}
											class="text-[var(--text-muted)] hover:text-white text-xs underline">retry</button>
									</span>
								{:else if status === 'downloading' || status === 'queued'}
									<span class="inline-flex items-center gap-1.5 text-blue-400 text-xs font-medium">
										<Loader2 class="w-3.5 h-3.5 animate-spin" />
										{status === 'queued' ? 'Queued' : 'Downloading'}
									</span>
								{:else}
									<Button variant="success" size="sm" onclick={() => downloadTrack(t)}>
										<Download class="w-3 h-3" />
									</Button>
								{/if}
							</td>
						{/snippet}
					</DataTable>
				</Card>
			{:else}
				<Card>
					<EmptyState title="No top tracks" description="Click 'Check Chart' to pull the current Last.fm top chart." />
				</Card>
			{/if}

		{:else if activeTab === 'similar'}
			{#if similarLoading && !similarTracks.length}
				<Card padding="p-0">
					<div class="space-y-0.5">
						{#each Array(10) as _}
							<div class="px-4 py-3 flex items-center gap-4">
								<Skeleton class="h-4 w-40" />
								<Skeleton class="h-4 w-28" />
								<Skeleton class="h-5 w-16 rounded-full" />
							</div>
						{/each}
					</div>
				</Card>
			{:else if similarTracks.length}
				<Card padding="p-0">
					<DataTable
						columns={[]}
						rows={sortedSimilarTracks}
						rowKey={(t) => `${t.artist}::${t.name}`.toLowerCase()}
						rowClass={(t) => {
							const s = getStatus(t);
							if (s === 'completed') return 'bg-green-500/5';
							if (s === 'failed') return 'bg-red-500/5';
							return '';
						}}>
						{#snippet header()}
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider whitespace-nowrap cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'name' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('name')}>
								Track {sortIndicator('name')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider whitespace-nowrap cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors hidden sm:table-cell {sortColumn === 'artist' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('artist')}>
								Artist {sortIndicator('artist')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider hidden md:table-cell cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'source_artist' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('source_artist')}>
								Similar to {sortIndicator('source_artist')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider text-right cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'status' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('status')}>
								Status {sortIndicator('status')}
							</th>
						{/snippet}
						{#snippet row(t)}
							{@const status = getStatus(t)}
							{@const art = getArtwork(t.artist, t.name)}
							{@const tKey = `${t.artist}::${t.name}`.toLowerCase()}
							<td class="px-4 py-3">
								<div class="flex items-center gap-3">
									<button onclick={() => playPreview(art?.preview, tKey)}
										class="relative w-8 h-8 rounded overflow-hidden flex-shrink-0 group" disabled={!art?.preview}>
										<div class="w-full h-full bg-[var(--surface-container)] flex items-center justify-center">
											<Music class="w-3.5 h-3.5 text-[var(--text-disabled)]" />
										</div>
										{#if art?.image}
											<img src={art.image} alt="" class="absolute inset-0 w-full h-full object-cover"
												onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
										{/if}
										{#if art?.preview}
											<div class="absolute inset-0 bg-black/50 flex items-center justify-center opacity-0 group-hover:opacity-100 transition-opacity {previewKey === tKey ? 'opacity-100' : ''}">
												{#if previewKey === tKey}
													<Pause class="w-3.5 h-3.5 text-white" />
												{:else}
													<Play class="w-3.5 h-3.5 text-white" />
												{/if}
											</div>
										{/if}
									</button>
									<div class="min-w-0">
										<span class="font-medium text-[var(--text-primary)] truncate block">{t.name}</span>
										<span class="text-xs text-[var(--text-muted)] truncate block sm:hidden">{t.artist}</span>
									</div>
								</div>
							</td>
							<td class="px-4 py-3 text-[var(--text-secondary)] hidden sm:table-cell">{t.artist}</td>
							<td class="px-4 py-3 text-[var(--text-muted)] text-xs font-mono hidden md:table-cell">
								{#if t.source_artist}
									{t.source_artist} — {t.source_track}
								{/if}
							</td>
							<td class="px-4 py-3 text-right">
								{#if t.in_library}
									<Badge variant="success">In Library</Badge>
								{:else if status === 'completed'}
									<span class="inline-flex items-center gap-1 text-green-400 text-xs font-medium">
										<Check class="w-3.5 h-3.5" /> Downloaded
									</span>
								{:else if status === 'failed'}
									<span class="inline-flex items-center gap-2">
										<span class="text-red-400 text-xs font-medium inline-flex items-center gap-1">
											<X class="w-3.5 h-3.5" /> Failed
										</span>
										<button onclick={() => downloadTrack(t)}
											class="text-[var(--text-muted)] hover:text-white text-xs underline">retry</button>
									</span>
								{:else if status === 'downloading' || status === 'queued'}
									<span class="inline-flex items-center gap-1.5 text-blue-400 text-xs font-medium">
										<Loader2 class="w-3.5 h-3.5 animate-spin" />
										{status === 'queued' ? 'Queued' : 'Downloading'}
									</span>
								{:else}
									<Button variant="success" size="sm" onclick={() => downloadTrack(t)}>
										<Download class="w-3 h-3" />
									</Button>
								{/if}
							</td>
						{/snippet}
					</DataTable>
				</Card>
			{:else}
				<Card>
					<EmptyState title="No similar tracks" description="Click 'Discover' to find tracks similar to your favorites, or star some tracks first." />
				</Card>
			{/if}

		{:else if activeTab === 'search'}
			{#if searchLoading && !searchResults.length}
				<Card padding="p-0">
					<div class="space-y-0.5">
						{#each Array(10) as _}
							<div class="px-4 py-3 flex items-center gap-4">
								<Skeleton class="h-4 w-40" />
								<Skeleton class="h-4 w-28" />
								<Skeleton class="h-5 w-16 rounded-full" />
							</div>
						{/each}
					</div>
				</Card>
			{:else if sortedSearchResults.length}
				<Card padding="p-0">
					<DataTable
						columns={[]}
						rows={sortedSearchResults}
						rowKey={(t, i) => `${t.artist}::${t.name}::${i}`.toLowerCase()}
						rowClass={(t) => {
							const s = getStatus(t);
							if (s === 'completed') return 'bg-green-500/5';
							if (s === 'failed') return 'bg-red-500/5';
							return '';
						}}>
						{#snippet header()}
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider whitespace-nowrap cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'name' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('name')}>
								Track {sortIndicator('name')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider whitespace-nowrap cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors hidden sm:table-cell {sortColumn === 'artist' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('artist')}>
								Artist {sortIndicator('artist')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider hidden md:table-cell cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'listeners' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('listeners')}>
								Listeners {sortIndicator('listeners')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider text-right text-[var(--text-muted)]">Status</th>
						{/snippet}
						{#snippet row(t)}
							{@const status = getStatus(t)}
							<td class="px-4 py-3 font-medium text-[var(--text-primary)]">{t.name}</td>
							<td class="px-4 py-3 text-[var(--text-secondary)] hidden sm:table-cell">{t.artist}</td>
							<td class="px-4 py-3 text-[var(--text-muted)] font-mono text-xs hidden md:table-cell">{t.listeners?.toLocaleString() || ''}</td>
							<td class="px-4 py-3 text-right">
								{#if t.in_library}
									<Badge variant="success">In Library</Badge>
								{:else if status === 'completed'}
									<span class="inline-flex items-center gap-1 text-green-400 text-xs font-medium">
										<Check class="w-3.5 h-3.5" /> Downloaded
									</span>
								{:else if status === 'failed'}
									<span class="inline-flex items-center gap-2">
										<span class="text-red-400 text-xs font-medium inline-flex items-center gap-1">
											<X class="w-3.5 h-3.5" /> Failed
										</span>
										<button onclick={() => downloadTrack(t)}
											class="text-[var(--text-muted)] hover:text-white text-xs underline">retry</button>
									</span>
								{:else if status === 'downloading' || status === 'queued'}
									<span class="inline-flex items-center gap-1 text-[var(--color-accent)] text-xs">
										<Loader2 class="w-3.5 h-3.5 animate-spin" />
									</span>
								{:else}
									<button onclick={() => downloadTrack(t)}
										class="inline-flex items-center gap-1 text-xs text-[var(--text-muted)] hover:text-[var(--color-discover)] transition-colors">
										<Download class="w-3.5 h-3.5" /> Download
									</button>
								{/if}
							</td>
						{/snippet}
					</DataTable>
				</Card>
			{:else if searchDone}
				<Card>
					<EmptyState title="No results" description="Try a different search term." />
				</Card>
			{:else}
				<Card>
					<EmptyState title="Search Last.fm" description="Search for tracks or artists to find music not in your library." />
				</Card>
			{/if}

		{:else if activeTab === 'artists'}
			{#if artistsLoading}
				<Card padding="p-0">
					<div class="space-y-0.5">
						{#each Array(10) as _}
							<div class="px-4 py-3 flex items-center gap-4">
								<Skeleton class="h-4 w-40" />
								<Skeleton class="h-5 w-16 rounded-full" />
							</div>
						{/each}
					</div>
				</Card>
			{:else if similarArtists.length}
				<Card padding="p-0">
					<div class="space-y-0.5">
						{#each similarArtists as a}
							<div class="px-4 py-3 flex items-center justify-between hover:bg-[var(--surface-container-high)] transition-colors">
								<div class="flex items-center gap-3 min-w-0">
									<div class="relative w-8 h-8 rounded-full bg-[var(--surface-container)] flex items-center justify-center flex-shrink-0 overflow-hidden">
										<Users class="w-4 h-4 text-[var(--text-disabled)]" />
										{#if a.image_url || a.image || a.cover_url || a.cover_art}
											<img src={a.image_url || a.image || a.cover_url || a.cover_art} alt="" class="absolute inset-0 w-full h-full object-cover" loading="lazy"
												onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
										{/if}
									</div>
									<div class="min-w-0">
										<span class="font-medium text-[var(--text-primary)] truncate">{a.name}</span>
										<span class="text-xs text-[var(--text-muted)] ml-2 font-mono">similar to {a.source_artist}</span>
									</div>
								</div>
								<div class="flex items-center gap-2">
									{#if a.in_library}
										<Badge variant="success">In Library</Badge>
									{:else}
										<Badge variant="warning">New</Badge>
									{/if}
								</div>
							</div>
						{/each}
					</div>
				</Card>
			{:else}
				<Card>
					<EmptyState title="No similar artists" description="Star some tracks first to get artist suggestions." />
				</Card>
			{/if}

		{:else if activeTab === 'remixes'}
			<!-- Source pills + refresh -->
			<div class="flex items-center gap-3 mb-4 flex-wrap">
				{#each [{ key: 'popular', label: 'Popular' }, { key: 'favorites', label: 'Favorites' }, { key: 'random', label: 'Random' }] as src}
					<button
						onclick={() => { remixSource = src.key; remixTypeFilter = 'all'; loadRemixes(); }}
						class="px-3 py-1.5 text-xs rounded-md transition-colors {remixSource === src.key ? 'bg-purple-500/20 text-purple-400 border border-purple-500/30' : 'bg-[var(--surface-base)] text-[var(--text-secondary)] ghost-border hover:bg-[var(--surface-container-high)]'}"
					>{src.label}</button>
				{/each}
				<Button variant="ghost" onclick={loadRemixes} disabled={remixLoading}>
					{#if remixLoading}<Loader2 class="w-4 h-4 animate-spin" />{:else}<RefreshCw class="w-4 h-4" />{/if}
					Refresh
				</Button>
				{#if remixes.filter(r => !r.in_library).length > 0}
					<Button variant="primary" onclick={downloadAllRemixes}>
						<Download class="w-4 h-4" />
						Download All Missing ({remixes.filter(r => !r.in_library).length})
					</Button>
				{/if}
			</div>

			<!-- Version type filter pills -->
			{#if remixes.length > 0}
				{@const counts = remixTypeCounts()}
				<div class="flex items-center gap-1.5 mb-4 flex-wrap">
					<button
						onclick={() => remixTypeFilter = 'all'}
						class="px-2.5 py-1 text-xs rounded-md transition-colors {remixTypeFilter === 'all' ? 'bg-[var(--color-accent)]/20 text-[var(--color-accent-light)] border border-[var(--color-accent)]/30' : 'bg-[var(--surface-base)] text-[var(--text-secondary)] ghost-border hover:bg-[var(--surface-container-high)]'}"
					>All {counts.all || 0}</button>
					{#each Object.entries(counts).filter(([k]) => k !== 'all').sort((a, b) => b[1] - a[1]) as [type, count]}
						<button
							onclick={() => remixTypeFilter = type}
							class="px-2.5 py-1 text-xs rounded-md transition-colors capitalize {remixTypeFilter === type ? (versionTypeColors[type] || 'bg-gray-500/20 text-gray-400') + ' border border-current/30' : 'bg-[var(--surface-base)] text-[var(--text-secondary)] ghost-border hover:bg-[var(--surface-container-high)]'}"
						>{type} {count}</button>
					{/each}
				</div>
			{/if}

			{#if remixLoading}
				<Card padding="p-0">
					<div class="space-y-0.5">
						{#each Array(10) as _}
							<div class="px-4 py-3 flex items-center gap-4">
								<Skeleton class="w-10 h-10 rounded" />
								<div class="flex-1 space-y-1">
									<Skeleton class="h-4 w-48" />
									<Skeleton class="h-3 w-32" />
								</div>
								<Skeleton class="h-5 w-16 rounded-full" />
							</div>
						{/each}
					</div>
				</Card>
			{:else if remixes.length}
				<Card padding="p-0">
					<DataTable
						columns={[]}
						rows={sortedRemixes}
						rowKey={(r) => `${r.artist}::${r.name}`.toLowerCase()}
						rowClass={(r) => {
							const k = `${r.artist}::${r.name}`.toLowerCase();
							const s = trackStatus[k];
							if (s === 'completed') return 'bg-green-500/5';
							if (s === 'failed') return 'bg-red-500/5';
							return '';
						}}>
						{#snippet header()}
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider whitespace-nowrap cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'name' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('name')}>
								Track {sortIndicator('name')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider whitespace-nowrap cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors hidden sm:table-cell {sortColumn === 'artist' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('artist')}>
								Artist {sortIndicator('artist')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider hidden md:table-cell cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'version_type' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('version_type')}>
								Type {sortIndicator('version_type')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider hidden sm:table-cell cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'source_artist' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('source_artist')}>
								Source {sortIndicator('source_artist')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider hidden md:table-cell cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'listeners' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('listeners')}>
								Listeners {sortIndicator('listeners')}
							</th>
							<th class="px-4 py-3 font-medium text-xs uppercase tracking-wider text-right cursor-pointer select-none hover:text-[var(--text-secondary)] transition-colors {sortColumn === 'status' ? 'text-[var(--text-primary)]' : 'text-[var(--text-muted)]'}"
								onclick={() => toggleSort('status')}>
								Status {sortIndicator('status')}
							</th>
						{/snippet}
						{#snippet row(r)}
							{@const key = `${r.artist}::${r.name}`.toLowerCase()}
							{@const status = trackStatus[key]}
							{@const art = getArtwork(r.artist, r.name)}
							<td class="px-4 py-3">
								<div class="flex items-center gap-3">
									<button onclick={() => playPreview(art?.preview, key)}
										class="relative w-8 h-8 rounded overflow-hidden flex-shrink-0 group" disabled={!art?.preview}>
										<div class="w-full h-full bg-[var(--surface-container)] flex items-center justify-center">
											<Music class="w-3.5 h-3.5 text-[var(--text-disabled)]" />
										</div>
										{#if art?.image}
											<img src={art.image} alt="" class="absolute inset-0 w-full h-full object-cover"
												onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
										{/if}
										{#if art?.preview}
											<div class="absolute inset-0 bg-black/50 flex items-center justify-center opacity-0 group-hover:opacity-100 transition-opacity {previewKey === key ? 'opacity-100' : ''}">
												{#if previewKey === key}
													<Pause class="w-3.5 h-3.5 text-white" />
												{:else}
													<Play class="w-3.5 h-3.5 text-white" />
												{/if}
											</div>
										{/if}
									</button>
									<span class="font-medium text-[var(--text-primary)]">{r.name}</span>
								</div>
							</td>
							<td class="px-4 py-3 text-[var(--text-secondary)]">{r.artist}</td>
							<td class="px-4 py-3 hidden md:table-cell">
								{#if r.version_type}
									<span class="px-2 py-0.5 rounded-full text-xs font-medium {versionTypeColors[r.version_type] || 'bg-gray-500/20 text-gray-400'}">{r.version_type}</span>
								{/if}
							</td>
							<td class="px-4 py-3 hidden sm:table-cell">
								{#if r.source_track}
									<span class="text-xs text-[var(--text-muted)]">{r.source_artist} — {r.source_track}</span>
								{/if}
							</td>
							<td class="px-4 py-3 text-[var(--text-muted)] font-mono text-xs hidden md:table-cell">{r.listeners ? Number(r.listeners).toLocaleString() : ''}</td>
							<td class="px-4 py-3 text-right">
								{#if r.in_library || status === 'completed'}
									<Badge variant="success">In Library</Badge>
								{:else if status === 'downloading' || status === 'queued'}
									<Loader2 class="w-4 h-4 text-[var(--color-info)] animate-spin inline" />
								{:else if status === 'failed'}
									<button onclick={() => downloadTrack({artist: r.artist, name: r.name})}
										class="p-1.5 text-red-400 hover:text-red-300 transition-colors" title="Retry download">
										<X class="w-4 h-4" />
									</button>
								{:else}
									<button onclick={() => downloadTrack({artist: r.artist, name: r.name})}
										class="p-1.5 text-[var(--text-muted)] hover:text-[var(--color-downloads)] transition-colors" title="Download">
										<Download class="w-4 h-4" />
									</button>
								{/if}
							</td>
						{/snippet}
					</DataTable>
				</Card>
			{:else}
				<Card>
					<EmptyState title="No remixes found" description="Try a different source or play more tracks to build history.">
						{#snippet icon()}<Disc3 class="w-12 h-12" />{/snippet}
					</EmptyState>
				</Card>
			{/if}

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
