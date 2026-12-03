<script>
	let {
		options = [],
		value = null,
		onchange,
		variant = 'solid',
		class: className = '',
	} = $props();

	// The active pill is a tint of its colour with white text and a coloured edge: readable for any
	// colour a caller passes, with no glow (DESIGN.md).
	function activeStyle(color = 'accent') {
		const cssVar = color.startsWith('var(') || color.startsWith('#') ? color : `var(--color-${color}, var(--color-accent))`;
		const strength = variant === 'outline' ? 18 : 26;
		return `background: color-mix(in srgb, ${cssVar} ${strength}%, var(--surface)); color: var(--ink); box-shadow: inset 0 0 0 1px color-mix(in srgb, ${cssVar} 70%, transparent);`;
	}

	const inactiveClasses = {
		solid: 'bg-[var(--surface-container-high)] text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-container-highest)]',
		outline: 'bg-[var(--surface-container)] text-[var(--text-secondary)] ghost-border hover:text-[var(--text-primary)] hover:bg-[var(--surface-container-high)]',
	};
</script>

<div class="flex gap-1.5 flex-wrap {className}">
	{#each options as opt}
		{@const isActive = value === opt.value}
		<button
			aria-pressed={isActive}
			onclick={() => onchange?.(opt.value)}
			style={isActive ? activeStyle(opt.color || 'accent') : ''}
			class="px-3 py-1.5 rounded-lg text-xs font-medium transition-colors duration-150 whitespace-nowrap flex items-center gap-1.5 min-h-[44px] md:min-h-0 {isActive ? 'font-semibold' : ''}
				{isActive ? '' : inactiveClasses[variant]}">
			<span>{opt.label}</span>
			{#if opt.count != null}
				<span class="text-xs {isActive ? 'font-semibold' : 'text-[var(--text-muted)]'}">{opt.count.toLocaleString()}</span>
			{/if}
		</button>
	{/each}
</div>
