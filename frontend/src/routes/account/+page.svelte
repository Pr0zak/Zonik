<script>
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { UserRound, KeyRound, MonitorSmartphone, Tv, LogOut } from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Badge from '../../components/ui/Badge.svelte';
	import FormInput from '../../components/ui/FormInput.svelte';
	import { currentUser, authApi, loadMe, logout, passwordProblem, displayName as nameOf, isAdmin } from '$lib/auth.js';
	import { confirmAction, addToast } from '$lib/stores.js';
	import { formatDateTime, formatRelativeTime } from '$lib/utils.js';

	let displayName = $state('');
	let savingName = $state(false);
	let curPw = $state('');
	let newPw = $state('');
	let confirmPw = $state('');
	let pwError = $state('');
	let savingPw = $state(false);
	let devices = $state([]);
	let devicesLoading = $state(true);

	$effect(() => { displayName = $currentUser?.display_name || ''; });

	async function loadDevices() {
		try { devices = await authApi.getDevices(); }
		catch (e) { addToast(`Couldn't load sessions: ${e.message || 'no answer from the server'}`, 'error'); }
		finally { devicesLoading = false; }
	}
	onMount(loadDevices);

	async function saveName() {
		savingName = true;
		try {
			await authApi.updateMe(displayName.trim());
			await loadMe();
			addToast('Profile updated', 'success');
		} catch (e) {
			addToast(`Couldn't save your profile: ${e.message || 'no answer from the server'}`, 'error');
		} finally { savingName = false; }
	}

	async function savePassword(e) {
		e.preventDefault();
		pwError = '';
		if (!curPw) { pwError = 'Enter your current password'; return; }
		pwError = passwordProblem(newPw, confirmPw);
		if (pwError) return;
		savingPw = true;
		try {
			await authApi.changePassword(curPw, newPw);
			curPw = newPw = confirmPw = '';
			addToast('Password changed. Other sessions were signed out.', 'success');
			await Promise.all([loadMe(), loadDevices()]);
		} catch (err) {
			pwError = err.message || 'Could not change password';
		} finally { savingPw = false; }
	}

	async function revoke(d) {
		const msg = d.current ? 'Sign out of this browser?' : `Revoke "${d.label || d.kind}"?`;
		if (!(await confirmAction({ title: msg, body: d.current ? '' : 'That device stops working with Zonik until it signs in again.', confirm: d.current ? 'Sign out' : 'Revoke' }))) return;
		try {
			await authApi.revokeDevice(d.id);
			if (d.current) {
				await logout();
				goto('/login');
				return;
			}
			addToast('Session revoked', 'success');
			await loadDevices();
		} catch (e) {
			addToast(`Couldn't revoke the session: ${e.message || 'no answer from the server'}`, 'error');
		}
	}

	async function signOut() {
		await logout();
		goto('/login');
	}

	// The subtitle names the role in words (the raw role is "admin" or "user"), as the top bar does.
	const roleLabel = $derived($currentUser ? (isAdmin($currentUser) ? 'Owner' : 'Member') : '');
	const kindLabel = (d) => d.kind === 'session' ? 'Browser' : (d.platform === 'tv' ? 'TV' : (d.platform || 'device'));

	const th = 'text-left text-xs font-semibold text-[var(--muted)] px-3 py-2 whitespace-nowrap';
	const td = 'px-3 py-2 text-sm text-[var(--ink-2)] whitespace-nowrap tabular-nums';
</script>

<!-- Left-aligned on the shared page width like every other page; the two form sections keep a
     max width so their inputs don't stretch across 1320 px. -->
<div class="page-w space-y-4">
	<PageHeader title="Account" subtitle={$currentUser ? `${nameOf($currentUser)}, ${roleLabel}` : ''} icon={UserRound} color="var(--color-playlists)">
		{#snippet actions()}
			<Button variant="secondary" size="sm" onclick={signOut}><LogOut class="w-3.5 h-3.5" />Sign out</Button>
		{/snippet}
	</PageHeader>

	<Section source="sys" icon={UserRound} title="Profile" class="max-w-3xl">
		<div class="grid grid-cols-1 sm:grid-cols-2 gap-3 items-end">
			<div>
				<label for="acc-user" class="block text-xs text-[var(--muted)] mb-1">Username</label>
				<FormInput id="acc-user" value={$currentUser?.username || ''} disabled />
			</div>
			<div>
				<label for="acc-name" class="block text-xs text-[var(--muted)] mb-1">Display name</label>
				<FormInput id="acc-name" bind:value={displayName} placeholder={$currentUser?.username || ''} />
			</div>
		</div>
		<div class="mt-3 flex justify-end">
			<Button variant="primary" size="sm" loading={savingName} onclick={saveName}>Save</Button>
		</div>
	</Section>

	<Section source="sys" icon={KeyRound} title="Change password" class="max-w-3xl">
		<form onsubmit={savePassword} class="space-y-3">
			<div class="grid grid-cols-1 sm:grid-cols-3 gap-3">
				<div>
					<label for="acc-cur" class="block text-xs text-[var(--muted)] mb-1">Current password</label>
					<FormInput id="acc-cur" type="password" autocomplete="current-password" bind:value={curPw} />
				</div>
				<div>
					<label for="acc-new" class="block text-xs text-[var(--muted)] mb-1">New password</label>
					<FormInput id="acc-new" type="password" autocomplete="new-password" bind:value={newPw} />
				</div>
				<div>
					<label for="acc-conf" class="block text-xs text-[var(--muted)] mb-1">Confirm new password</label>
					<FormInput id="acc-conf" type="password" autocomplete="new-password" bind:value={confirmPw} />
				</div>
			</div>
			{#if pwError}<p class="text-xs text-[var(--crit-ink)]" role="alert">{pwError}</p>{/if}
			<div class="flex justify-end">
				<Button type="submit" variant="primary" size="sm" loading={savingPw}>Change password</Button>
			</div>
		</form>
	</Section>

	<Section source="sys" icon={MonitorSmartphone} title="Devices and sessions"
		aside={devices.length ? `${devices.length} active` : ''}>
		{#if devicesLoading}
			<Skeleton variant="list-item" count={2} tone="high" />
		{:else if !devices.length}
			<p class="text-sm text-[var(--muted)]">No active sessions.</p>
		{:else}
			<!-- Desktop: the table. -->
			<table class="w-full hidden md:table">
				<thead>
					<tr>
						<th class={th}>Device</th>
						<th class={th}>Type</th>
						<th class={th}>IP</th>
						<th class={th}>Signed in</th>
						<th class={th}>Last seen</th>
						<th class={th}></th>
					</tr>
				</thead>
				<tbody>
					{#each devices as d (d.kind + d.id)}
						<tr class="border-t border-[var(--grid)]">
							<td class="{td} max-w-[16rem] truncate">
								<span class="text-[var(--ink)]">{d.label || 'Unknown'}</span>
								{#if d.current}<Badge variant="success" size="sm" class="ml-2">This session</Badge>{/if}
							</td>
							<td class={td}><span class="inline-flex items-center gap-1.5">{#if d.platform === 'tv'}<Tv class="w-3.5 h-3.5" />{/if}{kindLabel(d)}</span></td>
							<td class="{td} font-mono text-xs">{d.ip || '-'}</td>
							<td class={td}>{d.created_at ? formatDateTime(d.created_at) : '-'}</td>
							<td class={td}>{d.last_seen_at ? formatRelativeTime(d.last_seen_at) : '-'}</td>
							<td class="{td} text-right">
								<Button variant="danger" size="sm" onclick={() => revoke(d)}>Revoke</Button>
							</td>
						</tr>
					{/each}
				</tbody>
			</table>
			<!-- Phone: stacked rows (device on top, the rest on muted lines, Revoke at the right) so
			     nothing is clipped or pushed off screen. -->
			<div class="md:hidden">
				{#each devices as d (d.kind + d.id)}
					<div class="zrow">
						<div class="flex-1 min-w-0">
							<div class="flex items-center gap-x-2 flex-wrap">
								<span class="text-[15px] font-semibold text-[var(--ink)] break-words min-w-0">{d.label || 'Unknown'}</span>
								{#if d.current}<Badge variant="success" size="sm">This session</Badge>{/if}
							</div>
							<div class="text-xs text-[var(--muted)] mt-0.5">
								<span class="inline-flex items-center gap-1">{#if d.platform === 'tv'}<Tv class="w-3 h-3" />{/if}{kindLabel(d)}</span>{#if d.ip}, <span class="font-mono break-all">{d.ip}</span>{/if}
							</div>
							<div class="text-xs text-[var(--muted)] tabular-nums">
								Signed in {d.created_at ? formatDateTime(d.created_at) : '-'}, last seen {d.last_seen_at ? formatRelativeTime(d.last_seen_at) : '-'}
							</div>
						</div>
						<Button variant="danger" size="sm" class="flex-shrink-0" onclick={() => revoke(d)}>Revoke</Button>
					</div>
				{/each}
			</div>
		{/if}
	</Section>
</div>
