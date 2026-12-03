<script>
	// Weekday × hour heatmap of plays (server-local time), optionally tinted by
	// the genre family you played most in each slot. Plain colour is the
	// listening (Last.fm) source colour; brightness is mixed in, not opacity.
	import { onMount } from 'svelte';
	import { familyColor } from '../map/explore.js';
	import { api } from '$lib/api.js';

	let clock = $state(null);
	let failed = $state(false);
	let byGenre = $state(false);
	let pick = $state(null); // { wd, hr } the cell touched or pointed at

	const DAYS = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
	const hourLabel = (hr) => (hr === 0 ? '12a' : hr === 12 ? '12p' : hr > 12 ? `${hr - 12}p` : `${hr}a`);

	// Same colour per family as the Music Map; ordered by how often it tops a slot.
	const familyColors = $derived.by(() => {
		if (!clock) return new Map();
		const counts = new Map();
		for (const row of clock.genre_grid) for (const g of row) if (g) counts.set(g, (counts.get(g) || 0) + 1);
		const ordered = [...counts.entries()].sort((a, b) => b[1] - a[1]).map((e) => e[0]);
		return new Map(ordered.map((g) => [g, familyColor(g)]));
	});

	// The busiest slot, for the text alternative and the resting readout.
	const peak = $derived.by(() => {
		if (!clock) return null;
		let best = null;
		clock.grid.forEach((row, wd) => row.forEach((c, hr) => { if (c && (!best || c > best.c)) best = { wd, hr, c }; }));
		return best;
	});

	function cellStyle(wd, hr) {
		const c = clock.grid[wd][hr];
		if (!c) return 'background:var(--surface-2)';
		const pct = Math.round(20 + 80 * (c / (clock.max || 1)));
		const col = byGenre ? familyColors.get(clock.genre_grid[wd][hr]) || 'var(--src-fm)' : 'var(--src-fm)';
		return `background:color-mix(in srgb, ${col} ${pct}%, var(--surface-2))`;
	}

	function cellText(wd, hr) {
		const c = clock.grid[wd][hr];
		const g = clock.genre_grid[wd][hr];
		return `${DAYS[wd]} ${hourLabel(hr)}: ${c} ${c === 1 ? 'play' : 'plays'}${g ? ', mostly ' + g : ''}`;
	}

	onMount(async () => {
		try { clock = await api.getListeningClock(); } catch { failed = true; }
	});
</script>

<div>
	<div class="flex items-center justify-between mb-2 flex-wrap gap-x-3">
		<p class="text-[13px] text-[var(--muted)]">{clock ? clock.total.toLocaleString() : '…'} plays by weekday and hour (server time)</p>
		<label class="text-[13px] text-[var(--ink-2)] flex items-center gap-2 cursor-pointer min-h-[44px] md:min-h-[32px]">
			<input type="checkbox" bind:checked={byGenre} class="w-4 h-4 accent-[var(--src-fm)]" /> Colour by genre
		</label>
	</div>
	{#if failed}
		<p class="text-sm text-[var(--muted)]">Couldn't load the listening clock.</p>
	{:else if !clock}
		<p class="text-sm text-[var(--muted)]">Loading…</p>
	{:else}
		<!-- svelte-ignore a11y_no_static_element_interactions -->
		<div class="grid gap-[3px] w-full" style="grid-template-columns: 32px repeat(24, minmax(0, 1fr)); touch-action: pan-y;"
			role="img"
			aria-label={peak ? `Heatmap of ${clock.total.toLocaleString()} plays by weekday and hour; busiest ${cellText(peak.wd, peak.hr)}.` : 'Heatmap of plays by weekday and hour; no plays yet.'}
			onpointerleave={() => (pick = null)}>
			<div></div>
			{#each Array(24) as _, hr}
				<div class="text-[11px] text-[var(--muted)] text-center">{hr % 3 === 0 ? hourLabel(hr) : ''}</div>
			{/each}
			{#each DAYS as day, wd}
				<div class="text-[11px] text-[var(--muted)] flex items-center">{day}</div>
				{#each Array(24) as _, hr}
					<!-- svelte-ignore a11y_no_static_element_interactions -->
					<div class="h-6 rounded-sm" style="{cellStyle(wd, hr)}{pick?.wd === wd && pick?.hr === hr ? ';outline:2px solid var(--ink);outline-offset:-1px' : ''}"
						title={cellText(wd, hr)}
						onpointerenter={() => (pick = { wd, hr })}
						onpointerdown={() => (pick = { wd, hr })}></div>
				{/each}
			{/each}
		</div>
		<p class="text-[13px] text-[var(--ink-2)] mt-2 min-h-[20px]" aria-live="polite">
			{#if pick}{cellText(pick.wd, pick.hr)}
			{:else if peak}Busiest: {cellText(peak.wd, peak.hr)}. Touch or point at a cell for its count.
			{:else}No plays yet. Plays from your apps fill this in.{/if}
		</p>
		{#if byGenre}
			<div class="flex flex-wrap gap-x-3 gap-y-1 mt-2 text-[12px] text-[var(--ink-2)]">
				{#each [...familyColors.entries()] as [g, col]}
					<span class="flex items-center gap-1"><span class="w-2.5 h-2.5 rounded-sm" style="background:{col}"></span>{g}</span>
				{/each}
			</div>
		{/if}
		<p class="text-[12px] text-[var(--muted)] mt-1">Brighter cells mean more plays.</p>
	{/if}
</div>
