<script>
	/** How a run turned out, as one bar. The same numbers stand in words beside it, so it is hidden from screen readers. */
	let { added = 0, had = 0, live = 0, missed = 0, waiting = 0 } = $props();
	let parts = $derived([['good', added], ['had', had], ['live', live], ['missed', missed], ['wait', waiting]].filter(([, v]) => v > 0));
</script>

<div class="split" aria-hidden="true">
	{#each parts as [key, v] (key)}<span class={key} style="flex-grow: {v}"></span>{/each}
</div>

<style>
	.split { display: flex; gap: 2px; height: 8px; border-radius: 4px; overflow: hidden; background: var(--grid); }
	.split span { flex-basis: 0; min-width: 3px; }
	.good { background: var(--good); }
	.had { background: color-mix(in srgb, var(--good) 45%, var(--surface)); }
	.live { background: var(--s1); }
	.missed { background: var(--muted); }
	.wait { background: var(--grid); }
</style>
