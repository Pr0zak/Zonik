<script>
	import { onMount } from 'svelte';
	import { api } from '$lib/api.js';
	import { confirmAction, addToast, playTrack as storePlayTrack } from '$lib/stores.js';
	import { formatDuration, coverUrl, inputClass } from '$lib/utils.js';
	import { Heart, Music, Play, Upload, Shuffle, Search } from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import EmptyState from '../../components/ui/EmptyState.svelte';
	import Modal from '../../components/ui/Modal.svelte';
	import Pagination from '../../components/ui/Pagination.svelte';

	let favorites = $state([]);
	let total = $state(0);
	let offset = $state(0);
	let limit = $state(25);
	let loading = $state(true);
	let showImport = $state(false);
	let importFile = $state(null);
	let importing = $state(false);
	let filterQuery = $state('');

	let filteredFavorites = $derived(
		filterQuery.trim()
			? favorites.filter(f =>
				(f.title || '').toLowerCase().includes(filterQuery.toLowerCase()) ||
				(f.artist || '').toLowerCase().includes(filterQuery.toLowerCase()) ||
				(f.album || '').toLowerCase().includes(filterQuery.toLowerCase())
			)
			: favorites
	);

	onMount(async () => {
		await loadFavorites();
	});

	async function loadFavorites() {
		loading = true;
		try {
			const data = await api.getFavorites(offset, limit);
			favorites = data.items;
			total = data.total;
		} catch (e) {
			console.error('Failed to load favorites:', e);
		} finally {
			loading = false;
		}
	}

	function handlePageChange(newOffset, newLimit) {
		offset = newOffset;
		limit = newLimit;
		loadFavorites();
	}

	async function unstar(fav) {
		if (!(await confirmAction({ title: `Remove "${fav.title || fav.name}" from favorites?`, body: 'Only the favorite goes; the music stays in the library.', confirm: 'Remove favorite' }))) return;
		try {
			if (fav.track_id) await api.unstar({ track_id: fav.track_id });
			else if (fav.album_id) await api.unstar({ album_id: fav.album_id });
			else if (fav.artist_id) await api.unstar({ artist_id: fav.artist_id });
			favorites = favorites.filter(f => f.id !== fav.id);
			total--;
		} catch (e) { addToast(`Couldn't remove the favorite: ${e?.message || 'no answer from the server'}`, 'error'); }
	}

	function playTrack(fav) {
		if (fav.track_id) {
			const queue = favorites.filter(f => f.track_id).map(f => ({ id: f.track_id, title: f.title, artist: f.artist }));
			storePlayTrack({ id: fav.track_id, title: fav.title, artist: fav.artist }, queue);
		}
	}

	function playAllFavorites(shuffle = false) {
		const playable = favorites.filter(f => f.track_id).map(f => ({ id: f.track_id, title: f.title, artist: f.artist }));
		if (!playable.length) return;
		const queue = shuffle ? [...playable].sort(() => Math.random() - 0.5) : playable;
		storePlayTrack(queue[0], queue);
	}

	async function handleImport() {
		if (!importFile) return;
		importing = true;
		try {
			const text = await importFile.text();
			const tracks = JSON.parse(text);
			const result = await api.importFavorites(tracks);
			addToast(`Imported ${result.imported}, skipped ${result.skipped}, not found ${result.not_found}`, 'success');
			showImport = false;
			importFile = null;
			offset = 0;
			await loadFavorites();
		} catch (e) {
			addToast(`Couldn't import favorites: ${e.message || 'no answer from the server'}`, 'error');
		} finally {
			importing = false;
		}
	}
</script>

<div class="page-w">
	<PageHeader
		title="Favorites"
		icon={Heart}
		color="var(--color-favorites)"
		subtitle={!loading && total ? `${total} favorites` : ''}>
		{#snippet actions()}
			{#if favorites.length}
				<Button variant="primary" size="sm" onclick={() => playAllFavorites(false)}>
					<Play class="w-3.5 h-3.5" fill="currentColor" /> Play all
				</Button>
				<Button variant="secondary" size="sm" onclick={() => playAllFavorites(true)}>
					<Shuffle class="w-3.5 h-3.5" /> Shuffle
				</Button>
			{/if}
			<Button variant="secondary" size="sm" onclick={() => showImport = true}>
				<Upload class="w-3.5 h-3.5" /> Import
			</Button>
		{/snippet}
	</PageHeader>

	{#if loading}
		<Section source="lib" icon={Heart} title="Your favorites">
			<Skeleton variant="list-item" count={8} />
		</Section>
	{:else if favorites.length}
		<!-- One section holds the filter and the list; the filter sits here (not in the page header)
		     so it shows on the phone too. -->
		<Section source="lib" icon={Heart} title="Your favorites"
			aside={filterQuery.trim() ? `${filteredFavorites.length} of ${favorites.length} on this page` : `${total} in all`}>
			<div class="relative mb-2 sm:max-w-xs">
				<Search class="w-4 h-4 absolute left-3 top-1/2 -translate-y-1/2 text-[var(--muted)] pointer-events-none" />
				<input type="search" bind:value={filterQuery} placeholder="Filter this page" aria-label="Filter this page"
					class="{inputClass} !pl-9 min-h-[44px]" />
			</div>
			<div>
				{#each filteredFavorites as fav, idx}
					<div class="zrow group">
						<span class="w-6 text-right text-xs tabular-nums text-[var(--muted)] select-none flex-shrink-0">{offset + idx + 1}</span>
						<button class="flex items-center gap-3 flex-1 min-w-0 text-left" onclick={() => playTrack(fav)}>
							<div class="relative w-10 h-10 rounded-lg bg-[var(--surface-2)] overflow-hidden flex-shrink-0">
								{#if coverUrl(fav.cover_art)}
									<img src={coverUrl(fav.cover_art)} alt="" class="w-full h-full object-cover" loading="lazy" />
								{:else}
									<div class="flex items-center justify-center w-full h-full text-[var(--muted)]">
										<Music class="w-4 h-4" />
									</div>
								{/if}
								{#if fav.track_id}
									<div class="absolute inset-0 bg-black/0 group-hover:bg-black/45 transition-colors flex items-center justify-center">
										<Play class="w-4 h-4 text-white opacity-0 group-hover:opacity-100 transition-opacity" fill="currentColor" />
									</div>
								{/if}
							</div>
							<div class="flex-1 min-w-0">
								<p class="text-[15px] font-semibold text-[var(--ink)] truncate group-hover:underline underline-offset-2">{fav.title || 'Unknown'}</p>
								<!-- Built as one joined string: Svelte whitespace around {#if} left a space before the comma. -->
								<p class="text-xs text-[var(--muted)] truncate">{[fav.artist, fav.album].filter(Boolean).join(', ')}</p>
							</div>
							{#if fav.duration}
								<span class="text-xs text-[var(--muted)] tabular-nums hidden sm:block">{formatDuration(fav.duration)}</span>
							{/if}
						</button>
						<button onclick={() => unstar(fav)}
							class="min-w-[44px] min-h-[44px] -mr-2 flex items-center justify-center rounded-full text-[var(--color-favorites)] hover:text-red-300 hover:bg-[var(--surface-2)] transition-colors flex-shrink-0"
							title="Remove from favorites" aria-label="Remove from favorites">
							<Heart class="w-4 h-4" fill="currentColor" />
						</button>
					</div>
				{:else}
					<p class="text-sm text-[var(--muted)] py-3">Nothing on this page matches "{filterQuery}".</p>
				{/each}
			</div>
			<Pagination {total} {offset} {limit} onchange={handlePageChange} />
		</Section>
	{:else if total === 0}
		<EmptyState
			title="No favorites yet"
			description="Add tracks, albums or artists to favorites from the Library page or the Zonik phone app.">
			{#snippet icon()}<Heart class="w-10 h-10" />{/snippet}
			{#snippet action()}<a href="/library" class="text-sm font-semibold text-[var(--s1)] hover:underline">Open the library</a>{/snippet}
		</EmptyState>
	{/if}
</div>

<Modal bind:open={showImport} title="Import favorites">
	{#snippet children()}
		<p class="text-sm text-[var(--text-secondary)] mb-4">
			Upload a JSON file with an array of tracks to import as favorites.
			Each entry should have <code class="text-xs bg-[var(--bg-primary)] px-1 py-0.5 rounded">title</code>,
			<code class="text-xs bg-[var(--bg-primary)] px-1 py-0.5 rounded">artist</code>, and optionally
			<code class="text-xs bg-[var(--bg-primary)] px-1 py-0.5 rounded">file_path</code>.
		</p>
		<input type="file" accept=".json"
			onchange={(e) => importFile = e.target.files[0]}
			class="w-full text-sm text-[var(--text-body)] file:mr-3 file:py-2 file:px-4 file:rounded-md file:border-0
				file:text-sm file:font-medium file:bg-[var(--surface-container-high)] file:text-[var(--text-primary)]
				file:cursor-pointer hover:file:bg-[var(--surface-container)]" />
	{/snippet}
	{#snippet footer()}
		<div class="flex justify-end">
			<Button variant="primary" size="sm" loading={importing} disabled={!importFile} onclick={handleImport}>
				<Upload class="w-3.5 h-3.5" /> Import
			</Button>
		</div>
	{/snippet}
</Modal>
