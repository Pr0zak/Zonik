<script>
	/**
	 * One download as a backdrop row (DESIGN.md "Item shapes"): cover, title, artist, then the
	 * state as an icon and a word with its detail. Live, finished and failed rows all use it.
	 *
	 * coverId   track id for the cover | null (placeholder)
	 * icon      lucide icon of the state; tone: good | acc | warn | crit | mute
	 * word      the state in words; detail: the rest of that line
	 * note      a further muted line; hint: its tooltip
	 * progress  0-100 while a file is arriving | null
	 * onOpen    opens the details; `actions` renders buttons beside the row (under it on phones
	 *           with `stackActions`)
	 */
	import { ChevronRight } from 'lucide-svelte';
	import CoverArt from '../ui/CoverArt.svelte';

	let {
		coverId = null,
		title = '',
		artist = '',
		icon = null,
		spin = false,
		tone = 'mute',
		word = '',
		detail = '',
		note = '',
		hint = '',
		progress = null,
		selected = false,
		stackActions = false,
		onOpen = null,
		actions = null,
	} = $props();

	const Icon = $derived(icon);
</script>

<div class="trow" class:stack={stackActions} class:sel={selected}>
	<svelte:element this={onOpen ? 'button' : 'div'} type={onOpen ? 'button' : undefined} class="main" role={onOpen ? 'button' : undefined}
		aria-current={selected ? 'true' : undefined} onclick={onOpen || undefined}>
		<CoverArt id={coverId} size="lg" class="cv" />
		<span class="tx">
			<b>{title}</b>
			{#if artist}<span class="ar">{artist}</span>{/if}
			<span class="st"><span class="w {tone}">{#if Icon}<Icon class="w-[15px] h-[15px] flex-shrink-0 {spin ? 'animate-spin' : ''}" strokeWidth={2.4} />{/if}{word}</span>{#if detail}<span class="d">{detail}</span>{/if}</span>
			{#if note}<span class="nt" title={hint || undefined}>{note}</span>{/if}
			{#if progress != null}<span class="bar"><span style="width: {Math.min(100, Math.max(0, progress))}%"></span></span>{/if}
		</span>
		{#if onOpen}<ChevronRight class="chev w-5 h-5" />{/if}
	</svelte:element>
	{#if actions}<div class="acts">{@render actions()}</div>{/if}
</div>

<style>
	.trow { display: flex; align-items: center; gap: 8px; border-top: 1px solid var(--grid); min-width: 0; }
	.trow:first-child { border-top: 0; }
	.main {
		flex: 1; min-width: 0; display: flex; align-items: center; gap: 12px; padding: 10px 0; text-align: left;
		background: none; border: 0; color: inherit; font: inherit;
	}
	button.main { cursor: pointer; }
	button.main:hover b { text-decoration: underline; text-underline-offset: 3px; }
	.sel b { color: var(--s1); }
	.main :global(.cv) { background: var(--surface-2); }
	.tx { flex: 1; min-width: 0; display: block; font-variant-numeric: tabular-nums; }
	.tx > * { display: block; overflow-wrap: anywhere; }
	b { font-size: 15px; line-height: 20px; font-weight: 600; color: var(--ink); }
	.ar { font-size: 13px; line-height: 18px; color: var(--ink-2); }
	.st { font-size: 13px; line-height: 18px; color: var(--muted); }
	.w { display: inline-flex; align-items: center; gap: 6px; font-weight: 600; margin-right: 8px; vertical-align: top; }
	.good { color: var(--good); }
	.acc { color: var(--s1); }
	.warn { color: var(--warn-ink); }
	.crit { color: var(--crit-ink); }
	.mute { color: var(--ink-2); }
	.nt { font-size: 13px; line-height: 18px; color: var(--muted); }
	.bar { height: 4px; border-radius: 2px; background: var(--grid); overflow: hidden; margin-top: 6px; }
	.bar > span { display: block; height: 100%; background: var(--s1); }
	.main :global(.chev) { flex: 0 0 auto; color: var(--muted); }
	.acts { flex: 0 0 auto; display: flex; gap: 8px; }
	.acts :global(button), .acts :global(a) { min-height: 36px; }
	@media (max-width: 767px) {
		.acts :global(button), .acts :global(a) { min-height: 44px; }
		.trow:not(.stack):has(.acts) .main :global(.chev) { display: none; }
		.stack { flex-wrap: wrap; gap: 0; }
		.stack .main { flex-basis: 100%; }
		.stack .acts { padding: 0 0 10px 60px; }
	}
</style>
