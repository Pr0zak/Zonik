<script>
	import { Loader2 } from 'lucide-svelte';

	let {
		variant = 'primary',
		size = 'md',
		loading = false,
		disabled = false,
		class: className = '',
		onclick,
		type = 'button',
		children,
		...rest
	} = $props();

	// Disabled buttons take the disabled token pair rather than opacity, so the label stays readable.
	// Below md every button gets a 44 px hit area through ::before, keeping its drawn size.
	const base = 'zbtn-hit relative inline-flex items-center justify-center font-medium transition-colors duration-200 disabled:cursor-not-allowed disabled:!bg-[var(--disabled-fill)] disabled:!text-[var(--disabled-ink)] disabled:!shadow-none';

	const variants = {
		primary: 'bg-[var(--color-accent)] text-[var(--color-on-primary)] hover:bg-[var(--color-accent-hover)] rounded-md',
		secondary: 'bg-[var(--surface-container-high)] hover:bg-[var(--surface-container-highest)] text-[var(--text-primary)] ghost-border rounded-md',
		ghost: 'text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-container-high)] rounded-md',
		danger: 'text-red-400 hover:bg-red-500/10 ghost-border hover:border-red-500/30 rounded-md',
		success: 'bg-emerald-700 hover:bg-emerald-800 text-white rounded-md',
		warning: 'bg-amber-500/10 text-amber-400 hover:bg-amber-500/20 rounded-md',
		default: 'bg-[var(--surface-container-high)] hover:bg-[var(--surface-container-highest)] text-[var(--text-body)] rounded-md',
		icon: 'text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-container-high)] rounded-md',
	};

	let sizes = $derived({
		sm: variant === 'icon' ? 'w-7 h-7' : 'px-2.5 py-1 text-xs gap-1.5',
		md: variant === 'icon' ? 'w-8 h-8' : 'px-4 py-2 text-sm gap-2',
		lg: variant === 'icon' ? 'w-10 h-10' : 'px-5 py-2.5 text-sm gap-2',
	});

	let variantClass = $derived(variants[variant] || variants.default);
	let sizeClass = $derived(sizes[size] || sizes.md);
</script>

<button
	{type}
	class="{base} {variantClass} {sizeClass} {className}"
	disabled={disabled || loading}
	{onclick}
	{...rest}
>
	{#if loading}
		<Loader2 class="w-4 h-4 animate-spin" />
	{/if}
	{@render children?.()}
</button>
