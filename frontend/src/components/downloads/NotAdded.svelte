<script>
	/**
	 * What did not make it into the library in the period, one row per kind of reason, each
	 * opening the failed list on that reason. `failed` is GET /api/jobs/summary `failed`,
	 * `next` its `next` (what happens to those songs from here).
	 */
	import { afterFailure } from '$lib/downloads/stage.js';
	import { Search, TriangleAlert, FileX2, Equal, Unplug, ChevronRight, Check } from 'lucide-svelte';

	let { failed = null, next = null, phrase = '', hrefFor = () => '', action = null } = $props();
	const n = (v) => (Number.isFinite(Number(v)) ? Number(v) : 0);

	const KINDS = [
		{ key: 'not_found', icon: Search, tone: 'mute', title: (k) => `${k} not found`, text: 'No matching file on Soulseek.' },
		{ key: 'peer', icon: TriangleAlert, tone: 'warn', title: (k) => `${k} found, but not sent`, text: "The people sharing the file didn't send it." },
		{ key: 'rejected', icon: FileX2, tone: 'warn', title: (k) => `${k} arrived, but not kept`, text: 'A duplicate, the wrong song, or no better than yours.' },
		{ key: 'no_better', icon: Equal, tone: 'mute', title: (k) => `${k} with nothing better`, text: 'No copy was better than the file you have.' },
		{ key: 'infra', icon: Unplug, tone: 'warn', title: (k) => `${k} interrupted`, text: 'Cancelled, or stopped by a restart or an outage.' },
	];
	let rows = $derived(KINDS.map((k) => ({ ...k, count: n(failed?.[k.key]) })).filter((k) => k.count > 0));
	let after = $derived(afterFailure(next));
</script>

{#if !rows.length}
	<div class="zrow">
		<span class="ic good"><Check class="w-[18px] h-[18px]" /></span>
		<span class="tx"><b>{failed ? `Nothing failed ${phrase}` : 'Not counted yet'}</b></span>
	</div>
{:else}
	{#each rows as r (r.key)}
		<a href={hrefFor(r.key)} class="zrow" data-sveltekit-noscroll>
			<span class="ic {r.tone}"><r.icon class="w-[18px] h-[18px]" /></span>
			<span class="tx"><b>{r.title(r.count.toLocaleString())}</b><span>{r.text}</span></span>
			<ChevronRight class="w-5 h-5 text-[var(--muted)] flex-shrink-0" />
		</a>
	{/each}
	{#if after}<p>{after}</p>{/if}
	{@render action?.()}
{/if}

<style>
	a.zrow { color: inherit; text-decoration: none; }
	a.zrow:hover b { text-decoration: underline; text-underline-offset: 3px; }
	.ic { width: 34px; height: 34px; border-radius: 10px; display: grid; place-items: center; flex: 0 0 auto; }
	.mute { color: var(--ink-2); background: var(--surface-2); }
	.warn { color: var(--warn-ink); background: color-mix(in srgb, var(--warn-ink) 14%, transparent); }
	.good { color: var(--good); background: color-mix(in srgb, var(--good) 14%, transparent); }
	p { margin: 6px 0 10px; font-size: 13px; line-height: 18px; color: var(--muted); font-variant-numeric: tabular-nums; }
</style>
