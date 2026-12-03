<script>
	import { Clock, Play, Download } from 'lucide-svelte';
	import Button from './Button.svelte';
	import { parseUTC, formatDateTime } from '$lib/utils.js';

	let {
		taskName,
		label = '',
		enabled = false,
		intervalHours = 24,
		runAt = '',
		dayOfWeek = null,
		count = null,
		lastRunAt = null,
		countLabel = 'Limit',
		running = false,
		autoDownload = null,
		onToggle = () => {},
		onUpdate = () => {},
		onRun = () => {},
		onToggleAutoDownload = null,
	} = $props();

	const intervalOptions = [
		{ value: 6, label: '6h' },
		{ value: 12, label: '12h' },
		{ value: 24, label: '24h' },
		{ value: 48, label: '2d' },
		{ value: 168, label: '7d' },
	];

	const dayOptions = [
		{ value: 0, label: 'Mon' },
		{ value: 1, label: 'Tue' },
		{ value: 2, label: 'Wed' },
		{ value: 3, label: 'Thu' },
		{ value: 4, label: 'Fri' },
		{ value: 5, label: 'Sat' },
		{ value: 6, label: 'Sun' },
	];
</script>

<!-- Wraps on narrow screens: name on the first line, the controls on a second, indented under it. -->
<div class="flex flex-wrap items-center gap-x-3 gap-y-2 py-2">
	<!-- Toggle -->
	<button
		type="button"
		role="switch"
		aria-checked={enabled}
		aria-label={label ? `Toggle ${label}` : 'Toggle schedule'}
		title={label ? `${enabled ? 'Disable' : 'Enable'} ${label}` : (enabled ? 'Disable schedule' : 'Enable schedule')}
		onclick={onToggle}
		class="zbtn-hit w-8 h-5 rounded-full transition-colors relative flex-shrink-0 border
			{enabled ? 'bg-[var(--color-accent)] border-[var(--color-accent)]' : 'bg-[var(--surface-2)] border-[var(--control-edge)]'}">
		<span class="absolute top-1/2 -translate-y-1/2 w-4 h-4 rounded-full transition-[left] shadow-sm
			{enabled ? 'left-[13px] bg-white' : 'left-0.5 bg-[var(--ink-2)]'}"></span>
	</button>

	<!-- Label + Last run -->
	{#if label}
		<span class="text-xs text-[var(--text-secondary)] font-medium min-w-0">{label}</span>
	{/if}
	{#if lastRunAt}
		<span class="text-xs text-[var(--text-muted)] font-mono flex-shrink-0" title="{formatDateTime(lastRunAt)}">
			{(() => {
				const diff = Math.max(0, Date.now() - parseUTC(lastRunAt));
				const mins = Math.floor(diff / 60000);
				if (mins < 1) return 'just now';
				if (mins < 60) return `${mins}m ago`;
				const hrs = Math.floor(mins / 60);
				if (hrs < 24) return `${hrs}h ago`;
				const days = Math.floor(hrs / 24);
				return `${days}d ago`;
			})()}
		</span>
	{/if}

	<!-- Auto-download toggle (inline) -->
	{#if onToggleAutoDownload}
		<button
			type="button"
			aria-pressed={!!autoDownload}
			onclick={onToggleAutoDownload}
			class="flex items-center gap-1 px-1.5 py-0.5 rounded text-xs font-medium transition-colors flex-shrink-0
				{autoDownload ? 'bg-green-500/15 text-green-400' : 'bg-[var(--surface-container-high)] text-[var(--text-muted)] hover:text-[var(--text-primary)]'}"
			title="{autoDownload ? 'Auto-download enabled — missing tracks will be downloaded after scan' : 'Enable auto-download of missing tracks after scan'}"
			aria-label="{autoDownload ? 'Auto-download enabled — missing tracks will be downloaded after scan' : 'Enable auto-download of missing tracks after scan'}">
			<Download class="w-3 h-3" />
			Auto-download
		</button>
	{/if}

	<div class="flex flex-wrap items-center gap-2 w-full pl-11 sm:w-auto sm:pl-0 sm:ml-auto">
		<!-- Interval -->
		<select value={intervalHours}
			aria-label="Interval"
			onchange={(e) => onUpdate({ interval_hours: parseInt(e.target.value) })}
			class="bg-[var(--surface-lowest)] border border-[var(--control-edge)] rounded px-1.5 py-1 text-xs text-[var(--text-body)] focus:outline-none">
			{#each intervalOptions as opt}
				<option value={opt.value} selected={opt.value === intervalHours}>{opt.label}</option>
			{/each}
		</select>

		<!-- Time -->
		<input type="time" value={runAt || ''}
			aria-label="Run time"
			onchange={(e) => onUpdate({ run_at: e.target.value })}
			class="bg-[var(--surface-lowest)] border border-[var(--control-edge)] rounded px-1.5 py-1 text-xs text-[var(--text-body)] w-[104px] focus:outline-none" />

		<!-- Day of week (for weekly tasks) -->
		{#if dayOfWeek !== null && dayOfWeek !== undefined}
			<select value={dayOfWeek}
				aria-label="Day of week"
				onchange={(e) => onUpdate({ day_of_week: parseInt(e.target.value) })}
				class="bg-[var(--surface-lowest)] border border-[var(--control-edge)] rounded px-1.5 py-1 text-xs text-[var(--text-body)] focus:outline-none">
				{#each dayOptions as opt}
					<option value={opt.value} selected={opt.value === dayOfWeek}>{opt.label}</option>
				{/each}
			</select>
		{/if}

		<!-- Count -->
		{#if count !== null && count !== undefined}
			<label class="flex items-center gap-1.5 text-xs text-[var(--text-muted)]">
				{countLabel}
				<input type="number" value={count} min="1" max="1000"
					onchange={(e) => onUpdate({ count: parseInt(e.target.value) })}
					class="bg-[var(--surface-lowest)] border border-[var(--control-edge)] rounded px-1.5 py-1 text-xs text-[var(--text-body)] w-16 focus:outline-none" />
			</label>
		{/if}

		<!-- Run -->
		<Button
			variant="default"
			size="sm"
			loading={running}
			onclick={onRun}
			title={label ? `Run ${label} now` : 'Run task now'}
			aria-label={label ? `Run ${label} now` : 'Run task now'}
		>
			<Play class="w-3 h-3" />
		</Button>
	</div>

</div>
