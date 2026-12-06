<script>
	import ScheduleLink from '../../components/ui/ScheduleLink.svelte';
	import { onMount, untrack } from 'svelte';
	import { page } from '$app/state';
	import { replaceState } from '$app/navigation';
	import { api } from '$lib/api.js';
	import { confirmAction, addToast, playTrack as storePlayTrack } from '$lib/stores.js';
	import { formatDuration, formatRelativeTime, inputClass, coverUrl } from '$lib/utils.js';
	import { setParams, openOverlay, closeOverlay } from '$lib/urlstate.js';
	import { ListMusic, Wand2, Plus, Play, Music, ArrowLeft, Trash2, Sparkles, Import, Search, Download, Check, ExternalLink, Globe, Lock, Users, ChevronRight } from 'lucide-svelte';
	import { currentUser } from '$lib/auth.js';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import Pagination from '../../components/ui/Pagination.svelte';

	let playlists = $state([]);
	let loading = $state(true);

	// ---- Views in the URL (DESIGN.md rule 7) ---------------------------------
	// ?pl=<id> opens a playlist (a full view; Back returns to the list), &p=<n> is its page.
	// The create panels (import, AI, smart) open as a history entry: Back closes them.
	let plId = $derived(page.url.searchParams.get('pl'));
	let pageNo = $derived(Math.max(1, parseInt(page.url.searchParams.get('p') || '1', 10) || 1));
	let createPanel = $derived(page.state?.overlay === 'pl-create' ? page.state.create : null);
	let showImport = $derived(createPanel === 'import');
	let showAIGen = $derived(createPanel === 'ai');
	let showGenerator = $derived(createPanel === 'smart');

	function toggleCreate(kind) {
		if (createPanel === kind) closeOverlay('pl-create');
		// Switching from one create panel to another replaces the entry, so one Back closes either.
		else if (createPanel) replaceState('', { ...page.state, overlay: 'pl-create', create: kind });
		else openOverlay('pl-create', { create: kind });
	}
	function closeCreate() {
		closeOverlay('pl-create');
	}

	// Detail view
	let playlistDetail = $state(null);
	let detailLoading = $state(false);
	let detailSeq = 0;
	let deleting = $state(false);
	let trackLimit = $state(25);
	let trackOffset = $derived((pageNo - 1) * trackLimit);
	// True when this page pushed the ?pl= entry, so Back-to-list can step back instead of stacking entries.
	let pushedDetail = false;

	let selectedPlaylist = $derived(
		plId ? (playlists.find((p) => String(p.id) === plId) || (playlistDetail && String(playlistDetail.id) === plId ? playlistDetail : { id: plId, name: '' })) : null
	);

	let genName = $state('');
	let genRule = $state('genre');
	let genValue = $state('');
	let genLimit = $state(50);
	let generating = $state(false);

	// AI generate
	let aiPrompt = $state('');
	let aiName = $state('');
	let aiLimit = $state(30);
	let aiGenerating = $state(false);

	// Import
	let importUrl = $state('');
	let importSearchQuery = $state('');
	let importFetching = $state(false);
	let importSearching = $state(false);
	let importPreview = $state(null);  // fetched playlist data
	let importSearchResults = $state([]);
	let importCreating = $state(false);

	async function fetchExternalPlaylist() {
		if (!importUrl.trim()) return;
		importFetching = true;
		importPreview = null;
		try {
			const data = await api.fetchExternalPlaylist(importUrl.trim());
			if (data.error) { addToast(data.error, 'error'); return; }
			importPreview = data;
		} catch (e) { addToast(`Couldn't fetch the playlist: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { importFetching = false; }
	}

	async function searchExternalPlaylists() {
		if (!importSearchQuery.trim()) return;
		importSearching = true;
		try {
			const data = await api.searchExternalPlaylists(importSearchQuery.trim());
			importSearchResults = data.results || [];
			if (!importSearchResults.length) addToast('No playlists found', 'info');
		} catch (e) { addToast(`Couldn't search for playlists: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { importSearching = false; }
	}

	async function importPlaylist(downloadMissing = false) {
		if (!importPreview) return;
		importCreating = true;
		try {
			const data = await api.importExternalPlaylist(
				importPreview.name,
				importPreview.tracks,
				downloadMissing
			);
			addToast(`Imported "${data.name}": ${data.matched} of ${data.total} tracks found in the library${data.download_jobs ? `, ${data.download_jobs} downloads queued` : ''}`, 'success');
			playlists = await api.getPlaylists();
			importPreview = null;
			importUrl = '';
			closeCreate();
		} catch (e) { addToast(`Couldn't import the playlist: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { importCreating = false; }
	}

	let aiReview = $state(null);
	let aiReviewLoading = $state(false);

	async function reviewImport() {
		if (!importPreview?.tracks?.length) return;
		aiReviewLoading = true;
		try {
			aiReview = await api.aiReviewImport(importPreview.tracks);
		} catch (e) { addToast(`Couldn't review the playlist with AI: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { aiReviewLoading = false; }
	}

	async function previewSearchResult(result) {
		importFetching = true;
		importPreview = null;
		importSearchResults = [];
		try {
			const data = await api.fetchExternalPlaylist(result.id, result.source);
			if (data.error) { addToast(data.error, 'error'); return; }
			importPreview = data;
		} catch (e) { addToast(`Couldn't fetch the playlist: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { importFetching = false; }
	}

	async function aiGeneratePlaylist() {
		if (!aiPrompt.trim()) return;
		aiGenerating = true;
		try {
			const data = await api.aiGeneratePlaylist(aiPrompt.trim(), aiName.trim() || null, aiLimit);
			if (data.error) {
				addToast(data.error, 'error');
			} else {
				addToast(`Created "${data.name}" with ${data.track_count} tracks`, 'success');
				playlists = await api.getPlaylists();
				closeCreate();
				aiPrompt = ''; aiName = '';
			}
		} catch (e) {
			addToast(`Couldn't make the playlist: ${e?.message || 'no answer from the server'}`, 'error');
		} finally {
			aiGenerating = false;
		}
	}

	const ruleOptions = [
		{ value: 'genre', label: 'Genre', needsValue: true, placeholder: 'e.g. Electronic' },
		{ value: 'bpm_range', label: 'BPM range', needsValue: true, placeholder: 'e.g. 120-140' },
		{ value: 'recent', label: 'Recently added', needsValue: false },
		{ value: 'top_played', label: 'Most played', needsValue: false },
		{ value: 'random', label: 'Random mix', needsValue: false },
	];

	let selectedRule = $derived(ruleOptions.find(r => r.value === genRule));

	async function generatePlaylist() {
		if (!genName.trim()) return;
		generating = true;
		try {
			const data = await fetch('/api/playlists/generate', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({
					name: genName.trim(),
					rule: genRule,
					value: genValue || null,
					limit: genLimit,
				})
			}).then(r => r.json());
			if (data.error) {
				addToast(data.error, 'error');
			} else {
				addToast(`Created "${data.name}" with ${data.track_count} tracks`, 'success');
				playlists = await api.getPlaylists();
				closeCreate();
				genName = ''; genValue = '';
			}
		} catch (e) {
			addToast(`Couldn't make the playlist: ${e?.message || 'no answer from the server'}`, 'error');
		} finally {
			generating = false;
		}
	}

	let paginatedTracks = $derived(
		playlistDetail?.tracks?.slice(trackOffset, trackOffset + trackLimit) || []
	);
	let totalTracks = $derived(playlistDetail?.tracks?.length || 0);

	async function loadDetail(id) {
		const seq = ++detailSeq;
		detailLoading = true;
		playlistDetail = null;
		try {
			const d = await fetch(`/api/playlists/${encodeURIComponent(id)}`).then(r => {
				if (!r.ok) throw new Error(r.status === 404 ? 'it no longer exists' : `${r.status}`);
				return r.json();
			});
			if (seq === detailSeq) playlistDetail = d;
		} catch (e) {
			if (seq === detailSeq) addToast(`Couldn't load the playlist: ${e?.message || 'no answer from the server'}`, 'error');
		} finally {
			if (seq === detailSeq) detailLoading = false;
		}
	}

	// The open playlist follows the URL: a row, Back, or a reload on ?pl=.
	$effect(() => {
		const id = plId;
		untrack(() => {
			if (id) loadDetail(id);
			else { detailSeq++; playlistDetail = null; detailLoading = false; pushedDetail = false; }
		});
	});

	function openPlaylist(playlist) {
		pushedDetail = true;
		setParams({ pl: playlist.id, p: null });
	}

	function closeDetail() {
		if (pushedDetail) history.back();
		else setParams({ pl: null, p: null }, { push: false });
	}

	function setTrackPage(offset, limit) {
		if (limit !== trackLimit) trackLimit = limit;
		const p = Math.floor(offset / limit) + 1;
		setParams({ p: p > 1 ? p : null }, { push: false });
	}

	function playTrack(track) {
		const queue = (playlistDetail?.tracks || []).map(t => ({ id: t.id, title: t.title, artist: t.artist }));
		storePlayTrack({ id: track.id, title: track.title, artist: track.artist }, queue);
	}

	function sharedBy(pl) {
		const o = pl?.owner;
		if (!o || (pl.can_edit !== false && o.id === $currentUser?.id)) return null;
		if ($currentUser && o.id === $currentUser.id) return null;
		return o.display_name || o.username || null;
	}
	let canEditDetail = $derived((playlistDetail?.can_edit ?? selectedPlaylist?.can_edit) !== false);
	let isOwnDetail = $derived(!!playlistDetail?.owner && playlistDetail.owner.id === $currentUser?.id);
	let togglingPublic = $state(false);

	async function togglePublic() {
		if (!playlistDetail || togglingPublic) return;
		const next = !playlistDetail.is_public;
		togglingPublic = true;
		try {
			await api.updatePlaylist(selectedPlaylist.id, { is_public: next });
			playlistDetail = { ...playlistDetail, is_public: next };
			playlists = playlists.map(p => p.id === selectedPlaylist.id ? { ...p, is_public: next } : p);
			addToast(next ? 'Playlist is now public' : 'Playlist is now private', 'success');
		} catch (e) { addToast(`Couldn't update the playlist: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { togglingPublic = false; }
	}

	async function deletePlaylist(id) {
		const pl = playlists.find(p => p.id === id) || playlistDetail;
		if (!(await confirmAction({ title: `Delete ${pl?.name ? `"${pl.name}"` : 'this playlist'}?`, body: 'Only the playlist goes; its songs stay in the library.', confirm: 'Delete playlist' }))) return;
		deleting = true;
		try {
			await fetch(`/api/playlists/${id}`, { method: 'DELETE' });
			playlists = playlists.filter(p => p.id !== id);
			closeDetail();
			addToast('Playlist deleted', 'success');
		} catch (e) { addToast(`Couldn't delete the playlist: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { deleting = false; }
	}

	let detailCount = $derived(playlistDetail?.tracks?.length ?? selectedPlaylist?.track_count ?? 0);

	onMount(async () => {
		try {
			playlists = await api.getPlaylists();
		} catch (e) {
			console.error('Failed to load playlists:', e);
		} finally {
			loading = false;
		}
	});
</script>

<div class="pl">
	<PageHeader title="Playlists">
		{#snippet actions()}
			<Button onclick={() => toggleCreate('import')} variant="secondary" size="sm" aria-expanded={showImport}>
				{#if showImport}
					Hide import
				{:else}
					<Import class="w-4 h-4" /> Import
				{/if}
			</Button>
			<Button onclick={() => toggleCreate('ai')} variant="secondary" size="sm" aria-expanded={showAIGen}>
				{#if showAIGen}
					Hide AI
				{:else}
					<Sparkles class="w-4 h-4" /> AI playlist
				{/if}
			</Button>
			<Button onclick={() => toggleCreate('smart')} variant="secondary" size="sm" aria-expanded={showGenerator}>
				{#if showGenerator}
					Hide smart playlist
				{:else}
					<Wand2 class="w-4 h-4" /> Smart playlist
				{/if}
			</Button>
		{/snippet}
	</PageHeader>

	<ScheduleLink tasks={['playlist_weekly_top', 'playlist_weekly_discover', 'playlist_favorites', 'playlist_unfavorites']} anchor="playlists" class="mb-4" />

	<div class="stack">
		{#if showImport}
			<Section source="fm" icon={Import} from="From Spotify, Apple Music or Deezer" title="Import a playlist">
				<!-- URL import -->
				<div class="mb-3">
					<label for="pl-paste-a-spotify-apple-mu" class="flabel">Paste a Spotify, Apple Music or Deezer playlist link</label>
					<div class="flex gap-2">
						<input id="pl-paste-a-spotify-apple-mu" type="text" bind:value={importUrl} placeholder="https://open.spotify.com/playlist/..." class="{inputClass} flex-1 min-w-0"
							onkeydown={(e) => { if (e.key === 'Enter') fetchExternalPlaylist(); }} />
						<Button variant="primary" size="md" loading={importFetching} onclick={fetchExternalPlaylist} disabled={!importUrl.trim()}>
							Fetch
						</Button>
					</div>
				</div>

				<!-- Or search -->
				<div>
					<label for="pl-or-search-for-playlists" class="flabel">Or search for playlists</label>
					<div class="flex gap-2">
						<input id="pl-or-search-for-playlists" type="text" bind:value={importSearchQuery} placeholder="Search Spotify and Deezer" class="{inputClass} flex-1 min-w-0"
							onkeydown={(e) => { if (e.key === 'Enter') searchExternalPlaylists(); }} />
						<Button variant="secondary" size="md" loading={importSearching} onclick={searchExternalPlaylists} disabled={!importSearchQuery.trim()}>
							<Search class="w-4 h-4" /> Search
						</Button>
					</div>
				</div>

				<!-- Search results -->
				{#if importSearchResults.length}
					<div class="mt-3">
						{#each importSearchResults as result}
							<button class="zrow w-full text-left" onclick={() => previewSearchResult(result)}>
								{#if result.image_url}
									<img src={result.image_url} alt="" class="cov" />
								{:else}
									<span class="cov"><ListMusic class="w-5 h-5" /></span>
								{/if}
								<span class="tx">
									<b class="truncate">{result.name}</b>
									<span>{result.owner}, {result.track_count} tracks, from <span class="capitalize">{result.source.replace(/_/g, ' ')}</span></span>
								</span>
								<ExternalLink class="w-4 h-4 text-[var(--muted)] flex-shrink-0" />
							</button>
						{/each}
					</div>
				{/if}

				<!-- Preview -->
				{#if importPreview}
					<div class="mt-4">
						<div class="flex items-center gap-3 mb-3">
							{#if importPreview.image_url}
								<img src={importPreview.image_url} alt="" class="w-14 h-14 rounded-[10px] object-cover" />
							{/if}
							<div class="flex-1 min-w-0">
								<h3 class="text-[15px] font-semibold text-[var(--ink)] truncate">{importPreview.name}</h3>
								<p class="text-[13px] text-[var(--muted)]">
									{importPreview.owner}, {importPreview.track_count} tracks,
									<span class="text-[var(--good)] font-semibold">{importPreview.matched_count || 0} in library</span>
								</p>
							</div>
						</div>

						<!-- Track list preview -->
						<ul class="prev">
							{#each importPreview.tracks?.slice(0, 50) || [] as track}
								<li>
									{#if track.in_library}
										<Check class="w-4 h-4 text-[var(--good)] flex-shrink-0" aria-label="In library" />
									{:else}
										<Download class="w-4 h-4 text-[var(--muted)] flex-shrink-0" aria-label="Not in library" />
									{/if}
									<span class="text-[var(--ink-2)] truncate flex-1">{track.title}</span>
									<span class="text-[var(--muted)] truncate max-w-[40%]">{track.artist}</span>
								</li>
							{/each}
							{#if (importPreview.tracks?.length || 0) > 50}
								<li class="justify-center text-[var(--muted)]">And {importPreview.tracks.length - 50} more</li>
							{/if}
						</ul>

						<!-- AI review -->
						{#if aiReview}
							<div class="zrow">
								<span class="ic acc"><Sparkles class="w-5 h-5" /></span>
								<span class="tx">
									<b>AI review: {Math.round((aiReview.overall_score || 0) * 100)}% match</b>
									{#if aiReview.summary}<span>{aiReview.summary}</span>{/if}
								</span>
							</div>
						{/if}

						<div class="flex flex-wrap items-center gap-2 justify-end mt-3">
							<Button variant="secondary" size="md" loading={aiReviewLoading} onclick={reviewImport}>
								<Sparkles class="w-4 h-4" /> AI review
							</Button>
							<Button variant="secondary" size="md" onclick={() => { importPreview = null; aiReview = null; }}>Cancel</Button>
							<Button variant="primary" size="md" loading={importCreating} onclick={() => importPlaylist(false)}>
								Import tracks in library
							</Button>
							<Button variant="success" size="md" loading={importCreating} onclick={() => importPlaylist(true)}>
								<Download class="w-4 h-4" /> Import and download missing
							</Button>
						</div>
					</div>
				{/if}
			</Section>
		{/if}

		{#if showAIGen}
			<Section source="lib" icon={Sparkles} from="From your library" title="AI playlist">
				<p class="note">Describe the playlist you want in your own words. Claude picks the tracks from your library.</p>
				<div class="space-y-3">
					<div>
						<label for="pl-prompt" class="flabel">Prompt</label>
						<input id="pl-prompt" type="text" bind:value={aiPrompt} placeholder="e.g. Make a playlist for a late night drive" class={inputClass} />
					</div>
					<div class="grid grid-cols-1 md:grid-cols-2 gap-3">
						<div>
							<label for="pl-name-optional" class="flabel">Name (optional)</label>
							<input id="pl-name-optional" type="text" bind:value={aiName} placeholder="Made up for you if empty" class={inputClass} />
						</div>
						<div>
							<label for="pl-max-tracks" class="flabel">Most tracks: <b>{aiLimit}</b></label>
							<input id="pl-max-tracks" type="range" bind:value={aiLimit} min="10" max="100" step="5" class="range" />
						</div>
					</div>
				</div>
				<div class="mt-4 flex justify-end">
					<Button onclick={aiGeneratePlaylist} disabled={!aiPrompt.trim() || aiGenerating} variant="primary" size="md">
						<Sparkles class="w-4 h-4" />
						{aiGenerating ? 'Making the playlist' : 'Make with AI'}
					</Button>
				</div>
			</Section>
		{/if}

		{#if showGenerator}
			<Section source="lib" icon={Wand2} from="From your library" title="Smart playlist">
				<div class="grid grid-cols-1 md:grid-cols-2 gap-3">
					<div>
						<label for="pl-playlist-name" class="flabel">Playlist name</label>
						<input id="pl-playlist-name" type="text" bind:value={genName} placeholder="My smart playlist" class={inputClass} />
					</div>

					<div>
						<label for="pl-rule" class="flabel">Rule</label>
						<select id="pl-rule" bind:value={genRule} class={inputClass}>
							{#each ruleOptions as opt}
								<option value={opt.value}>{opt.label}</option>
							{/each}
						</select>
					</div>

					{#if selectedRule?.needsValue}
						<div>
							<label for="pl-value" class="flabel">Value</label>
							<input id="pl-value" type="text" bind:value={genValue} placeholder={selectedRule.placeholder} class={inputClass} />
						</div>
					{/if}

					<div>
						<label for="pl-track-limit" class="flabel">Most tracks: <b>{genLimit}</b></label>
						<input id="pl-track-limit" type="range" bind:value={genLimit} min="10" max="100" step="5" class="range" />
					</div>
				</div>

				<div class="mt-4 flex justify-end">
					<Button onclick={generatePlaylist} disabled={!genName.trim() || generating} variant="primary" size="md">
						<Plus class="w-4 h-4" />
						{generating ? 'Making the playlist' : 'Make playlist'}
					</Button>
				</div>
			</Section>
		{/if}

		{#if plId}
			<!-- Detail view: ?pl=<id>, so Back returns to the list -->
			<div>
				<button class="back" onclick={closeDetail}>
					<ArrowLeft class="w-5 h-5" /> Playlists
				</button>
			</div>
			<Section source="lib" icon={ListMusic} from={sharedBy(playlistDetail || selectedPlaylist) ? `Shared by ${sharedBy(playlistDetail || selectedPlaylist)}` : 'From your library'}
				title={selectedPlaylist?.name || playlistDetail?.name || 'Playlist'} aside={detailLoading && !playlistDetail ? '' : `${detailCount.toLocaleString()} tracks`}>
				{#if playlistDetail?.comment}
					<p class="note">{playlistDetail.comment}</p>
				{/if}
				{#if (isOwnDetail && playlistDetail && 'is_public' in playlistDetail) || canEditDetail}
					<div class="flex flex-wrap items-center gap-2 mb-2">
						{#if isOwnDetail && playlistDetail && 'is_public' in playlistDetail}
							<Button variant="secondary" size="md" loading={togglingPublic} onclick={togglePublic}
								title={playlistDetail.is_public ? 'Every user can see it. Select to make it private.' : 'Only you can see it. Select to make it public.'}
								aria-label={playlistDetail.is_public ? 'Public. Make private' : 'Private. Make public'}>
								{#if playlistDetail.is_public}<Globe class="w-4 h-4" /> Public{:else}<Lock class="w-4 h-4" /> Private{/if}
							</Button>
						{/if}
						{#if canEditDetail}
							<Button variant="danger" size="md" loading={deleting} onclick={() => deletePlaylist(selectedPlaylist.id)} aria-label="Delete playlist">
								<Trash2 class="w-4 h-4" /> Delete
							</Button>
						{/if}
					</div>
				{/if}

				{#if detailLoading}
					<Skeleton variant="list-item" count={8} />
				{:else if playlistDetail?.tracks?.length}
					<div>
						{#each paginatedTracks as track, i (track.id + ':' + (trackOffset + i))}
							<button class="zrow w-full text-left trk" onclick={() => playTrack(track)} aria-label="Play {track.title}{track.artist ? ` by ${track.artist}` : ''}">
								<span class="n">{trackOffset + i + 1}</span>
								<span class="cov">
									{#if coverUrl(track.cover_art)}
										<img src={coverUrl(track.cover_art)} alt="" loading="lazy" />
									{/if}
									<Music class="w-4 h-4" />
								</span>
								<span class="tx">
									<b class="truncate">{track.title}</b>
									<span class="truncate">{track.artist || 'Unknown'}{#if track.album}, {track.album}{/if}</span>
								</span>
								{#if track.duration}
									<span class="dur hidden sm:block">{formatDuration(track.duration)}</span>
								{/if}
								<span class="play" aria-hidden="true"><Play class="w-4 h-4" /></span>
							</button>
						{/each}
					</div>

					<Pagination total={totalTracks} offset={trackOffset} limit={trackLimit} onchange={setTrackPage} />
				{:else if playlistDetail}
					<EmptyState title="Empty playlist" description="This playlist has no tracks. Add tracks from the library or the player." compact headingLevel={3}>
						{#snippet icon()}<ListMusic class="w-10 h-10" />{/snippet}
					</EmptyState>
				{:else}
					<p class="note">This playlist didn't load. <button class="underline min-h-[44px]" onclick={() => loadDetail(plId)}>Try again</button></p>
				{/if}
			</Section>
		{:else}
			<Section source="lib" icon={ListMusic} from="From your library" title="Your playlists"
				aside={!loading && playlists.length ? `${playlists.length.toLocaleString()} playlists` : ''}>
				{#if loading}
					<Skeleton variant="list-item" count={6} />
				{:else if playlists.length}
					<div class="rows">
						{#each playlists as playlist (playlist.id)}
							{@const isSmart = /^(Weekly|Favorites|Unfavorites|Daily|Top)/i.test(playlist.name)}
							{@const shared = sharedBy(playlist)}
							<button class="zrow w-full text-left" onclick={() => openPlaylist(playlist)} aria-label="Open {playlist.name}">
								<span class="cov lg">
									{#if coverUrl(playlist.cover_art)}
										<img src={coverUrl(playlist.cover_art, 112)} alt="" loading="lazy" />
									{/if}
									<ListMusic class="w-5 h-5" />
								</span>
								<span class="tx">
									<b class="truncate">{playlist.name}</b>
									<span>{playlist.track_count.toLocaleString()} tracks{#if playlist.updated_at}, updated {formatRelativeTime(playlist.updated_at)}{/if}</span>
									{#if shared || playlist.is_public || isSmart}
										<span class="marks">
											{#if shared}<span><Users class="w-3.5 h-3.5" /> Shared by {shared}</span>
											{:else if playlist.is_public}<span><Globe class="w-3.5 h-3.5" /> Public</span>{/if}
											{#if isSmart}<span><Wand2 class="w-3.5 h-3.5" /> Auto</span>{/if}
										</span>
									{/if}
								</span>
								<ChevronRight class="w-5 h-5 text-[var(--muted)] flex-shrink-0" />
							</button>
						{/each}
					</div>
				{:else}
					<EmptyState
						title="No playlists yet"
						description="Make a smart playlist from a rule, describe one for AI to build, or import one from Spotify, Apple Music or Deezer."
						headingLevel={3}
					>
						{#snippet icon()}<ListMusic class="w-10 h-10" />{/snippet}
						{#snippet action()}
							<div class="flex flex-wrap justify-center gap-2">
								<Button variant="primary" size="md" onclick={() => toggleCreate('smart')}>
									<Wand2 class="w-4 h-4" /> Smart playlist
								</Button>
								<Button variant="secondary" size="md" onclick={() => toggleCreate('ai')}>
									<Sparkles class="w-4 h-4" /> AI playlist
								</Button>
								<Button variant="secondary" size="md" onclick={() => toggleCreate('import')}>
									<Import class="w-4 h-4" /> Import
								</Button>
							</div>
						{/snippet}
					</EmptyState>
				{/if}
			</Section>
		{/if}
	</div>
</div>

<style>
	.pl { max-width: 1320px; }
	.stack { display: flex; flex-direction: column; gap: 14px; }
	.note { font-size: 13px; color: var(--muted); line-height: 1.45; margin: 0 0 10px; }
	.flabel { display: block; font-size: 13px; color: var(--ink-2); margin-bottom: 6px; }
	.flabel b { color: var(--ink); }
	.range { width: 100%; min-height: 44px; accent-color: var(--s1); }
	@media (min-width: 768px) { .range { min-height: 32px; } }

	.zrow { color: inherit; }
	.zrow:hover .tx b { text-decoration: underline; text-underline-offset: 3px; }
	.zrow:focus-visible { outline: 2px solid var(--s1); outline-offset: 2px; border-radius: 8px; }
	.tx { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 1px; }
	.tx b { font-size: 15px; font-weight: 600; color: var(--ink); }
	.tx > span { font-size: 13px; color: var(--muted); }
	.ic { width: 34px; height: 34px; border-radius: 10px; display: grid; place-items: center; flex: 0 0 auto; }
	.ic.acc { color: color-mix(in srgb, var(--src) 70%, #fff); background: color-mix(in srgb, var(--src) 18%, transparent); }

	/* Cover tile: round-cornered, the icon sits under the image and shows when there is none. */
	.cov {
		position: relative; flex: 0 0 auto; width: 40px; height: 40px; border-radius: 10px; overflow: hidden; display: grid; place-items: center;
		background: color-mix(in srgb, var(--src) 18%, var(--surface-2)); color: color-mix(in srgb, var(--src) 55%, #fff); object-fit: cover;
	}
	.cov.lg { width: 48px; height: 48px; }
	.cov img { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: cover; z-index: 1; }
	.marks { display: flex; flex-wrap: wrap; gap: 4px 12px; margin-top: 2px; }
	.marks > span { display: inline-flex; align-items: center; gap: 4px; font-size: 12px; font-weight: 600; color: color-mix(in srgb, var(--src) 70%, #fff); }

	.trk .n { width: 24px; text-align: right; font-size: 12px; color: var(--muted); flex: 0 0 auto; }
	.trk .dur { font-size: 13px; color: var(--muted); flex: 0 0 auto; }
	.trk .play { width: 32px; height: 32px; border-radius: 16px; display: grid; place-items: center; flex: 0 0 auto;
		color: color-mix(in srgb, var(--src) 70%, #fff); background: color-mix(in srgb, var(--src) 14%, transparent); }

	.back {
		display: inline-flex; align-items: center; gap: 6px; min-height: 44px; padding: 0 12px 0 6px; border-radius: 10px;
		font-size: 14px; font-weight: 600; color: var(--ink-2);
	}
	.back:hover { color: var(--ink); background: var(--surface-2); }

	.prev { list-style: none; margin: 0 0 8px; padding: 0; max-height: 15rem; overflow-y: auto; overscroll-behavior: contain; }
	.prev li { display: flex; align-items: center; gap: 8px; font-size: 13px; min-height: 32px; border-top: 1px solid color-mix(in srgb, var(--src) 14%, var(--grid)); }
	.prev li:first-child { border-top: 0; }
</style>
