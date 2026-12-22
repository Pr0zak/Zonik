<script>
	// One album from the cover wall or the timeline.
	import { coverUrl } from '$lib/utils.js';
	import { X } from 'lucide-svelte';
	let { album, onclose } = $props();
	const n = (v, one, many) => `${v.toLocaleString()} ${v === 1 ? one : many}`;
</script>

<div class="flex items-center gap-3 rounded-lg border border-[var(--grid)] bg-[var(--surface)] p-3">
	<img src={coverUrl(album.id, 240)} alt="" class="w-20 h-20 rounded-md object-cover bg-[var(--surface-2)] flex-shrink-0" />
	<div class="min-w-0 flex-1">
		<p class="text-[15px] font-semibold text-[var(--ink)] truncate">{album.title}</p>
		<p class="text-[13px] text-[var(--ink-2)] truncate">{album.artist || 'Unknown artist'}{album.year ? `, ${album.year}` : ''}</p>
		<p class="text-xs text-[var(--muted)] mt-1 tabular-nums">{n(album.tracks, 'song', 'songs')}, {album.plays ? n(album.plays, 'play', 'plays') : 'never played'}</p>
		<a href="/library?album={album.id}&album_name={encodeURIComponent(album.title)}" class="text-xs text-[var(--s1)] hover:underline">Open in library</a>
	</div>
	<button onclick={onclose} aria-label="Close" class="self-start p-2 text-[var(--muted)] hover:text-[var(--ink)]"><X class="w-4 h-4" /></button>
</div>
