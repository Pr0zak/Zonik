<script>
	/**
	 * Downloads: the Soulseek status section (replaces the old tile strip, DESIGN.md rule 5).
	 * The connection state in the soulseekState() words, then transfers, search pacing, the queue
	 * and what was added, each a row with an icon and a sentence. The four figure rows link to the
	 * lane they describe (filtered where it makes sense), so they still work as filters and Back
	 * steps back out of them.
	 *
	 * status:     GET /api/download/status (limits, stages, aggregate_speed, pacer, soulseek)
	 * summary:    GET /api/jobs/summary (outcomes, failed, last_finished)
	 * backlog:    tracks not yet submitted (batches API) | null when not counted
	 * nextRun:    { at: ISO, label } | null
	 * scopePhrase: 'today' | 'in the last 7 days' | 'in the last 30 days'
	 * active:     'transferring' | 'searching' | 'queue' | 'added' | null (the row whose lane is showing)
	 * hrefFor:    (key) => href of that row's lane
	 * admin:      may open Settings (where Soulseek is set up)
	 * now:        the page's 1 s tick (ms)
	 */
	import { Radio, CheckCircle2, TriangleAlert, Loader2, PlugZap, ArrowDownToLine, Search, ListOrdered, Disc3, ChevronRight } from 'lucide-svelte';
	import { formatSpeed, soulseekState } from '$lib/utils.js';
	import { clockTime, formatDurationWords, plural } from '$lib/downloads/stage.js';
	import Section from '../ui/Section.svelte';

	let {
		status = null,
		summary = null,
		backlog = null,
		nextRun = null,
		scopePhrase = 'today',
		active = null,
		hrefFor = () => '/downloads',
		admin = false,
		now = Date.now(),
	} = $props();

	const n = (v) => (Number.isFinite(Number(v)) ? Number(v) : 0);

	function age(seconds) {
		const s = Math.max(0, Math.floor(seconds));
		if (s < 60) return `${s} s`;
		if (s < 3600) return `${Math.floor(s / 60)} min`;
		return formatDurationWords(s);
	}

	let loaded = $derived(!!status);
	let limits = $derived(status?.limits || {});
	let stages = $derived(status?.stages || {});
	let pacer = $derived(status?.pacer || {});
	let slsk = $derived(status?.soulseek || null);
	let state = $derived(loaded ? soulseekState(slsk) : null);

	// Where the Soulseek state leads: Settings while it is not set up (admins), else its stats.
	let slskHref = $derived(state === 'Not set up' ? (admin ? '/settings#soulseek' : '') : '/stats');
	let slskAction = $derived(state === 'Not set up' ? 'Settings' : 'Stats');

	let conn = $derived.by(() => {
		if (!loaded) return { cls: 'mute', icon: Radio, word: 'Checking', detail: 'Asking the server about Soulseek' };
		if (state === 'Not set up') {
			return { cls: 'mute', icon: PlugZap, word: 'Not set up', detail: admin ? 'The Soulseek client is not running. Add an account in Settings to download and share.' : 'The Soulseek client is not running. An admin can set it up in Settings.' };
		}
		if (state === 'Connected') {
			const bits = [`up ${formatDurationWords(n(slsk.uptime_seconds)) || '0 s'}`, plural(n(slsk.reconnects), 'reconnect')];
			if (slsk.username) bits.push(`signed in as ${slsk.username}`);
			return { cls: 'good', icon: CheckCircle2, word: 'Connected', detail: `${bits.join(', ')}.` };
		}
		const wait = n(limits.reconnect_wait_s) || 30;
		const since = Number(slsk?.disconnected_since);
		const down = since > 0 ? `Down for ${age(n(now) / 1000 - since)}; ` : '';
		if (state === 'Connecting') {
			return { cls: 'warn', icon: Loader2, spin: true, word: 'Connecting', detail: `${down}jobs wait ${wait} s for it, then fail.` };
		}
		return { cls: 'crit', icon: TriangleAlert, word: 'Disconnected', detail: `${down}jobs wait ${wait} s for it, then fail.` };
	});

	let transfers = $derived.by(() => {
		const moving = n(stages.transferring);
		const slots = n(limits.transfer_slots);
		const waiting = n(stages.waiting_slot);
		const head = slots ? `${moving} of ${plural(slots, 'transfer slot')} in use` : `${moving} transferring`;
		let detail;
		if (moving > 0) {
			const bits = [formatSpeed(n(status?.aggregate_speed)) || 'Starting'];
			if (waiting > 0) bits.push(`${waiting} waiting for a slot`);
			detail = bits.join(', ');
		} else if (waiting > 0) {
			detail = `${waiting} waiting for a slot`;
		} else {
			const last = clockTime(summary?.last_finished?.finished_at);
			detail = last ? `Idle since ${last}` : 'Idle';
		}
		return { head, detail };
	});

	let searches = $derived.by(() => {
		const searching = n(stages.searching);
		const slots = n(limits.search_slots);
		const waiting = n(stages.pacer_waiting) + n(stages.queue_search);
		const sent = n(pacer.sent_last_minute);
		const perMin = n(limits.searches_per_minute);
		const gap = n(limits.search_min_interval_s);
		const head = slots ? `${searching} of ${plural(slots, 'search slot')} in use` : `${searching} searching`;
		const rule = perMin ? `at most ${perMin} a minute${gap ? `, ${gap} s apart` : ''}` : '';
		let detail;
		if (!searching && !waiting && !sent) detail = `Search pacing idle${rule ? `, ${rule}` : ''}`;
		else detail = `${waiting} waiting, ${sent}${perMin ? ` of ${perMin}` : ''} sent this minute${gap ? `, ${gap} s apart` : ''}`;
		return { head, detail };
	});

	let queue = $derived.by(() => {
		const live = n(stages.live);
		const hasBacklog = backlog != null && Number.isFinite(Number(backlog));
		const back = hasBacklog ? n(backlog) : 0;
		let head;
		let detail;
		if (live > 0 || back > 0) {
			head = back > 0 ? `${live} live, ${back} not yet submitted` : `${live} live`;
			detail = hasBacklog ? 'Sorted by stage in the Live list' : 'Imports not yet submitted are not counted';
		} else {
			head = 'Nothing queued';
			if (nextRun?.at) {
				const at = clockTime(nextRun.at);
				detail = nextRun.label ? `Next run ${at}: ${nextRun.label}` : `Next run ${at}`;
			} else detail = 'No scheduled run is waiting';
		}
		return { head, detail };
	});

	let added = $derived.by(() => {
		const o = summary?.outcomes || {};
		return {
			head: summary ? `${(n(o.new) + n(o.replaced)).toLocaleString()} added ${scopePhrase}` : `Added ${scopePhrase}`,
			had: n(o.already_had),
			failed: n(summary?.failed?.total),
		};
	});
</script>

{#snippet figure(key, Icon, head, detail)}
	<a href={hrefFor(key)} class="zrow srow" data-sveltekit-noscroll aria-current={active === key ? 'true' : undefined}>
		<span class="ic acc"><Icon class="w-5 h-5" /></span>
		<span class="tx"><b>{head}</b><span>{@render detail()}</span></span>
		<span class="act" aria-hidden="true">{#if active === key}<span class="on">Showing</span>{:else}<ChevronRight class="w-5 h-5" />{/if}</span>
	</a>
{/snippet}

{#snippet tDetail()}{transfers.detail}{/snippet}
{#snippet sDetail()}{searches.detail}{/snippet}
{#snippet qDetail()}{queue.detail}{/snippet}
{#snippet aDetail()}
	{#if summary}{added.had.toLocaleString()} already had, <span class={added.failed ? 'bad' : ''}>{added.failed.toLocaleString()} failed</span>{:else}Not counted yet{/if}
{/snippet}

<Section source="slsk" icon={Radio} from="From Soulseek" title="Soulseek" href={state && state !== 'Not set up' ? '/stats' : ''}>
	<svelte:element this={slskHref ? 'a' : 'div'} href={slskHref || undefined} class="zrow srow">
		<span class="ic {conn.cls}"><conn.icon class="w-5 h-5 {conn.spin ? 'animate-spin' : ''}" /></span>
		<span class="tx"><b>{conn.word}</b><span>{conn.detail}</span></span>
		{#if slskHref}<span class="act"><span class="word">{slskAction}</span><ChevronRight class="w-5 h-5" /></span>{/if}
	</svelte:element>
	{#if loaded}
		{@render figure('transferring', ArrowDownToLine, transfers.head, tDetail)}
		{@render figure('searching', Search, searches.head, sDetail)}
		{@render figure('queue', ListOrdered, queue.head, qDetail)}
		{@render figure('added', Disc3, added.head, aDetail)}
	{/if}
</Section>

<style>
	.zrow { color: inherit; text-decoration: none; }
	a.zrow:hover .tx b { text-decoration: underline; text-underline-offset: 3px; }
	.srow[aria-current='true'] .tx b { color: color-mix(in srgb, var(--src) 70%, #fff); }
	.tx { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 1px; }
	.tx b { font-size: 15px; font-weight: 600; color: var(--ink); font-variant-numeric: tabular-nums; }
	.tx > span { font-size: 13px; color: var(--muted); font-variant-numeric: tabular-nums; }
	.tx .bad { color: var(--crit-ink); }
	.ic { width: 34px; height: 34px; border-radius: 10px; display: grid; place-items: center; flex: 0 0 auto; }
	.ic.good { color: var(--good); background: color-mix(in srgb, var(--good) 14%, transparent); }
	.ic.warn { color: var(--warn-ink); background: color-mix(in srgb, var(--warn-ink) 14%, transparent); }
	.ic.crit { color: var(--crit-ink); background: color-mix(in srgb, var(--crit) 22%, transparent); }
	.ic.mute { color: var(--muted); background: var(--surface-2); }
	.ic.acc { color: color-mix(in srgb, var(--src) 70%, #fff); background: color-mix(in srgb, var(--src) 18%, transparent); }
	.act { flex: 0 0 auto; display: inline-flex; align-items: center; gap: 2px; font-size: 13px; font-weight: 600; color: var(--muted); }
	.act .on { color: color-mix(in srgb, var(--src) 70%, #fff); }
	/* Phones: the chevron alone, so the state's sentence keeps the width. */
	@media (max-width: 480px) { .act .word { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; } }
</style>
