<script>
	import '../app.css';
	import Sidebar from '../components/Sidebar.svelte';
	import TopBar from '../components/TopBar.svelte';
	import BottomTabs from '../components/BottomTabs.svelte';
	import Player from '../components/Player.svelte';
	import Toast from '../components/Toast.svelte';
	import ConfirmSheet from '../components/ui/ConfirmSheet.svelte';
	import Modal from '../components/ui/Modal.svelte';
	import { onMount, onDestroy } from 'svelte';
	import { connectWebSocket, disconnectWebSocket } from '$lib/websocket.js';
	import { initCast } from '$lib/cast.js';
	import { goto } from '$app/navigation';
	import { page } from '$app/stores';
	import { Loader2 } from 'lucide-svelte';
	import AdminsOnly from '../components/AdminsOnly.svelte';
	import ChangePasswordModal from '../components/ChangePasswordModal.svelte';
	import {
		currentUser, authReady, loadStatus, loadMe, isAdmin, isAdminPath, isPublicPath,
		loginUrl, setUnauthorizedHandler, notifyUnauthorized, isAuthExempt,
	} from '$lib/auth.js';
	import { sidebarOpen, isPlaying, showShortcuts, playNext, playPrev, isMobile } from '$lib/stores.js';

	let { children } = $props();

	let mql;
	let mqlHandler;
	let socketsUp = false;
	let castStarted = false;

	let pathname = $derived($page.url.pathname);
	let publicPage = $derived(isPublicPath(pathname));
	let showShell = $derived($authReady && !!$currentUser && !publicPage);
	let blocked = $derived(showShell && !isAdmin($currentUser) && isAdminPath(pathname));

	function toLogin() {
		const here = window.location.pathname + window.location.search;
		if (isPublicPath(window.location.pathname)) return;
		goto(loginUrl(here), { replaceState: true });
	}

	// Redirect once auth has resolved and there is no session on a non-public page.
	$effect(() => {
		if ($authReady && !$currentUser && !publicPage) toLogin();
	});

	// Websocket and cast only run while someone is signed in.
	$effect(() => {
		if ($currentUser && !socketsUp) {
			socketsUp = true;
			connectWebSocket();
			if (!castStarted) { castStarted = true; initCast(); }
		} else if (!$currentUser && socketsUp) {
			socketsUp = false;
			disconnectWebSocket();
		}
	});

	onMount(async () => {
		// One-time wrapper so raw fetch('/api/...') calls also bounce to the login page on 401.
		if (!window.__zonikFetchWrapped) {
			window.__zonikFetchWrapped = true;
			const orig = window.fetch.bind(window);
			window.fetch = async (input, init) => {
				const res = await orig(input, init);
				if (res.status === 401) {
					const url = typeof input === 'string' ? input : input?.url;
					if (url && !isAuthExempt(url) && new URL(url, window.location.origin).pathname.startsWith('/api/')) notifyUnauthorized();
				}
				return res;
			};
		}
		let bouncing = false;
		setUnauthorizedHandler(() => {
			if (bouncing) return;
			bouncing = true;
			$currentUser = null;
			toLogin();
			setTimeout(() => { bouncing = false; }, 1500);
		});

		mql = window.matchMedia('(max-width: 767px)');
		$isMobile = mql.matches;
		mqlHandler = (e) => { $isMobile = e.matches; };
		mql.addEventListener('change', mqlHandler);
		if ($isMobile) {
			$sidebarOpen = false;
		}

		await loadStatus();
		await loadMe();
		$authReady = true;
	});

	onDestroy(() => {
		disconnectWebSocket();
		if (mql && mqlHandler) mql.removeEventListener('change', mqlHandler);
	});

	function handleKeydown(event) {
		if (!$currentUser || publicPage) return;
		// Don't trigger shortcuts when typing in inputs
		const target = event.target;
		const tag = target?.tagName?.toLowerCase();
		if (tag === 'input' || tag === 'textarea' || tag === 'select' || target?.isContentEditable) return;

		const key = event.key.toLowerCase();
		const ctrl = event.ctrlKey || event.metaKey;
		// Some layouts report Shift+/ as "/" with Shift held rather than "?".
		const helpKey = key === '?' || (key === '/' && event.shiftKey);

		// An open dialog owns the keyboard: only Escape and ? (to close help) pass through.
		// (? only to close the help itself, never to open it over another dialog.)
		if (document.querySelector('[aria-modal="true"]') && key !== 'escape' && !(helpKey && $showShortcuts)) return;

		// Space and Enter activate the focused control; they must not also play/pause.
		if ((key === ' ' || key === 'enter') && target?.closest?.(
			'button, a, summary, [role="button"], [role="tab"], [role="checkbox"], [role="switch"], [role="menuitem"], [role="option"], [role="slider"], [tabindex]'
		)) return;

		// ? = show shortcuts help
		if (helpKey) {
			event.preventDefault();
			$showShortcuts = !$showShortcuts;
			return;
		}

		// Space = play/pause
		if (key === ' ' && !ctrl) {
			event.preventDefault();
			$isPlaying = !$isPlaying;
			return;
		}

		// Escape = close shortcuts / clear focus
		if (key === 'escape') {
			$showShortcuts = false;
			return;
		}

		// / = focus search bar
		if (key === '/' && !event.shiftKey && !ctrl) {
			event.preventDefault();
			document.querySelector('[data-search-input]')?.focus();
			return;
		}

		// b = toggle sidebar
		if (key === 'b' && !ctrl) {
			$sidebarOpen = !$sidebarOpen;
			return;
		}

		// Navigation shortcuts: number keys go to the pages used to run the server.
		const admin = isAdmin($currentUser);
		const NAV = {
			'1': '/', '2': '/library', '3': '/discover', '4': '/downloads',
			'5': admin && '/upgrades', '6': admin && '/duplicates', '7': admin && '/tidy',
			'8': '/stats', '9': admin && '/schedule', '0': admin && '/logs',
			a: admin && '/analysis', l: admin && '/lyrics', m: '/map', s: admin && '/settings',
		};
		if (!ctrl && !event.altKey && NAV[key]) { goto(NAV[key]); return; }

		// n = next track, p = prev track
		if (key === 'n' && !ctrl) { playNext(); return; }
		if (key === 'p' && !ctrl) { playPrev(); return; }
	}
</script>

<svelte:window onkeydown={handleKeydown} />

<Modal bind:open={$showShortcuts} title="Keyboard shortcuts" maxWidth="max-w-md">
	{#snippet children()}
		<div class="space-y-4">
			<div>
				<h3 class="text-xs font-mono font-bold text-[var(--text-muted)] mb-2">General</h3>
				<div class="space-y-1.5">
					{#each [
						['?', 'Show shortcuts'],
						['/', 'Search'],
						['Space', 'Play or pause'],
						['N', 'Next track'],
						['P', 'Previous track'],
						['B', 'Toggle sidebar'],
						['Esc', 'Close dialog'],
					] as [key, desc]}
						<div class="flex items-center justify-between text-sm">
							<span class="text-[var(--text-secondary)]">{desc}</span>
							<kbd class="px-2 py-0.5 bg-[var(--surface-lowest)] rounded text-xs font-mono text-[var(--text-muted)]">{key}</kbd>
						</div>
					{/each}
				</div>
			</div>
			<div>
				<h3 class="text-xs font-mono font-bold text-[var(--text-muted)] mb-2">Navigation</h3>
				<div class="space-y-1.5">
					{#each [
						['1', 'Dashboard'],
						['2', 'Library'],
						['3', 'Discover'],
						['4', 'Downloads'],
						['5', 'Upgrades', true],
						['6', 'Duplicates', true],
						['7', 'Library tidy', true],
						['8', 'Stats'],
						['9', 'Schedule', true],
						['0', 'Logs', true],
						['A', 'Analysis', true],
						['L', 'Lyrics', true],
						['M', 'Music Map'],
						['S', 'Settings', true],
					].filter(([, , adminOnly]) => !adminOnly || isAdmin($currentUser)) as [key, desc]}
						<div class="flex items-center justify-between text-sm">
							<span class="text-[var(--text-secondary)]">{desc}</span>
							<kbd class="px-2 py-0.5 bg-[var(--surface-lowest)] rounded text-xs font-mono text-[var(--text-muted)]">{key}</kbd>
						</div>
					{/each}
				</div>
			</div>
			<p class="text-xs text-[var(--text-disabled)]">Press <kbd class="px-1 py-0.5 bg-[var(--surface-lowest)] rounded text-xs font-mono">?</kbd> to show or hide this list</p>
		</div>
	{/snippet}
</Modal>

{#if !$authReady || (!$currentUser && !publicPage)}
	<!-- Auth not resolved yet (or redirecting to /login): nothing of the app shell renders. -->
	<div class="h-screen flex items-center justify-center bg-[var(--bg-primary)]">
		<Loader2 class="w-6 h-6 text-[var(--text-disabled)] animate-spin" />
	</div>
{:else if publicPage}
	<div class="h-screen overflow-y-auto bg-[var(--bg-primary)]">
		{@render children()}
	</div>
	<Toast />
{:else}
<div class="h-[100dvh] flex flex-col bg-[var(--plane)]">
	<a href="#main" class="skip">Skip to content</a>
	<div class="flex flex-1 overflow-hidden">
		<Sidebar />
		<div class="flex-1 flex flex-col overflow-hidden">
			<!-- Top bar with search -->
			<!-- Phone: the Z mark leads the bar (the menu lives under More in the tab bar). -->
			<div class="flex items-center gap-3 px-3 md:px-6 py-2.5 md:py-3 bg-[var(--plane)] shrink-0">
				<a href="/" class="md:hidden shrink-0" aria-label="Zonik, dashboard"><img src="/favicon.svg" alt="" class="w-8 h-8 rounded-lg" /></a>
				<TopBar />
			</div>
			<main id="main" tabindex="-1" class="flex-1 overflow-y-auto p-4 md:p-6">
				<div class="animate-fade-in">
					{#if blocked}
						<AdminsOnly />
					{:else}
						{@render children()}
					{/if}
				</div>
			</main>
			<!-- In the content column, not under the whole window, so the sidebar keeps the full
			     height and its last links (Logs, Settings) aren't pushed out of view. -->
			<Player />
		</div>
	</div>
	<BottomTabs />
	<Toast />
	<ConfirmSheet />
</div>

{#if $currentUser?.must_change_password}
	<ChangePasswordModal />
{/if}
{/if}
