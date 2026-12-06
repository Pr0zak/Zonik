<script>
	/**
	 * A file format as plain text (DESIGN.md rule 1: no outlined pills). Lossless formats
	 * in the body ink, lossy ones in the muted grey, the same split as the format bars.
	 */
	let {
		format = '',
		class: className = '',
	} = $props();

	const LOSSLESS = new Set(['flac', 'wav', 'alac', 'aiff', 'ape', 'wv']);
	let lossless = $derived(LOSSLESS.has(String(format || '').toLowerCase()));
</script>

<span class="fmt text-xs font-semibold tabular-nums {className}" class:lossless>{format?.toUpperCase() || '?'}</span>

<style>
	.fmt { color: var(--muted); letter-spacing: 0.02em; white-space: nowrap; }
	.fmt.lossless { color: var(--ink-2); }
</style>
