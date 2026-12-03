<script>
	import { realVersion, jobTypeLabel } from '$lib/utils.js';
	import { onMount, tick, untrack } from 'svelte';
	import { page } from '$app/stores';
	import { page as pageState } from '$app/state';
	import { pushState, goto } from '$app/navigation';
	import { sidebarOpen, updateAvailable, activeJobs, activeTransfers } from '$lib/stores.js';
	import { Loader2 } from 'lucide-svelte';
	import { currentUser, isAdmin, navVisible } from '$lib/auth.js';
	import {
		LayoutDashboard, Library, Compass, Download, ListMusic,
		Heart, AudioWaveform, BarChart3, Clock, ScrollText, Settings, Github, Network, Copy, ArrowUpCircle, Radio, Tv, FolderTree, Mic2
	} from 'lucide-svelte';

	// Phone: the menu opened from More is a dialog and a history entry, so the back gesture closes it.
	let asideEl = $state(null);
	let returnFocus = null;
	const phone = () => typeof window !== 'undefined' && window.matchMedia('(max-width: 767px)').matches;
	$effect(() => {
		if ($sidebarOpen && phone()) {
			returnFocus = document.activeElement;
			// Only the menu opening runs this: reading the history state untracked keeps a Back
			// (which changes it) from pushing the entry again.
			untrack(() => { if (pageState.state?.overlay !== 'nav') pushState('', { ...pageState.state, overlay: 'nav' }); });
			tick().then(() => asideEl?.querySelector('nav a')?.focus());
		}
	});
	// Back (or any history move away from the menu entry) closes it.
	$effect(() => {
		if (pageState.state?.overlay !== 'nav' && $sidebarOpen && phone()) closeMenu(false);
	});
	function closeMenu(viaHistory = true) {
		$sidebarOpen = false;
		if (viaHistory && pageState.state?.overlay === 'nav') history.back();
		const el = returnFocus; returnFocus = null;
		if (el?.isConnected) el.focus?.();
	}
	// A link chosen from the phone menu replaces the menu's history entry, so Back from the new page
	// goes to the page before, not to an invisible menu step.
	function navFromMenu(e) {
		if (!phone()) return;
		$sidebarOpen = false;
		if (pageState.state?.overlay === 'nav') {
			e.preventDefault();
			goto(e.currentTarget.getAttribute('href'), { replaceState: true });
		}
	}
	function onkeydown(e) {
		if (!$sidebarOpen || !phone()) return;
		if (e.key === 'Escape') { e.preventDefault(); closeMenu(); return; }
		if (e.key === 'Tab' && asideEl) {
			const items = [...asideEl.querySelectorAll('a[href], button:not([disabled])')];
			const i = items.indexOf(document.activeElement);
			if (e.shiftKey && i <= 0) { e.preventDefault(); items[items.length - 1]?.focus(); }
			else if (!e.shiftKey && (i === items.length - 1 || i === -1)) { e.preventDefault(); items[0]?.focus(); }
		}
	}

	let currentTransfer = $derived($activeTransfers.find(t => t.state === 'transferring') || null);
	let appVersion = $state('');

	onMount(async () => {
		try {
			const data = await fetch('/api/config/version').then(r => r.json());
			appVersion = realVersion(data.version) || '';
		} catch {}
	});

	// Grouped for running the server: what's happening, getting music, keeping it tidy, the
	// machinery. Listening pages sit last; the web UI is mostly an admin console.
	const navGroups = [
		{
			label: 'Overview',
			items: [
				{ href: '/', label: 'Dashboard', icon: LayoutDashboard, color: 'var(--color-dashboard)' },
				{ href: '/library', label: 'Library', icon: Library, color: 'var(--color-library)' },
				{ href: '/stats', label: 'Stats', icon: BarChart3, color: 'var(--color-stats)' },
				{ href: '/live', label: 'Live', icon: Radio, color: 'var(--color-live)' },
			]
		},
		{
			label: 'Acquire',
			items: [
				{ href: '/discover', label: 'Discover', icon: Compass, color: 'var(--color-discover)' },
				{ href: '/downloads', label: 'Downloads', icon: Download, color: 'var(--color-downloads)' },
				{ href: '/upgrades', label: 'Upgrades', icon: ArrowUpCircle, color: 'var(--color-upgrades)' },
			]
		},
		{
			label: 'Curate',
			items: [
				{ href: '/duplicates', label: 'Duplicates', icon: Copy, color: 'var(--color-duplicates)' },
				{ href: '/tidy', label: 'Library tidy', icon: FolderTree, color: 'var(--color-tidy)' },
				{ href: '/lyrics', label: 'Lyrics', icon: Mic2, color: 'var(--color-lyrics)' },
				{ href: '/analysis', label: 'Analysis', icon: AudioWaveform, color: 'var(--color-analysis)' },
			]
		},
		{
			label: 'System',
			items: [
				{ href: '/schedule', label: 'Schedule', icon: Clock, color: 'var(--color-schedule)' },
				{ href: '/logs', label: 'Logs', icon: ScrollText, color: 'var(--color-logs)' },
				{ href: '/settings', label: 'Settings', icon: Settings, color: 'var(--color-settings)' },
			]
		},
		{
			label: 'Listening',
			items: [
				{ href: '/playlists', label: 'Playlists', icon: ListMusic, color: 'var(--color-playlists)' },
				{ href: '/favorites', label: 'Favorites', icon: Heart, color: 'var(--color-favorites)' },
				{ href: '/map', label: 'Music Map', icon: Network, color: 'var(--color-map)' },
				{ href: '/visualizer', label: 'TV Visualizer', icon: Tv, color: 'var(--color-visualizer)' },
			]
		},
	];

	let admin = $derived(isAdmin($currentUser));
	let visibleGroups = $derived(
		navGroups
			.map((g) => ({ ...g, items: g.items.filter((i) => navVisible($currentUser, i.href)) }))
			.filter((g) => g.items.length)
	);

	function isActive(pathname, href) {
		if (href === '/') return pathname === '/';
		return pathname.startsWith(href);
	}

	onMount(async () => {
		try {
			const data = await fetch('/api/config/updates').then(r => r.json());
			$updateAvailable = data.update_available || false;
		} catch {
			// ignore
		}
	});
</script>

<svelte:window {onkeydown} />

<!-- Mobile backdrop -->
{#if $sidebarOpen}
	<!-- svelte-ignore a11y_click_events_have_key_events -->
	<div class="fixed inset-0 bg-black/60 z-40 md:hidden" onclick={() => closeMenu()}
		role="presentation"></div>
{/if}

<aside bind:this={asideEl} role={$sidebarOpen ? 'dialog' : undefined} aria-modal={$sidebarOpen ? 'true' : undefined} aria-label={$sidebarOpen ? 'Menu' : undefined}
	style="overscroll-behavior: contain"
	class="{$sidebarOpen ? '' : 'hidden'} w-[80vw] max-w-64 bg-[var(--surface)] border-r border-[var(--grid)] flex flex-col h-full shrink-0
	fixed inset-y-0 left-0 z-50 md:static md:z-auto md:w-64 md:max-w-none">

	<!-- Brand: the Z mark and the name; the version sits quietly beside it. -->
	<div class="px-4 pt-4 pb-3 flex items-center gap-2.5">
		<img src="/favicon.svg" alt="" class="w-8 h-8 rounded-lg" />
		<span class="text-[19px] font-bold text-[var(--ink)] tracking-[-0.01em]">Zonik</span>
		{#if appVersion}
			<span class="ml-auto text-xs text-[var(--muted)] num">{appVersion}</span>
		{/if}
	</div>

	<nav class="navscroll flex-1 px-3 overflow-y-auto space-y-3" aria-label="Main">
		{#each visibleGroups as group}
			<div>
				<p class="px-3 mb-1 text-xs font-semibold text-[var(--muted)]">{group.label}</p>
				<div class="space-y-0.5">
					{#each group.items as item}
						{@const active = isActive($page.url.pathname, item.href)}
						{@const Icon = item.icon}
						<a href={item.href}
							aria-current={active ? 'page' : undefined}
							onclick={navFromMenu}
							class="group flex items-center gap-3 px-3 min-h-[44px] md:min-h-[36px] text-[14px] rounded-[10px] transition-colors
								{active
									? 'text-[var(--ink)] font-semibold bg-[color-mix(in_srgb,var(--s1)_20%,var(--surface))]'
									: 'text-[var(--ink-2)] hover:text-[var(--ink)] hover:bg-[var(--surface-2)]'}"
						>
							<Icon class="w-[18px] h-[18px] shrink-0 {active ? 'text-[#cfe0fb]' : 'text-[var(--muted)] group-hover:text-[var(--ink-2)]'}" />
							<span class="flex-1 truncate">{item.label}</span>
							{#if item.href === '/settings' && $updateAvailable}
								<span class="text-xs font-semibold text-[var(--warn-ink)]">Update</span>
							{/if}
						</a>
					{/each}
				</div>
			</div>
		{/each}
	</nav>

	<!-- Footer -->
	<div class="px-5 py-2.5 border-t border-[var(--grid)]">
		{#if currentTransfer}
			<a href="/downloads" class="block mb-2 -mx-2 px-2 py-1.5 hover:bg-white/5 rounded transition-colors"
				onclick={navFromMenu}>
				<div class="flex items-center gap-2 mb-1">
					<Download class="w-3 h-3 text-[var(--color-downloads)] flex-shrink-0" />
					<span class="text-xs text-[var(--text-primary)] truncate flex-1">
						{currentTransfer.filename?.split(/[/\\]/).pop() || 'Downloading…'}
					</span>
					<span class="text-xs text-[var(--color-downloads)] font-mono flex-shrink-0">{currentTransfer.progress || 0}%</span>
				</div>
				<div class="h-0.5 bg-[var(--border-interactive)] rounded-full overflow-hidden">
					<div class="h-full bg-[var(--color-downloads)] rounded-full transition-[width] duration-300"
						style="width: {currentTransfer.progress || 0}%"></div>
				</div>
			</a>
		{/if}
		{#if $activeJobs.length > 0}
			<a href={admin ? '/logs' : '/downloads'} class="flex items-center gap-2 mb-2 hover:bg-white/5 -mx-2 px-2 py-1 rounded transition-colors"
				onclick={navFromMenu}>
				<Loader2 class="w-3.5 h-3.5 text-[var(--color-info)] animate-spin" />
				<div class="flex-1 min-w-0">
					<span class="text-xs text-[var(--color-info)]">{$activeJobs.length} {$activeJobs.length > 1 ? 'jobs' : 'job'} running</span>
					{#if $activeJobs[0]}
						<p class="text-xs text-[var(--text-muted)] truncate">{jobTypeLabel($activeJobs[0].type)}{$activeJobs[0].total ? `, ${$activeJobs[0].progress || 0} of ${$activeJobs[0].total}` : ''}</p>
					{/if}
				</div>
			</a>
		{/if}
		<div class="flex items-center justify-between">
			<p class="text-xs text-[var(--muted)]">OpenSubsonic server</p>
			<a href="https://github.com/Pr0zak/Zonik" target="_blank" rel="noopener noreferrer"
				class="flex items-center gap-1.5 text-[var(--text-disabled)] hover:text-[var(--text-secondary)] transition-colors group" title="Zonik on GitHub" aria-label="Zonik on GitHub">
				<Github class="w-3.5 h-3.5 group-hover:text-white transition-colors" />
			</a>
		</div>
	</div>
</aside>

<style>
	/* A fade at the bottom edge says the list scrolls when it doesn't fit (short desktop windows). */
	.navscroll { mask-image: linear-gradient(to bottom, #000 calc(100% - 28px), transparent); padding-bottom: 20px; }
</style>
