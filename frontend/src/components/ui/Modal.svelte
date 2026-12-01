<script>
	import { tick } from 'svelte';
	import { X } from 'lucide-svelte';

	let {
		open = $bindable(true),
		title = '',
		maxWidth = 'max-w-2xl',
		onclose = null,
		children,
		footer,
	} = $props();

	const uid = $props.id();
	const titleId = `modal-title-${uid}`;
	let panel = $state(null);
	// The element that had focus before the dialog opened; focus goes back to it on close.
	let returnFocus = null;

	const FOCUSABLE = 'a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';

	function close() {
		open = false;
		onclose?.();
	}

	function handleBackdrop(e) {
		if (e.target === e.currentTarget) close();
	}

	function handleKeydown(e) {
		if (!open) return;
		if (e.key === 'Escape') {
			close();
			return;
		}
		// Keep Tab inside the dialog, also when focus sits on the panel itself or got outside.
		if (e.key === 'Tab' && panel) {
			const items = [...panel.querySelectorAll(FOCUSABLE)].filter((el) => el.offsetParent !== null);
			if (!items.length) { e.preventDefault(); panel.focus(); return; }
			const first = items[0];
			const last = items[items.length - 1];
			const active = document.activeElement;
			const outside = !panel.contains(active) || active === panel;
			if (e.shiftKey && (active === first || outside)) {
				e.preventDefault();
				last.focus();
			} else if (!e.shiftKey && (active === last || outside)) {
				e.preventDefault();
				first.focus();
			}
		}
	}

	function restoreFocus() {
		const el = returnFocus;
		returnFocus = null;
		if (el?.isConnected) el.focus?.();
	}

	$effect(() => {
		if (!open) return;
		returnFocus = document.activeElement;
		tick().then(() => {
			// First field if there is one, otherwise the panel itself (not the close button).
			const field = panel?.querySelector('input:not([disabled]), select:not([disabled]), textarea:not([disabled])');
			(field ?? panel)?.focus();
		});
		// Runs when the dialog closes and also when it is unmounted while open
		// ({#if}-wrapped modals): either way focus goes back where it was.
		return restoreFocus;
	});
</script>

<svelte:window onkeydown={handleKeydown} />

{#if open}
	<!-- svelte-ignore a11y_click_events_have_key_events -->
	<!-- svelte-ignore a11y_no_static_element_interactions -->
	<div
		class="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60"
		onclick={handleBackdrop}
	>
		<div
			bind:this={panel}
			role="dialog"
			aria-modal="true"
			aria-labelledby={title ? titleId : undefined}
			tabindex="-1"
			class="bg-[var(--surface-container)] rounded-xl shadow-float {maxWidth} w-full max-h-[85vh] flex flex-col animate-slide-up focus:outline-none"
		>
			<div class="flex items-center justify-between p-4">
				<h2 id={titleId} class="text-lg font-semibold text-[var(--text-primary)] tracking-editorial">{title}</h2>
				<button
					class="w-8 h-8 flex items-center justify-center text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-container-high)] rounded-md transition-colors"
					onclick={close}
					aria-label="Close"
				>
					<X class="w-4 h-4" />
				</button>
			</div>

			<div class="flex-1 overflow-y-auto p-4">
				{@render children()}
			</div>

			{#if footer}
				<div class="p-4">
					{@render footer()}
				</div>
			{/if}
		</div>
	</div>
{/if}
