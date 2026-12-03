<script>
	/**
	 * Phone tab bar (DESIGN.md layout): the four places used most, and More, which opens the full
	 * navigation. Desktop uses the sidebar instead.
	 */
	import { page } from '$app/stores';
	import { page as pageState } from '$app/state';
	import { goto } from '$app/navigation';
	import { sidebarOpen } from '$lib/stores.js';
	import { currentUser, isAdmin } from '$lib/auth.js';
	import { LayoutDashboard, Library, Download, CalendarClock, Compass, Ellipsis } from 'lucide-svelte';

	let admin = $derived(isAdmin($currentUser));
	let tabs = $derived([
		{ href: '/', label: 'Dashboard', icon: LayoutDashboard },
		{ href: '/library', label: 'Library', icon: Library },
		{ href: '/downloads', label: 'Downloads', icon: Download },
		admin ? { href: '/schedule', label: 'Schedule', icon: CalendarClock } : { href: '/discover', label: 'Discover', icon: Compass },
	]);
	function isActive(path, href) {
		return href === '/' ? path === '/' : path.startsWith(href);
	}
	// On a page reached through More, the More tab is the current one.
	let onMorePage = $derived(!tabs.some(t => isActive($page.url.pathname, t.href)));
</script>

<nav class="tabs" aria-label="Main">
	{#each tabs as t (t.href)}
		{@const on = isActive($page.url.pathname, t.href) && !$sidebarOpen}
		<a href={t.href} class:on aria-current={on ? 'page' : undefined} onclick={(e) => {
			// With the menu open, the tab replaces the menu's history entry (see Sidebar.svelte).
			if ($sidebarOpen && pageState.state?.overlay === 'nav') { e.preventDefault(); $sidebarOpen = false; goto(t.href, { replaceState: true }); }
			else $sidebarOpen = false;
		}}>
			<span class="ib"><t.icon class="w-[22px] h-[22px]" /></span>{t.label}
		</a>
	{/each}
	<button class:on={$sidebarOpen || onMorePage} aria-expanded={$sidebarOpen} onclick={() => {
		if ($sidebarOpen && pageState.state?.overlay === 'nav') history.back();
		else $sidebarOpen = !$sidebarOpen;
	}}>
		<span class="ib"><Ellipsis class="w-[22px] h-[22px]" /></span>More
	</button>
</nav>

<style>
	.tabs {
		flex: 0 0 auto; display: none; grid-template-columns: repeat(5, 1fr);
		background: var(--surface); border-top: 1px solid var(--grid);
		padding: 4px 4px calc(4px + env(safe-area-inset-bottom, 0px));
		position: relative; z-index: 45;
	}
	.tabs a, .tabs button {
		display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 3px;
		min-height: 56px; font-size: 12px; font-weight: 600; color: var(--muted);
	}
	@media (max-width: 767px) { .tabs { display: grid; } }
	.ib { width: 56px; height: 28px; border-radius: 14px; display: grid; place-items: center; }
	.on { color: var(--ink) !important; }
	.on .ib { background: color-mix(in srgb, var(--s1) 26%, var(--surface)); color: #cfe0fb; }
</style>
