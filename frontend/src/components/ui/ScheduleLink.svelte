<script>
	// One line on a section page saying when its background tasks run, linking to /schedule
	// where they are edited. Replaces the per-page schedule panels.
	import { onMount } from 'svelte';
	import { Clock, ArrowRight } from 'lucide-svelte';

	let { tasks = [], anchor = '', class: className = '' } = $props();

	let rows = $state([]);

	const DAYS = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];

	function when(t) {
		if (!t.enabled) return 'off';
		const at = t.run_at ? ` at ${t.run_at}` : '';
		const h = t.interval_hours;
		if (h === 24) return `daily${at}`;
		if (h === 168) return `weekly${t.day_of_week != null ? ` on ${DAYS[t.day_of_week]}` : ''}${at}`;
		if (h === 48) return `every 2 days${at}`;
		return `every ${h} h`;
	}

	onMount(async () => {
		try {
			const res = await fetch('/api/schedule');
			if (!res.ok) return;
			const byName = Object.fromEntries((await res.json()).map((t) => [t.task_name, t]));
			rows = tasks.map((n) => byName[n]).filter(Boolean);
		} catch {
			// The line simply doesn't show; the Schedule page reports load errors.
		}
	});
</script>

{#if rows.length}
	<div class="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-[var(--text-muted)] {className}">
		<Clock class="w-3.5 h-3.5 flex-shrink-0" />
		{#each rows as t, i (t.task_name)}
			<span>
				<span class="text-[var(--text-secondary)]">{t.label}</span>
				<span class={t.enabled ? '' : 'text-[var(--text-disabled)]'}>{when(t)}</span>{#if i < rows.length - 1},{/if}
			</span>
		{/each}
		<a href="/schedule{anchor ? `#${anchor}` : ''}"
			class="inline-flex items-center gap-1 text-[var(--text-secondary)] hover:text-[var(--text-primary)] underline underline-offset-2 decoration-[var(--border-interactive)] rounded">
			Edit schedule <ArrowRight class="w-3 h-3" />
		</a>
	</div>
{/if}
