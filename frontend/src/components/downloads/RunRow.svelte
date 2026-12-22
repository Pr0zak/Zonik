<script>
	/**
	 * One finished run on the Downloads page: what asked for it, when, how many songs were added
	 * and how many were not, with a bar. Opens the run's songs (`href`).
	 *
	 * run  a GET /api/jobs/runs item { id, label, kind, card, start, end, counts }
	 * now  the page's 1 s tick (ms)
	 */
	import { ChevronRight, ListMusic, CircleArrowUp, Compass, Radio, Sparkles, Download } from 'lucide-svelte';
	import SplitBar from './SplitBar.svelte';
	import { dayTime, sourceLabel } from '$lib/downloads/stage.js';
	import { runTotals, runDuration } from '$lib/downloads/groups.js';

	let { run, href = '', now = Date.now() } = $props();

	function iconFor(r) {
		const card = r?.card || '';
		const kind = r?.kind || '';
		if (kind === 'playlist' || card === 'dl:playlist') return ListMusic;
		if (card === 'dl:upgrade' || card === 'dl:upgrade_scan') return CircleArrowUp;
		if (['dl:weekly-radar', 'dl:radar', 'dl:new-releases'].includes(card)) return Radio;
		if (kind === 'recommendation' || card === 'dl:recommendation') return Sparkles;
		if (['dl:similar', 'dl:discovery', 'dl:remix'].includes(card) || kind === 'scheduled') return Compass;
		return Download;
	}

	let Icon = $derived(iconFor(run));
	let t = $derived(runTotals(run?.counts));
	let when = $derived([dayTime(run?.start, now), runDuration(run)].filter(Boolean).join(', '));
	const num = (k) => k.toLocaleString();
</script>

<a {href} class="run" data-sveltekit-noscroll>
	<span class="top">
		<span class="ic"><Icon class="w-[18px] h-[18px]" /></span>
		<span class="tx"><b>{run?.label || sourceLabel(run?.card)}</b><span>{when}</span></span>
		<span class="nums">
			<span class={t.added ? 'good' : ''}>{num(t.added)} added</span>
			<span>{t.missed ? `${num(t.missed)} not added` : t.had ? `${num(t.had)} already had` : 'All added'}</span>
		</span>
		<ChevronRight class="chev w-5 h-5" />
	</span>
	<SplitBar added={t.added} had={t.had} missed={t.missed} />
</a>

<style>
	.run { display: block; padding: 12px 0; border-top: 1px solid var(--grid); color: inherit; text-decoration: none; }
	.run:first-child { border-top: 0; padding-top: 2px; }
	.run:hover b { text-decoration: underline; text-underline-offset: 3px; }
	.top { display: flex; align-items: center; gap: 12px; margin-bottom: 8px; }
	.ic { width: 34px; height: 34px; border-radius: 10px; display: grid; place-items: center; flex: 0 0 auto; background: var(--surface-2); color: var(--ink-2); }
	.tx { flex: 1; min-width: 0; font-variant-numeric: tabular-nums; }
	.tx > *, .nums > * { display: block; }
	b { font-size: 15px; line-height: 20px; font-weight: 600; color: var(--ink); overflow-wrap: anywhere; }
	.tx > span, .nums { font-size: 13px; line-height: 18px; color: var(--muted); }
	.nums { text-align: right; white-space: nowrap; font-variant-numeric: tabular-nums; }
	.good { color: var(--good); font-weight: 600; }
	.top :global(.chev) { flex: 0 0 auto; color: var(--muted); }
</style>
