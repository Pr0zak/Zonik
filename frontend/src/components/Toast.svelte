<script>
	import { toasts, dismissToast } from '$lib/stores.js';
	import { CheckCircle, AlertCircle, Info, AlertTriangle, X } from 'lucide-svelte';

	const styles = {
		info: { stripe: 'var(--s1)', icon: Info, color: 'text-[var(--s1)]', word: 'Note' },
		success: { stripe: 'var(--good)', icon: CheckCircle, color: 'text-[var(--good)]', word: 'Done' },
		error: { stripe: 'var(--crit-ink)', icon: AlertCircle, color: 'text-[var(--crit-ink)]', word: 'Error' },
		warning: { stripe: 'var(--warn-ink)', icon: AlertTriangle, color: 'text-[var(--warn-ink)]', word: 'Warning' },
	};
</script>

<!-- Two live regions: errors interrupt (role=alert), everything else is read when the reader is idle. -->
<div class="fixed bottom-20 right-4 left-4 sm:left-auto z-50 flex flex-col items-end gap-2 pointer-events-none">
	{#each ['polite', 'assertive'] as mode}
		<div role={mode === 'assertive' ? 'alert' : 'status'} aria-live={mode} class="contents">
			{#each $toasts.filter(t => (t.type === 'error') === (mode === 'assertive')) as toast (toast.id)}
				{@const s = styles[toast.type] || styles.info}
				{@const Icon = s.icon}
				<div class="pointer-events-auto flex items-center gap-2.5 pl-4 pr-1 py-1 rounded-lg text-sm shadow-float glass-subtle animate-slide-in max-w-md"
					style="border-left: 3px solid {s.stripe};">
					<Icon class="w-4 h-4 shrink-0 {s.color}" aria-hidden="true" />
					<span class="text-[var(--text-body)] py-1.5"><span class="sr-only">{s.word}: </span>{toast.message}</span>
					{#if toast.extra?.href}
						<a href={toast.extra.href} onclick={() => dismissToast(toast.id)}
							class="ml-1 text-[var(--s1)] hover:underline font-semibold whitespace-nowrap">
							{toast.extra.label || 'Open'}
						</a>
					{/if}
					<button onclick={() => dismissToast(toast.id)} aria-label="Dismiss"
						class="ml-auto w-9 h-9 shrink-0 grid place-items-center rounded-md text-[var(--text-muted)] hover:text-[var(--ink)] hover:bg-[var(--surface-2)]">
						<X class="w-4 h-4" />
					</button>
				</div>
			{/each}
		</div>
	{/each}
</div>
