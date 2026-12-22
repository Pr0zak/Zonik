<script>
	/**
	 * A run in progress, above the live list: its name, when it started, a bar of how it is
	 * going and the same numbers as icon and word, with Cancel for an import this server hands out.
	 *
	 * batch      GET /api/download/batches item (an import still handing out songs) | null
	 * run        GET /api/jobs/runs item with live rows (used when there is no batch) | null
	 * cancelling true while the cancel request runs
	 * onCancel   (batch) => void; no button without it (or without a batch)
	 */
	import { X, Check, Download, Search, Clock, TriangleAlert } from 'lucide-svelte';
	import Button from '../ui/Button.svelte';
	import SplitBar from './SplitBar.svelte';
	import { dayTime, sourceLabel } from '$lib/downloads/stage.js';
	import { runTotals } from '$lib/downloads/groups.js';

	let { batch = null, run = null, cancelling = false, onCancel = null, now = Date.now() } = $props();

	const KIND = { playlist: 'Playlist import', bulk: 'Download all', recommendation: 'Recommendations', scheduled: 'Scheduled run' };
	const n = (v) => (Number.isFinite(Number(v)) ? Number(v) : 0);

	let heading = $derived.by(() => {
		const kind = KIND[batch?.kind ?? run?.kind] || '';
		const label = ((batch?.label ?? run?.label) || '').trim() || sourceLabel(run?.card);
		if (!kind || kind === 'Scheduled run' || label.toLowerCase() === kind.toLowerCase()) return label || kind || 'Import';
		return label ? `${kind}: ${label}` : kind;
	});
	let started = $derived(dayTime(batch?.started_at ?? run?.start, now));
	// The run's rows tell "added" from "already had" and "not found" from other failures; a batch only counts.
	let t = $derived.by(() => {
		if (run) {
			const c = runTotals(run.counts);
			return { ...c, live: Math.max(c.live, n(batch?.live)), waiting: n(batch?.pending), skipped: n(batch?.skipped) };
		}
		return { added: n(batch?.done), had: 0, live: n(batch?.live), missed: n(batch?.failed), notFound: 0, waiting: n(batch?.pending), skipped: n(batch?.skipped) };
	});
	let figures = $derived([
		[t.added, `${t.added.toLocaleString()} added`, Check, 'good'],
		[t.live, `${t.live.toLocaleString()} in progress`, Download, 'acc'],
		[t.waiting, `${t.waiting.toLocaleString()} waiting`, Clock, 'mute'],
		[t.had, `${t.had.toLocaleString()} already had`, Check, 'mute'],
		[t.notFound, `${t.notFound.toLocaleString()} not found`, Search, 'mute'],
		[t.missed - t.notFound, `${(t.missed - t.notFound).toLocaleString()} failed`, TriangleAlert, 'warn'],
		[t.skipped, `${t.skipped.toLocaleString()} skipped`, X, 'mute'],
	].filter(([v]) => v > 0));
</script>

<div class="live">
	<div class="head">
		<b>{heading}</b>
		{#if started}<span>Started {started.replace(/^(Today|Yesterday)/, (d) => d.toLowerCase())}</span>{/if}
		{#if onCancel && batch}
			<Button variant="secondary" size="sm" loading={cancelling} disabled={cancelling} onclick={() => onCancel(batch)}>Cancel import</Button>
		{/if}
	</div>
	<SplitBar added={t.added} had={t.had} live={t.live} missed={t.missed} waiting={t.waiting} />
	<div class="figs">
		{#each figures as [, text, Icon, tone] (text)}
			<span class={tone}><Icon class="w-[15px] h-[15px]" strokeWidth={2.4} />{text}</span>
		{/each}
	</div>
</div>

<style>
	.live { padding: 2px 0 12px; }
	.live + :global(.live) { border-top: 1px solid var(--grid); padding-top: 12px; }
	.head { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 12px; margin-bottom: 8px; }
	.head b { flex: 1 1 auto; min-width: 0; font-size: 15px; font-weight: 600; color: var(--ink); overflow-wrap: anywhere; }
	.head > span { font-size: 13px; color: var(--muted); font-variant-numeric: tabular-nums; }
	.figs { display: flex; flex-wrap: wrap; gap: 4px 16px; margin-top: 8px; font-size: 13px; font-weight: 600; font-variant-numeric: tabular-nums; }
	.figs span { display: inline-flex; align-items: center; gap: 6px; }
	.good { color: var(--good); }
	.acc { color: var(--s1); }
	.warn { color: var(--warn-ink); }
	.mute { color: var(--ink-2); }
</style>
