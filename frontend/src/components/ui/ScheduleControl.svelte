<script>
	// One scheduled task as a row: a switch that carries the task name, a Run button, when it runs next
	// and last ran, then its timing fields labelled in words ("Every", "At", "On"). Phone first: every
	// control is at least 44 px tall below md, and fields use 16 px text so iOS doesn't zoom.
	import { Play, Download, ChevronDown } from 'lucide-svelte';
	import Button from './Button.svelte';
	import { parseUTC, formatDateTime, formatCountdown, formatWhen } from '$lib/utils.js';

	let {
		taskName,
		label = '',
		enabled = false,
		intervalHours = 24,
		runAt = '',
		dayOfWeek = null,
		count = null,
		lastRunAt = null,
		// ISO time of the next run as the server computes it (GET /api/schedule next_run_at).
		// undefined hides the "Next" line (callers that don't pass it); null means it won't run.
		nextRunAt = undefined,
		// True while the task queue (Redis) is down: nothing runs, whatever the schedule says.
		queueDown = false,
		countLabel = 'Limit',
		running = false,
		autoDownload = null,
		onToggle = () => {},
		onUpdate = () => {},
		onRun = () => {},
		onToggleAutoDownload = null,
		// Extra lines under the timing fields (description, task-specific options).
		children = undefined,
	} = $props();

	const intervalOptions = [
		{ value: 6, label: '6 hours' },
		{ value: 12, label: '12 hours' },
		{ value: 24, label: 'day' },
		{ value: 48, label: '2 days' },
		{ value: 168, label: 'week' },
	];
	// A stored interval the list doesn't offer still shows as itself instead of a blank select.
	let intervals = $derived(
		intervalHours && !intervalOptions.some((o) => o.value === intervalHours)
			? [...intervalOptions, { value: intervalHours, label: `${intervalHours} hours` }].sort((a, b) => a.value - b.value)
			: intervalOptions,
	);

	const dayOptions = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'].map((label, value) => ({ value, label }));

	const id = $derived(`sc-${taskName}`);
	const field = 'min-h-[44px] md:min-h-[32px] bg-[var(--surface-lowest)] border border-[var(--control-edge)] rounded-md px-2 text-base md:text-sm text-[var(--text-body)] focus:outline-none focus:border-[var(--s1)]';

	function ago(iso) {
		const mins = Math.floor(Math.max(0, Date.now() - parseUTC(iso)) / 60000);
		if (mins < 1) return 'just now';
		if (mins < 60) return `${mins} min ago`;
		const hrs = Math.floor(mins / 60);
		if (hrs < 24) return `${hrs} h ago`;
		const days = Math.floor(hrs / 24);
		return days === 1 ? '1 day ago' : `${days} days ago`;
	}
	const lowerFirst = (s) => (s ? s[0].toLowerCase() + s.slice(1) : s);

	// The settings fold away so the page lists tasks, not 18 open forms; one line says
	// how the task is set, with the UTC clock time also in the viewer's own time.
	let open = $state(false);
	function localTime(hhmm) {
		const [h, m] = String(hhmm || '').split(':').map(Number);
		if (!Number.isFinite(h) || !Number.isFinite(m)) return '';
		const d = new Date();
		d.setUTCHours(h, m, 0, 0);
		return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
	}
	let summary = $derived.by(() => {
		const every = intervals.find((o) => o.value === intervalHours)?.label || `${intervalHours} hours`;
		const parts = [`Every ${every}`];
		if (intervalHours >= 168 && intervalHours % 168 === 0 && dayOfWeek !== null && dayOfWeek !== undefined)
			parts[0] += ` on ${dayOptions[dayOfWeek]?.label ?? ''}`;
		if (runAt) parts[0] += ` at ${runAt} UTC (${localTime(runAt)} your time)`;
		if (count !== null && count !== undefined) parts.push(`${countLabel.toLowerCase()} ${count}`);
		if (autoDownload !== null) parts.push(autoDownload ? 'auto-download on' : 'auto-download off');
		return parts.join(', ');
	});
</script>

<div class="py-2">
	<div class="flex items-center gap-2">
		<!-- The switch and the task name are one control, so the whole name is the hit area. -->
		<button
			type="button"
			role="switch"
			aria-checked={enabled}
			aria-describedby="{id}-status"
			title={label ? `${enabled ? 'Switch off' : 'Switch on'} ${label}` : (enabled ? 'Switch off the schedule' : 'Switch on the schedule')}
			onclick={onToggle}
			class="flex-1 min-w-0 flex items-center gap-3 min-h-[44px] text-left rounded-md">
			<span class="w-10 h-6 rounded-full transition-colors relative flex-shrink-0 border
				{enabled ? 'bg-[var(--color-accent)] border-[var(--color-accent)]' : 'bg-[var(--surface-2)] border-[var(--control-edge)]'}"
				aria-hidden="true">
				<span class="absolute top-1/2 -translate-y-1/2 w-5 h-5 rounded-full transition-[left] shadow-sm
					{enabled ? 'left-[17px] bg-white' : 'left-0.5 bg-[var(--ink-2)]'}"></span>
			</span>
			<span class="text-[15px] font-semibold min-w-0 {enabled ? 'text-[var(--ink)]' : 'text-[var(--ink-2)]'}">
				{label || (enabled ? 'On a schedule' : 'Off')}
			</span>
		</button>

		<Button
			variant="default"
			size="md"
			class="min-h-[44px] md:min-h-[36px] flex-shrink-0"
			loading={running}
			onclick={onRun}
			title={label ? `Run ${label} now` : 'Run task now'}
			aria-label={label ? `Run ${label} now` : 'Run task now'}
		>
			{#if !running}<Play class="w-4 h-4" />{/if}
			Run
		</Button>
	</div>

	<!-- Under the name: when it runs next and when it last ran, each with its date. -->
	<div id="{id}-status" class="pl-[52px] -mt-1 flex flex-col gap-0.5 text-[13px]">
		{#if running}
			<span class="font-semibold" style="color: var(--good)">Running now</span>
		{/if}
		{#if !enabled}
			<span class="text-[var(--muted)]">Off: it runs only when you press Run</span>
		{:else if queueDown}
			<span class="font-semibold" style="color: var(--warn-ink)">Won't run while Redis is down</span>
		{:else if nextRunAt}
			<span class="text-[var(--ink-2)]">Next: <span class="font-semibold">{lowerFirst(formatCountdown(nextRunAt))}</span></span>
		{:else if nextRunAt === null}
			<span class="font-semibold" style="color: var(--warn-ink)">Won't run: the run time isn't a valid time of day</span>
		{/if}
		<span class="text-[var(--muted)]" title={lastRunAt ? formatDateTime(lastRunAt) : undefined}>
			Last: {lastRunAt ? `${ago(lastRunAt)} · ${formatWhen(lastRunAt)}` : 'never'}
		</span>
	</div>

	<!-- How it is set, in one line; the fields open under it. -->
	<button type="button" class="pl-[52px] mt-1 flex items-center gap-1.5 min-h-[44px] md:min-h-[32px] text-left text-[13px] text-[var(--ink-2)] hover:text-[var(--ink)]"
		aria-expanded={open} aria-controls="{id}-fields" onclick={() => (open = !open)}>
		<span class="min-w-0">{summary}</span>
		<ChevronDown class="w-4 h-4 flex-shrink-0 transition-transform {open ? 'rotate-180' : ''}" aria-hidden="true" />
		<span class="sr-only">{open ? 'Hide settings' : 'Change settings'}</span>
	</button>

	{#if open}
	<div id="{id}-fields">
	<!-- Timing fields, labelled so "24 h" next to "03:00" doesn't read as a clock setting. -->
	<div class="pl-[52px] mt-2 flex flex-wrap items-center gap-x-4 gap-y-2 text-sm text-[var(--muted)]">
		<label class="flex items-center gap-2">
			Every
			<select value={intervalHours}
				onchange={(e) => onUpdate({ interval_hours: parseInt(e.target.value) })}
				class={field}>
				{#each intervals as opt (opt.value)}
					<option value={opt.value} selected={opt.value === intervalHours}>{opt.label}</option>
				{/each}
			</select>
		</label>

		<label class="flex items-center gap-2" title="The server runs tasks on UTC time">
			At
			<input type="time" value={runAt || ''}
				onchange={(e) => onUpdate({ run_at: e.target.value })}
				class="{field} w-[9.5rem] md:w-[8rem]" />
			<span class="text-xs">UTC</span>
		</label>

		<!-- The day only counts for a weekly task (backend/api/schedule.is_due). -->
		{#if dayOfWeek !== null && dayOfWeek !== undefined && intervalHours >= 168 && intervalHours % 168 === 0}
			<label class="flex items-center gap-2">
				On
				<select value={dayOfWeek}
					onchange={(e) => onUpdate({ day_of_week: parseInt(e.target.value) })}
					class={field}>
					{#each dayOptions as opt (opt.value)}
						<option value={opt.value} selected={opt.value === dayOfWeek}>{opt.label}</option>
					{/each}
				</select>
			</label>
		{/if}

		{#if count !== null && count !== undefined}
			<label class="flex items-center gap-2">
				{countLabel}
				<input type="number" value={count} min="1" max="1000" inputmode="numeric"
					onchange={(e) => onUpdate({ count: parseInt(e.target.value) })}
					class="{field} w-20" />
			</label>
		{/if}

		{#if onToggleAutoDownload}
			<button
				type="button"
				aria-pressed={!!autoDownload}
				onclick={onToggleAutoDownload}
				class="flex items-center gap-1.5 min-h-[44px] md:min-h-[32px] px-3 rounded-md text-sm font-medium transition-colors
					{autoDownload ? 'bg-[color-mix(in_srgb,var(--good)_16%,transparent)] text-[var(--good)]' : 'bg-[var(--surface-2)] text-[var(--ink-2)] hover:text-[var(--ink)]'}"
				title={autoDownload ? 'Downloads missing tracks after each run' : 'Download missing tracks after each run'}>
				<Download class="w-4 h-4" />
				Auto-download{autoDownload ? ' on' : ' off'}
			</button>
		{/if}
	</div>

	{#if children}
		<div class="pl-[52px] mt-2">{@render children()}</div>
	{/if}
	</div>
	{/if}
</div>
