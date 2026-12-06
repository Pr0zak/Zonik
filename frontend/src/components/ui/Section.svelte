<script>
	/**
	 * A block marked by where its data comes from (DESIGN.md "Sections"): a neutral card with
	 * a thin source-colour edge,
	 * round icon, a small "From X" line, the title, and a chevron when a fuller view opens.
	 * source: slsk | lib | sched | fm | an | sys
	 */
	import { ChevronRight } from 'lucide-svelte';

	let { source = 'sys', icon = null, from = '', title, href = '', aside = '', headingLevel = 2, class: cls = '', children } = $props();
	const Icon = $derived(icon);
</script>

<section class="zsec {cls}" style="--src: var(--src-{source})">
	<header class="zsec-h">
		{#if Icon}<span class="zsec-i" aria-hidden="true"><Icon class="w-[18px] h-[18px]" /></span>{/if}
		<span class="zsec-t">
			{#if from}<span class="zsec-from">{from}</span>{/if}
			<svelte:element this={'h' + headingLevel} class="zsec-title">{title}</svelte:element>
		</span>
		{#if aside}<span class="zsec-aside">{aside}</span>{/if}
		{#if href}
			<a {href} class="zsec-go" aria-label="Open {title}"><ChevronRight class="w-[22px] h-[22px]" /></a>
		{/if}
	</header>
	{@render children?.()}
</section>

<style>
	.zsec {
		border-radius: 18px;
		padding: 14px 14px 12px;
		/* Look C (2026-12): one neutral card everywhere; the source shows as the round icon
		   and a thin edge, so status colours (warn, crit) are the only loud colour. */
		background: var(--surface);
		border: 1px solid var(--grid);
		border-left: 3px solid var(--src);
		min-width: 0;
	}
	.zsec-h { display: flex; align-items: center; gap: 12px; margin: 0 0 10px; min-height: 44px; }
	.zsec-i {
		flex: 0 0 auto; width: 34px; height: 34px; border-radius: 50%; display: grid; place-items: center;
		color: #fff; background: color-mix(in srgb, var(--src) 82%, #000);
	}
	.zsec-t { flex: 1; min-width: 0; display: flex; flex-direction: column; line-height: 1.15; }
	.zsec-from { font-size: 12px; font-weight: 600; color: var(--muted); }
	.zsec-title { font-size: 19px; font-weight: 700; color: var(--ink); letter-spacing: -0.01em; margin: 0; }
	.zsec-aside { font-size: 12px; font-weight: 500; color: var(--muted); white-space: nowrap; }
	.zsec-go {
		flex: 0 0 auto; width: 44px; height: 44px; margin-right: -10px; display: grid; place-items: center;
		color: var(--muted); border-radius: 22px;
	}
	.zsec-go:hover { color: var(--ink); background: color-mix(in srgb, var(--src) 14%, transparent); }
	/* Rows inside a section share this look. */
	.zsec :global(.zrow) {
		display: flex; align-items: center; gap: 12px; min-height: 48px; padding: 6px 0;
		border-top: 1px solid var(--grid);
	}
	.zsec :global(.zrow:first-of-type) { border-top: 0; }
	.zsec :global(.zlink) {
		display: block; text-align: center; min-height: 44px; line-height: 44px; font-size: 14px; font-weight: 600;
		color: color-mix(in srgb, var(--src) 70%, #fff); border-radius: 10px;
	}
	.zsec :global(.zlink:hover) { background: color-mix(in srgb, var(--src) 10%, transparent); }
	.zsec :global(.zsrc-ink) { color: color-mix(in srgb, var(--src) 70%, #fff); }
</style>
