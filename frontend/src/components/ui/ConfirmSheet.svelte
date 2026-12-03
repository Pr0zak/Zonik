<script>
	/**
	 * The one confirmation for destructive actions (DESIGN.md rule 13): a bottom sheet on phones,
	 * a small dialog on desktop. Opened through confirmAction() in $lib/stores.js. Focus starts on
	 * Cancel, Escape and the backdrop cancel, Tab stays inside, and focus returns where it was.
	 */
	import { tick } from 'svelte';
	import { confirmRequest } from '$lib/stores.js';

	let req = $derived($confirmRequest);
	let panel = $state(null);
	let cancelBtn = $state(null);
	let returnFocus = null;
	const uid = $props.id();

	$effect(() => {
		if (req) {
			returnFocus = document.activeElement;
			tick().then(() => cancelBtn?.focus());
		}
	});

	function answer(ok) {
		const r = $confirmRequest;
		confirmRequest.set(null);
		r?.resolve(ok);
		const el = returnFocus;
		returnFocus = null;
		if (el?.isConnected) el.focus?.();
	}

	function onkeydown(e) {
		if (!req) return;
		if (e.key === 'Escape') { e.preventDefault(); answer(false); return; }
		if (e.key === 'Tab' && panel) {
			const items = [...panel.querySelectorAll('button')];
			const i = items.indexOf(document.activeElement);
			if (e.shiftKey && i <= 0) { e.preventDefault(); items[items.length - 1].focus(); }
			else if (!e.shiftKey && i === items.length - 1) { e.preventDefault(); items[0].focus(); }
		}
	}
</script>

<svelte:window {onkeydown} />

{#if req}
	<!-- svelte-ignore a11y_click_events_have_key_events -->
	<!-- svelte-ignore a11y_no_static_element_interactions -->
	<div class="back" onclick={(e) => e.target === e.currentTarget && answer(false)}>
		<div bind:this={panel} class="sheet" role="alertdialog" aria-modal="true"
			aria-labelledby="cs-t-{uid}" aria-describedby={req.body ? `cs-b-${uid}` : undefined}>
			<h2 id="cs-t-{uid}">{req.title}</h2>
			{#if req.body}<p id="cs-b-{uid}">{req.body}</p>{/if}
			<div class="acts">
				<button bind:this={cancelBtn} class="b" onclick={() => answer(false)}>{req.cancel}</button>
				<button class="b {req.danger ? 'danger' : 'pri'}" onclick={() => answer(true)}>{req.confirm}</button>
			</div>
		</div>
	</div>
{/if}

<style>
	.back { position: fixed; inset: 0; z-index: 90; background: rgba(0, 0, 0, 0.6); display: flex; align-items: center; justify-content: center; padding: 16px; }
	.sheet { width: 100%; max-width: 440px; background: var(--surface-2); border: 1px solid var(--grid); border-radius: 18px; padding: 20px; }
	h2 { margin: 0; font-size: 18px; font-weight: 700; color: var(--ink); line-height: 1.3; overflow-wrap: anywhere; }
	p { margin: 8px 0 0; font-size: 14.5px; line-height: 1.5; color: var(--ink-2); }
	.acts { display: flex; justify-content: flex-end; gap: 8px; margin-top: 20px; }
	.b { min-height: 44px; padding: 0 16px; border-radius: 10px; font-size: 14.5px; font-weight: 600; color: var(--ink); background: var(--surface); border: 1px solid var(--grid); }
	.b:hover { background: var(--grid); }
	.b.danger { background: var(--crit); border-color: var(--crit); color: #fff; }
	.b.danger:hover { background: #b52f2f; }
	.b.pri { background: var(--s1-fill); border-color: var(--s1-fill); color: #fff; }
	@media (max-width: 767px) {
		.back { align-items: flex-end; padding: 0; }
		.sheet { max-width: none; border-radius: 18px 18px 0 0; padding: 20px 16px calc(16px + env(safe-area-inset-bottom, 0px)); }
		.acts { flex-direction: column-reverse; }
		.b { width: 100%; }
	}
</style>
