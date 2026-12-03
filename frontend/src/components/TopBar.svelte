<script>
	import { tick } from 'svelte';
	import { goto } from '$app/navigation';
	import { Search, X, RefreshCw, Bell, UserRound, LogOut } from 'lucide-svelte';
	import { currentUser, isAdmin, initials, displayName, logout } from '$lib/auth.js';
	import { api } from '$lib/api.js';
	import { activeJobs, addToast } from '$lib/stores.js';
	import { formatSize, jobTypeLabel } from '$lib/utils.js';
	import SearchDropdown from './SearchDropdown.svelte';

	function jobProgressLabel(job) {
		// Downloads track bytes (total > 1024); other jobs track item counts.
		if (job.type === 'download' && job.total > 1024) {
			const pct = job.total > 0 ? Math.round((job.progress / job.total) * 100) : 0;
			return `${pct}%, ${formatSize(job.progress || 0)} of ${formatSize(job.total)}`;
		}
		return `${job.progress || 0}/${job.total}`;
	}

	let query = $state('');
	let showResults = $state(false);
	let showNotifications = $state(false);
	let syncing = $state(false);
	let inputEl;
	let dropdownRef = $state(null);

	let showUserMenu = $state(false);
	let admin = $derived(isAdmin($currentUser));
	// Users cannot open /logs, so job links lead to Downloads instead.
	let jobsHref = $derived(admin ? '/logs' : '/downloads');

	async function signOut() {
		showUserMenu = false;
		await logout();
		goto('/login');
	}

	let runningJobs = $derived($activeJobs.filter(j => j.status === 'running'));

	function onInput() {
		if (!query.trim()) {
			showResults = false;
			return;
		}
		showResults = true;
	}

	function onKeydown(e) {
		if (e.key === 'Escape') {
			showResults = false;
			query = '';
			inputEl?.blur();
		} else if (showResults && dropdownRef) {
			dropdownRef.handleKeydown(e);
		} else if (e.key === 'Enter' && query.trim()) {
			showResults = true;
		}
	}

	// The Activity panel and the account menu: Escape closes them and focus goes back to their
	// button; the account menu moves with the arrow keys.
	let bellBtn = $state(null), userBtn = $state(null), activityEl = $state(null), userMenuEl = $state(null);
	$effect(() => { if (showNotifications) tick().then(() => activityEl?.querySelector('button, a')?.focus()); });
	$effect(() => { if (showUserMenu) tick().then(() => userMenuEl?.querySelector('[role="menuitem"]')?.focus()); });
	function popKeydown(e) {
		if (e.key === 'Escape') {
			if (showNotifications) { e.preventDefault(); showNotifications = false; bellBtn?.focus(); }
			else if (showUserMenu) { e.preventDefault(); showUserMenu = false; userBtn?.focus(); }
			return;
		}
		if (showUserMenu && (e.key === 'ArrowDown' || e.key === 'ArrowUp')) {
			const items = [...(userMenuEl?.querySelectorAll('[role="menuitem"]') || [])];
			const i = items.indexOf(document.activeElement);
			e.preventDefault();
			items[(i + (e.key === 'ArrowDown' ? 1 : -1) + items.length) % items.length]?.focus();
		}
		if (showUserMenu && e.key === 'Tab') showUserMenu = false;
	}

	function onBlur() {
		setTimeout(() => { showResults = false; }, 200);
	}

	function handleClose() {
		showResults = false;
		query = '';
	}

	function handleNavigate(url) {
		showResults = false;
		query = '';
		goto(url);
	}

	async function syncLibrary() {
		syncing = true;
		try {
			await api.scanLibrary();
			addToast('Library scan started', 'success');
		} catch (e) {
			addToast(`Couldn't start the library scan: ${e?.message || 'no answer from the server'}`, 'error');
		} finally {
			setTimeout(() => syncing = false, 2000);
		}
	}
</script>

<div class="relative flex-1 max-w-xl">
	<div class="relative">
		<Search class="absolute left-3 top-1/2 -translate-y-1/2 w-4 h-4 text-[var(--text-disabled)]" />
		<input
			bind:this={inputEl}
			type="text"
			data-search-input
			placeholder="Search music"
			aria-label="Search music"
			bind:value={query}
			oninput={onInput}
			onkeydown={onKeydown}
			onfocus={() => { if (query.trim()) showResults = true; }}
			onblur={onBlur}
			class="w-full bg-[var(--surface-lowest)] ghost-border rounded-lg pl-9 pr-12 py-2 text-sm text-[var(--text-body)]
				placeholder-[var(--text-disabled)] focus:outline-none focus:border-[var(--border-focus)] focus:ring-1 focus:ring-[var(--color-primary)]/15 ghost-border-focus transition-colors"
		/>
		{#if query}
			<button aria-label="Clear search" onclick={() => { query = ''; showResults = false; }}
				class="absolute right-2.5 top-1/2 -translate-y-1/2 text-[var(--text-disabled)] hover:text-[var(--text-muted)] transition-colors">
				<X class="w-3.5 h-3.5" />
			</button>
		{:else}
			<kbd class="hidden sm:inline-flex items-center justify-center absolute right-2.5 top-1/2 -translate-y-1/2 px-1.5 py-0.5 text-[11px] font-mono text-[var(--text-disabled)] bg-[var(--surface-container)] rounded border border-white/[0.06] pointer-events-none">/</kbd>
		{/if}
	</div>

	{#if showResults && query.trim()}
		<SearchDropdown bind:this={dropdownRef} {query} onclose={handleClose} onnavigate={handleNavigate} />
	{/if}
</div>

<!-- Action icons -->
<div class="flex items-center gap-1.5 ml-auto">
	<!-- Scan library -->
	{#if admin}
	<button onclick={syncLibrary}
		class="flex items-center gap-1.5 px-2.5 py-1.5 rounded-lg text-xs font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)] bg-[var(--surface-container)] hover:bg-[var(--surface-container-high)] ghost-border transition-colors"
		title="Scan library" aria-label="Scan library">
		<RefreshCw class="w-3.5 h-3.5 {syncing ? 'animate-spin text-[var(--color-library)]' : ''}" />
		<span class="hidden md:inline">Scan library</span>
	</button>
	{/if}

	<!-- Notifications / Activity -->
	<div class="relative">
		<button bind:this={bellBtn} onclick={() => showNotifications = !showNotifications}
			class="zbtn-hit p-2 rounded-lg text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-container-high)] transition-colors relative"
			title="Activity" aria-label={runningJobs.length ? `Activity, ${runningJobs.length} running` : 'Activity'} aria-haspopup="dialog" aria-expanded={showNotifications}>
			<Bell class="w-4 h-4" />
			{#if runningJobs.length > 0}
				<span class="absolute top-1 right-1 w-2 h-2 rounded-full bg-[var(--color-downloads)]" aria-hidden="true"></span>
			{/if}
		</button>

		{#if showNotifications}
			<!-- svelte-ignore a11y_click_events_have_key_events -->
			<!-- svelte-ignore a11y_no_static_element_interactions -->
			<div class="fixed inset-0 z-40" onclick={() => showNotifications = false}></div>
			<div bind:this={activityEl} role="dialog" aria-label="Activity" class="absolute top-full right-0 mt-1 w-[calc(100vw-2rem)] sm:w-80 glass rounded-lg shadow-float z-50 overflow-hidden animate-fade-slide-in">
				<div class="px-3 py-2 flex items-center justify-between">
					<span class="text-xs font-medium text-[var(--text-primary)]">Activity</span>
					<button aria-label="Close activity" onclick={() => { showNotifications = false; bellBtn?.focus(); }} class="w-9 h-9 -mr-2 grid place-items-center rounded-md text-[var(--text-muted)] hover:text-[var(--ink)]">
						<X class="w-4 h-4" />
					</button>
				</div>
				{#if runningJobs.length}
					{#each runningJobs as job}
						<button onclick={() => { showNotifications = false; goto(admin ? `/logs?job=${job.id}` : '/downloads'); }}
							class="w-full text-left px-3 py-2.5  hover:bg-[var(--surface-container-high)] transition-colors cursor-pointer">
							<div class="flex items-center gap-2">
								<span class="inline-block w-1.5 h-1.5 rounded-full bg-[var(--color-downloads)] animate-pulse flex-shrink-0"></span>
								<p class="text-sm text-[var(--text-primary)] truncate flex-1">{job.description || jobTypeLabel(job.type)}</p>
							</div>
							{#if job.total > 0}
								<div class="mt-1.5 h-1 bg-[var(--border-interactive)] rounded-full overflow-hidden">
									<div class="h-full bg-[var(--color-downloads)] rounded-full transition-[width] duration-300"
										style="width: {((job.progress || 0) / job.total) * 100}%"></div>
								</div>
								<p class="text-xs text-[var(--text-muted)] mt-1">{jobProgressLabel(job)}</p>
							{/if}
						</button>
					{/each}
				{:else}
					<div class="px-3 py-6 text-center">
						<p class="text-sm text-[var(--text-muted)]">Nothing running</p>
					</div>
				{/if}
				<button onclick={() => { showNotifications = false; goto(jobsHref); }}
					class="w-full px-3 py-2 mt-1 text-xs text-center text-[var(--text-muted)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-container-high)] transition-colors">
					{admin ? 'View all jobs' : 'Open downloads'}
				</button>
			</div>
		{/if}
	</div>

	<!-- User menu -->
	{#if $currentUser}
		<div class="relative">
			<button bind:this={userBtn} onclick={() => showUserMenu = !showUserMenu}
				class="flex items-center gap-2 pl-1 pr-1 sm:pr-2.5 py-1 rounded-full hover:bg-[var(--surface-container-high)] transition-colors"
				title="Account" aria-label="Account: {displayName($currentUser)}" aria-haspopup="menu" aria-expanded={showUserMenu}>
				<span class="w-7 h-7 rounded-full bg-gradient-primary text-[var(--color-on-primary)] text-xs font-bold flex items-center justify-center">{initials($currentUser)}</span>
				<span class="hidden sm:inline text-xs font-medium text-[var(--text-secondary)] max-w-[8rem] truncate">{displayName($currentUser)}</span>
			</button>
			{#if showUserMenu}
				<!-- svelte-ignore a11y_click_events_have_key_events -->
				<!-- svelte-ignore a11y_no_static_element_interactions -->
				<div class="fixed inset-0 z-40" onclick={() => showUserMenu = false}></div>
				<div bind:this={userMenuEl} class="absolute top-full right-0 mt-1 w-56 glass rounded-lg shadow-float z-50 overflow-hidden animate-fade-slide-in" role="menu" tabindex="-1">
					<div class="px-3 py-2.5">
						<p class="text-sm font-medium text-[var(--text-primary)] truncate">{displayName($currentUser)}</p>
						<p class="text-xs text-[var(--text-muted)]">{$currentUser.role === 'admin' ? 'Owner' : 'Member'}</p>
					</div>
					<button role="menuitem" onclick={() => { showUserMenu = false; goto('/account'); }}
						class="w-full flex items-center gap-2 px-3 min-h-[44px] md:min-h-[38px] text-sm text-left text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-container-high)] transition-colors">
						<UserRound class="w-4 h-4" />Account
					</button>
					<button role="menuitem" onclick={signOut}
						class="w-full flex items-center gap-2 px-3 min-h-[44px] md:min-h-[38px] text-sm text-left text-[var(--text-secondary)] hover:text-red-400 hover:bg-[var(--surface-container-high)] transition-colors">
						<LogOut class="w-4 h-4" />Sign out
					</button>
				</div>
			{/if}
		</div>
	{/if}
</div>

<svelte:window onkeydown={popKeydown} />
