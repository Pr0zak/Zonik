<script>
	import ScheduleLink from '../../components/ui/ScheduleLink.svelte';
	import { onMount } from 'svelte';
	import { api } from '$lib/api.js';
	import { confirmAction, addToast, playTrack as storePlayTrack } from '$lib/stores.js';
	import { formatDuration, formatRelativeTime, inputClass, coverUrl } from '$lib/utils.js';
	import { ListMusic, Wand2, Plus, Clock, Play, Music, ArrowLeft, Trash2, ChevronDown, ChevronUp, Sparkles, Import, Search, Download, Check, Loader2, ExternalLink } from 'lucide-svelte';
	import { currentUser } from '$lib/auth.js';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Card from '../../components/ui/Card.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Badge from '../../components/ui/Badge.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import Pagination from '../../components/ui/Pagination.svelte';

	let playlists = $state([]);
	let loading = $state(true);

	// Detail view
	let selectedPlaylist = $state(null);
	let playlistDetail = $state(null);
	let detailLoading = $state(false);
	let deleting = $state(false);
	let trackOffset = $state(0);
	let trackLimit = $state(25);

	let showGenerator = $state(false);
	let genName = $state('');
	let genRule = $state('genre');
	let genValue = $state('');
	let genLimit = $state(50);
	let generating = $state(false);

	// AI generate
	let showAIGen = $state(false);
	let aiPrompt = $state('');
	let aiName = $state('');
	let aiLimit = $state(30);
	let aiGenerating = $state(false);

	// Import
	let showImport = $state(false);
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
			showImport = false;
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
				showAIGen = false;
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
				showGenerator = false;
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

	async function openPlaylist(playlist) {
		selectedPlaylist = playlist;
		detailLoading = true;
		trackOffset = 0;
		try {
			playlistDetail = await fetch(`/api/playlists/${playlist.id}`).then(r => r.json());
		} catch (e) {
			addToast(`Couldn't load the playlist: ${e?.message || 'no answer from the server'}`, 'error');
		} finally {
			detailLoading = false;
		}
	}

	function closeDetail() {
		selectedPlaylist = null;
		playlistDetail = null;
	}

	function playTrack(track) {
		const queue = (playlistDetail || []).map(t => ({ id: t.id, title: t.title, artist: t.artist }));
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
		const pl = playlists.find(p => p.id === id);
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

<div class="max-w-6xl">
	<PageHeader title="Playlists" icon={ListMusic} color="var(--color-playlists)">
		{#snippet actions()}
			<Button onclick={() => { showImport = !showImport; if (showImport) { showAIGen = false; showGenerator = false; } }} variant="secondary" size="sm" aria-expanded={showImport}>
				{#if showImport}
					Hide import
				{:else}
					<Import class="w-4 h-4" /> Import
				{/if}
			</Button>
			<Button onclick={() => { showAIGen = !showAIGen; if (showAIGen) { showGenerator = false; showImport = false; } }} variant="secondary" size="sm" aria-expanded={showAIGen}>
				{#if showAIGen}
					Hide AI
				{:else}
					<Sparkles class="w-4 h-4 text-amber-400" /> AI playlist
				{/if}
			</Button>
			<Button onclick={() => { showGenerator = !showGenerator; if (showGenerator) { showAIGen = false; showImport = false; } }} variant="secondary" size="sm" aria-expanded={showGenerator}>
				{#if showGenerator}
					Hide smart playlist
				{:else}
					<Wand2 class="w-4 h-4" /> Smart playlist
				{/if}
			</Button>
		{/snippet}
	</PageHeader>

	<ScheduleLink tasks={['playlist_weekly_top', 'playlist_weekly_discover', 'playlist_favorites', 'playlist_unfavorites']} anchor="playlists" class="mb-4" />

	{#if showImport}
		<Card padding="p-4" class="mb-6">
			<div class="flex items-center gap-2 mb-4">
				<Import class="w-4 h-4 text-blue-400" />
				<h3 class="text-base font-semibold text-[var(--text-primary)]">Import a playlist</h3>
			</div>

			<!-- URL import -->
			<div class="mb-4">
				<label for="pl-paste-a-spotify-apple-mu" class="block text-xs text-[var(--text-muted)] mb-1.5">Paste a Spotify, Apple Music or Deezer playlist link</label>
				<div class="flex gap-2">
					<input id="pl-paste-a-spotify-apple-mu" type="text" bind:value={importUrl} placeholder="https://open.spotify.com/playlist/..." class="{inputClass} flex-1"
						onkeydown={(e) => { if (e.key === 'Enter') fetchExternalPlaylist(); }} />
					<Button variant="primary" size="sm" loading={importFetching} onclick={fetchExternalPlaylist} disabled={!importUrl.trim()}>
						Fetch
					</Button>
				</div>
			</div>

			<!-- Or search -->
			<div class=" pt-3">
				<label for="pl-or-search-for-playlists" class="block text-xs text-[var(--text-muted)] mb-1.5">Or search for playlists</label>
				<div class="flex gap-2">
					<input id="pl-or-search-for-playlists" type="text" bind:value={importSearchQuery} placeholder="Search Spotify and Deezer" class="{inputClass} flex-1"
						onkeydown={(e) => { if (e.key === 'Enter') searchExternalPlaylists(); }} />
					<Button variant="secondary" size="sm" loading={importSearching} onclick={searchExternalPlaylists} disabled={!importSearchQuery.trim()}>
						<Search class="w-3.5 h-3.5" /> Search
					</Button>
				</div>
			</div>

			<!-- Search results -->
			{#if importSearchResults.length}
				<div class="mt-3 space-y-2">
					{#each importSearchResults as result}
						<button class="w-full flex items-center gap-3 p-2 rounded-lg bg-[var(--surface-container)] hover:bg-[var(--surface-container-high)] transition-colors text-left"
							onclick={() => previewSearchResult(result)}>
							{#if result.image_url}
								<img src={result.image_url} alt="" class="w-10 h-10 rounded object-cover flex-shrink-0" />
							{:else}
								<div class="w-10 h-10 rounded bg-[var(--surface-base)] flex items-center justify-center flex-shrink-0">
									<ListMusic class="w-4 h-4 text-[var(--text-disabled)]" />
								</div>
							{/if}
							<div class="flex-1 min-w-0">
								<p class="text-sm text-[var(--text-primary)] truncate">{result.name}</p>
								<p class="text-xs text-[var(--text-muted)]">{result.owner}, {result.track_count} tracks, from <span class="capitalize">{result.source.replace(/_/g, ' ')}</span></p>
							</div>
							<ExternalLink class="w-3.5 h-3.5 text-[var(--text-disabled)] flex-shrink-0" />
						</button>
					{/each}
				</div>
			{/if}

			<!-- Preview -->
			{#if importPreview}
				<div class="mt-4 pt-4">
					<div class="flex items-center gap-3 mb-3">
						{#if importPreview.image_url}
							<img src={importPreview.image_url} alt="" class="w-14 h-14 rounded-lg object-cover" />
						{/if}
						<div class="flex-1 min-w-0">
							<h4 class="font-semibold text-[var(--text-primary)] truncate">{importPreview.name}</h4>
							<p class="text-xs text-[var(--text-muted)]">
								{importPreview.owner}, {importPreview.track_count} tracks,
								<span class="text-emerald-400">{importPreview.matched_count || 0} in library</span>
							</p>
						</div>
					</div>

					<!-- Track list preview -->
					<div class="max-h-60 overflow-y-auto space-y-1 mb-3">
						{#each importPreview.tracks?.slice(0, 50) || [] as track}
							<div class="flex items-center gap-2 text-xs px-2 py-1 rounded {track.in_library ? 'bg-emerald-500/10' : 'bg-[var(--surface-container)]'}">
								{#if track.in_library}
									<Check class="w-3 h-3 text-emerald-400 flex-shrink-0" />
								{:else}
									<Download class="w-3 h-3 text-[var(--text-disabled)] flex-shrink-0" />
								{/if}
								<span class="text-[var(--text-body)] truncate flex-1">{track.title}</span>
								<span class="text-[var(--text-muted)] truncate max-w-32">{track.artist}</span>
							</div>
						{/each}
						{#if (importPreview.tracks?.length || 0) > 50}
							<p class="text-xs text-[var(--text-muted)] text-center py-1">And {importPreview.tracks.length - 50} more</p>
						{/if}
					</div>

					<!-- AI review -->
					{#if aiReview}
						<div class="mb-3 p-3 rounded-lg bg-amber-500/10 border border-amber-500/20">
							<div class="flex items-center gap-2 mb-1">
								<Sparkles class="w-3.5 h-3.5 text-amber-400" />
								<span class="text-xs font-medium text-amber-400">AI review: {Math.round((aiReview.overall_score || 0) * 100)}% match</span>
							</div>
							{#if aiReview.summary}
								<p class="text-xs text-[var(--text-muted)]">{aiReview.summary}</p>
							{/if}
						</div>
					{/if}

					<div class="flex items-center gap-2 justify-end">
						<Button variant="secondary" size="sm" loading={aiReviewLoading} onclick={reviewImport}>
							<Sparkles class="w-3.5 h-3.5 text-amber-400" /> AI review
						</Button>
						<Button variant="secondary" size="sm" onclick={() => { importPreview = null; aiReview = null; }}>Cancel</Button>
						<Button variant="primary" size="sm" loading={importCreating} onclick={() => importPlaylist(false)}>
							Import tracks in library
						</Button>
						<Button variant="success" size="sm" loading={importCreating} onclick={() => importPlaylist(true)}>
							<Download class="w-3.5 h-3.5" /> Import and download missing
						</Button>
					</div>
				</div>
			{/if}
		</Card>
	{/if}

	{#if showAIGen}
		<Card padding="p-4" class="mb-6">
			<div class="flex items-center gap-2 mb-4">
				<Sparkles class="w-4 h-4 text-amber-400" />
				<h3 class="text-base font-semibold text-[var(--text-primary)]">AI playlist</h3>
			</div>
			<p class="text-xs text-[var(--text-muted)] mb-3">Describe the playlist you want in your own words. Claude picks the tracks from your library.</p>
			<div class="space-y-3">
				<div>
					<label for="pl-prompt" class="block text-xs text-[var(--text-muted)] mb-1.5">Prompt</label>
					<input id="pl-prompt" type="text" bind:value={aiPrompt} placeholder="e.g. Make a playlist for a late night drive" class={inputClass} />
				</div>
				<div class="grid grid-cols-1 md:grid-cols-2 gap-3">
					<div>
						<label for="pl-name-optional" class="block text-xs text-[var(--text-muted)] mb-1.5">Name (optional)</label>
						<input id="pl-name-optional" type="text" bind:value={aiName} placeholder="Made up for you if empty" class={inputClass} />
					</div>
					<div>
						<label for="pl-max-tracks" class="block text-xs text-[var(--text-muted)] mb-1.5">Most tracks: {aiLimit}</label>
						<div class="flex items-center gap-3">
							<input id="pl-max-tracks" type="range" bind:value={aiLimit} min="10" max="100" step="5" class="flex-1 accent-amber-500" />
							<Badge>{aiLimit}</Badge>
						</div>
					</div>
				</div>
			</div>
			<div class="mt-4 flex justify-end">
				<Button onclick={aiGeneratePlaylist} disabled={!aiPrompt.trim() || aiGenerating} variant="primary" size="sm">
					<span class="flex items-center gap-1.5">
						<Sparkles class="w-4 h-4" />
						{aiGenerating ? 'Making the playlist' : 'Make with AI'}
					</span>
				</Button>
			</div>
		</Card>
	{/if}

	{#if showGenerator}
		<Card padding="p-4" class="mb-6">
			<div class="flex items-center gap-2 mb-4">
				<Wand2 class="w-4 h-4 text-amber-400" />
				<h3 class="text-base font-semibold text-[var(--text-primary)]">Smart playlist</h3>
			</div>

			<div class="grid grid-cols-1 md:grid-cols-2 gap-4">
				<div>
					<label for="pl-playlist-name" class="block text-xs text-[var(--text-muted)] mb-1.5">Playlist name</label>
					<input id="pl-playlist-name" type="text" bind:value={genName} placeholder="My smart playlist" class={inputClass} />
				</div>

				<div>
					<label for="pl-rule" class="block text-xs text-[var(--text-muted)] mb-1.5">Rule</label>
					<select id="pl-rule" bind:value={genRule} class={inputClass}>
						{#each ruleOptions as opt}
							<option value={opt.value}>{opt.label}</option>
						{/each}
					</select>
				</div>

				{#if selectedRule?.needsValue}
					<div>
						<label for="pl-value" class="block text-xs text-[var(--text-muted)] mb-1.5">Value</label>
						<input id="pl-value" type="text" bind:value={genValue} placeholder={selectedRule.placeholder} class={inputClass} />
					</div>
				{/if}

				<div>
					<label for="pl-track-limit" class="block text-xs text-[var(--text-muted)] mb-1.5">Most tracks: {genLimit}</label>
					<div class="flex items-center gap-3">
						<input id="pl-track-limit"
							type="range"
							bind:value={genLimit}
							min="10"
							max="100"
							step="5"
							class="flex-1 accent-amber-500"
						/>
						<Badge>{genLimit}</Badge>
					</div>
				</div>
			</div>

			<div class="mt-4 flex justify-end">
				<Button onclick={generatePlaylist} disabled={!genName.trim() || generating} variant="primary" size="sm">
					<span class="flex items-center gap-1.5">
						<Plus class="w-4 h-4" />
						{generating ? 'Making the playlist' : 'Make playlist'}
					</span>
				</Button>
			</div>
		</Card>
	{/if}

	{#if selectedPlaylist}
		<!-- Detail view -->
		<div class="mb-4 flex items-center gap-3">
			<Button variant="ghost" size="sm" onclick={closeDetail} aria-label="Back to playlists" title="Back to playlists">
				<ArrowLeft class="w-4 h-4" />
			</Button>
			<div class="flex-1 min-w-0">
				<h2 class="text-lg font-semibold text-[var(--text-primary)] truncate">{selectedPlaylist.name}</h2>
				{#if playlistDetail?.comment}
					<p class="text-xs text-[var(--text-muted)]">{playlistDetail.comment}</p>
				{/if}
				{#if sharedBy(playlistDetail || selectedPlaylist)}
					<p class="text-xs text-[var(--text-muted)]">Shared by {sharedBy(playlistDetail || selectedPlaylist)}</p>
				{/if}
			</div>
			<span class="text-sm text-[var(--text-muted)] font-mono">{selectedPlaylist.track_count} tracks</span>
			{#if isOwnDetail && playlistDetail && 'is_public' in playlistDetail}
				<Button variant="secondary" size="sm" loading={togglingPublic} onclick={togglePublic}
					title={playlistDetail.is_public ? 'Every user can see it. Select to make it private.' : 'Only you can see it. Select to make it public.'}
					aria-label={playlistDetail.is_public ? 'Public. Make private' : 'Private. Make public'}>
					{playlistDetail.is_public ? 'Public' : 'Private'}
				</Button>
			{/if}
			{#if canEditDetail}
				<Button variant="ghost" size="sm" loading={deleting} onclick={() => deletePlaylist(selectedPlaylist.id)} aria-label="Delete playlist" title="Delete playlist">
					<Trash2 class="w-4 h-4 text-red-400" />
				</Button>
			{/if}
		</div>

		{#if detailLoading}
			<Card padding="p-0">
				<Skeleton variant="list-item" count={8} />
			</Card>
		{:else if playlistDetail?.tracks?.length}
			<Card padding="p-0">
				<div class="space-y-0.5">
					{#each paginatedTracks as track, i}
						<button class="w-full flex items-center gap-3 px-4 py-3 hover:bg-[var(--surface-container-high)] transition-colors group text-left"
							onclick={() => playTrack(track)}>
							<span class="text-xs text-[var(--text-disabled)] font-mono w-6 text-right flex-shrink-0">{trackOffset + i + 1}</span>
							<div class="relative w-9 h-9 rounded bg-[var(--surface-base)] overflow-hidden flex-shrink-0">
								{#if coverUrl(track.cover_art)}
									<img src={coverUrl(track.cover_art)} alt="" class="w-full h-full object-cover" loading="lazy" />
								{:else}
									<div class="flex items-center justify-center w-full h-full">
										<Music class="w-3.5 h-3.5 text-[var(--text-disabled)]" />
									</div>
								{/if}
								<div class="absolute inset-0 bg-black/0 group-hover:bg-black/40 transition-colors flex items-center justify-center">
									<Play class="w-4 h-4 text-white opacity-0 group-hover:opacity-100 transition-opacity" />
								</div>
							</div>
							<div class="flex-1 min-w-0">
								<p class="text-sm font-medium text-[var(--text-primary)] truncate">{track.title}</p>
								<p class="text-xs text-[var(--text-muted)] truncate">{track.artist || 'Unknown'}{#if track.album}<span class="text-[var(--text-disabled)]">, {track.album}</span>{/if}</p>
							</div>
							{#if track.duration}
								<span class="text-xs text-[var(--text-muted)] font-mono flex-shrink-0 hidden sm:block">{formatDuration(track.duration)}</span>
							{/if}
						</button>
					{/each}
				</div>
			</Card>

			<Pagination total={totalTracks} offset={trackOffset} limit={trackLimit} onchange={(o, l) => { trackOffset = o; trackLimit = l; }} />
		{:else}
			<Card>
				<EmptyState title="Empty playlist" description="This playlist has no tracks.">
					{#snippet icon()}<ListMusic class="w-10 h-10" />{/snippet}
				</EmptyState>
			</Card>
		{/if}
	{:else if loading}
		<div class="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
			<Skeleton variant="card" count={6} />
		</div>
	{:else if playlists.length}
		<div class="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
			{#each playlists as playlist}
				{@const isSmart = /^(Weekly|Favorites|Unfavorites|Daily|Top)/i.test(playlist.name)}
				<div role="button" tabindex="0" aria-label="Open {playlist.name}" class="rounded-lg"
					onclick={() => openPlaylist(playlist)}
					onkeydown={(e) => { if (e.target === e.currentTarget && (e.key === 'Enter' || e.key === ' ')) { e.preventDefault(); openPlaylist(playlist); } }}>
					<Card hover padding="p-4" class="cursor-pointer group">
						<div class="flex items-center gap-3.5">
							<div class="relative w-14 h-14 rounded-xl overflow-hidden flex-shrink-0 bg-[var(--surface-container-high)] ghost-border shadow-sm">
								{#if coverUrl(playlist.cover_art)}
									<img src={coverUrl(playlist.cover_art, 112)} alt="" loading="lazy"
										class="w-full h-full object-cover transition-transform duration-300 group-hover:scale-105" />
								{:else}
									<div class="w-full h-full flex items-center justify-center"
										style="background: radial-gradient(circle at 30% 30%, #33271a, #171513 75%);">
										<ListMusic class="w-6 h-6 text-[var(--color-playlists)]/70" />
									</div>
								{/if}
								<div class="absolute inset-0 bg-black/0 group-hover:bg-black/45 transition-colors flex items-center justify-center">
									<Play class="w-5 h-5 text-white opacity-0 group-hover:opacity-100 transition-opacity" fill="currentColor" />
								</div>
							</div>
							<div class="flex-1 min-w-0">
								<div class="flex items-center gap-2">
									<h3 class="font-semibold text-sm text-[var(--text-primary)] truncate group-hover:text-white transition-colors">{playlist.name}</h3>
									{#if sharedBy(playlist)}
										<span class="text-[11px] font-mono px-1.5 py-0.5 rounded bg-sky-500/15 text-sky-400 flex-shrink-0 truncate max-w-[50%]">Shared by {sharedBy(playlist)}</span>
									{:else if playlist.is_public}
										<span class="text-[11px] font-mono px-1.5 py-0.5 rounded bg-emerald-500/15 text-emerald-400 flex-shrink-0">Public</span>
									{/if}
									{#if isSmart}
										<span class="text-[11px] font-mono px-1.5 py-0.5 rounded bg-amber-500/15 text-amber-400 flex-shrink-0">Auto</span>
									{/if}
								</div>
								<p class="text-xs text-[var(--text-muted)] mt-0.5 font-mono">
									{playlist.track_count.toLocaleString()} tracks{#if playlist.updated_at}<span class="font-sans text-[var(--text-disabled)]">, updated {formatRelativeTime(playlist.updated_at)}</span>{/if}
								</p>
							</div>
						</div>
					</Card>
				</div>
			{/each}
		</div>
	{:else}
		<Card>
			<EmptyState
				title="No playlists yet"
				description="Make a smart playlist from a rule, describe one for AI to build, or import one from Spotify, Apple Music or Deezer."
			>
				{#snippet icon()}<ListMusic class="w-10 h-10" />{/snippet}
				{#snippet action()}
					<div class="flex flex-wrap justify-center gap-2">
						<Button variant="primary" size="sm" onclick={() => { showGenerator = true; showAIGen = false; showImport = false; }}>
							<Wand2 class="w-4 h-4" /> Smart playlist
						</Button>
						<Button variant="secondary" size="sm" onclick={() => { showAIGen = true; showGenerator = false; showImport = false; }}>
							<Sparkles class="w-4 h-4 text-amber-400" /> AI playlist
						</Button>
						<Button variant="secondary" size="sm" onclick={() => { showImport = true; showAIGen = false; showGenerator = false; }}>
							<Import class="w-4 h-4" /> Import
						</Button>
					</div>
				{/snippet}
			</EmptyState>
		</Card>
	{/if}

</div>
