<script>
	/**
	 * "Needs you": the first section of the dashboard (DESIGN.md: the status block opens every
	 * dashboard and is never more optimistic than the system). Problems from /api/attention,
	 * ranked by severity, each a row with an icon and a word for its state and a link to the page
	 * where it gets fixed; services the health check reports as failing; and Soulseek's state.
	 * Lower-severity rows fold away past the first few.
	 */
	import { onMount } from 'svelte';
	import { CheckCircle2, RefreshCw, ChevronRight, ChevronDown, ChevronUp, TriangleAlert, Info, Activity } from 'lucide-svelte';
	import { formatRelativeTime, soulseekState } from '$lib/utils.js';
	import Section from './ui/Section.svelte';

	let { onsummary = null, health = null, slsk = null } = $props();

	let data = $state(null);
	let loading = $state(true);
	let failed = $state(false);

	const COLLAPSED_ROWS = 3;
	const EXPANDED_KEY = 'zonik.attention.expanded';
	let expanded = $state(false);
	try { expanded = localStorage.getItem(EXPANDED_KEY) === '1'; } catch {}

	function toggle() {
		expanded = !expanded;
		try { localStorage.setItem(EXPANDED_KEY, expanded ? '1' : '0'); } catch {}
	}

	// Services the health check reports as failing are problems too, so the block can never
	// read "Nothing needs you" while one is down.
	// What each service's outage means, in plain words; the raw error stays in the row's tooltip.
	const OUTAGE = {
		redis: { title: 'The task queue (Redis) is down', detail: "Scheduled tasks, downloads and scans can't run until it's back. Logs has the error.", action: 'Logs', href: '/logs' },
		// Last.fm's data is replaced by ListenBrainz, Deezer and MusicBrainz, so only scrobbling and
		// favorites sync depend on it: a review item, not a problem. (A Pro-required refusal comes
		// back as a warning and shows no row at all.)
		lastfm: { severity: 'warning', title: "Last.fm isn't answering", detail: 'Charts, similar tracks and track info come from ListenBrainz, Deezer and MusicBrainz, so this only affects scrobbling and favorites sync to Last.fm.', action: 'Last.fm', href: '/settings?section=lastfm' },
		listenbrainz: { severity: 'warning', title: "ListenBrainz isn't working", detail: 'Similar tracks and genre picks may come back empty and your plays are not sent there. Check the user token in Settings.', action: 'ListenBrainz', href: '/settings?section=listenbrainz' },
		database: { title: 'The database is down', detail: "Nothing can be read or saved until it's back. Logs has the error.", action: 'Logs', href: '/logs' },
	};
	let down = $derived(Object.entries(health?.services || {}).filter(([, v]) => v.status === 'error')
		.map(([name, v]) => {
			const raw = v.message || v.detail || 'The health check reports an error.';
			const o = OUTAGE[name];
			return o ? { key: `svc-${name}`, severity: 'critical', raw, ...o }
				: { key: `svc-${name}`, severity: 'critical', raw, title: `${name.charAt(0).toUpperCase()}${name.slice(1)} is down`, detail: raw, action: 'Settings', href: '/settings' };
		}));

	let items = $derived([...down, ...(data?.items ?? [])]);
	let shown = $derived.by(() => {
		if (expanded) return items;
		const critical = items.filter(i => i.severity === 'critical').length;
		return items.slice(0, Math.max(COLLAPSED_ROWS, critical));
	});
	let hidden = $derived(items.length - shown.length);
	let urgent = $derived(items.some(i => i.severity !== 'info'));

	const KIND = {
		critical: { icon: TriangleAlert, cls: 'crit', word: 'Problem' },
		warning: { icon: TriangleAlert, cls: 'warn', word: 'To review' },
		info: { icon: Info, cls: 'mute', word: 'Note' },
	};

	async function load() {
		loading = true;
		failed = false;
		try {
			const r = await fetch('/api/attention');
			if (!r.ok) throw new Error(String(r.status));
			data = await r.json();
			onsummary?.(data);
		} catch {
			failed = true;
		} finally {
			loading = false;
		}
	}

	onMount(load);
</script>

<Section source="sys" icon={Activity} from="From your server" title="Needs you"
	aside={data ? `Checked ${formatRelativeTime(data.generated_at)}` : ''}>
	{#if loading && !data}
		<div class="space-y-2" aria-busy="true">
			{#each [0, 1, 2] as _}
				<div class="h-12 rounded-lg bg-[var(--surface-2)] animate-pulse"></div>
			{/each}
		</div>
	{:else if failed}
		<div class="zrow">
			<span class="ic warn"><TriangleAlert class="w-5 h-5" /></span>
			<span class="tx"><b>Couldn't check what needs you</b><span>The server didn't answer. Nothing here means "all clear".</span></span>
			<button onclick={load} class="zbtn">Try again</button>
		</div>
	{:else if data}
		{#each shown as item (item.key)}
			{@const k = KIND[item.severity] || KIND.info}
			<a href={item.href} class="zrow group" title={item.raw || null}>
				<span class="ic {k.cls}"><k.icon class="w-5 h-5" /></span>
				<span class="tx">
					<b><span class="sr-only">{k.word}: </span>{item.title}</b>
					<span class="detail">{item.detail}</span>
				</span>
				<span class="act">{item.action}<ChevronRight class="w-5 h-5" /></span>
			</a>
		{/each}
		{#if !urgent}
			<div class="zrow">
				<span class="ic good"><CheckCircle2 class="w-5 h-5" /></span>
				<span class="tx">
					<b>Nothing urgent</b>
					<span>{slsk ? `Soulseek ${soulseekState(slsk).toLowerCase()}, ` : ''}no failures to look at{items.length ? '; the notes above can wait' : ''}.</span>
				</span>
			</div>
		{:else if slsk?.connected}
			<div class="zrow">
				<span class="ic good"><CheckCircle2 class="w-5 h-5" /></span>
				<span class="tx"><b>Soulseek connected</b><span>{slsk.peers ?? 0} peers{slsk.username ? `, signed in as ${slsk.username}` : ''}</span></span>
			</div>
		{:else if slsk && !items.some(i => i.key?.startsWith('soulseek'))}
			<!-- Only when the server's own list has no Soulseek item, so the state is never said twice. -->
			{@const ss = soulseekState(slsk)}
			<a href={ss === 'Not set up' ? '/settings' : '/downloads'} class="zrow">
				<span class="ic mute"><Activity class="w-5 h-5" /></span>
				<span class="tx"><b>Soulseek {ss.toLowerCase()}</b><span>{ss === 'Not set up' ? 'Set it up in Settings to download and share.' : 'Downloads and sharing wait until it connects.'}</span></span>
			</a>
		{/if}
		<div class="foot">
			{#if hidden > 0 || expanded}
				<button onclick={toggle} class="fbtn flex-1">
					{#if expanded}Show less <ChevronUp class="w-4 h-4" />{:else}Show {hidden} more <ChevronDown class="w-4 h-4" />{/if}
				</button>
			{/if}
			<button onclick={load} class="fbtn" aria-label="Check again">
				<RefreshCw class="w-4 h-4 {loading ? 'animate-spin' : ''}" /> Check again
			</button>
		</div>
	{/if}
</Section>

<style>
	.zrow { color: inherit; text-decoration: none; }
	a.zrow:hover .tx b { text-decoration: underline; text-underline-offset: 3px; }
	.tx { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 1px; }
	.tx b { font-size: 15px; font-weight: 600; color: var(--ink); }
	.tx span { font-size: 13px; color: var(--muted); }
	.tx .detail { display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; }
	.ic { width: 34px; height: 34px; border-radius: 10px; display: grid; place-items: center; flex: 0 0 auto; }
	.ic.good { color: var(--good); background: color-mix(in srgb, var(--good) 14%, transparent); }
	.ic.warn { color: var(--warn-ink); background: color-mix(in srgb, var(--warn-ink) 14%, transparent); }
	.ic.crit { color: var(--crit-ink); background: color-mix(in srgb, var(--crit) 22%, transparent); }
	.ic.mute { color: var(--muted); background: var(--surface-2); }
	.act { flex: 0 0 auto; display: inline-flex; align-items: center; gap: 2px; font-size: 13px; font-weight: 600; color: var(--muted); }
	@media (max-width: 480px) { .act :global(svg) { display: none; } .act { font-size: 12.5px; } }
	.zbtn {
		flex: 0 0 auto; min-height: 40px; padding: 0 12px; border-radius: 10px; font-size: 13.5px; font-weight: 600;
		background: var(--surface-2); color: var(--ink); border: 1px solid var(--grid);
	}
	.foot { display: flex; gap: 4px; margin-top: 4px; justify-content: flex-end; }
	.fbtn {
		display: inline-flex; align-items: center; justify-content: center; gap: 6px; min-height: 44px; padding: 0 12px;
		border-radius: 10px; font-size: 14px; font-weight: 600; color: var(--ink-2);
	}
	.fbtn:hover { background: color-mix(in srgb, var(--src) 12%, transparent); color: var(--ink); }
</style>
