<script>
	/**
	 * A failed load: what didn't load, that nothing shown means "not known" rather than "empty",
	 * and Try again. Used where a page's main list or panel fails to load.
	 */
	import { TriangleAlert, RotateCw } from 'lucide-svelte';

	let { title = "Couldn't load this", detail = "The server didn't answer. Check that it's running, then try again.", onretry = null, busy = false } = $props();
</script>

<div class="err" role="alert">
	<span class="ic"><TriangleAlert class="w-5 h-5" /></span>
	<span class="tx"><b>{title}</b><span>{detail}</span></span>
	{#if onretry}
		<button class="rb" onclick={onretry} disabled={busy}><RotateCw class="w-4 h-4 {busy ? 'animate-spin' : ''}" />Try again</button>
	{/if}
</div>

<style>
	.err { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; padding: 14px 16px; border-radius: 14px; background: var(--surface); border: 1px solid var(--grid); }
	.ic { width: 34px; height: 34px; border-radius: 10px; display: grid; place-items: center; flex: 0 0 auto; color: var(--warn-ink); background: color-mix(in srgb, var(--warn-ink) 14%, transparent); }
	.tx { flex: 1 1 16rem; min-width: 0; display: flex; flex-direction: column; gap: 2px; }
	.tx b { font-size: 15px; font-weight: 600; color: var(--ink); }
	.tx span { font-size: 13.5px; color: var(--muted); }
	.rb { display: inline-flex; align-items: center; gap: 6px; min-height: 44px; padding: 0 14px; border-radius: 10px; font-size: 14px; font-weight: 600; color: var(--ink); background: var(--surface-2); border: 1px solid var(--grid); }
	.rb:hover { background: var(--grid); }
</style>
