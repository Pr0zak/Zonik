<script>
	/** A group's name and count inside a downloads list, with its reason under it and an optional action. */
	let { name = '', count = null, reason = '', action = null } = $props();
</script>

<div class="gh">
	<div class="tx">
		<h3>{name}{#if count != null}<span>{Number(count).toLocaleString()}</span>{/if}</h3>
		{#if reason}<p>{reason.charAt(0).toUpperCase() + reason.slice(1)}</p>{/if}
	</div>
	{#if action}{@render action()}{/if}
</div>

<style>
	.gh { display: flex; align-items: center; gap: 12px; padding: 14px 0 4px; }
	.tx { flex: 1; min-width: 0; }
	h3 { margin: 0; font-size: 15px; line-height: 20px; font-weight: 700; color: var(--ink); }
	h3 span { margin-left: 8px; font-weight: 600; color: var(--muted); font-variant-numeric: tabular-nums; }
	p { margin: 0; font-size: 13px; line-height: 18px; color: var(--muted); }
</style>
