<script>
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { api } from '$lib/api.js';
	import FormatBadge from '../../components/ui/FormatBadge.svelte';
	import { addToast, playTrack as storePlayTrack } from '$lib/stores.js';
	import { formatSize, formatRelativeTime, formatDateTime } from '$lib/utils.js';
	import {
		Copy, Play, Search, Download, Trash2, Check, Loader2, Filter,
		ChevronDown, ChevronUp, Heart, Music, AlertTriangle, HardDrive, Clock,
		ChevronsDown, ChevronsUp, Zap, ArrowDownUp, Layers, Star, Sparkles
	} from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import Modal from '../../components/ui/Modal.svelte';
	import StarRating from '../../components/ui/StarRating.svelte';
	import FilterPills from '../../components/ui/FilterPills.svelte';
	import Toolbar from '../../components/ui/Toolbar.svelte';

	let loading = $state(true);
	let data = $state(null);
	let selected = $state(new Set());
	let executing = $state(false);
	let expandedGroups = $state(new Set());
	let confirmModal = $state(null); // null | 'db' | 'files' | 'auto-db' | 'auto-files'
	let sortBy = $state('space');
	let filterBy = $state('all');
	let searchQuery = $state('');

	function qualityPercent(score, maxScore) {
		if (!maxScore) return 0;
		return Math.min(100, Math.round((score / maxScore) * 100));
	}

	function qualityBarColor(pct) {
		if (pct >= 80) return 'bg-emerald-500';
		if (pct >= 60) return 'bg-amber-500';
		if (pct >= 40) return 'bg-orange-500';
		return 'bg-red-500';
	}

	async function loadDuplicates() {
		loading = true;
		try {
			data = await api.getDuplicates();
			// Nothing selected on load: pre-selecting every non-best copy left "Delete Files"
			// one click (and one confirm) from removing hundreds of files. "Select inferior"
			// in the toolbar does the same thing on purpose.
			selected = new Set();
			// Collapsed by default — large libraries have hundreds of groups; the
			// user expands individual groups or uses "Expand" in the toolbar.
			expandedGroups = new Set();
		} catch (e) {
			addToast(`Couldn't load the duplicates: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			loading = false;
		}
	}

	function toggleGroup(idx) {
		const s = new Set(expandedGroups);
		s.has(idx) ? s.delete(idx) : s.add(idx);
		expandedGroups = s;
	}

	function expandAll() {
		expandedGroups = new Set(displayGroups.map((_, i) => i));
	}

	function collapseAll() {
		expandedGroups = new Set();
	}

	function toggleTrack(id) {
		const s = new Set(selected);
		s.has(id) ? s.delete(id) : s.add(id);
		selected = s;
	}

	function selectAllInferior() {
		selected = new Set(
			displayGroups.flatMap(g => g.tracks.filter(t => !t.is_best && !t.is_favorite).map(t => t.id))
		);
	}

	function deselectAll() {
		selected = new Set();
	}

	function autoResolve() {
		// Only the groups on screen: with a filter or search on, the rest must not be touched.
		const ids = displayGroups.flatMap(g =>
			g.tracks.filter(t => !t.is_best && !t.is_favorite).map(t => t.id)
		);
		if (!ids.length) { addToast('Nothing to remove in the groups shown', 'info'); return; }
		selected = new Set(ids);
		confirmModal = 'auto';
	}

	let aiResolveLoading = $state(false);
	let aiReviewOpen = $state(false);
	let aiReviewItems = $state([]);
	let aiAccepted = $state(new Set());
	let aiReviewNote = $state('');

	async function aiResolve() {
		aiResolveLoading = true;
		try {
			const res = await api.aiResolveDuplicates();
			if (res.error) { addToast(res.error, 'error'); return; }
			const recs = res.recommendations || [];
			if (!recs.length) { addToast('AI had no suggestions', 'info'); return; }
			// Correlate each recommendation back to its group's tracks (with real titles)
			const byTrack = new Map();
			for (const g of (data?.groups || [])) for (const t of g.tracks) byTrack.set(t.id, t);
			// "Possible different version" detection — precise, so it doesn't flag benign
			// dupes (apostrophe curls, "(2)" collision suffixes, feat. credits). Flag only
			// when the base song differs, or a removed copy carries a version keyword the
			// kept copy lacks (remix/live/acoustic/…).
			const VERSION_RE = /\b(remix|live|acoustic|instrumental|edit|version|mix|remaster|remastered|demo|extended|radio|unplugged|reprise|cover|karaoke|slowed|sped)\b/g;
			const baseTitle = (s) => (s || '').toLowerCase()
				.replace(/[’']/g, "'")
				.replace(/\s*\(\d+\)\s*$/, '')
				.replace(/\s*(feat\.?|ft\.?|featuring)\b.*$/, '')
				.replace(/[\[(].*?[\])]/g, ' ')
				.replace(/[^a-z0-9\s]/g, '')
				.replace(/\s+/g, ' ').trim();
			const versionTokens = (s) => new Set((s || '').toLowerCase().match(VERSION_RE) || []);
			const isVersionDiff = (keep, t) => {
				if (!keep) return true;
				if (baseTitle(t.title) !== baseTitle(keep.title)) return true;
				const kt = versionTokens(keep.title), rt = versionTokens(t.title);
				for (const tok of rt) if (!kt.has(tok)) return true;
				return false;
			};
			const items = [];
			for (const r of recs) {
				const removeTracks = (r.remove_ids || []).map((id) => byTrack.get(id)).filter(Boolean);
				if (!removeTracks.length) continue;
				const keepTrack = byTrack.get(r.keep_id) || null;
				const versionMismatch = removeTracks.some((t) => isVersionDiff(keepTrack, t));
				items.push({ reason: r.reason || '', keepTrack, removeTracks, versionMismatch });
			}
			if (!items.length) { addToast('AI found no duplicates to remove', 'info'); return; }
			aiReviewItems = items;
			// Default: accept clean same-title groups; leave possible-versions unchecked (opt-in)
			aiAccepted = new Set(items.map((it, i) => (it.versionMismatch ? -1 : i)).filter((i) => i >= 0));
			aiReviewNote = res.note || '';
			aiReviewOpen = true;
		} catch (e) { addToast(`Couldn't get AI suggestions: ${e.message || 'no answer from the server'}`, 'error'); }
		finally { aiResolveLoading = false; }
	}

	function toggleAiItem(i) {
		const s = new Set(aiAccepted);
		s.has(i) ? s.delete(i) : s.add(i);
		aiAccepted = s;
	}

	let aiReviewRemoveCount = $derived(
		aiReviewItems.reduce((n, it, i) => n + (aiAccepted.has(i) ? it.removeTracks.length : 0), 0)
	);

	function applyAiReview() {
		const ids = new Set();
		aiReviewItems.forEach((it, i) => { if (aiAccepted.has(i)) it.removeTracks.forEach((t) => ids.add(t.id)); });
		selected = ids;
		aiReviewOpen = false;
		addToast(`Selected ${ids.size} track${ids.size !== 1 ? 's' : ''}`, 'success');
	}

	function findUpgrade(track) {
		goto(`/downloads?artist=${encodeURIComponent(track.artist)}&track=${encodeURIComponent(track.title)}`);
	}

	function playTrack(track) {
		storePlayTrack({
			id: track.id,
			title: track.title,
			artist: track.artist,
			album: track.album,
			album_id: track.album_id,
		});
	}

	async function executeRemoval(deleteFiles = false) {
		const removeIds = [...selected];
		if (!removeIds.length) return;
		executing = true;
		try {
			const result = await api.removeDuplicates(removeIds, deleteFiles);
			if (result.files_failed) addToast(`${result.files_failed} file${result.files_failed !== 1 ? 's' : ''} couldn't be deleted from disk`, 'error');
			addToast(
				`Removed ${result.removed} duplicate${result.removed !== 1 ? 's' : ''}${deleteFiles ? `, deleted ${result.files_deleted} file${result.files_deleted !== 1 ? 's' : ''}` : ''}`,
				'success'
			);
			confirmModal = null;
			await loadDuplicates();
		} catch (e) {
			addToast(`Couldn't remove the duplicates: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			executing = false;
		}
	}

	// --- Computed stats ---
	let stats = $derived.by(() => {
		const groups = data?.groups || [];
		if (!groups.length) return null;
		const formatMismatches = groups.filter(g => g.best_format !== g.worst_format).length;
		const largestGroup = Math.max(...groups.map(g => g.count));
		// Groups, extra files and reclaimable space are in the page subtitle; the rest of the
		// old number strip lives in the filter chips and the section aside (DESIGN.md rule 5).
		return {
			totalGroups: groups.length,
			formatMismatches,
			sameFormat: groups.length - formatMismatches,
			withFavorites: groups.filter(g => g.tracks.some(t => t.is_favorite)).length,
			largestGroup,
		};
	});

	// --- Sort + Filter ---
	function sortGroups(groups, sort) {
		const sorted = [...groups];
		switch (sort) {
			case 'space':
				sorted.sort((a, b) => {
					const aSpace = a.tracks.filter(t => !t.is_best).reduce((s, t) => s + (t.file_size || 0), 0);
					const bSpace = b.tracks.filter(t => !t.is_best).reduce((s, t) => s + (t.file_size || 0), 0);
					return bSpace - aSpace;
				});
				break;
			case 'copies':
				sorted.sort((a, b) => b.count - a.count);
				break;
			case 'gap':
				sorted.sort((a, b) => {
					const aGap = (a.tracks[0]?.quality_score || 0) - (a.tracks[a.tracks.length - 1]?.quality_score || 0);
					const bGap = (b.tracks[0]?.quality_score || 0) - (b.tracks[b.tracks.length - 1]?.quality_score || 0);
					return bGap - aGap;
				});
				break;
			case 'artist':
				sorted.sort((a, b) => a.artist.localeCompare(b.artist));
				break;
			case 'recent':
				sorted.sort((a, b) => {
					const aMax = Math.max(...a.tracks.map(t => t.created_at ? new Date(t.created_at).getTime() : 0));
					const bMax = Math.max(...b.tracks.map(t => t.created_at ? new Date(t.created_at).getTime() : 0));
					return bMax - aMax;
				});
				break;
		}
		return sorted;
	}

	function filterGroups(groups, filter) {
		switch (filter) {
			case 'format_mismatch':
				return groups.filter(g => g.best_format !== g.worst_format);
			case 'same_format':
				return groups.filter(g => g.best_format === g.worst_format);
			case 'has_favorites':
				return groups.filter(g => g.tracks.some(t => t.is_favorite));
			default:
				return groups;
		}
	}

	let displayGroups = $derived.by(() => {
		let groups = data?.groups || [];
		if (searchQuery.trim()) {
			const q = searchQuery.trim().toLowerCase();
			groups = groups.filter(g =>
				g.artist.toLowerCase().includes(q) || g.title.toLowerCase().includes(q)
			);
		}
		groups = filterGroups(groups, filterBy);
		groups = sortGroups(groups, sortBy);
		return groups;
	});

	let maxQuality = $derived(
		data?.groups
			? Math.max(...data.groups.flatMap(g => g.tracks.map(t => t.quality_score || 0)), 1)
			: 1
	);

	// Count selected favorites for warning
	let selectedFavCount = $derived.by(() => {
		if (!data?.groups) return 0;
		const allTracks = data.groups.flatMap(g => g.tracks);
		return allTracks.filter(t => selected.has(t.id) && t.is_favorite).length;
	});

	// Selected earlier, then hidden by the filter or search: still removed, so say so.
	let selectedHiddenCount = $derived.by(() => {
		const shown = new Set(displayGroups.flatMap(g => g.tracks.map(t => t.id)));
		return [...selected].filter(id => !shown.has(id)).length;
	});

	let selectedTotalSize = $derived.by(() => {
		if (!data?.groups) return 0;
		const allTracks = data.groups.flatMap(g => g.tracks);
		return allTracks.filter(t => selected.has(t.id)).reduce((s, t) => s + (t.file_size || 0), 0);
	});

	onMount(loadDuplicates);
</script>

<div class="page-w">
	<PageHeader title="Duplicates" icon={Copy} color="var(--color-duplicates)"
		subtitle={data ? `${data.total_groups} group${data.total_groups !== 1 ? 's' : ''} with ${data.total_duplicates} extra file${data.total_duplicates !== 1 ? 's' : ''}; ${formatSize(data.reclaimable_bytes)} could be freed.` : ''} />

	{#if loading}
		<div class="space-y-4 mt-4">
			<Skeleton class="h-40 rounded-lg" />
			<Skeleton class="h-40 rounded-lg" />
			<Skeleton class="h-40 rounded-lg" />
		</div>
	{:else if !data?.groups?.length}
		<div class="mt-8">
			<EmptyState title="No duplicates" description="Your library has no duplicate tracks.">
				{#snippet icon()}<Check class="w-12 h-12" />{/snippet}
			</EmptyState>
		</div>
	{:else}
		<Section source="lib" icon={Copy} title="Duplicate groups" class="mt-4"
			aside={stats ? `Largest group: ${stats.largestGroup} copies` : ''}>
		<!-- Still sticky, painted in the section's surface so it doesn't band across the card. -->
		<Toolbar class="!mt-0 !bg-[var(--surface)]">
			{#snippet row1Left()}
				<FilterPills
					options={[
						{ value: 'all', label: 'All', color: 'duplicates', count: stats?.totalGroups },
						{ value: 'format_mismatch', label: 'Format mismatch', color: 'duplicates', count: stats?.formatMismatches },
						{ value: 'same_format', label: 'Same format', color: 'duplicates', count: stats?.sameFormat },
						{ value: 'has_favorites', label: 'Has favorites', color: 'duplicates', count: stats?.withFavorites },
					]}
					value={filterBy}
					onchange={(v) => filterBy = v}
					variant="outline"
				/>
			{/snippet}
			{#snippet row1Right()}
				<div class="relative flex-1 sm:flex-none">
					<Search class="w-3.5 h-3.5 absolute left-2.5 top-1/2 -translate-y-1/2 text-[var(--text-muted)]" />
					<input type="text" bind:value={searchQuery} placeholder="Search..." aria-label="Search duplicates"
						class="pl-8 pr-3 py-1.5 text-xs rounded-md bg-[var(--surface-lowest)] text-[var(--text-primary)] placeholder:text-[var(--text-disabled)] w-full sm:w-36 focus:outline-none focus:ring-2 focus:ring-[var(--color-primary)]/20" />
				</div>
				<select bind:value={sortBy} aria-label="Sort groups"
					class="text-xs rounded-md bg-[var(--surface-lowest)] text-[var(--text-secondary)] px-2 py-1.5 focus:outline-none focus:ring-2 focus:ring-[var(--color-primary)]/20">
					<option value="space">Space to free</option>
					<option value="copies">Most copies</option>
					<option value="gap">Quality gap</option>
					<option value="artist">Artist A-Z</option>
					<option value="recent">Recently added</option>
				</select>
			{/snippet}
			{#snippet row2Left()}
				<span class="text-xs text-[var(--ink-2)] tabular-nums font-medium mr-1">{selected.size} selected{selectedHiddenCount ? ` (${selectedHiddenCount} not shown)` : ''}</span>
				<button onclick={selectAllInferior} class="px-2.5 py-1 rounded-md text-xs font-medium bg-[var(--color-accent)]/15 text-[var(--color-accent-light)] hover:bg-[var(--color-accent)]/25 transition-colors whitespace-nowrap">Select lower-quality copies</button>
				<button onclick={deselectAll} class="px-2.5 py-1 rounded-md text-xs text-[var(--text-muted)] hover:text-[var(--text-primary)] bg-[var(--surface-container-high)] hover:bg-[var(--surface-container-highest)] transition-colors whitespace-nowrap">Deselect</button>
				<button onclick={expandAll} class="px-2.5 py-1 rounded-md text-xs text-[var(--text-secondary)] hover:text-[var(--text-primary)] bg-[var(--surface-container-high)] hover:bg-[var(--surface-container-highest)] transition-colors flex items-center gap-1 whitespace-nowrap">
					<ChevronsDown class="w-3 h-3" /> Expand
				</button>
				<button onclick={collapseAll} class="px-2.5 py-1 rounded-md text-xs text-[var(--text-secondary)] hover:text-[var(--text-primary)] bg-[var(--surface-container-high)] hover:bg-[var(--surface-container-highest)] transition-colors flex items-center gap-1 whitespace-nowrap">
					<ChevronsUp class="w-3 h-3" /> Collapse
				</button>
			{/snippet}
			{#snippet row2Right()}
				<Button variant="secondary" size="sm" loading={aiResolveLoading} onclick={aiResolve}>
					<Sparkles class="w-3.5 h-3.5 mr-1 text-amber-400" /> Ask AI
				</Button>
				<Button variant="primary" size="sm" onclick={autoResolve}>
					<Zap class="w-3.5 h-3.5 mr-1" /> Select all but the best
				</Button>
				{#if selected.size > 0}
					<Button variant="warning" size="sm" onclick={() => confirmModal = 'db'}>
						<Trash2 class="w-3.5 h-3.5 mr-1" /> Remove
					</Button>
					<Button variant="danger" size="sm" onclick={() => confirmModal = 'files'}>
						<Trash2 class="w-3.5 h-3.5 mr-1" /> Delete files
					</Button>
				{/if}
			{/snippet}
		</Toolbar>

		<!-- Results count -->
		{#if displayGroups.length !== (data?.groups?.length || 0)}
			<p class="text-xs text-[var(--muted)] tabular-nums mb-2">Showing {displayGroups.length} of {data.groups.length} groups</p>
		{/if}

		<!-- Duplicate groups -->
		<div>
			{#each displayGroups as group, gi}
				<div class="dgroup">
					<!-- Group header -->
					<button onclick={() => toggleGroup(gi)}
						class="w-full flex items-center gap-3 px-2 py-3 rounded-lg hover:bg-[var(--surface-2)] transition-colors text-left">
						<!-- The music icon sits under the cover, so a cover that fails to load leaves
						     the icon, not an empty black square. -->
						<div class="relative w-12 h-12 rounded-lg overflow-hidden bg-[var(--surface-2)] flex items-center justify-center flex-shrink-0">
							<Music class="w-6 h-6 text-[var(--muted)]" />
							{#if group.tracks[0]?.album_id}
								<img src="/rest/getCoverArt?id={group.tracks[0].album_id}&size=56" alt=""
									class="absolute inset-0 w-full h-full object-cover"
									onerror={(e) => e.target.style.display='none'} />
							{/if}
						</div>
						<div class="flex-1 min-w-0">
							<p class="text-[15px] font-semibold text-[var(--ink)] truncate">{group.artist} — {group.title}</p>
							<p class="text-xs sm:text-sm text-[var(--muted)] tabular-nums mt-0.5">
								{group.count} copies
								{#if group.best_format && group.worst_format && group.best_format !== group.worst_format}
									<span class="text-[var(--muted)]">,</span>
									<span class="tabular-nums text-xs">
										<span class="text-emerald-400 font-medium">{group.best_format.toUpperCase()}{group.best_bitrate ? ` ${Math.round(group.best_bitrate / 1000)}k` : ''}</span>
										<span class="text-[var(--muted)] mx-1">vs</span>
										<span class="text-red-400 font-medium">{group.worst_format.toUpperCase()}{group.worst_bitrate ? ` ${Math.round(group.worst_bitrate / 1000)}k` : ''}</span>
									</span>
								{:else if group.best_bitrate && group.worst_bitrate && group.best_bitrate > group.worst_bitrate * 2}
									<span class="text-[var(--muted)]">,</span>
									<span class="tabular-nums text-xs">
										<span class="text-emerald-400 font-medium">{Math.round(group.best_bitrate / 1000)}k</span>
										<span class="text-[var(--muted)] mx-1">vs</span>
										<span class="text-red-400 font-medium">{Math.round(group.worst_bitrate / 1000)}k</span>
									</span>
								{/if}
							</p>
						</div>
						<!-- "N versions" is plain; the warning icon marks only groups whose copies differ in format. -->
						<span class="hidden sm:inline-flex items-center gap-1 text-xs text-[var(--muted)] tabular-nums whitespace-nowrap flex-shrink-0">
							{#if group.best_format && group.worst_format && group.best_format !== group.worst_format}
								<AlertTriangle class="w-3.5 h-3.5 text-[var(--warn-ink)]" aria-label="Copies differ in format" />
							{/if}
							{group.count} versions
						</span>
						{#if expandedGroups.has(gi)}
							<ChevronUp class="w-5 h-5 text-[var(--muted)] flex-shrink-0" />
						{:else}
							<ChevronDown class="w-5 h-5 text-[var(--muted)] flex-shrink-0" />
						{/if}
					</button>

					<!-- Expanded track list -->
					{#if expandedGroups.has(gi)}
						<div>
							{#each group.tracks as track}
								{@const qpct = qualityPercent(track.quality_score, maxQuality)}
								<div class="px-2 py-3 rounded-lg transition-colors
									{track.is_best ? 'bg-emerald-500/5' : selected.has(track.id) ? (track.is_favorite ? 'bg-amber-500/5 border-l-2 border-l-amber-500' : 'bg-red-500/5') : 'hover:bg-[var(--surface-container-high)]'}">

									<!-- Row 1: Main info -->
									<div class="flex items-center gap-2 sm:gap-3 flex-wrap sm:flex-nowrap">
										<!-- Checkbox / BEST badge -->
										<div class="w-11 sm:w-14 flex-shrink-0 flex justify-center">
											{#if track.is_best}
												<!-- A state is an icon and a word, not a pill (rule 1). -->
												<span class="inline-flex items-center gap-0.5 text-xs font-semibold text-[var(--good)]"><Check class="w-3 h-3" />Best</span>
											{:else}
												<input type="checkbox" checked={selected.has(track.id)}
													onchange={() => toggleTrack(track.id)} aria-label="Select {track.title}"
													class="w-4.5 h-4.5 rounded accent-red-500 cursor-pointer" />
											{/if}
										</div>

										<!-- Cover art -->
										<div class="relative w-10 h-10 sm:w-11 sm:h-11 rounded overflow-hidden bg-[var(--surface-2)] flex items-center justify-center flex-shrink-0">
											<Music class="w-5 h-5 text-[var(--muted)]" />
											{#if track.album_id}
												<img src="/rest/getCoverArt?id={track.album_id}&size=44" alt=""
													class="absolute inset-0 w-full h-full object-cover"
													onerror={(e) => e.target.style.display='none'} />
											{/if}
										</div>

										<!-- Title + Album -->
										<div class="flex-1 min-w-0">
											<p class="text-sm font-medium text-[var(--ink)] truncate">{track.title}</p>
											{#if track.album}
												<p class="text-xs text-[var(--muted)] truncate">{track.album}</p>
											{/if}
										</div>

										<FormatBadge format={track.format} class="flex-shrink-0 px-2.5 py-1" />

										<!-- Bitrate -->
										<div class="text-right flex-shrink-0 min-w-[50px] hidden sm:block">
											{#if track.bitrate}
												<p class="text-sm text-[var(--ink-2)] tabular-nums">{Math.round(track.bitrate / 1000)}k</p>
											{:else}
												<p class="text-sm text-[var(--muted)]">—</p>
											{/if}
										</div>

										<!-- File size -->
										<div class="flex-shrink-0 min-w-[50px] text-right hidden sm:block">
											<p class="text-sm text-[var(--ink-2)] tabular-nums">
												{track.file_size ? formatSize(track.file_size) : '—'}
											</p>
										</div>

										<!-- Quality bar -->
										<div class="flex items-center gap-2 flex-shrink-0 hidden md:flex min-w-[100px]">
											<div class="w-16 h-2 bg-[var(--surface-2)] rounded-full overflow-hidden">
												<div class="h-full rounded-full transition-[width] {qualityBarColor(qpct)}" style="width: {qpct}%"></div>
											</div>
											<span class="text-xs text-[var(--muted)] tabular-nums w-6 text-right">{track.quality_score}</span>
										</div>

										<!-- Actions -->
										<div class="flex items-center gap-0.5 flex-shrink-0">
											<button onclick={() => playTrack(track)} class="p-2 min-w-[44px] min-h-[44px] sm:p-1.5 sm:min-w-0 sm:min-h-0 flex items-center justify-center hover:bg-white/10 rounded transition-colors" title="Play" aria-label="Play {track.title}">
												<Play class="w-4 h-4 text-[var(--text-secondary)]" />
											</button>
											<button onclick={() => findUpgrade(track)} class="p-2 min-w-[44px] min-h-[44px] sm:p-1.5 sm:min-w-0 sm:min-h-0 flex items-center justify-center hover:bg-white/10 rounded transition-colors" title="Find upgrade on Soulseek" aria-label="Find a better copy of {track.title} on Soulseek">
												<Download class="w-4 h-4 text-[var(--text-secondary)]" />
											</button>
											{#if track.is_favorite}
												<Heart class="w-4 h-4 text-red-400 fill-red-400 ml-1" />
											{/if}
										</div>
									</div>

									<!-- Favorite warning when selected -->
									{#if !track.is_best && track.is_favorite && selected.has(track.id)}
										<div class="flex items-center gap-1.5 mt-1.5 ml-0 sm:ml-[6.75rem] text-xs text-amber-400">
											<AlertTriangle class="w-3 h-3" />
											This track is favorited
										</div>
									{/if}

									<!-- Row 2: Secondary details -->
									<div class="flex items-center gap-4 mt-2 ml-0 sm:ml-[6.75rem] text-xs text-[var(--muted)] overflow-x-auto">
										<!-- File path -->
										<span class="font-code truncate flex-1 min-w-0" title={track.file_path}>
											{track.file_path}
										</span>

										<!-- Technical specs -->
										{#if track.bit_depth && track.sample_rate}
											<span class="flex-shrink-0 tabular-nums">
												{track.bit_depth}bit / {Math.round(track.sample_rate / 1000)}kHz
											</span>
										{/if}

										<!-- Play count -->
										{#if track.play_count > 0}
											<span class="flex items-center gap-1 flex-shrink-0">
												<Play class="w-3 h-3" />
												{track.play_count} play{track.play_count !== 1 ? 's' : ''}
											</span>
										{/if}

										<!-- Rating -->
										{#if track.rating}
											<span class="flex-shrink-0" onclick={(e) => e.stopPropagation()}>
												<StarRating rating={track.rating} size="xs" />
											</span>
										{/if}

										<!-- Added date -->
										{#if track.created_at}
											<span class="flex items-center gap-1 flex-shrink-0" title={formatDateTime(track.created_at)}>
												<Clock class="w-3 h-3" />
												{formatRelativeTime(track.created_at)}
											</span>
										{/if}
									</div>
								</div>
							{/each}
						</div>
					{/if}
				</div>
			{/each}
		</div>
		</Section>
	{/if}
</div>

<!-- Confirmation Modal -->
{#if confirmModal}
	<Modal title={confirmModal === 'auto' ? 'Remove all but the best copies' : 'Remove duplicates'} onclose={() => confirmModal = null}>
		<div class="space-y-3">
			<div class="flex items-start gap-2 p-3 rounded bg-amber-500/10 border border-amber-500/30">
				<AlertTriangle class="w-5 h-5 text-amber-400 flex-shrink-0 mt-0.5" />
				<div>
					{#if confirmModal === 'auto'}
						<p class="text-sm text-[var(--text-primary)]">
							This will remove <span class="font-bold">{selected.size}</span> non-best track{selected.size !== 1 ? 's' : ''} in {displayGroups.length === (data?.groups?.length || 0) ? 'all' : 'the'} {displayGroups.length} group{displayGroups.length !== 1 ? 's' : ''}{displayGroups.length === (data?.groups?.length || 0) ? '' : ' shown'}, keeping the best quality version{selectedFavCount > 0 ? '' : ' and all favorited tracks'}.
						</p>
					{:else}
						<p class="text-sm text-[var(--text-primary)]">
							{confirmModal === 'files'
								? `This will remove ${selected.size} track${selected.size !== 1 ? 's' : ''} from the library and delete their files from disk.`
								: `This will remove ${selected.size} track${selected.size !== 1 ? 's' : ''} from the library. The files stay on disk.`}
						</p>
					{/if}
					{#if selectedHiddenCount > 0}
						<p class="text-xs text-amber-400 mt-1">Includes {selectedHiddenCount} not shown with the current filter</p>
					{/if}
					{#if selectedFavCount > 0}
						<p class="text-xs text-amber-400 mt-1 flex items-center gap-1">
							<Heart class="w-3 h-3 fill-amber-400" />
							Includes {selectedFavCount} favorited track{selectedFavCount !== 1 ? 's' : ''}
						</p>
					{/if}
					<p class="text-xs text-[var(--text-muted)] mt-1">
						Space to reclaim: <span class="tabular-nums text-[var(--ink-2)]">{formatSize(selectedTotalSize)}</span>
					</p>
					<p class="text-xs text-[var(--text-muted)] mt-0.5">This action cannot be undone.</p>
				</div>
			</div>
			<div class="flex justify-end gap-2">
				<Button variant="secondary" size="sm" onclick={() => confirmModal = null}>Cancel</Button>
				{#if confirmModal === 'auto'}
					<Button variant="warning" size="sm" disabled={executing} onclick={() => executeRemoval(false)}>
						{#if executing}<Loader2 class="w-3 h-3 animate-spin mr-1" />{/if}
						Remove from library
					</Button>
					<Button variant="danger" size="sm" disabled={executing} onclick={() => executeRemoval(true)}>
						{#if executing}<Loader2 class="w-3 h-3 animate-spin mr-1" />{/if}
						Remove and delete files
					</Button>
				{:else}
					<Button variant={confirmModal === 'files' ? 'danger' : 'warning'} size="sm"
						disabled={executing}
						onclick={() => executeRemoval(confirmModal === 'files')}>
						{#if executing}<Loader2 class="w-3 h-3 animate-spin mr-1" />{/if}
						{confirmModal === 'files' ? 'Delete files' : 'Remove from library'}
					</Button>
				{/if}
			</div>
		</div>
	</Modal>
{/if}

<!-- AI Suggestions Review -->
{#if aiReviewOpen}
	<Modal title="Review AI suggestions" onclose={() => aiReviewOpen = false}>
		<div class="space-y-3">
			<p class="text-xs text-[var(--text-muted)]">
				Lower-quality copies the AI suggests removing. Groups whose copies have
				<span class="text-amber-400">different titles</span> (possible remix / live / version) are
				<span class="text-amber-400">unchecked by default</span> — tick only true duplicates.
				{#if aiReviewNote}<span class="block mt-1 text-[var(--muted)]">{aiReviewNote} Use Select all but the best for the rest.</span>{/if}
			</p>
			<div class="max-h-[55vh] overflow-y-auto space-y-2 pr-1">
				{#each aiReviewItems as it, i}
					<div class="rounded-lg border p-2.5 transition-colors {aiAccepted.has(i) ? 'border-[var(--color-primary)]/40 bg-[var(--surface-container)]' : 'border-[var(--border-subtle)] ai-off'}">
						<label class="flex items-start gap-2 cursor-pointer">
							<input type="checkbox" checked={aiAccepted.has(i)} onchange={() => toggleAiItem(i)}
								class="mt-1 w-4 h-4 rounded accent-[var(--color-primary)] flex-shrink-0 cursor-pointer" />
							<div class="flex-1 min-w-0">
								<div class="flex items-center gap-2 flex-wrap">
									<span class="text-sm font-medium text-[var(--text-primary)] truncate">{it.keepTrack?.artist || it.removeTracks[0]?.artist}</span>
									{#if it.versionMismatch}
										<span class="text-xs font-semibold text-[var(--warn-ink)] flex items-center gap-1 flex-shrink-0">
											<AlertTriangle class="w-3 h-3" /> Possible different versions
										</span>
									{/if}
								</div>
								{#if it.keepTrack}
									<div class="flex items-center gap-2 mt-1 text-xs">
										<span class="text-emerald-400 font-bold w-14 flex-shrink-0">Keep</span>
										<span class="text-[var(--text-primary)] truncate flex-1">{it.keepTrack.title}</span>
										<span class="tabular-nums text-[var(--muted)] flex-shrink-0">{(it.keepTrack.format || '').toUpperCase()}{#if it.keepTrack.bitrate} {Math.round(it.keepTrack.bitrate / 1000)}k{/if}, {formatSize(it.keepTrack.file_size)}</span>
									</div>
								{/if}
								{#each it.removeTracks as rt}
									<div class="flex items-center gap-2 mt-0.5 text-xs">
										<span class="text-red-400 font-bold w-14 flex-shrink-0">Remove</span>
										<span class="text-[var(--text-secondary)] truncate flex-1">{rt.title}</span>
										<span class="tabular-nums text-[var(--muted)] flex-shrink-0">{(rt.format || '').toUpperCase()}{#if rt.bitrate} {Math.round(rt.bitrate / 1000)}k{/if}, {formatSize(rt.file_size)}</span>
									</div>
								{/each}
								{#if it.reason}
									<p class="text-xs text-[var(--muted)] italic mt-1 truncate">{it.reason}</p>
								{/if}
							</div>
						</label>
					</div>
				{/each}
			</div>
			<div class="flex items-center justify-between pt-1 gap-2">
				<span class="text-xs text-[var(--muted)] tabular-nums">{aiReviewRemoveCount} track{aiReviewRemoveCount !== 1 ? 's' : ''} in {aiAccepted.size} of {aiReviewItems.length} groups</span>
				<div class="flex gap-2">
					<Button variant="secondary" size="sm" onclick={() => aiReviewOpen = false}>Cancel</Button>
					<Button variant="primary" size="sm" disabled={aiReviewRemoveCount === 0} onclick={applyAiReview}>
						Select {aiReviewRemoveCount} for removal
					</Button>
				</div>
			</div>
		</div>
	</Modal>
{/if}

<style>
	/* Groups as rows inside the section, split by a rule. */
	.dgroup { border-top: 1px solid var(--grid); }
	.dgroup:first-child { border-top: 0; }
	/* An unticked AI suggestion greys its text instead of fading with opacity (rule 11). */
	.ai-off :global(span), .ai-off :global(p) { color: var(--muted); }
</style>
