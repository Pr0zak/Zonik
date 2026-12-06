<script>
	import ErrorState from '../../components/ui/ErrorState.svelte';
	import ScheduleLink from '../../components/ui/ScheduleLink.svelte';
	import { onMount, untrack, tick } from 'svelte';
	import { page } from '$app/state';
	import { setParams, openOverlay, closeOverlay, overlayOpen } from '$lib/urlstate.js';
	import Section from '../../components/ui/Section.svelte';
	import { api } from '$lib/api.js';
	import FormatBadge from '../../components/ui/FormatBadge.svelte';
	import { confirmAction, currentTrack, addToast, activeJobs, playTrack as storePlayTrack, isMobile } from '$lib/stores.js';
	import { formatDuration, formatSize, formatRelativeTime, formatDateTime, debounce, coverUrl } from '$lib/utils.js';
	import {
		Search, ScanLine, Download, Music, Users, Disc3,
		Play, ChevronLeft, Grid3x3, List, Trash2, CheckSquare, Heart,
		MoreVertical, Pencil, AudioWaveform, ShieldBan, Clock, Columns3,
		Eye, Loader2, X, Check, RotateCcw,
		ChevronDown, ChevronUp, ChevronsUpDown, Sparkles, Library
	} from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Badge from '../../components/ui/Badge.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import Modal from '../../components/ui/Modal.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import StarRating from '../../components/ui/StarRating.svelte';
	import Pagination from '../../components/ui/Pagination.svelte';
	import DataTable from '../../components/ui/DataTable.svelte';

	const tabs = [
		{ id: 'tracks', label: 'Tracks', icon: Music },
		{ id: 'artists', label: 'Artists', icon: Users },
		{ id: 'albums', label: 'Albums', icon: Disc3 },
	];

	const TAB_IDS = tabs.map(t => t.id);

	// View state lives in the URL (DESIGN.md rule 7: Back steps back within the page):
	// ?tab, ?offset, ?search, ?sort, ?order, ?view, ?flagged, ?analyzed, ?artist(+artist_name),
	// ?album(+album_name). ?track=<id> highlights one track (links from Downloads).
	const sp = $derived(page.url.searchParams);
	const tab = $derived(TAB_IDS.includes(sp.get('tab')) ? sp.get('tab') : 'tracks');
	const offset = $derived(Math.max(0, parseInt(sp.get('offset') || '0', 10) || 0));
	const urlSearch = $derived(sp.get('search') || '');
	const sort = $derived(sp.get('sort') || 'created_at');
	const order = $derived(sp.get('order') === 'asc' ? 'asc' : 'desc');
	const analyzedFilter = $derived(['yes', 'no'].includes(sp.get('analyzed')) ? sp.get('analyzed') : ''); // '', 'yes', 'no'
	const flaggedFilter = $derived(sp.get('flagged') === '1'); // show only rating=1 tracks
	const filterArtistId = $derived(sp.get('artist') || '');
	const filterArtistName = $derived(sp.get('artist_name') || '');
	const filterAlbumId = $derived(sp.get('album') || '');
	const filterAlbumName = $derived(sp.get('album_name') || '');
	const trackParam = $derived(sp.get('track') || '');

	// The search box is local while typing and lands in ?search= after a pause (replacing the
	// history entry). lastPushedSearch stops a late URL update from clobbering newer keystrokes.
	let search = $state(page.url.searchParams.get('search') || '');
	let lastPushedSearch = page.url.searchParams.get('search') || '';
	$effect(() => {
		const s = urlSearch;
		if (s !== lastPushedSearch) { lastPushedSearch = s; search = s; }
	});
	const limitOptions = [24, 48, 96, 192];
	// Remembered per browser. Pages rather than endless scroll on purpose: select mode and
	// the bulk actions work on the visible page. 24 was a lot of paging for 6,500+ tracks.
	function savedLimit() {
		try {
			const v = parseInt(localStorage.getItem('libraryPageSize') || '', 10);
			return limitOptions.includes(v) ? v : 48;
		} catch { return 48; }
	}
	let limit = $state(savedLimit());
	let loading = $state(true);
	// Tracks open as a list (format, bitrate and analysis columns matter more here than covers);
	// the last choice is remembered and also kept in ?view= so Back returns to it. A search or
	// track link without ?view opens the list.
	const VIEW_KEY = 'zonik.library.view';
	let savedView = 'list';
	try { savedView = localStorage.getItem(VIEW_KEY) === 'grid' ? 'grid' : 'list'; } catch {}
	const viewMode = $derived(
		['grid', 'list'].includes(sp.get('view')) ? sp.get('view')
			: (sp.has('search') || sp.has('track')) ? 'list' : savedView
	);
	function setView(v) {
		savedView = v;
		try { localStorage.setItem(VIEW_KEY, v); } catch {}
		setParams({ view: v });
	}

	// Column visibility (persisted in localStorage)
	const ALL_COLUMNS = [
		{ id: 'artist', label: 'Artist', default: true },
		{ id: 'album', label: 'Album', default: true },
		{ id: 'format', label: 'Format', default: false },
		{ id: 'bitrate', label: 'Bitrate', default: false },
		{ id: 'plays', label: 'Plays', default: false },
		{ id: 'rating', label: 'Rating', default: false },
		{ id: 'added', label: 'Added', default: false },
		{ id: 'analyzed', label: 'Analyzed', default: false },
		{ id: 'time', label: 'Time', default: true },
	];
	const DEFAULT_COLS = new Set(ALL_COLUMNS.filter(c => c.default).map(c => c.id));

	function loadColumns() {
		try {
			const saved = localStorage.getItem('zonik_library_columns');
			if (saved) return new Set(JSON.parse(saved));
		} catch {}
		return new Set(DEFAULT_COLS);
	}

	let visibleCols = $state(loadColumns());
	let showColPicker = $state(false);

	function toggleColumn(id) {
		const s = new Set(visibleCols);
		s.has(id) ? s.delete(id) : s.add(id);
		visibleCols = s;
		localStorage.setItem('zonik_library_columns', JSON.stringify([...s]));
	}

	function colVisible(id) {
		return visibleCols.has(id);
	}

	// Tracks state
	let tracks = $state([]);
	let trackTotal = $state(0);

	// Artists state
	let artists = $state([]);
	let artistTotal = $state(0);

	// Albums state
	let albums = $state([]);
	let albumTotal = $state(0);

	// Scan state
	let scanTriggered = $state(false);
	let scanning = $derived(scanTriggered || $activeJobs.some(j => j.type === 'library_scan'));
	let prevScanning = $state(false);

	$effect(() => {
		if (prevScanning && !scanning) {
			scanTriggered = false;
			loadData();
			addToast('Library scan finished', 'success');
		}
		prevScanning = scanning;
	});

	// Schedule state


	// Select mode (tracks only)
	let selectMode = $state(false);
	let selected = $state(new Set());

	// Favorites
	let favTrackIds = $state(new Set());
	let favAlbumIds = $state(new Set());
	let favArtistIds = $state(new Set());

	async function loadFavoriteIds() {
		try {
			const ids = await api.getFavoriteIds();
			favTrackIds = new Set(ids.track_ids);
			favAlbumIds = new Set(ids.album_ids);
			favArtistIds = new Set(ids.artist_ids);
		} catch {}
	}

	async function toggleFav(type, id, e) {
		e?.stopPropagation();
		const setMap = { track: favTrackIds, album: favAlbumIds, artist: favArtistIds };
		const keyMap = { track: 'track_id', album: 'album_id', artist: 'artist_id' };
		const s = setMap[type];
		const isFav = s.has(id);
		try {
			if (isFav) {
				await api.unstar({ [keyMap[type]]: id });
				s.delete(id);
			} else {
				await api.star({ [keyMap[type]]: id });
				s.add(id);
			}
			// Trigger reactivity
			if (type === 'track') favTrackIds = new Set(favTrackIds);
			else if (type === 'album') favAlbumIds = new Set(favAlbumIds);
			else favArtistIds = new Set(favArtistIds);
		} catch (e) { addToast(`Couldn't update the favorite: ${e?.message || 'no answer from the server'}`, 'error'); }
	}

	// Similar tracks modal (modals are history entries: Back closes them)
	const showSimilar = $derived(overlayOpen('similar'));
	let similarSource = $state(null);
	let similarTracks = $state([]);
	let similarLoading = $state(false);
	let similarTab = $state('listeners');
	let similarDownloading = $state(new Set());

	// Remix discovery modal
	const showRemixes = $derived(overlayOpen('remixes'));
	let remixSource = $state(null);
	let remixes = $state([]);
	let remixLoading = $state(false);
	let remixDownloadStatus = $state({}); // { "artist|name": "downloading"|"done"|"failed" }

	// Find Upgrade modal
	const showUpgrade = $derived(overlayOpen('upgrade'));
	let upgradeTrack = $state(null);
	let upgradeSearching = $state(false);
	let upgradeResults = $state([]);
	let upgradeSearchDone = $state(false);
	let upgradeStatuses = $state({}); // key → { status, jobId }

	async function openUpgradeModal(track) {
		closeMenu();
		upgradeTrack = track;
		openOverlay('upgrade');
		upgradeResults = [];
		upgradeSearchDone = false;
		upgradeStatuses = {};
		// Auto-search on open
		await searchUpgrade(track);
	}

	async function searchUpgrade(track) {
		upgradeSearching = true;
		upgradeResults = [];
		upgradeSearchDone = false;
		try {
			const body = { artist: track.artist_name || track.artist || '', track: track.title || '' };
			const data = await fetch('/api/download/search', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify(body)
			}).then(r => r.json());
			upgradeResults = data.results || [];
			upgradeSearchDone = true;
			if (!upgradeResults.length) addToast('No upgrade sources found', 'warning');
		} catch (e) {
			addToast(`Couldn't search Soulseek: ${e?.message || 'no answer from the server'}`, 'error');
		} finally {
			upgradeSearching = false;
		}
	}

	async function downloadUpgrade(result) {
		const key = result.username + result.filename;
		upgradeStatuses[key] = { status: 'downloading' };
		upgradeStatuses = { ...upgradeStatuses };
		try {
			const artist = upgradeTrack?.artist_name || upgradeTrack?.artist || '';
			const track = upgradeTrack?.title || '';
			const resp = await fetch('/api/download/trigger', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ artist, track, username: result.username, filename: result.filename, source: 'upgrade' })
			}).then(r => r.json());
			if (resp.error) {
				upgradeStatuses[key] = { status: 'failed' };
			} else {
				upgradeStatuses[key] = { status: 'done', jobId: resp.job_id };
				addToast('Download started', 'success');
			}
		} catch (e) {
			upgradeStatuses[key] = { status: 'failed' };
			addToast(`Couldn't start the download: ${e?.message || 'no answer from the server'}`, 'error');
		}
		upgradeStatuses = { ...upgradeStatuses };
	}

	async function autoDownloadUpgrade() {
		try {
			const artist = upgradeTrack?.artist_name || upgradeTrack?.artist || '';
			const track = upgradeTrack?.title || '';
			await fetch('/api/download/trigger', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ artist, track, source: 'upgrade' })
			}).then(r => r.json());
			addToast('Download started from the best source found', 'success');
		} catch (e) {
			addToast(`Couldn't start the download: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}

	// Track action menu
	let menuTrack = $state(null);
	let menuPos = $state({ x: 0, y: 0 });
	let menuEl = $state(null);
	let menuTrigger = null;

	async function openMenu(track, e) {
		e.stopPropagation();
		menuTrigger = e.currentTarget;
		const rect = e.currentTarget.getBoundingClientRect();
		menuPos = { x: rect.left, y: rect.bottom + 4 };
		menuTrack = track;
		await tick();
		menuEl?.querySelector('[role="menuitem"]')?.focus();
	}

	function closeMenu(returnFocus = false) {
		menuTrack = null;
		if (returnFocus && menuTrigger?.isConnected) menuTrigger.focus();
		menuTrigger = null;
	}

	function menuKeydown(e) {
		if (e.key === 'Escape') { e.preventDefault(); closeMenu(true); return; }
		if (e.key === 'Tab') { closeMenu(); return; }
		if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
			e.preventDefault();
			const items = [...(menuEl?.querySelectorAll('[role="menuitem"]') || [])];
			const i = items.indexOf(document.activeElement);
			const next = e.key === 'ArrowDown' ? (i + 1) % items.length : (i - 1 + items.length) % items.length;
			items[next]?.focus();
		}
	}

	async function deleteTrack(track) {
		closeMenu();
		if (!(await confirmAction({ title: `Delete "${track.title}"?`, body: 'The file is deleted from disk and the library. This cannot be undone.', confirm: 'Delete track' }))) return;
		try {
			await api.deleteTrack(track.id);
			addToast(`Deleted: ${track.title}`, 'success');
			await loadData();
		} catch (e) { addToast(`Couldn't delete the track: ${e?.message || 'no answer from the server'}`, 'error'); }
	}

	async function blacklistArtist(track) {
		closeMenu();
		const artist = track.artist_name || 'Unknown';
		if (!(await confirmAction({ title: `Block downloads from ${artist}?`, body: 'Zonik stops downloading this artist. Music already in the library stays.', confirm: 'Block artist' }))) return;
		try {
			await api.addToBlacklist(artist);
			addToast(`Blocked ${artist}`, 'success');
		} catch (e) { addToast(`Couldn't block the artist: ${e?.message || 'no answer from the server'}`, 'error'); }
	}

	// Edit track modal
	let editTrack = $state(null);
	const showEdit = $derived(overlayOpen('edit'));
	let editForm = $state({ title: '', genre: '', year: '', track_number: '' });
	let editSaving = $state(false);

	$effect(() => {
		if (!showEdit) editTrack = null;
	});

	async function openEdit(track) {
		closeMenu();
		editForm = {
			title: track.title || '',
			genre: track.genre || '',
			year: track.year || '',
			track_number: track.track_number || '',
		};
		editTrack = track;
		openOverlay('edit');
		// Fetch full track details (includes file_path, sample_rate, bit_depth)
		try {
			const full = await api.getTrack(track.id);
			editTrack = { ...editTrack, ...full };
		} catch (e) { /* keep partial data */ }
	}

	async function saveEdit() {
		if (!editTrack) return;
		editSaving = true;
		try {
			const data = {};
			if (editForm.title) data.title = editForm.title;
			if (editForm.genre) data.genre = editForm.genre;
			if (editForm.year) data.year = parseInt(editForm.year) || null;
			if (editForm.track_number) data.track_number = parseInt(editForm.track_number) || null;
			await api.updateTrack(editTrack.id, data);
			addToast('Track updated', 'success');
			closeOverlay('edit');
			await loadData();
		} catch (e) { addToast(`Couldn't update the track: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { editSaving = false; }
	}

	// Artist detail: a full view inside the Artists tab, opened as a history entry
	// (openOverlay('artist')) so Back returns to the artist list. The artist rides along in
	// page.state, so a modal opened on top of it keeps it visible.
	const selectedArtist = $derived(tab === 'artists' && page.state?.artistId ? page.state.artist : null);
	let artistAlbums = $state([]);
	let artistTracks = $state([]);
	let loadedArtistId = null;
	$effect(() => {
		const a = selectedArtist;
		if (a?.id && a.id !== loadedArtistId) untrack(() => loadArtistDetail(a));
		if (!a) loadedArtistId = null;
	});


	let loadError = $state(false);
	let loadSeq = 0;
	async function loadData() {
		const seq = ++loadSeq;
		loading = true;
		loadError = false;
		try {
			if (tab === 'tracks') {
				const result = await api.getTracks({ offset, limit, sort, order, search: urlSearch || undefined, analyzed: analyzedFilter || undefined, artist_id: filterArtistId || undefined, album_id: filterAlbumId || undefined, rating: flaggedFilter ? 'flagged' : undefined });
				if (seq !== loadSeq) return;
				tracks = result.tracks;
				trackTotal = result.total;
			} else if (tab === 'artists') {
				const result = await api.getArtists({ offset, limit, search: urlSearch || undefined });
				if (seq !== loadSeq) return;
				artists = result.artists;
				artistTotal = result.total;
			} else if (tab === 'albums') {
				const result = await api.getAlbums({ offset, limit, search: urlSearch || undefined });
				if (seq !== loadSeq) return;
				albums = result.albums;
				albumTotal = result.total;
			}
		} catch (e) {
			if (seq !== loadSeq) return;
			console.error('Failed to load:', e);
			loadError = true;
		} finally {
			if (seq === loadSeq) loading = false;
		}
	}

	// Reload whenever the URL's view state (or the page size) changes.
	const queryKey = $derived(JSON.stringify([tab, offset, urlSearch, sort, order, analyzedFilter, flaggedFilter, filterArtistId, filterAlbumId]));
	$effect(() => {
		queryKey; limit;
		untrack(() => loadData());
	});

	// Selection belongs to the visible page of tracks; drop it when the tab changes (also on Back).
	let prevTab = null;
	$effect(() => {
		const t = tab;
		if (prevTab !== null && prevTab !== t) untrack(() => { selectMode = false; selected = new Set(); showColPicker = false; });
		prevTab = t;
	});

	// `?track=<id>` (e.g. "Open track" on the Downloads page): look the track up, search the
	// tracks list for "artist title" and highlight its row. Remembered so the effect doesn't
	// re-trigger it for the same id; the highlight follows the param.
	const highlightTrackId = $derived(trackParam || null);
	let handledTrackParam = null;

	async function openTrackParam(id) {
		handledTrackParam = id;
		let q = urlSearch;
		try {
			const t = await api.getTrack(id);
			q = `${t?.artist || ''} ${t?.title || ''}`.trim();
		} catch (e) {
			console.error('Track lookup failed:', e);
			addToast('That track is no longer in the library', 'error');
		}
		if (page.url.searchParams.get('track') !== id) return;
		await setParams({ search: q, tab: null, offset: null, view: 'list' }, { push: false });
	}

	$effect(() => {
		const id = trackParam;
		if (id) { if (id !== handledTrackParam) untrack(() => openTrackParam(id)); }
		else handledTrackParam = null;
	});

	onMount(async () => {
		await loadFavoriteIds();
		try {
			const active = await api.getActiveJobs();
			if (active.some(j => j.type === 'library_scan')) scanTriggered = true;
		} catch (e) { console.error('Active jobs check failed:', e); }
	});

	function switchTab(newTab) {
		if (newTab === tab) {
			// Tapping Artists while an artist is open goes back to the list.
			if (selectedArtist) closeOverlay('artist');
			return;
		}
		selectMode = false;
		selected = new Set();
		setParams({ tab: newTab === 'tracks' ? null : newTab, offset: null, search: null, track: null });
	}

	const debouncedSearch = debounce(() => {
		lastPushedSearch = search.trim();
		setParams({ search: search.trim() || null, offset: null, view: viewMode }, { push: false });
	}, 300);

	// Filters are view changes, so each one is a history entry.
	function setFilter(params) {
		setParams({ ...params, offset: null });
	}

	async function scanLibrary() {
		scanTriggered = true;
		try {
			await api.scanLibrary();
			addToast('Library scan started', 'success');
		} catch (e) {
			addToast(`Couldn't start the library scan: ${e?.message || 'no answer from the server'}`, 'error');
			scanTriggered = false;
		}
	}

	function playTrack(track) {
		storePlayTrack(track, tracks);
	}

	function toggleSort(col) {
		const nextOrder = sort === col
			? (order === 'asc' ? 'desc' : 'asc')
			: (col === 'created_at' || col === 'play_count') ? 'desc' : 'asc';
		setParams({ sort: col === 'created_at' ? null : col, order: nextOrder === 'desc' ? null : nextOrder, offset: null }, { push: false });
	}

	function ariaSort(col) {
		return sort === col ? (order === 'asc' ? 'ascending' : 'descending') : 'none';
	}

	function handlePageChange(newOffset, newLimit) {
		if (newLimit !== limit) {
			limit = newLimit;
			try { localStorage.setItem('libraryPageSize', String(newLimit)); } catch {}
		}
		setParams({ offset: newOffset || null }, { push: false });
	}

	let currentTotal = $derived(tab === 'tracks' ? trackTotal : tab === 'artists' ? artistTotal : albumTotal);

	// Select mode helpers
	function toggleSelectMode() { selectMode = !selectMode; if (!selectMode) selected = new Set(); }
	function toggleSelect(id) {
		const next = new Set(selected);
		if (next.has(id)) next.delete(id); else next.add(id);
		selected = next;
	}
	function toggleSelectAll() {
		selected = selected.size === tracks.length ? new Set() : new Set(tracks.map(t => t.id));
	}
	async function bulkDelete() {
		if (!selected.size || !(await confirmAction({ title: `Delete ${selected.size} ${selected.size === 1 ? 'track' : 'tracks'}?`, body: 'The files are deleted from disk and the library. This cannot be undone.', confirm: selected.size === 1 ? 'Delete track' : `Delete ${selected.size} tracks` }))) return;
		try {
			const result = await api.bulkDeleteTracks([...selected]);
			addToast(`Deleted ${result.deleted} track(s)`, 'success');
			selected = new Set();
			await loadData();
		} catch (e) { addToast(`Couldn't delete the tracks: ${e?.message || 'no answer from the server'}`, 'error'); }
	}
	async function bulkAnalyze() {
		if (!selected.size) return;
		try {
			const result = await api.bulkAnalyzeTracks([...selected]);
			addToast(`Queued ${result.queued} track(s) for analysis`, 'success');
			selected = new Set();
		} catch (e) { addToast(`Couldn't queue the tracks for analysis: ${e?.message || 'no answer from the server'}`, 'error'); }
	}

	let aiTagLoading = $state(false);
	let aiTagResults = $state(null);

	async function bulkAITag() {
		if (!selected.size) return;
		aiTagLoading = true;
		try {
			const data = await api.aiTagTracks([...selected]);
			if (data.error) { addToast(data.error, 'error'); return; }
			aiTagResults = data.suggestions || [];
			if (!aiTagResults.length) { addToast('No genre suggestions for these tracks', 'info'); return; }
			addToast(`Genre suggestions for ${aiTagResults.length} ${aiTagResults.length === 1 ? 'track' : 'tracks'}`, 'success');
		} catch (e) { addToast(`Couldn't get genre suggestions: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { aiTagLoading = false; }
	}

	async function applyAITags() {
		if (!aiTagResults?.length) return;
		const tags = aiTagResults.map(s => ({ track_id: s.id, genre: s.suggested_genres[0] })).filter(t => t.genre);
		try {
			const data = await api.applyAITags(tags);
			addToast(`Applied tags to ${data.applied} track(s)`, 'success');
			aiTagResults = null;
			selected = new Set();
			await loadData();
		} catch (e) { addToast(`Couldn't apply the tags: ${e?.message || 'no answer from the server'}`, 'error'); }
	}

	let moodTagLoading = $state(false);
	let trackMoods = $state({});  // track_id -> {moods, primary_mood}

	async function bulkMoodTag() {
		if (!selected.size) return;
		moodTagLoading = true;
		try {
			const data = await api.tagMoods([...selected]);
			if (data.error) { addToast(data.error, 'error'); return; }
			// Merge results into trackMoods map
			if (data.results) {
				for (const [id, info] of Object.entries(data.results)) {
					trackMoods[id] = info;
				}
			}
			addToast(`Tagged ${data.tagged} track(s) with moods`, 'success');
		} catch (e) { addToast(`Couldn't tag moods: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { moodTagLoading = false; }
	}

	async function bulkFindUpgrades() {
		if (!selected.size) return;
		const selectedTracks = tracks.filter(t => selected.has(t.id));
		const items = selectedTracks.map(t => ({ artist: t.artist || '', track: t.title || '' }));
		try {
			const resp = await fetch('/api/download/bulk', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ tracks: items, source: 'upgrade' }),
			});
			const data = await resp.json();
			addToast(`Searching upgrades for ${items.length} track(s)`, 'success');
			selected = new Set();
			selectMode = false;
		} catch (e) { addToast(`Couldn't look for upgrades: ${e?.message || 'no answer from the server'}`, 'error'); }
	}

	// Similar tracks
	async function findSimilar(track, e) {
		e.stopPropagation();
		similarSource = track;
		openOverlay('similar');
		similarTracks = [];
		similarLoading = true;
		similarTab = 'listeners';
		similarDownloading = new Set();
		await loadSimilarListeners();
	}
	async function loadSimilarListeners() {
		if (!similarSource?.artist) { similarTracks = []; similarLoading = false; return; }
		similarLoading = true;
		try {
			const data = await api.getSimilarTracks(similarSource.artist, similarSource.title);
			similarTracks = data.tracks || [];
		} catch (e) { console.error('Similar tracks failed:', e); similarTracks = []; } finally { similarLoading = false; }
	}
	async function loadSimilarVibe() {
		if (!similarSource?.id) { similarTracks = []; similarLoading = false; return; }
		similarLoading = true;
		try {
			const data = await api.echoMatch(similarSource.id);
			similarTracks = (data.tracks || []).map(t => ({
				name: t.title, artist: t.artist, in_library: true, track_id: t.id, match: t.similarity,
			}));
		} catch (e) { console.error('Vibe match failed:', e); similarTracks = []; } finally { similarLoading = false; }
	}
	async function findRemixes(track) {
		remixSource = track;
		openOverlay('remixes');
		remixes = [];
		remixLoading = true;
		remixDownloadStatus = {};
		try {
			const data = await api.getRemixes(track.artist, track.title);
			remixes = data.remixes || [];
		} catch (e) { console.error('Remix search failed:', e); remixes = []; }
		remixLoading = false;
	}

	async function switchSimilarTab(t) {
		similarTab = t;
		if (t === 'listeners') await loadSimilarListeners(); else await loadSimilarVibe();
	}
	async function downloadSimilar(t) {
		const key = `${t.artist}::${t.name}`.toLowerCase();
		similarDownloading = new Set([...similarDownloading, key]);
		try {
			await fetch('/api/download/trigger', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ artist: t.artist, track: t.name, source: 'similar' }) });
			addToast(`Downloading ${t.name}`, 'success');
		} catch (e) { addToast(`Couldn't start the download: ${e?.message || 'no answer from the server'}`, 'error'); similarDownloading.delete(key); similarDownloading = new Set(similarDownloading); }
	}
	async function downloadAllMissing() {
		const missing = similarTracks.filter(t => !t.in_library && !similarDownloading.has(`${t.artist}::${t.name}`.toLowerCase()));
		if (!missing.length) return;
		for (const t of missing) similarDownloading = new Set([...similarDownloading, `${t.artist}::${t.name}`.toLowerCase()]);
		let started = 0;
		for (const t of missing) {
			try {
				await fetch('/api/download/trigger', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ artist: t.artist, track: t.name, source: 'similar', bulk: true }) });
				started++;
			} catch { /* individual failures tracked via WS */ }
		}
		addToast(`Queued ${started} downloads`, 'success');
	}

	// Moves focus to the artist's name when the detail view opens, for keyboard and screen reader users.
	function focusOnMount(node) { node.focus(); }

	// Artist detail
	function openArtist(artist) {
		const a = { id: artist.id, name: artist.name, cover_art: artist.cover_art ?? null, track_count: artist.track_count ?? 0 };
		openOverlay('artist', { artistId: a.id, artist: a });
	}
	async function loadArtistDetail(artist) {
		loadedArtistId = artist.id;
		artistAlbums = [];
		artistTracks = [];
		try {
			const [albumsRes, tracksRes] = await Promise.all([
				api.getAlbums({ artist_id: artist.id, limit: 100 }),
				api.getTracks({ artist_id: artist.id, limit: 100, sort: 'title', order: 'asc' }),
			]);
			artistAlbums = albumsRes.albums;
			artistTracks = tracksRes.tracks;
		} catch (e) { console.error('Artist detail failed:', e); artistAlbums = []; artistTracks = []; addToast(`Couldn't load the artist: ${e?.message || 'no answer from the server'}`, 'error'); }
	}

	// Album: the tracks tab filtered to the album, in track order (a history entry, so Back
	// returns to the albums or the artist).
	function openAlbum(album) {
		setParams({
			tab: null, offset: null, search: null, track: null,
			album: album.id, album_name: album.title || 'Album', artist: null, artist_name: null,
			sort: 'track_number', order: 'asc',
		});
	}
</script>

{#snippet scanButton()}
	<Button variant="primary" size="sm" loading={scanning} onclick={scanLibrary}>
		<ScanLine class="w-3.5 h-3.5" />
		{scanning ? 'Scanning' : 'Scan library'}
	</Button>
{/snippet}

{#snippet sortHead(key, label, cls = '', iconOnly = false)}
	<th class="px-3 py-1 font-medium text-xs whitespace-nowrap {cls}" aria-sort={ariaSort(key)}>
		<button type="button" class="sorth {sort === key ? 'on' : ''}" onclick={() => toggleSort(key)}
			aria-label={iconOnly ? `Sort by ${label.toLowerCase()}` : undefined} title={iconOnly ? label : undefined}>
			{#if iconOnly}<AudioWaveform class="w-3.5 h-3.5" />{:else}<span>{label}</span>{/if}
			{#if sort === key}
				{#if order === 'asc'}<ChevronUp class="w-3 h-3" aria-hidden="true" />{:else}<ChevronDown class="w-3 h-3" aria-hidden="true" />{/if}
			{:else}
				<ChevronsUpDown class="w-3 h-3 opacity-40" aria-hidden="true" />
			{/if}
		</button>
	</th>
{/snippet}

<div class="page-w lib">
	<PageHeader title="Library">
		{#snippet actions()}{@render scanButton()}{/snippet}
	</PageHeader>

	<ScheduleLink tasks={['library_scan', 'upgrade_scan']} anchor="library" class="mb-4" />

	<!-- One Library section holds the toolbar (what to show, search, view controls), the list or
	     grid, and the page controls; the count sits in the section header. -->
	<Section source="lib" icon={Library}
		title={selectedArtist ? selectedArtist.name : tabs.find(t => t.id === tab)?.label}
		aside={!selectedArtist && !loading && !loadError ? `${currentTotal.toLocaleString()} ${tab === 'tracks' ? (currentTotal === 1 ? 'track' : 'tracks') : tab === 'artists' ? (currentTotal === 1 ? 'artist' : 'artists') : (currentTotal === 1 ? 'album' : 'albums')}` : ''}>
		<div class="tb">
			<div class="seg" role="group" aria-label="Show">
				{#each tabs as t}
					{@const Icon = t.icon}
					<button type="button" onclick={() => switchTab(t.id)} aria-pressed={tab === t.id} class:on={tab === t.id}>
						<Icon class="w-4 h-4" aria-hidden="true" />
						{t.label}
					</button>
				{/each}
			</div>

			<label class="srch">
				<Search class="w-4 h-4" aria-hidden="true" />
				<input type="search" aria-label="Filter {tab}" placeholder="Filter {tab}" enterkeyhint="search"
					bind:value={search} oninput={debouncedSearch} />
			</label>

			<div class="ctrls">
				<select aria-label="Items per page" class="ctl sel" value={limit} onchange={(e) => handlePageChange(0, +e.currentTarget.value)}>
					{#each limitOptions as opt}
						<option value={opt}>{opt} per page</option>
					{/each}
				</select>

				<div class="vt" role="group" aria-label="View">
					<button type="button" onclick={() => setView('grid')} title="Grid view" aria-label="Grid view" aria-pressed={viewMode === 'grid'} class:on={viewMode === 'grid'}>
						<Grid3x3 class="w-4 h-4" />
					</button>
					<button type="button" onclick={() => setView('list')} title="List view" aria-label="List view" aria-pressed={viewMode === 'list'} class:on={viewMode === 'list'}>
						<List class="w-4 h-4" />
					</button>
				</div>

				<!-- Column picker (desktop table only) -->
				{#if viewMode === 'list' && tab === 'tracks' && !$isMobile}
					<div class="relative">
						<button type="button" onclick={() => showColPicker = !showColPicker}
							class="ctl icon" class:on={showColPicker}
							title="Choose columns" aria-label="Choose columns" aria-haspopup="true" aria-expanded={showColPicker}>
							<Columns3 class="w-4 h-4" />
						</button>
						{#if showColPicker}
							<!-- svelte-ignore a11y_no_static_element_interactions -->
							<!-- svelte-ignore a11y_click_events_have_key_events -->
							<div class="fixed inset-0 z-20" onclick={() => showColPicker = false}></div>
							<!-- svelte-ignore a11y_no_static_element_interactions -->
							<div class="absolute right-0 top-full mt-1 z-30 glass rounded-lg shadow-float p-2 min-w-[160px]"
								onkeydown={(e) => { if (e.key === 'Escape') showColPicker = false; }}>
								<p class="text-xs text-[var(--text-muted)] px-2 py-1">Columns</p>
								{#each ALL_COLUMNS as col}
									<label class="flex items-center gap-2 px-2 py-1.5 rounded hover:bg-[var(--surface-container-high)] cursor-pointer text-xs text-[var(--text-secondary)]">
										<input type="checkbox" checked={visibleCols.has(col.id)}
											onchange={() => toggleColumn(col.id)}
											class="rounded accent-[var(--color-accent)] cursor-pointer" />
										{col.label}
									</label>
								{/each}
							</div>
						{/if}
					</div>
				{/if}

				{#if tab === 'tracks' && !selectMode}
					<button type="button" class="ctl txt" class:crit={flaggedFilter} aria-pressed={flaggedFilter}
						onclick={() => setFilter({ flagged: flaggedFilter ? null : '1' })}>
						<Trash2 class="w-4 h-4" aria-hidden="true" /> Flagged
					</button>
					<button type="button" class="ctl txt" onclick={toggleSelectMode}>
						<CheckSquare class="w-4 h-4" aria-hidden="true" /> Select
					</button>
				{/if}
			</div>
		</div>

		<!-- Active filters -->
		{#if tab === 'tracks' && (filterArtistId || filterAlbumId || flaggedFilter || analyzedFilter)}
			<div class="chips" role="group" aria-label="Active filters">
				{#if filterArtistId}
					<span class="chip">
						<Users class="w-3.5 h-3.5" aria-hidden="true" /> Artist: {filterArtistName || 'chosen artist'}
						<button type="button" aria-label="Clear artist filter" onclick={() => setFilter({ artist: null, artist_name: null })}><X class="w-3.5 h-3.5" /></button>
					</span>
				{/if}
				{#if filterAlbumId}
					<span class="chip">
						<Disc3 class="w-3.5 h-3.5" aria-hidden="true" /> Album: {filterAlbumName || 'chosen album'}
						<button type="button" aria-label="Clear album filter" onclick={() => setFilter({ album: null, album_name: null, ...(sort === 'track_number' ? { sort: null, order: null } : {}) })}><X class="w-3.5 h-3.5" /></button>
					</span>
				{/if}
				{#if flaggedFilter}
					<span class="chip crit">
						<Trash2 class="w-3.5 h-3.5" aria-hidden="true" /> Flagged for deletion
						<button type="button" aria-label="Clear flagged filter" onclick={() => setFilter({ flagged: null })}><X class="w-3.5 h-3.5" /></button>
					</span>
				{/if}
				{#if analyzedFilter}
					<span class="chip">
						<AudioWaveform class="w-3.5 h-3.5" aria-hidden="true" /> {analyzedFilter === 'yes' ? 'Analyzed' : 'Not analyzed'}
						<button type="button" aria-label="Clear analysis filter" onclick={() => setFilter({ analyzed: null })}><X class="w-3.5 h-3.5" /></button>
					</span>
				{/if}
			</div>
		{/if}

		<!-- Select mode bar (tracks only) -->
		{#if tab === 'tracks' && selectMode}
			<div class="selbar">
				<span class="text-sm text-[var(--text-secondary)] font-medium">{selected.size} selected</span>
				<Button variant="secondary" size="sm" onclick={toggleSelectAll}>
					{selected.size === tracks.length ? 'Select none' : 'Select all'}
				</Button>
				{#if selected.size > 0}
					<Button variant="danger" size="sm" onclick={bulkDelete}>
						<Trash2 class="w-3.5 h-3.5" /> Delete
					</Button>
					<Button variant="primary" size="sm" onclick={bulkAnalyze}>
						<ScanLine class="w-3.5 h-3.5" /> Analyze
					</Button>
					<Button variant="success" size="sm" onclick={bulkFindUpgrades}>
						<Download class="w-3.5 h-3.5" /> Find upgrades
					</Button>
					<Button variant="secondary" size="sm" loading={aiTagLoading} onclick={bulkAITag}>
						<Sparkles class="w-3.5 h-3.5 text-amber-400" /> Suggest genres
					</Button>
					<Button variant="secondary" size="sm" loading={moodTagLoading} onclick={bulkMoodTag}>
						<Sparkles class="w-3.5 h-3.5 text-purple-400" /> Tag moods
					</Button>
				{/if}
				<div class="flex-1"></div>
				<Button variant="secondary" size="sm" onclick={toggleSelectMode}>Cancel</Button>
			</div>
		{/if}

	<div class="body">
	<!-- TRACKS TAB -->
	{#if tab === 'tracks'}
		{#if loadError && !loading}
			<ErrorState title="Couldn't load the library" onretry={loadData} />
		{:else if loading}
			<div class="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-6 gap-3">
				{#each Array(12) as _}
					<div class="animate-pulse">
						<div class="aspect-square bg-[var(--surface-base)] rounded-lg mb-2"></div>
						<Skeleton class="h-3 w-3/4 mb-1" />
						<Skeleton class="h-2.5 w-1/2" />
					</div>
				{/each}
			</div>
		{:else if tracks.length}
			{#if viewMode === 'grid'}
				<div class="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-6 gap-3">
					{#each tracks as track}
						<div class="group text-left">
							<button class="cover w-full text-left" onclick={() => selectMode ? toggleSelect(track.id) : playTrack(track)}
								aria-label={selectMode ? `Select ${track.title}` : `Play ${track.title}`} aria-pressed={selectMode ? selected.has(track.id) : undefined}>
								<div class="relative aspect-square bg-[var(--surface-container)] rounded-xl overflow-hidden mb-2 ghost-border shadow-sm
									{selectMode && selected.has(track.id) ? 'ring-2 ring-[var(--color-accent)]' : ''}">
									<div class="flex items-center justify-center w-full h-full absolute inset-0"
										style="background: radial-gradient(circle at 30% 30%, #2a283e, #151419 75%);">
										<div class="w-16 h-16 rounded-full border border-white/10 bg-black/30 flex items-center justify-center">
											<Disc3 class="w-7 h-7 text-[var(--color-library)]/60" />
										</div>
									</div>
									{#if coverUrl(track.cover_art)}
										<img src={coverUrl(track.cover_art)} alt="" class="absolute inset-0 w-full h-full object-cover transition-transform duration-300 group-hover:scale-105" loading="lazy"
											onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
									{/if}
									{#if !selectMode}
										<div class="playshade absolute inset-0 flex items-center justify-center" aria-hidden="true">
											<div class="playhint w-11 h-11 rounded-full bg-[var(--color-library)] text-[var(--on-fill)] flex items-center justify-center shadow-lg">
												<Play class="w-5 h-5 ml-0.5" fill="currentColor" />
											</div>
										</div>
									{/if}
									{#if track.format}
										<div class="absolute top-1.5 right-1.5">
											<span class="text-[11px] tabular-nums font-bold px-1.5 py-0.5 rounded bg-black/70 backdrop-blur-sm text-white/90 border border-white/10">{track.format}</span>
										</div>
									{/if}
									{#if !track.analyzed}
										<div class="absolute bottom-1.5 left-1.5" title="Not analyzed">
											<AudioWaveform class="w-3.5 h-3.5 text-white/40" />
										</div>
									{/if}
									{#if selectMode}
										<div class="absolute top-1.5 left-1.5">
											<div class="w-5 h-5 rounded border-2 flex items-center justify-center
												{selected.has(track.id) ? 'bg-[var(--color-accent)] border-[var(--color-accent)]' : 'border-white/60 bg-black/30'}">
												{#if selected.has(track.id)}
													<svg class="w-3 h-3 text-white" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3"><polyline points="20 6 9 17 4 12"></polyline></svg>
												{/if}
											</div>
										</div>
									{/if}
								</div>
							</button>
							<div class="flex items-center justify-between gap-0.5">
								<p class="text-sm font-medium text-[var(--text-primary)] truncate flex-1">{track.title}</p>
								<button aria-label="Favorite {track.title}" aria-pressed={favTrackIds.has(track.id)} onclick={(e) => toggleFav('track', track.id, e)}
									class="ib {favTrackIds.has(track.id) ? 'text-red-400' : 'text-[var(--text-muted)] hover:text-red-400'}">
									<Heart class="w-3.5 h-3.5" fill={favTrackIds.has(track.id) ? 'currentColor' : 'none'} />
								</button>
								<button aria-label="More actions for {track.title}" aria-haspopup="menu" aria-expanded={menuTrack?.id === track.id} onclick={(e) => openMenu(track, e)}
									class="ib text-[var(--text-muted)] hover:text-[var(--text-primary)]">
									<MoreVertical class="w-3.5 h-3.5" />
								</button>
							</div>
							<p class="text-xs text-[var(--text-muted)] truncate">{track.artist || 'Unknown'}</p>
							{#if track.format || track.bitrate}
								<p class="text-xs text-[var(--text-disabled)] tabular-nums truncate">{track.format?.toUpperCase() || ''}{track.format && track.bitrate ? ', ' : ''}{track.bitrate ? Math.round(track.bitrate / 1000) + 'k' : ''}</p>
							{/if}
							{#if trackMoods[track.id]}
								<div class="flex gap-1 flex-wrap mt-0.5">
									{#each trackMoods[track.id].moods?.slice(0, 2) || [] as mood}
										<span class="text-[11px] px-1.5 py-0.5 rounded-full bg-purple-500/20 text-purple-300 border border-purple-500/30">{mood}</span>
									{/each}
								</div>
							{/if}
						</div>
					{/each}
				</div>
			{:else}
				<!-- List view, phone: one compact row per track (cover, title, artist and album, format
				     and time, then favorite and menu inline) instead of the table. -->
				{#if $isMobile}
					<div>
						{#each tracks as track}
							<div class="zrow mrow {selectMode && selected.has(track.id) ? 'sel-on' : highlightTrackId === track.id ? 'hl' : ''}">
								<button class="flex items-center gap-3 flex-1 min-w-0 min-h-[44px] text-left"
									onclick={() => selectMode ? toggleSelect(track.id) : playTrack(track)}
									aria-label={selectMode ? `Select ${track.title}` : `Play ${track.title}`} aria-pressed={selectMode ? selected.has(track.id) : undefined}>
									{#if selectMode}
										<div class="w-5 h-5 rounded border-2 flex items-center justify-center flex-shrink-0
											{selected.has(track.id) ? 'bg-[var(--color-accent)] border-[var(--color-accent)]' : 'border-[var(--muted)]'}">
											{#if selected.has(track.id)}
												<svg class="w-3 h-3 text-white" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3"><polyline points="20 6 9 17 4 12"></polyline></svg>
											{/if}
										</div>
									{/if}
									<div class="relative w-10 h-10 rounded bg-[var(--surface-2)] overflow-hidden flex-shrink-0">
										<div class="flex items-center justify-center w-full h-full"><Music class="w-4 h-4 text-[var(--muted)]" /></div>
										{#if coverUrl(track.cover_art)}
											<img src={coverUrl(track.cover_art)} alt="" class="absolute inset-0 w-full h-full object-cover" loading="lazy"
												onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
										{/if}
									</div>
									<div class="flex-1 min-w-0">
										<p class="text-[15px] font-semibold text-[var(--ink)] truncate">{track.title}</p>
										<p class="text-xs text-[var(--muted)] truncate">{[track.artist || 'Unknown', track.album].filter(Boolean).join(', ')}</p>
									</div>
									<div class="flex flex-col items-end flex-shrink-0 text-xs text-[var(--muted)] tabular-nums leading-tight">
										{#if track.format}<FormatBadge format={track.format} class="text-[11px]" />{/if}
										<span>{formatDuration(track.duration)}</span>
									</div>
								</button>
								<button aria-label="Favorite {track.title}" aria-pressed={favTrackIds.has(track.id)} onclick={(e) => { e.stopPropagation(); toggleFav('track', track.id, e); }}
									class="ib -mx-1 {favTrackIds.has(track.id) ? 'text-red-400' : 'text-[var(--muted)] hover:text-red-400'}">
									<Heart class="w-4 h-4" fill={favTrackIds.has(track.id) ? 'currentColor' : 'none'} />
								</button>
								<button aria-label="More actions for {track.title}" aria-haspopup="menu" aria-expanded={menuTrack?.id === track.id} onclick={(e) => { e.stopPropagation(); openMenu(track, e); }}
									class="ib -mr-2 text-[var(--muted)] hover:text-[var(--ink)]">
									<MoreVertical class="w-4 h-4" />
								</button>
							</div>
						{/each}
					</div>
				{:else}
				<!-- List view: desktop table -->
				<div class="-mx-1">
					<DataTable
						columns={[]}
						rows={tracks}
						rowKey={(t) => t.id}
						onrowclick={(track) => selectMode ? toggleSelect(track.id) : playTrack(track)}
						rowClass={(t) => highlightTrackId === t.id ? 'group bg-sky-500/[0.08]' : 'group'}>
						{#snippet header()}
							{#if selectMode}
								<th class="px-3 py-2.5 w-10">
									<input type="checkbox" aria-label="Select all tracks on this page" checked={selected.size === tracks.length && tracks.length > 0}
										onchange={toggleSelectAll} class="rounded cursor-pointer" />
								</th>
							{/if}
							<th class="px-3 py-2.5 w-10"></th>
							{@render sortHead('title', 'Title')}
							{#if colVisible('artist')}{@render sortHead('artist_id', 'Artist')}{/if}
							{#if colVisible('album')}<th class="px-3 py-2.5 font-medium text-xs whitespace-nowrap">Album</th>{/if}
							{#if colVisible('format')}{@render sortHead('format', 'Format')}{/if}
							{#if colVisible('bitrate')}{@render sortHead('bitrate', 'Bitrate')}{/if}
							{#if colVisible('plays')}{@render sortHead('play_count', 'Plays', 'w-16')}{/if}
							{#if colVisible('rating')}{@render sortHead('rating', 'Rating', 'w-24')}{/if}
							{#if colVisible('added')}{@render sortHead('created_at', 'Added', 'w-20')}{/if}
							{#if colVisible('analyzed')}{@render sortHead('analyzed', 'Analyzed', 'w-12', true)}{/if}
							{#if colVisible('time')}<th class="px-3 py-2.5 font-medium text-xs whitespace-nowrap w-16">Time</th>{/if}
							<th class="px-3 py-2.5 w-10"></th>
						{/snippet}
						{#snippet row(track)}
							{#if selectMode}
								<td class="px-3 py-2 w-10">
									<input type="checkbox" aria-label="Select {track.title}" checked={selected.has(track.id)}
										onclick={(e) => { e.stopPropagation(); toggleSelect(track.id); }} class="rounded cursor-pointer" />
								</td>
							{/if}
							<td class="px-3 py-2 w-10">
								<div class="relative w-8 h-8 rounded bg-[var(--surface-base)] overflow-hidden flex-shrink-0">
									<div class="flex items-center justify-center w-full h-full"><Music class="w-4 h-4 text-[var(--text-disabled)]" /></div>
									{#if coverUrl(track.cover_art)}
										<img src={coverUrl(track.cover_art)} alt="" class="absolute inset-0 w-full h-full object-cover" loading="lazy"
											onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
									{/if}
								</div>
							</td>
							<td class="px-3 py-2">
								<p class="font-medium text-[var(--text-primary)] truncate max-w-xs">{track.title}</p>
								{#if !colVisible('artist')}
									<p class="text-xs text-[var(--text-muted)] truncate">{track.artist || '-'}</p>
								{/if}
							</td>
							{#if colVisible('artist')}
								<td class="px-3 py-2 truncate max-w-[200px]">
									{#if track.artist_id}
										<button class="text-[var(--text-secondary)] hover:text-[var(--s1)] hover:underline transition-colors text-left truncate max-w-full"
											onclick={(e) => { e.stopPropagation(); setFilter({ artist: track.artist_id, artist_name: track.artist || null, album: null, album_name: null, track: null }); }}>
											{track.artist || '-'}
										</button>
									{:else}
										<span class="text-[var(--text-secondary)]">{track.artist || '-'}</span>
									{/if}
								</td>
							{/if}
							{#if colVisible('album')}
								<td class="px-3 py-2 truncate max-w-[200px]">
									{#if track.album_id}
										<button class="text-[var(--text-muted)] hover:text-[var(--s1)] hover:underline transition-colors text-left truncate max-w-full"
											onclick={(e) => { e.stopPropagation(); setFilter({ album: track.album_id, album_name: track.album || null, artist: null, artist_name: null, track: null }); }}>
											{track.album || '-'}
										</button>
									{:else}
										<span class="text-[var(--text-muted)]">{track.album || '-'}</span>
									{/if}
								</td>
							{/if}
							{#if colVisible('format')}
								<td class="px-3 py-2">
									{#if track.format}
										<FormatBadge format={track.format} />
									{:else}
										<span class="text-[var(--text-disabled)]">—</span>
									{/if}
								</td>
							{/if}
							{#if colVisible('bitrate')}
								<td class="px-3 py-2 text-[var(--text-muted)] tabular-nums text-xs">{track.bitrate ? Math.round(track.bitrate / 1000) + 'k' : '—'}</td>
							{/if}
							{#if colVisible('plays')}
								<td class="px-3 py-2 text-[var(--text-muted)] tabular-nums text-xs">{track.play_count || 0}</td>
							{/if}
							{#if colVisible('rating')}
								<td class="px-3 py-2" onclick={(e) => e.stopPropagation()}>
									<StarRating rating={track.rating || 0} size="xs" onrate={async (r) => { await api.setRating(track.id, r); track.rating = r || null; }} />
								</td>
							{/if}
							{#if colVisible('added')}
								<td class="px-3 py-2 text-[var(--text-muted)] text-xs" title={track.created_at ? formatDateTime(track.created_at) : ''}>{track.created_at ? formatRelativeTime(track.created_at) : '-'}</td>
							{/if}
							{#if colVisible('analyzed')}
								<td class="px-3 py-2 text-center" title={track.analyzed ? 'Analyzed' : 'Not analyzed'}>
									<AudioWaveform class="w-3.5 h-3.5 inline {track.analyzed ? 'text-pink-400' : 'text-[var(--text-disabled)] opacity-30'}" />
								</td>
							{/if}
							{#if colVisible('time')}
								<td class="px-3 py-2 text-[var(--text-muted)] tabular-nums text-xs">{formatDuration(track.duration)}</td>
							{/if}
							<td class="px-3 py-2 w-20">
								<div class="flex items-center gap-0.5">
									<button aria-label="Favorite" aria-pressed={favTrackIds.has(track.id)} onclick={(e) => toggleFav('track', track.id, e)}
										class="min-w-[44px] min-h-[44px] flex items-center justify-center transition-colors {favTrackIds.has(track.id) ? 'text-red-400' : 'text-[var(--text-muted)] hover:text-red-400'}">
										<Heart class="w-3.5 h-3.5" fill={favTrackIds.has(track.id) ? 'currentColor' : 'none'} />
									</button>
									<button aria-label="More actions for {track.title}" aria-haspopup="menu" aria-expanded={menuTrack?.id === track.id} onclick={(e) => openMenu(track, e)}
										class="min-w-[44px] min-h-[44px] flex items-center justify-center text-[var(--text-disabled)] hover:text-[var(--text-primary)] transition-colors">
										<MoreVertical class="w-3.5 h-3.5" />
									</button>
								</div>
							</td>
						{/snippet}
					</DataTable>
				</div>
				{/if}
			{/if}

			{:else}
			<EmptyState title="No tracks found" description={search ? 'Try a different search term.' : 'Scan the library to add the tracks in your music folder.'}>
				{#snippet icon()}<Music class="w-10 h-10" />{/snippet}
				{#snippet action()}{#if !search}{@render scanButton()}{/if}{/snippet}
			</EmptyState>
		{/if}

	<!-- ARTISTS TAB -->
	{:else if tab === 'artists'}
		{#if selectedArtist}
			<button onclick={() => closeOverlay('artist')} class="flex items-center gap-1 min-h-[44px] -mt-2 text-sm text-[var(--text-muted)] hover:text-[var(--text-primary)] mb-2 transition-colors">
				<ChevronLeft class="w-4 h-4" /> Back to artists
			</button>
			<div class="flex items-center gap-4 mb-6">
				<div class="relative w-20 h-20 rounded-full bg-[var(--surface-base)] overflow-hidden ghost-border flex-shrink-0">
					<div class="flex items-center justify-center w-full h-full"><Users class="w-8 h-8 text-[var(--text-disabled)]" /></div>
					{#if coverUrl(selectedArtist.cover_art)}
						<img src={coverUrl(selectedArtist.cover_art)} alt="" class="absolute inset-0 w-full h-full object-cover"
							onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
					{/if}
				</div>
				<div class="flex-1">
					<h2 class="text-xl font-bold text-[var(--text-primary)]" tabindex="-1" use:focusOnMount>{selectedArtist.name}</h2>
					<p class="text-sm text-[var(--text-muted)]">{selectedArtist.track_count} track{selectedArtist.track_count !== 1 ? 's' : ''}, {artistAlbums.length} album{artistAlbums.length !== 1 ? 's' : ''}</p>
				</div>
				<button onclick={async () => {
					if (!(await confirmAction({ title: `Block downloads from ${selectedArtist.name}?`, body: 'Zonik stops downloading this artist. Music already in the library stays.', confirm: 'Block artist' }))) return;
					try {
						await api.addToBlacklist(selectedArtist.name);
						addToast(`Blocked ${selectedArtist.name}`, 'success');
					} catch (e) { addToast(`Couldn't block the artist: ${e?.message || 'no answer from the server'}`, 'error'); }
				}} class="flex items-center gap-1.5 px-3 py-1.5 min-h-[44px] md:min-h-0 text-sm text-orange-400 hover:text-orange-300 bg-[var(--surface-container)] hover:bg-[var(--surface-container-high)] rounded-md transition-colors"
					title="Block downloads from this artist">
					<ShieldBan class="w-3.5 h-3.5" /> Block
				</button>
			</div>

			{#if artistAlbums.length}
				<h3 class="text-sm font-semibold text-[var(--text-muted)] mb-3">Albums</h3>
				<div class="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-6 gap-3 mb-6">
					{#each artistAlbums as album}
						<button class="group text-left" onclick={() => openAlbum(album)}>
							<div class="relative aspect-square bg-[var(--surface-base)] rounded-lg overflow-hidden mb-2 ghost-border">
								<div class="flex items-center justify-center w-full h-full"><Disc3 class="w-8 h-8 text-[var(--text-disabled)]" /></div>
								{#if coverUrl(album.cover_art)}
									<img src={coverUrl(album.cover_art)} alt="" class="absolute inset-0 w-full h-full object-cover" loading="lazy"
										onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
								{/if}
								<div class="absolute inset-0 bg-black/0 group-hover:bg-black/30 transition-colors"></div>
							</div>
							<p class="text-sm font-medium text-[var(--text-primary)] truncate">{album.title}</p>
							<p class="text-xs text-[var(--text-muted)]">{album.year ? `${album.year}, ` : ''}{album.track_count} tracks</p>
						</button>
					{/each}
				</div>
			{/if}

			{#if artistTracks.length}
				<h3 class="text-sm font-semibold text-[var(--text-muted)] mb-3">Tracks</h3>
				<div>
					<div>
						{#each artistTracks as track, i}
							<div class="zrow group">
								<button class="flex items-center gap-3 flex-1 min-w-0 text-left" onclick={() => playTrack(track)}>
									<span class="text-xs text-[var(--text-disabled)] tabular-nums w-6 text-right">{i + 1}</span>
									<div class="relative w-8 h-8 rounded bg-[var(--surface-base)] overflow-hidden flex-shrink-0">
										<div class="flex items-center justify-center w-full h-full"><Music class="w-3 h-3 text-[var(--text-disabled)]" /></div>
										{#if coverUrl(track.cover_art)}
											<img src={coverUrl(track.cover_art)} alt="" class="absolute inset-0 w-full h-full object-cover" loading="lazy"
												onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
										{/if}
									</div>
									<div class="flex-1 min-w-0">
										<p class="text-sm font-medium text-[var(--text-primary)] truncate">{track.title}</p>
										<p class="text-xs text-[var(--text-muted)] truncate">{track.album || ''}</p>
									</div>
									<span class="text-xs text-[var(--text-muted)] tabular-nums">{formatDuration(track.duration)}</span>
								</button>
								<div class="flex items-center gap-0.5">
									<button aria-label="Favorite" aria-pressed={favTrackIds.has(track.id)} onclick={(e) => toggleFav('track', track.id, e)}
										class="ib {favTrackIds.has(track.id) ? 'text-red-400' : 'text-[var(--text-muted)] hover:text-red-400'}">
										<Heart class="w-3.5 h-3.5" fill={favTrackIds.has(track.id) ? 'currentColor' : 'none'} />
									</button>
									<button aria-label="More actions for {track.title}" aria-haspopup="menu" aria-expanded={menuTrack?.id === track.id} onclick={(e) => openMenu(track, e)}
										class="ib text-[var(--text-muted)] hover:text-[var(--text-primary)]">
										<MoreVertical class="w-3.5 h-3.5" />
									</button>
								</div>
							</div>
						{/each}
					</div>
				</div>
			{/if}
		{:else if loadError && !loading}
			<ErrorState title="Couldn't load the library" onretry={loadData} />
		{:else if loading}
			<div class="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-6 gap-3">
				{#each Array(12) as _}
					<div class="animate-pulse">
						<div class="aspect-square bg-[var(--surface-base)] rounded-full mb-2"></div>
						<Skeleton class="h-3 w-3/4 mx-auto mb-1" />
						<Skeleton class="h-2.5 w-1/2 mx-auto" />
					</div>
				{/each}
			</div>
		{:else if artists.length}
			{#if viewMode === 'grid'}
				<div class="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-6 gap-3">
					{#each artists as artist}
						<div class="group text-center">
							<button class="w-full" onclick={() => openArtist(artist)}>
								<div class="relative aspect-square bg-[var(--surface-base)] rounded-full overflow-hidden mb-2 ghost-border mx-auto
									group-hover:border-[var(--color-accent)]/50 transition-colors">
									<div class="flex items-center justify-center w-full h-full">
										<Users class="w-8 h-8 text-[var(--text-disabled)]" />
									</div>
									{#if coverUrl(artist.cover_art)}
										<img src={coverUrl(artist.cover_art)} alt="" class="absolute inset-0 w-full h-full object-cover" loading="lazy"
											onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
									{/if}
								</div>
							</button>
							<div class="flex items-center justify-center gap-1">
								<p class="text-sm font-medium text-[var(--text-primary)] truncate">{artist.name}</p>
								<button aria-label="Favorite" aria-pressed={favArtistIds.has(artist.id)} onclick={(e) => toggleFav('artist', artist.id, e)}
									class="ib {favArtistIds.has(artist.id) ? 'text-red-400' : 'text-[var(--text-muted)] hover:text-red-400'}">
									<Heart class="w-3.5 h-3.5" fill={favArtistIds.has(artist.id) ? 'currentColor' : 'none'} />
								</button>
							</div>
							<p class="text-xs text-[var(--text-muted)]">{artist.track_count} track{artist.track_count !== 1 ? 's' : ''}</p>
						</div>
					{/each}
				</div>
			{:else}
				<div>
					<div>
						{#each artists as artist}
							<div class="zrow">
								<button class="flex items-center gap-3 flex-1 min-w-0 text-left" onclick={() => openArtist(artist)}>
									<div class="relative w-10 h-10 rounded-full bg-[var(--surface-base)] overflow-hidden flex-shrink-0">
										<div class="flex items-center justify-center w-full h-full"><Users class="w-4 h-4 text-[var(--text-disabled)]" /></div>
										{#if coverUrl(artist.cover_art)}
											<img src={coverUrl(artist.cover_art)} alt="" class="absolute inset-0 w-full h-full object-cover" loading="lazy"
												onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
										{/if}
									</div>
									<div class="flex-1 min-w-0">
										<p class="text-sm font-medium text-[var(--text-primary)]">{artist.name}</p>
									</div>
									<span class="text-xs text-[var(--text-muted)] tabular-nums">{artist.track_count} tracks</span>
								</button>
								<button aria-label="Favorite" aria-pressed={favArtistIds.has(artist.id)} onclick={(e) => toggleFav('artist', artist.id, e)}
									class="ib {favArtistIds.has(artist.id) ? 'text-red-400' : 'text-[var(--text-muted)] hover:text-red-400'}">
									<Heart class="w-3.5 h-3.5" fill={favArtistIds.has(artist.id) ? 'currentColor' : 'none'} />
								</button>
							</div>
						{/each}
					</div>
				</div>
			{/if}
		{:else}
			<EmptyState title="No artists found" description={search ? 'Try a different search term.' : 'Scan the library to add the artists in your music folder.'}>
				{#snippet icon()}<Users class="w-10 h-10" />{/snippet}
				{#snippet action()}{#if !search}{@render scanButton()}{/if}{/snippet}
			</EmptyState>
		{/if}

	<!-- ALBUMS TAB -->
	{:else if tab === 'albums'}
		{#if loadError && !loading}
			<ErrorState title="Couldn't load the library" onretry={loadData} />
		{:else if loading}
			<div class="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-6 gap-3">
				{#each Array(12) as _}
					<div class="animate-pulse">
						<div class="aspect-square bg-[var(--surface-base)] rounded-lg mb-2"></div>
						<Skeleton class="h-3 w-3/4 mb-1" />
						<Skeleton class="h-2.5 w-1/2" />
					</div>
				{/each}
			</div>
		{:else if albums.length}
			{#if viewMode === 'grid'}
				<div class="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-6 gap-3">
					{#each albums as album}
						<div class="group text-left">
							<button class="w-full text-left" onclick={() => openAlbum(album)}>
								<div class="relative aspect-square bg-[var(--surface-base)] rounded-lg overflow-hidden mb-2 ghost-border">
									<div class="flex items-center justify-center w-full h-full">
										<Disc3 class="w-8 h-8 text-[var(--text-disabled)]" />
									</div>
									{#if coverUrl(album.cover_art)}
										<img src={coverUrl(album.cover_art)} alt="" class="absolute inset-0 w-full h-full object-cover" loading="lazy"
											onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
									{/if}
									<div class="absolute inset-0 bg-black/0 group-hover:bg-black/30 transition-colors"></div>
									{#if album.year}
										<div class="absolute top-1.5 right-1.5">
											<span class="text-[11px] tabular-nums font-bold px-1.5 py-0.5 rounded bg-black/60 text-white/80">{album.year}</span>
										</div>
									{/if}
								</div>
							</button>
							<div class="flex items-center justify-between">
								<p class="text-sm font-medium text-[var(--text-primary)] truncate flex-1">{album.title}</p>
								<button aria-label="Favorite" aria-pressed={favAlbumIds.has(album.id)} onclick={(e) => toggleFav('album', album.id, e)}
									class="ib {favAlbumIds.has(album.id) ? 'text-red-400' : 'text-[var(--text-muted)] hover:text-red-400'}">
									<Heart class="w-3.5 h-3.5" fill={favAlbumIds.has(album.id) ? 'currentColor' : 'none'} />
								</button>
							</div>
							<p class="text-xs text-[var(--text-muted)] truncate">{album.artist || 'Various'}, {album.track_count} tracks</p>
						</div>
					{/each}
				</div>
			{:else}
				<div>
					<div>
						{#each albums as album}
							<div class="zrow">
								<button class="flex items-center gap-3 flex-1 min-w-0 text-left" onclick={() => openAlbum(album)}>
									<div class="relative w-10 h-10 rounded bg-[var(--surface-base)] overflow-hidden flex-shrink-0">
										<div class="flex items-center justify-center w-full h-full"><Disc3 class="w-4 h-4 text-[var(--text-disabled)]" /></div>
										{#if coverUrl(album.cover_art)}
											<img src={coverUrl(album.cover_art)} alt="" class="absolute inset-0 w-full h-full object-cover" loading="lazy"
												onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
										{/if}
									</div>
									<div class="flex-1 min-w-0">
										<p class="text-sm font-medium text-[var(--text-primary)] truncate">{album.title}</p>
										<p class="text-xs text-[var(--text-muted)] truncate">{album.artist || 'Various'}</p>
									</div>
									<div class="text-right flex-shrink-0">
										{#if album.year}<span class="text-xs text-[var(--text-muted)] tabular-nums">{album.year}</span>{/if}
										<p class="text-xs text-[var(--text-disabled)]">{album.track_count} tracks</p>
									</div>
								</button>
								<button aria-label="Favorite" aria-pressed={favAlbumIds.has(album.id)} onclick={(e) => toggleFav('album', album.id, e)}
									class="ib {favAlbumIds.has(album.id) ? 'text-red-400' : 'text-[var(--text-muted)] hover:text-red-400'}">
									<Heart class="w-3.5 h-3.5" fill={favAlbumIds.has(album.id) ? 'currentColor' : 'none'} />
								</button>
							</div>
						{/each}
					</div>
				</div>
			{/if}
		{:else}
			<EmptyState title="No albums found" description={search ? 'Try a different search term.' : 'Scan the library to add the albums in your music folder.'}>
				{#snippet icon()}<Disc3 class="w-10 h-10" />{/snippet}
				{#snippet action()}{#if !search}{@render scanButton()}{/if}{/snippet}
			</EmptyState>
		{/if}
	{/if}

	{#if !selectedArtist}
		<!-- Prev/next only: the per-page choice lives once, in the toolbar above. -->
		<Pagination total={currentTotal} {offset} {limit} limitOptions={[]} onchange={handlePageChange} />
	{/if}
	</div>
	</Section>
</div>

<!-- Track action menu -->
{#if menuTrack}
	<!-- svelte-ignore a11y_click_events_have_key_events -->
	<!-- svelte-ignore a11y_no_static_element_interactions -->
	<div class="fixed inset-0 z-40" onclick={() => closeMenu()}></div>
	<div class="tmenu fixed z-50 glass rounded-lg shadow-float py-1 min-w-[180px]" role="menu" tabindex="-1" aria-label="Actions for {menuTrack.title}"
		bind:this={menuEl} onkeydown={menuKeydown}
		style="left: {Math.max(8, Math.min(menuPos.x, window.innerWidth - 196))}px; top: {Math.max(8, Math.min(menuPos.y, window.innerHeight - ($isMobile ? 360 : 260)))}px">
		<button role="menuitem" class="mi w-full flex items-center gap-2 px-3 py-2 text-sm text-[var(--text-body)] hover:bg-[var(--surface-container-high)] transition-colors text-left"
			onclick={() => { const t = menuTrack; closeMenu(); findSimilar(t, new Event('click')); }}>
			<AudioWaveform class="w-3.5 h-3.5 text-purple-400" /> Find similar
		</button>
		<button role="menuitem" class="mi w-full flex items-center gap-2 px-3 py-2 text-sm text-[var(--text-body)] hover:bg-[var(--surface-container-high)] transition-colors text-left"
			onclick={() => openEdit(menuTrack)}>
			<Pencil class="w-3.5 h-3.5 text-blue-400" /> Edit info
		</button>
		<button role="menuitem" class="mi w-full flex items-center gap-2 px-3 py-2 text-sm text-[var(--text-body)] hover:bg-[var(--surface-container-high)] transition-colors text-left"
			onclick={() => { toggleFav('track', menuTrack.id); closeMenu(); }}>
			<Heart class="w-3.5 h-3.5 {favTrackIds.has(menuTrack.id) ? 'text-red-400' : ''}"
				fill={favTrackIds.has(menuTrack.id) ? 'currentColor' : 'none'} />
			{favTrackIds.has(menuTrack.id) ? 'Unfavorite' : 'Favorite'}
		</button>
		<button role="menuitem" class="mi w-full flex items-center gap-2 px-3 py-2 text-sm text-[var(--text-body)] hover:bg-[var(--surface-container-high)] transition-colors text-left"
			onclick={() => { const t = menuTrack; closeMenu(); findRemixes(t); }}>
			<Disc3 class="w-3.5 h-3.5 text-teal-400" /> Find remixes
		</button>
		<button role="menuitem" class="mi w-full flex items-center gap-2 px-3 py-2 text-sm text-[var(--text-body)] hover:bg-[var(--surface-container-high)] transition-colors text-left"
			onclick={() => { openUpgradeModal(menuTrack); }}>
			<Download class="w-3.5 h-3.5 text-green-400" /> Find upgrade
		</button>
		<button role="menuitem" class="mi w-full flex items-center gap-2 px-3 py-2 text-sm text-[var(--text-body)] hover:bg-[var(--surface-container-high)] transition-colors text-left"
			onclick={() => blacklistArtist(menuTrack)}>
			<ShieldBan class="w-3.5 h-3.5 text-orange-400" /> Block artist
		</button>
		<div class="mt-1 pt-1" role="none">
			<button role="menuitem" class="mi w-full flex items-center gap-2 px-3 py-2 text-sm text-red-400 hover:bg-[var(--surface-container-high)] transition-colors text-left"
				onclick={() => deleteTrack(menuTrack)}>
				<Trash2 class="w-3.5 h-3.5" /> Delete track
			</button>
		</div>
	</div>
{/if}

<!-- Edit track modal -->
<Modal bind:open={() => showEdit, (v) => { if (!v) closeOverlay('edit'); }} title="Edit track info">
	{#snippet children()}
		<div class="space-y-3">
			<div>
				<label for="lib-edit-title" class="block text-xs text-[var(--text-muted)] mb-1">Title</label>
				<input id="lib-edit-title" type="text" bind:value={editForm.title}
					class="w-full bg-[var(--surface-lowest)] ghost-border rounded-md px-3 py-2 text-sm
						focus:outline-none focus:ring-1 focus:border-[var(--color-accent)]/50 focus:ring-[var(--color-accent)]/20" />
			</div>
			<div class="grid grid-cols-3 gap-3">
				<div>
					<label for="lib-edit-genre" class="block text-xs text-[var(--text-muted)] mb-1">Genre</label>
					<input id="lib-edit-genre" type="text" bind:value={editForm.genre}
						class="w-full bg-[var(--surface-lowest)] ghost-border rounded-md px-3 py-2 text-sm
							focus:outline-none focus:ring-1 focus:border-[var(--color-accent)]/50 focus:ring-[var(--color-accent)]/20" />
				</div>
				<div>
					<label for="lib-edit-year" class="block text-xs text-[var(--text-muted)] mb-1">Year</label>
					<input id="lib-edit-year" type="number" bind:value={editForm.year}
						class="w-full bg-[var(--surface-lowest)] ghost-border rounded-md px-3 py-2 text-sm
							focus:outline-none focus:ring-1 focus:border-[var(--color-accent)]/50 focus:ring-[var(--color-accent)]/20" />
				</div>
				<div>
					<label for="lib-edit-track" class="block text-xs text-[var(--text-muted)] mb-1">Track #</label>
					<input id="lib-edit-track" type="number" bind:value={editForm.track_number}
						class="w-full bg-[var(--surface-lowest)] ghost-border rounded-md px-3 py-2 text-sm
							focus:outline-none focus:ring-1 focus:border-[var(--color-accent)]/50 focus:ring-[var(--color-accent)]/20" />
				</div>
			</div>
			{#if editTrack?.file_path}
			<div class="mt-1 px-2.5 py-2 rounded bg-[var(--bg-primary)] ghost-border space-y-1.5">
				<div>
					<p class="text-xs text-[var(--text-disabled)] mb-0.5">File path</p>
					<p class="text-xs text-[var(--text-muted)] font-code break-all">{editTrack.file_path}</p>
				</div>
				<div class="flex flex-wrap gap-x-4 gap-y-1">
					{#if editTrack.format}
						<div>
							<span class="text-xs text-[var(--text-disabled)]">Format</span>
							<span class="text-xs text-[var(--text-muted)] ml-1 tabular-nums">{editTrack.format?.toUpperCase()}</span>
						</div>
					{/if}
					{#if editTrack.bitrate}
						<div>
							<span class="text-xs text-[var(--text-disabled)]">Bitrate</span>
							<span class="text-xs text-[var(--text-muted)] ml-1 tabular-nums">{editTrack.bitrate}k</span>
						</div>
					{/if}
					{#if editTrack.sample_rate}
						<div>
							<span class="text-xs text-[var(--text-disabled)]">Sample rate</span>
							<span class="text-xs text-[var(--text-muted)] ml-1 tabular-nums">{(editTrack.sample_rate / 1000).toFixed(1)}kHz</span>
						</div>
					{/if}
					{#if editTrack.bit_depth}
						<div>
							<span class="text-xs text-[var(--text-disabled)]">Bit depth</span>
							<span class="text-xs text-[var(--text-muted)] ml-1 tabular-nums">{editTrack.bit_depth}-bit</span>
						</div>
					{/if}
					{#if editTrack.file_size}
						<div>
							<span class="text-xs text-[var(--text-disabled)]">Size</span>
							<span class="text-xs text-[var(--text-muted)] ml-1 tabular-nums">{formatSize(editTrack.file_size)}</span>
						</div>
					{/if}
				</div>
			</div>
		{/if}
		<p class="text-xs text-[var(--text-disabled)]">Changes are saved to both the database and the audio file tags.</p>
		</div>
	{/snippet}
	{#snippet footer()}
		<div class="flex justify-end gap-2">
			<Button variant="secondary" size="sm" onclick={() => closeOverlay('edit')}>Cancel</Button>
			<Button variant="primary" size="sm" loading={editSaving} onclick={saveEdit}>Save</Button>
		</div>
	{/snippet}
</Modal>

<!-- Similar Tracks Modal -->
<Modal bind:open={() => showSimilar, (v) => { if (!v) closeOverlay('similar'); }} title="Find similar">
	{#snippet children()}
		{#if similarSource}
			<p class="text-sm text-[var(--text-secondary)] mb-3">{similarSource.title} - {similarSource.artist}</p>
		{/if}
		<div class="flex gap-1 mb-4">
			<button onclick={() => switchSimilarTab('listeners')} aria-pressed={similarTab === 'listeners'}
				class="px-3 py-1 rounded-md text-xs font-medium transition-colors
					{similarTab === 'listeners' ? 'bg-[var(--color-accent)] text-[var(--on-fill)]' : 'bg-[var(--surface-container-high)] text-[var(--text-secondary)] hover:text-white'}">
				Similar listeners
			</button>
			<button onclick={() => switchSimilarTab('vibe')} aria-pressed={similarTab === 'vibe'}
				class="px-3 py-1 rounded-md text-xs font-medium transition-colors
					{similarTab === 'vibe' ? 'bg-purple-600 text-white' : 'bg-[var(--surface-container-high)] text-[var(--text-secondary)] hover:text-white'}">
				Sounds alike
			</button>
		</div>
		{#if similarLoading}
			<div class="space-y-2 py-4">{#each Array(5) as _}<Skeleton class="h-10 rounded" />{/each}</div>
		{:else if similarTracks.length}
			<div class="space-y-1">
				{#each similarTracks as t}
					<div class="flex items-center justify-between px-3 py-2 rounded-md hover:bg-[var(--surface-container-high)] text-sm transition-colors">
						<div class="flex-1 min-w-0">
							<span class="font-medium text-[var(--text-primary)]">{t.name}</span>
							<span class="text-[var(--text-secondary)]"> - {t.artist}</span>
						</div>
						<div class="flex items-center gap-2 ml-3 shrink-0">
							{#if t.match != null}
								<span class="text-xs text-[var(--text-muted)] tabular-nums">{Math.round((t.match || 0) * 100)}%</span>
							{/if}
							{#if t.in_library}
								<Badge variant="success">In library</Badge>
							{:else if similarDownloading.has(`${t.artist}::${t.name}`.toLowerCase())}
								<Badge variant="info">
									<span class="inline-block w-1.5 h-1.5 rounded-full bg-current animate-pulse mr-1"></span>
									Downloading
								</Badge>
							{:else}
								<Button variant="success" size="sm" onclick={() => downloadSimilar(t)}>
									<Download class="w-3 h-3" /> Download
								</Button>
							{/if}
						</div>
					</div>
				{/each}
			</div>
		{:else}
			<p class="text-[var(--text-muted)] text-center py-8 text-sm">
				{similarTab === 'vibe' ? 'No sound-alike data for this track yet. The Vibe Embeddings task on Schedule makes it.' : 'No similar tracks found.'}
			</p>
		{/if}
	{/snippet}
	{#snippet footer()}
		{@const missingCount = similarTracks.filter(t => !t.in_library && !similarDownloading.has(`${t.artist}::${t.name}`.toLowerCase())).length}
		{@const dlCount = similarTracks.filter(t => similarDownloading.has(`${t.artist}::${t.name}`.toLowerCase())).length}
		<div class="flex items-center justify-between">
			<span class="text-xs text-[var(--text-muted)]">
				{similarTracks.length} similar, {similarTracks.filter(t => t.in_library).length} in library{#if dlCount > 0}, {dlCount} downloading{/if}{#if missingCount > 0}, {missingCount} missing{/if}
			</span>
			{#if missingCount > 0}
				<Button variant="success" size="sm" onclick={downloadAllMissing}>
					<Download class="w-3 h-3" /> Download all missing ({missingCount})
				</Button>
			{/if}
		</div>
	{/snippet}
</Modal>

<!-- Remix Discovery Modal -->
<Modal bind:open={() => showRemixes, (v) => { if (!v) closeOverlay('remixes'); }} title="Find remixes">
	{#snippet children()}
		{#if remixSource}
			<p class="text-xs text-[var(--text-muted)] mb-3">
				Remixes of <span class="text-[var(--text-primary)]">{remixSource.title}</span> by <span class="text-[var(--text-secondary)]">{remixSource.artist}</span>
			</p>
		{/if}
		{#if remixLoading}
			<div class="space-y-2">
				{#each Array(5) as _}
					<Skeleton class="h-10 rounded" />
				{/each}
			</div>
		{:else if remixes.length}
			<div class="space-y-1 max-h-96 overflow-y-auto">
				{#each remixes as remix}
					{@const rkey = `${remix.artist}|${remix.name}`}
					<div class="flex items-center gap-3 px-3 py-2 rounded hover:bg-[var(--surface-container-high)] transition-colors group">
						<div class="flex-1 min-w-0">
							<p class="text-sm text-[var(--text-primary)] truncate">{remix.name}</p>
							<p class="text-xs text-[var(--text-muted)]">{remix.artist}</p>
						</div>
						<Badge variant={remix.version_type === 'remix' ? 'info' : remix.version_type === 'extended' ? 'success' : 'default'}>
							{remix.version_type}
						</Badge>
						{#if remix.in_library}
							<Badge variant="success">In library</Badge>
						{:else if remixDownloadStatus[rkey] === 'downloading'}
							<Badge variant="info"><Loader2 class="w-3 h-3 animate-spin inline" /> Downloading</Badge>
						{:else if remixDownloadStatus[rkey] === 'done'}
							<Badge variant="success"><Check class="w-3 h-3 inline" /> Queued</Badge>
						{:else if remixDownloadStatus[rkey] === 'failed'}
							<Button variant="danger" size="sm"
								onclick={async () => {
									remixDownloadStatus[rkey] = 'downloading';
									try {
										await fetch('/api/download/trigger', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ artist: remix.artist, track: remix.name, source: 'remix' }) });
										remixDownloadStatus[rkey] = 'done';
									} catch (e) { remixDownloadStatus[rkey] = 'failed'; addToast(`Couldn't start the download: ${e?.message || 'no answer from the server'}`, 'error'); }
								}}>
								<RotateCcw class="w-3 h-3" /> Retry
							</Button>
						{:else}
							<Button variant="success" size="sm"
								onclick={async () => {
									remixDownloadStatus[rkey] = 'downloading';
									try {
										await fetch('/api/download/trigger', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ artist: remix.artist, track: remix.name, source: 'remix' }) });
										remixDownloadStatus[rkey] = 'done';
										addToast(`Downloading ${remix.name}`, 'success');
									} catch (e) { remixDownloadStatus[rkey] = 'failed'; addToast(`Couldn't start the download: ${e?.message || 'no answer from the server'}`, 'error'); }
								}}>
								<Download class="w-3 h-3" /> Download
							</Button>
						{/if}
					</div>
				{/each}
			</div>
		{:else}
			<p class="text-[var(--text-muted)] text-center py-8 text-sm">No remixes found.</p>
		{/if}
	{/snippet}
	{#snippet footer()}
		<span class="text-xs text-[var(--text-muted)]">
			{remixes.length} remixes found, {remixes.filter(r => r.in_library).length} in library
		</span>
	{/snippet}
</Modal>

<Modal bind:open={() => showUpgrade, (v) => { if (!v) closeOverlay('upgrade'); }} title="Find upgrade">
	{#snippet children()}
		{#if upgradeTrack}
			<div class="flex items-center gap-3 mb-4 p-3 rounded-lg bg-[var(--surface-base)]">
				<div class="relative w-12 h-12 rounded bg-[var(--surface-container)] overflow-hidden flex-shrink-0">
					<div class="flex items-center justify-center w-full h-full"><Music class="w-5 h-5 text-[var(--text-disabled)]" /></div>
					{#if coverUrl(upgradeTrack.cover_art || upgradeTrack.id)}
						<img src={coverUrl(upgradeTrack.cover_art || upgradeTrack.id)} alt="" class="absolute inset-0 w-full h-full object-cover"
							onerror={(e) => { e.currentTarget.style.display = 'none'; }} />
					{/if}
				</div>
				<div class="flex-1 min-w-0">
					<p class="text-sm font-medium text-[var(--text-primary)] truncate">{upgradeTrack.title}</p>
					<p class="text-xs text-[var(--text-muted)]">{upgradeTrack.artist_name || upgradeTrack.artist || 'Unknown'}</p>
				</div>
				<div class="flex items-center gap-2 flex-shrink-0">
					{#if upgradeTrack.format}
						<Badge variant={upgradeTrack.format === 'flac' ? 'success' : upgradeTrack.format === 'mp3' ? 'warning' : 'default'}>{upgradeTrack.format?.toUpperCase()}</Badge>
					{/if}
					{#if upgradeTrack.bitrate}
						<span class="text-xs text-[var(--text-muted)]">{Math.round(upgradeTrack.bitrate / 1000)}k</span>
					{/if}
				</div>
			</div>
		{/if}
		{#if upgradeSearching}
			<div class="flex items-center justify-center gap-2 py-8">
				<Loader2 class="w-5 h-5 animate-spin text-[var(--text-muted)]" />
				<span class="text-sm text-[var(--text-muted)]">Searching Soulseek</span>
			</div>
		{:else if upgradeSearchDone && upgradeResults.length}
			<div class="flex items-center justify-between mb-3">
				<span class="text-xs text-[var(--text-muted)]">{upgradeResults.length} sources found</span>
				<Button variant="success" size="sm" onclick={autoDownloadUpgrade}>
					<Download class="w-3.5 h-3.5" /> Download the best
				</Button>
			</div>
			<div class="space-y-1 max-h-80 overflow-y-auto">
				{#each upgradeResults as result}
					{@const key = result.username + result.filename}
					{@const ext = result.filename?.split('.').pop()?.toUpperCase() || '?'}
					{@const st = upgradeStatuses[key]}
					<div class="flex items-center gap-3 px-3 py-2 rounded hover:bg-[var(--surface-container-high)] transition-colors group">
						<div class="flex-1 min-w-0">
							<p class="text-sm text-[var(--text-primary)] truncate" title={result.filename}>{result.filename?.split(/[/\\]/).pop()}</p>
							<p class="text-xs text-[var(--text-muted)]">
								{result.username}
								{#if result.bit_rate}, {Math.round(result.bit_rate / 1000)} kbps{/if}{#if result.file_size}, {formatSize(result.file_size)}{/if}{#if result.queue_length !== undefined}, {result.queue_length} in their queue{/if}
							</p>
						</div>
						<Badge variant={ext === 'FLAC' ? 'success' : ext === 'MP3' ? 'warning' : 'default'}>{ext}</Badge>
						{#if st?.status === 'downloading'}
							<Badge variant="info"><Loader2 class="w-3 h-3 animate-spin inline" /></Badge>
						{:else if st?.status === 'done'}
							<Badge variant="success"><Check class="w-3 h-3 inline" /></Badge>
						{:else if st?.status === 'failed'}
							<Button variant="danger" size="sm" onclick={() => downloadUpgrade(result)} aria-label="Try this download again" title="Try again">
								<RotateCcw class="w-3 h-3" />
							</Button>
						{:else}
							<Button variant="ghost" size="sm" onclick={() => downloadUpgrade(result)} aria-label="Download this file" title="Download">
								<Download class="w-3.5 h-3.5" />
							</Button>
						{/if}
					</div>
				{/each}
			</div>
		{:else if upgradeSearchDone}
			<EmptyState title="No sources found" description="No Soulseek users are sharing this track right now.">
				{#snippet icon()}<Download class="w-12 h-12" />{/snippet}
			</EmptyState>
		{/if}
	{/snippet}
	{#snippet footer()}
		<div class="flex items-center justify-between w-full">
			<span class="text-xs text-[var(--text-muted)]">
				{#if upgradeSearchDone}{upgradeResults.length} results{/if}
			</span>
			{#if upgradeSearchDone}
				<Button variant="ghost" size="sm" onclick={() => searchUpgrade(upgradeTrack)}>
					<RotateCcw class="w-3 h-3" /> Search again
				</Button>
			{/if}
		</div>
	{/snippet}
</Modal>

<style>
	/* Toolbar inside the Library section: tabs, search, then view controls. Phone first. */
	.tb { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
	.seg { display: flex; flex: 1 1 100%; gap: 4px; padding: 3px; border-radius: 12px; background: var(--surface-2); border: 1px solid var(--grid); }
	.seg button {
		flex: 1 1 0; display: inline-flex; align-items: center; justify-content: center; gap: 6px; min-height: 44px; padding: 0 12px;
		border-radius: 9px; font-size: 14px; font-weight: 600; color: var(--muted); white-space: nowrap;
		transition: background-color 150ms, color 150ms;
	}
	.seg button:hover { color: var(--ink); }
	.seg button.on { background: color-mix(in srgb, var(--src) 58%, #000); color: #fff; }
	.srch {
		flex: 1 1 100%; display: flex; align-items: center; gap: 8px; min-height: 44px; padding: 0 12px; border-radius: 10px;
		background: var(--surface-2); border: 1px solid var(--control-edge, var(--grid)); color: var(--muted); cursor: text;
	}
	.srch:focus-within { border-color: var(--s1); }
	.srch input { flex: 1; min-width: 0; background: transparent; border: 0; outline: none; font-size: 16px; color: var(--ink-2); }
	.srch input::placeholder { color: var(--muted); }
	.ctrls { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; flex: 1 1 100%; }
	.ctl {
		display: inline-flex; align-items: center; justify-content: center; gap: 6px; min-height: 44px; min-width: 44px; padding: 0 12px;
		border-radius: 10px; background: var(--surface-2); border: 1px solid var(--grid); color: var(--ink-2);
		font-size: 14px; font-weight: 600; white-space: nowrap; transition: background-color 150ms, color 150ms;
	}
	.ctl:hover { background: var(--grid); color: var(--ink); }
	.ctl.icon { padding: 0; }
	.ctl.on { background: var(--grid); color: var(--ink); }
	.ctl.crit { color: var(--crit-ink, #f0a080); border-color: color-mix(in srgb, var(--crit, #d03b3b) 50%, var(--grid)); background: color-mix(in srgb, var(--crit, #d03b3b) 16%, var(--surface-2)); }
	.sel { font-size: 16px; font-weight: 500; padding: 0 10px; }
	.vt { display: inline-flex; padding: 2px; gap: 2px; border-radius: 10px; background: var(--surface-2); border: 1px solid var(--grid); }
	.vt button { width: 44px; height: 40px; display: grid; place-items: center; border-radius: 8px; color: var(--muted); transition: background-color 150ms, color 150ms; }
	.vt button:hover { color: var(--ink); }
	.vt button.on { background: var(--grid); color: var(--ink); }

	.chips { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 10px; }
	.chip {
		display: inline-flex; align-items: center; gap: 6px; padding-left: 10px; border-radius: 10px; font-size: 13px; font-weight: 500;
		background: var(--surface-2); border: 1px solid var(--grid); color: var(--ink-2); max-width: 100%;
	}
	.chip.crit { color: var(--crit-ink, #f0a080); border-color: color-mix(in srgb, var(--crit, #d03b3b) 45%, var(--grid)); }
	.chip button { width: 44px; height: 44px; display: grid; place-items: center; color: var(--muted); border-radius: 10px; flex: 0 0 auto; }
	.chip button:hover { color: var(--ink); }

	.selbar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-top: 10px; }

	/* The list or grid sits under the toolbar, inside the same section. */
	.body { margin-top: 14px; }
	/* Phone track rows: tight gaps so title, favorite and menu share one line at 412 px. */
	.mrow { gap: 8px; }
	.mrow.sel-on { background: color-mix(in srgb, var(--s1) 12%, transparent); border-radius: 10px; }
	.mrow.hl { background: color-mix(in srgb, var(--s1) 10%, transparent); border-radius: 10px; box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--s1) 50%, transparent); }

	@media (min-width: 768px) {
		.seg { flex: 0 0 auto; }
		.seg button { min-height: 34px; font-size: 13px; }
		.srch { flex: 1 1 200px; min-height: 38px; max-width: 320px; margin-left: auto; }
		.srch input { font-size: 14px; }
		.ctrls { flex: 0 0 auto; }
		.ctl { min-height: 38px; min-width: 38px; font-size: 13px; }
		.sel { font-size: 13px; }
		.vt button { width: 34px; height: 32px; }
		.chip button { width: 30px; height: 30px; }
	}

	/* Sortable table headers: a real button, so they work from the keyboard. */
	.sorth {
		display: inline-flex; align-items: center; gap: 4px; min-height: 32px; padding: 0 4px; margin: 0 -4px; border-radius: 6px;
		color: inherit; font: inherit; white-space: nowrap;
	}
	.sorth:hover, .sorth.on { color: var(--ink); }

	/* Small icon buttons (favorite, more): 44 px on phones, compact on desktop. */
	.lib :global(.ib) {
		flex: 0 0 auto; width: 44px; height: 44px; display: inline-grid; place-items: center; border-radius: 10px;
		transition: color 150ms, background-color 150ms;
	}
	.lib :global(.ib:hover) { background: var(--surface-2); }
	@media (min-width: 768px) {
		.lib :global(.ib) { width: 30px; height: 30px; border-radius: 6px; }
	}

	/* Play hint on covers: shown on hover, on keyboard focus, and always on touch screens. */
	.playshade { background: transparent; transition: background-color 150ms; }
	.playhint { opacity: 0; transform: scale(0.9); transition: opacity 150ms, transform 150ms; }
	.group:hover .playshade, .cover:focus-visible .playshade { background: rgb(0 0 0 / 0.45); }
	.group:hover .playhint, .cover:focus-visible .playhint { opacity: 1; transform: scale(1); }
	@media (hover: none) {
		.playshade { background: transparent !important; }
		.playhint { opacity: 0.92; transform: scale(0.82); }
	}

	/* Row menu items: 44 px tall on phones. */
	@media (max-width: 767px) {
		.tmenu .mi { min-height: 44px; font-size: 15px; }
	}
</style>
