<script>
	let {
		checked = false,
		onchange = null,
		disabled = false,
		size = 'md',
		color = 'var(--color-accent)',
		label = '',
		ariaLabel = 'On or off',
		class: className = '',
	} = $props();

	const sizes = {
		sm: { track: 'w-7 h-4', thumb: 'w-3 h-3', on: 'left-[14px]', off: 'left-0.5' },
		md: { track: 'w-8 h-5', thumb: 'w-4 h-4', on: 'left-[14px]', off: 'left-0.5' },
		lg: { track: 'w-11 h-6', thumb: 'w-5 h-5', on: 'left-[22px]', off: 'left-0.5' },
	};

	let s = $derived(sizes[size] || sizes.md);
</script>

<label class="inline-flex items-center gap-2 min-h-[44px] md:min-h-0 {disabled ? 'cursor-not-allowed' : 'cursor-pointer'} {className}">
	<button
		type="button"
		role="switch"
		aria-checked={checked}
		aria-label={label ? undefined : ariaLabel}
		onclick={() => !disabled && onchange?.(!checked)}
		{disabled}
		class="{s.track} rounded-full transition-colors relative flex-shrink-0 border"
		style="background: {disabled ? 'var(--disabled-fill)' : checked ? color : 'var(--surface-2)'}; border-color: {checked && !disabled ? color : 'var(--control-edge)'}"
	>
		<span class="absolute top-1/2 -translate-y-1/2 {s.thumb} rounded-full transition-[left] shadow-sm
			{checked ? s.on : s.off}" style="background: {disabled ? 'var(--disabled-ink)' : checked ? '#fff' : 'var(--ink-2)'}"></span>
	</button>
	{#if label}
		<span class="text-sm {disabled ? 'text-[var(--disabled-ink)]' : 'text-[var(--text-secondary)]'}">{label}</span>
	{/if}
</label>
