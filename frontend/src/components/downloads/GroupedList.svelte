<script>
	/**
	 * A list grouped by stage or reason: per group a GroupHeader and its rows. A group
	 * without a `name` renders its rows without a header (the finished list is one group).
	 *
	 * groups:     [{ key, dot, name, count, reason, rows }] (lib/downloads/groups.js)
	 * row:        snippet (row, group) -> one row
	 * footer:     optional snippet under the list
	 * empty:      optional snippet shown when no group has rows
	 * groupLimit: rows shown per group before "Show N more" (0 = all)
	 * rowKey:     (row) -> key (default row.id ?? row.key)
	 * groupAction: optional snippet (group) for the right side of each group header
	 */
	import GroupHeader from './GroupHeader.svelte';

	let {
		groups = [],
		row,
		footer = null,
		empty = null,
		groupLimit = 0,
		rowKey = (r) => r?.id ?? r?.key,
		groupAction = null,
		class: className = '',
	} = $props();

	let expanded = $state({});
	let list = $derived((Array.isArray(groups) ? groups : []).filter((g) => g && Array.isArray(g.rows)));
	let total = $derived(list.reduce((n, g) => n + g.rows.length, 0));

	function shown(g) {
		if (!groupLimit || expanded[g.key]) return g.rows;
		return g.rows.slice(0, groupLimit);
	}
</script>

<div class="min-w-0 {className}">
	{#if total === 0 && empty}
		{@render empty()}
	{:else}
		{#each list as g (g.key)}
			{#if g.rows.length || g.name}
				{#if g.name}
					{#snippet action()}{@render groupAction?.(g)}{/snippet}
					<GroupHeader name={g.name} count={g.count ?? g.rows.length} reason={g.reason}
						action={groupAction ? action : null} />
				{/if}
				<div>
					{#each shown(g) as r (rowKey(r))}
						{@render row(r, g)}
					{/each}
				</div>
				{#if groupLimit && g.rows.length > groupLimit}
					<button type="button" class="zlink w-full"
						onclick={() => (expanded = { ...expanded, [g.key]: !expanded[g.key] })}>
						{expanded[g.key] ? 'Show fewer' : `Show ${g.rows.length - groupLimit} more`}
					</button>
				{/if}
			{/if}
		{/each}
	{/if}
	{#if footer}
		<div class="flex items-center justify-between gap-3 flex-wrap pt-3 mt-2 border-t border-[var(--border-subtle)] text-[13px] text-[var(--text-muted)]">
			{@render footer()}
		</div>
	{/if}
</div>
