<script>
	/**
	 * A state shown as an icon and a word in the state's colour (DESIGN.md: no pills). `default`
	 * is a plain secondary word with no icon, for labels that are not a state.
	 */
	import { CheckCircle2, TriangleAlert, CircleAlert, Info } from 'lucide-svelte';

	let {
		variant = 'default',
		size = 'md', // 'md' | 'sm' (compact, for dense rows)
		class: className = '',
		children,
	} = $props();

	const variants = {
		success: { cls: 'text-[var(--good)]', icon: CheckCircle2 },
		warning: { cls: 'text-[var(--warn-ink)]', icon: TriangleAlert },
		error: { cls: 'text-[var(--crit-ink)]', icon: CircleAlert },
		info: { cls: 'text-[var(--s1)]', icon: Info },
		default: { cls: 'text-[var(--text-secondary)]', icon: null },
	};
	const sizes = {
		md: { text: 'text-xs', icon: 'w-3.5 h-3.5' },
		sm: { text: 'text-[12px] leading-4', icon: 'w-3 h-3' },
	};

	let v = $derived(variants[variant] || variants.default);
	let s = $derived(sizes[size] || sizes.md);
</script>

<span class="inline-flex items-center gap-1 font-semibold whitespace-nowrap {s.text} {v.cls} {className}">
	{#if v.icon}<v.icon class="{s.icon} shrink-0" aria-hidden="true" />{/if}
	{@render children()}
</span>
