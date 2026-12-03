<script>
	let {
		title = '',
		description = '',
		compact = false,
		icon,
		action,
		/** The heading level that fits under the page's own headings (h2 directly under a page title). */
		headingLevel = 2,
	} = $props();
</script>

<div class="flex flex-col items-center justify-center {compact ? 'py-6' : 'py-10'} px-4 text-center">
	{#if icon}
		<div class="text-[var(--text-disabled)] {compact ? 'mb-2' : 'mb-3'}" aria-hidden="true">
			{@render icon()}
		</div>
	{/if}
	{#if title}
		<svelte:element this={`h${headingLevel}`} class="{compact ? 'text-sm' : 'text-base'} font-semibold text-[var(--text-primary)] mb-1">{title}</svelte:element>
	{/if}
	{#if description}
		<p class="text-sm text-[var(--text-muted)] max-w-sm leading-relaxed">{description}</p>
	{/if}
	{#if action}
		<div class="mt-3">
			{@render action()}
		</div>
	{/if}
</div>
