<script>
	/**
	 * The page title, set like the dashboard's (DESIGN.md: plain 28 px title, no icon tile or glow),
	 * with the page's actions on the right. It also names the browser tab unless the page sets its
	 * own (`docTitle={false}`). `icon` and `color` are still accepted from older callers and unused.
	 */
	let {
		title = '',
		subtitle = '',
		icon = null,
		color = null,
		docTitle = true,
		actions,
		children,
	} = $props();
</script>

<svelte:head>
	{#if docTitle && title}<title>{title} · Zonik</title>{/if}
</svelte:head>

<div class="ph flex flex-col sm:flex-row sm:items-end justify-between gap-3 mb-6">
	<div class="min-w-0">
		<h1>{title}</h1>
		{#if subtitle}
			<p class="sub">{subtitle}</p>
		{/if}
	</div>
	{#if actions || children}
		<div class="flex items-center gap-2 flex-wrap flex-shrink-0">
			{#if actions}
				{@render actions()}
			{:else if children}
				{@render children()}
			{/if}
		</div>
	{/if}
</div>

<style>
	h1 { font-size: 28px; font-weight: 700; color: var(--ink); letter-spacing: -0.015em; line-height: 1.1; margin: 0; overflow-wrap: anywhere; }
	.sub { margin: 6px 0 0; font-size: 14px; line-height: 1.45; color: var(--muted); max-width: 70ch; }
</style>
