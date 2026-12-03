<script>
	import Skeleton from '../../components/ui/Skeleton.svelte';
	import ScheduleLink from '../../components/ui/ScheduleLink.svelte';
	import { onMount } from 'svelte';
	import { beforeNavigate, goto } from '$app/navigation';
	import { page } from '$app/state';
	import { tick } from 'svelte';
	import { setParams } from '$lib/urlstate.js';
	import { api } from '$lib/api.js';
	import { confirmAction, addToast } from '$lib/stores.js';
	import { realVersion, inputClass, formatDateTime, formatRelativeTime, healthStatusLabel, soulseekState } from '$lib/utils.js';
	import { currentUser } from '$lib/auth.js';
	import InvitesPanel from '../../components/InvitesPanel.svelte';
	import UserDevices from '../../components/UserDevices.svelte';
	import { Settings, Shuffle, Eye, EyeOff, Wifi, RefreshCw, Users, Plus, Trash2, Key, Database, RotateCcw, Clock, Copy, Shield, ExternalLink, LogIn, Music, Download, Radio, HardDrive, Server, Info, Sparkles, AudioWaveform, Tv, Smartphone, MonitorSmartphone, ChevronRight, ChevronLeft } from 'lucide-svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import Badge from '../../components/ui/Badge.svelte';

	// Claude models offered for the AI features, newest generation. Prices are per 1M
	// input / output tokens, so the cost of a switch is visible where it is made.
	const CLAUDE_MODELS = [
		{ id: 'claude-sonnet-5-5', label: 'Claude Sonnet 5.5 — recommended ($2 / $10)' },
		{ id: 'claude-opus-5-5', label: 'Claude Opus 5.5 — more capable ($4 / $20)' },
		{ id: 'claude-haiku-5-5', label: 'Claude Haiku 5.5 — fastest, cheapest ($0.10 / $0.50)' },
		{ id: 'claude-fable-5-1', label: 'Claude Fable 5.1 — most capable ($10 / $50)' },
	];
	import Toggle from '../../components/ui/Toggle.svelte';

	// The API never sends a stored secret back — it returns an empty value plus a has_* flag —
	// so the field shows this instead of looking unconfigured. Submitting it blank keeps
	// whatever the server already has.
	const SECRET_SET = 'Saved — leave blank to keep';

	let stats = $state(null);
	let testResults = $state({});
	let services = $state({
		download_dir: '',
		cover_cache_dir: '',
		naming_scheme: '{artist}/{album}/{track_number} - {title}',
		slsk_username: '',
		slsk_password: '',
		slsk_listen_port: 2234,
		slsk_max_concurrent_downloads: 4,
		slsk_parallel_sources: 1,
		slsk_source_strategy: 'first',
		slsk_share_library: true,
		lidarr_enabled: false,
		lidarr_url: '',
		lidarr_api_key: '',
		spotify_client_id: '',
		spotify_client_secret: '',
		apple_music_developer_token: '',
		lastfm_api_key: '',
		lastfm_write_api_key: '',
		lastfm_write_api_secret: '',
		listenbrainz_token: '',
		listenbrainz_username: '',
		ai_reranking: true,
		ai_search: true,
		ai_playlist_gen: true,
		ai_explanations: true,
		ai_auto_tagging: true,
		ai_mood_tags: true,
		ai_insights: true,
		ai_duplicate_resolver: true,
		ai_download_advisor: true,
		ai_playlist_curator: true,
	});
	let aiUsage = $state(null);
	// --- Shuffle Mix: saved on its own, straight away (the phone app edits the same settings) ---
	let shuffle = $state(null);
	const SHUFFLE_OPTIONS = {
		shuffle_new_arrival_percent: [[0, 'Off'], [5, '5%'], [10, '10%'], [20, '20%'], [30, '30%'], [50, '50%']],
		shuffle_new_arrival_days: [[7, '7 days'], [14, '14 days'], [30, '30 days'], [60, '60 days'], [90, '90 days'], [180, '6 months'], [365, '1 year']],
		shuffle_unplayed_percent: [[0, 'Off'], [10, '10%'], [25, '25%'], [50, '50%'], [75, '75%'], [100, '100%']],
		shuffle_cooldown_days: [[0, 'Off'], [1, '1 day'], [3, '3 days'], [7, '7 days'], [14, '14 days'], [30, '30 days'], [90, '90 days']],
		shuffle_max_per_artist: [[1, '1 song'], [2, '2 songs'], [3, '3 songs'], [5, '5 songs'], [0, 'No limit']],
		shuffle_artist_gap: [[0, 'Off'], [3, '3 songs'], [5, '5 songs'], [10, '10 songs'], [15, '15 songs']],
	};
	/** The choices for a setting, plus its current value if that isn't one of them. */
	function shuffleChoices(key) {
		const list = SHUFFLE_OPTIONS[key];
		const v = shuffle?.[key];
		return v == null || list.some(([x]) => x === v) ? list : [...list, [v, String(v)]];
	}
	async function saveShuffle(key, value) {
		try {
			shuffle = await api.putShuffleSettings({ [key]: value });
		} catch (e) {
			addToast(`Couldn't save the shuffle setting: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}
	let saving = $state(false);
	let dirty = $state(false);

	// Leaving with unsaved changes asks first: in-app links through the shared sheet, closing or
	// reloading the tab through the browser's own prompt (the only thing a page may show there).
	let leaving = false;
	beforeNavigate((nav) => {
		if (!dirty || leaving || nav.to?.url.pathname === '/settings') return;
		if (nav.type === 'leave') return; // tab close or reload: handled by beforeunload below
		nav.cancel();
		const to = nav.to?.url;
		confirmAction({ title: 'Leave without saving?', body: 'Your changes in Settings have not been saved and will be lost.', confirm: 'Discard changes', cancel: 'Keep editing' })
			.then((ok) => { if (ok && to) { leaving = true; dirty = false; goto(to.pathname + to.search + to.hash); } });
	});
	function onbeforeunload(e) {
		if (dirty) { e.preventDefault(); e.returnValue = ''; }
	}

	// --- Section navigation ---
	// One section at a time. The open section lives in the URL (?section=soulseek) as its own history
	// entry, so reload and Back restore it; old /settings#soulseek links still open it. On a phone
	// /settings with no section is the index of all sections; on desktop it shows the first one.
	const SECTION_GROUPS = ['Library', 'Sources', 'Server'];
	const SECTIONS = [
		{ key: 'library', label: 'Library & storage', group: 'Library', source: 'lib' },
		{ key: 'analysis', label: 'Audio analysis', group: 'Library', source: 'an' },
		{ key: 'shuffle', label: 'Shuffle Mix', group: 'Library', source: 'lib' },
		{ key: 'soulseek', label: 'Soulseek', group: 'Sources', source: 'slsk' },
		{ key: 'lastfm', label: 'Last.fm', group: 'Sources', source: 'fm' },
		{ key: 'listenbrainz', label: 'ListenBrainz', group: 'Sources', source: 'fm' },
		{ key: 'spotify', label: 'Spotify', group: 'Sources', source: 'fm' },
		{ key: 'lidarr', label: 'Lidarr', group: 'Sources', source: 'fm' },
		{ key: 'apple', label: 'Apple Music', group: 'Sources', source: 'fm' },
		{ key: 'subsonic', label: 'Subsonic & clients', group: 'Server', source: 'sys' },
		{ key: 'users', label: 'Users & access', group: 'Server', source: 'sys' },
		{ key: 'ai', label: 'AI assistant', group: 'Server', source: 'sys' },
		{ key: 'database', label: 'Database', group: 'Server', source: 'sys' },
		{ key: 'about', label: 'About & updates', group: 'Server', source: 'sys' },
	];
	const isSection = (k) => SECTIONS.some(x => x.key === k);
	const srcOf = (k) => SECTIONS.find(x => x.key === k)?.source || 'sys';
	// The section named in the URL, or '' for the index.
	const openKey = $derived.by(() => {
		const q = page.url.searchParams.get('section');
		if (isSection(q)) return q;
		const h = page.url.hash.slice(1);
		return isSection(h) ? h : '';
	});
	// What the panel shows (desktop has no index, so it falls back to the first section).
	const activeSection = $derived(openKey || 'library');
	// Status words in the list: a state gets its icon and colour, plain facts are a grey word.
	const STATUS_BADGE = { ok: 'success', warn: 'warning', bad: 'error', off: 'default', note: 'default' };
	let slskBlock = $state(null);
	let panelEl = $state(null);
	// True when the open section was opened from the phone index in this visit, so the
	// "All settings" link steps back instead of stacking another entry.
	let openedFromIndex = false;
	const phone = () => typeof window !== 'undefined' && window.matchMedia('(max-width: 767px)').matches;

	async function showSection(key) {
		if (!isSection(key) || key === openKey) return;
		openedFromIndex = !openKey && phone();
		await setParams({ section: key });
		await tick();
		if (phone() && panelEl) {
			// The index filled the screen: start the section at its top, with focus in it.
			panelEl.scrollIntoView({ block: 'start' });
			panelEl.focus({ preventScroll: true });
		}
	}

	function backToIndex(e) {
		e.preventDefault();
		if (openedFromIndex) { openedFromIndex = false; history.back(); }
		else setParams({ section: null });
	}

	// An old #key link (also from other pages) becomes ?section=key, without the hash.
	$effect(() => {
		const h = page.url.hash.slice(1);
		if (isSection(h) && !page.url.searchParams.get('section')) {
			goto(`/settings?section=${h}`, { replaceState: true, noScroll: true, keepFocus: true });
		}
	});

	/** Status shown beside each section in the list — from settings already loaded. */
	function sectionStatus(key) {
		const sv = services || {};
		switch (key) {
			case 'soulseek':
				if (!sv.slsk_username) return { tone: 'off', text: 'Not set up' };
				if (!slskBlock) return { tone: 'note', text: 'Set up' };
				{
					const word = soulseekState(slskBlock);
					return { tone: word === 'Connected' ? 'ok' : word === 'Connecting' ? 'warn' : word === 'Not set up' ? 'off' : 'bad', text: word };
				}
			case 'lastfm':
				if (sv.has_lastfm_session_key) return { tone: 'ok', text: 'Linked' };
				return sv.has_lastfm_api_key ? { tone: 'warn', text: 'Not linked' } : { tone: 'off', text: 'Off' };
			case 'listenbrainz':
				if (!sv.has_listenbrainz_token) return { tone: 'off', text: 'Not set up' };
				if (!lbCheck) return { tone: 'note', text: 'Set up' };
				if (lbCheck.status === 'ok') return { tone: 'ok', text: 'Connected' };
				if (lbCheck.code === 'token_rejected') return { tone: 'bad', text: 'Token rejected' };
				return { tone: 'warn', text: 'No answer' };
			case 'spotify':
				return sv.spotify_client_id ? { tone: 'ok', text: 'Set up' } : { tone: 'off', text: 'Off' };
			case 'lidarr':
				return sv.lidarr_enabled ? { tone: 'ok', text: 'On' } : { tone: 'off', text: 'Off' };
			case 'apple':
				return sv.has_apple_music_developer_token ? { tone: 'ok', text: 'Set up' } : { tone: 'off', text: 'Off' };
			case 'ai':
				return sv.has_claude_api_key ? { tone: 'ok', text: 'On' } : { tone: 'off', text: 'No key' };
			case 'users':
				return { tone: 'note', text: users.length ? `${users.length} ${users.length === 1 ? 'user' : 'users'}` : '' };
			case 'about':
				if (updateInfo?.update_available) return { tone: 'warn', text: 'Update available' };
				return { tone: 'note', text: realVersion(versionInfo?.version) ? `v${versionInfo.version}` : '' };
			case 'library':
				return { tone: 'note', text: stats?.tracks != null ? `${stats.tracks.toLocaleString()} tracks` : '' };
			case 'analysis':
				return { tone: 'note', text: analysisStats?.total_tracks ? `${Math.round((analysisStats.analyzed / analysisStats.total_tracks) * 100)}% analyzed` : '' };
			case 'database':
				return backups.length ? { tone: 'note', text: `${backups.length} ${backups.length === 1 ? 'backup' : 'backups'}` } : { tone: 'warn', text: 'No backups' };
			default:
				return { tone: 'note', text: '' };
		}
	}

	async function discardChanges() {
		try {
			applyServices(await api.getServices());
			dirty = false;
			addToast('Changes discarded', 'success');
		} catch (e) {
			addToast(`Couldn't reload settings: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}
	let showField = $state({});

	let versionInfo = $state(null);
	let updateInfo = $state(null);
	let checkingUpdates = $state(false);
	let upgradeJobId = $state(null);
	let upgradeJob = $state(null);
	let upgrading = $state(false);
	let restarting = $state(false);

	let lastfmSession = $state({ username: '', authenticated: false });
	let lastfmAuthLoading = $state(false);
	let lastfmToken = $state('');
	// ListenBrainz token check ({status, code, message, username}) for the section's status word.
	let lbCheck = $state(null);
	let backups = $state([]);
	let creatingBackup = $state(false);

	let users = $state([]);
	let devicesOpen = $state(null);
	let newUser = $state({ username: '', display_name: '', password: '', role: 'user' });
	let changingPw = $state(null);
	let pwForm = $state({ new_password: '' });

	function applyServices(d) {
		services = d;
		if (d.lastfm_session_key) {
			lastfmSession = { username: d.lastfm_username || 'Authenticated', authenticated: true };
		}
	}

	onMount(() => {
		fetch('/api/download/status').then(r => r.json()).then(d => slskBlock = d.soulseek || { connected: !!d.logged_in }).catch(() => {});

		// Load each section independently so one failure doesn't block the page
		api.getStats().then(d => stats = d).catch(() => {});
		api.getServices().then((d) => {
			applyServices(d);
			if (d.has_listenbrainz_token) api.testService('listenbrainz').then(r => lbCheck = r).catch(() => {});
		}).catch(() => {});
		api.getShuffleSettings().then(d => shuffle = d).catch(() => {});
		api.getVersion().then(d => versionInfo = d).catch(() => {});
		api.getUsers().then(d => users = d).catch(() => {});
		api.getBackups().then(d => backups = d).catch(() => {});
		api.getAIUsage().then(d => aiUsage = d).catch(() => {});
		loadAnalysisStats();

		// Handle Last.fm OAuth redirect
		const params = page.url.searchParams;
		if (params.get('lastfm_auth') === 'ok') {
			addToast('Last.fm is linked', 'success');
			goto('/settings?section=lastfm', { replaceState: true, noScroll: true });
			api.getServices().then(applyServices).catch(() => {});
		} else if (params.get('lastfm_auth') === 'failed') {
			addToast("Couldn't link Last.fm: it did not accept the sign-in", 'error');
			goto('/settings?section=lastfm', { replaceState: true, noScroll: true });
		}
	});

	async function checkForUpdates() {
		checkingUpdates = true;
		updateInfo = null;
		try {
			updateInfo = await api.checkUpdates();
		} catch (e) {
			addToast(`Couldn't check for updates: ${e?.message || 'no answer from the server'}`, 'error');
		} finally {
			checkingUpdates = false;
		}
	}

	async function restartApp() {
		if (!(await confirmAction({ title: 'Restart Zonik?', body: 'Playback, downloads and this page stop for about half a minute while the server restarts.', confirm: 'Restart server' }))) return;
		restarting = true;
		try {
			await api.restart();
			addToast('Restarting', 'success');
			const reloadCheck = setInterval(async () => {
				try {
					await api.getVersion();
					clearInterval(reloadCheck);
					restarting = false;
					window.location.reload();
				} catch {
					// still restarting
				}
			}, 3000);
		} catch (e) {
			addToast(`Couldn't restart: ${e?.message || 'no answer from the server'}`, 'error');
			restarting = false;
		}
	}

	async function triggerUpgrade() {
		upgrading = true;
		try {
			const data = await api.upgrade();
			if (data.error) {
				addToast(data.error, 'error');
				upgrading = false;
				return;
			}
			upgradeJobId = data.job_id;
			pollUpgradeJob();
		} catch (e) {
			addToast(`Couldn't start the upgrade: ${e?.message || 'no answer from the server'}`, 'error');
			upgrading = false;
		}
	}

	function pollUpgradeJob() {
		if (!upgradeJobId) return;
		let failCount = 0;
		const interval = setInterval(async () => {
			try {
				const data = await api.getJob(upgradeJobId);
				upgradeJob = data;
				failCount = 0;
				if (data.status === 'completed' || data.status === 'failed') {
					clearInterval(interval);
					upgrading = false;
					if (data.status === 'completed') {
						addToast('Upgrade finished. Reloading the page.', 'success');
						setTimeout(() => window.location.reload(), 5000);
					} else {
						addToast("Couldn't upgrade. The upgrade log below has the reason.", 'error');
					}
				}
			} catch {
				failCount++;
				if (failCount > 3) {
					clearInterval(interval);
					upgrading = false;
					addToast('The server is restarting after the upgrade', 'success');
					const reloadCheck = setInterval(async () => {
						try {
							await api.getVersion();
							clearInterval(reloadCheck);
							window.location.reload();
						} catch {
							// still restarting
						}
					}, 3000);
				}
			}
		}, 2000);
	}

	function markDirty() {
		dirty = true;
	}

	async function saveServices() {
		saving = true;
		try {
			await api.saveServices(services);
			addToast('Settings saved', 'success');
			dirty = false;
			const lbBefore = services.listenbrainz_token;
			services = await api.getServices();
			// A new token: check it so the section's status word is current.
			if (lbBefore && services.has_listenbrainz_token) api.testService('listenbrainz').then(r => lbCheck = r).catch(() => {});
		} catch (e) {
			addToast(`Couldn't save settings: ${e?.message || 'no answer from the server'}`, 'error');
		} finally {
			saving = false;
		}
	}

	async function testConnection(service) {
		testResults[service] = { status: 'testing', message: 'Testing' };
		testResults = { ...testResults };
		try {
			if (service === 'subsonic') {
				const data = await fetch('/rest/ping?f=json').then(r => r.json());
				const ok = data['subsonic-response']?.status === 'ok';
				testResults[service] = { status: ok ? 'ok' : 'error', message: ok ? healthStatusLabel('ok') : 'Error: no answer' };
			} else {
				if (dirty) await saveServices();
				const data = await api.testService(service);
				const word = healthStatusLabel(data.status, data.message);
				testResults[service] = { status: data.status, message: word === 'Error' && data.message ? `Error: ${data.message}` : word };
				if (service === 'listenbrainz') {
					lbCheck = data;
					if (data.status === 'ok' && data.username) {
						testResults[service].message = `Connected as ${data.username}`;
						// Fill in the account name the token belongs to, for the user to save.
						if (!services.listenbrainz_username) { services.listenbrainz_username = data.username; markDirty(); }
					}
				}
			}
		} catch (e) {
			testResults[service] = { status: 'error', message: `Error: ${e.message || 'no answer from the server'}` };
		}
		testResults = { ...testResults };
	}

	function testBadgeVariant(service) {
		const r = testResults[service];
		if (!r) return 'default';
		if (r.status === 'testing') return 'warning';
		if (r.status === 'ok') return 'success';
		return 'error';
	}

	function toggleField(field) {
		showField[field] = !showField[field];
		showField = { ...showField };
	}

	async function loadUsers() {
		try {
			users = await api.getUsers();
		} catch (e) {
			console.error('Failed to load users', e);
		}
	}

	async function addUser() {
		try {
			await api.createUser({ ...newUser, is_admin: newUser.role === 'admin' });
			addToast(`User "${newUser.username}" created`, 'success');
			newUser = { username: '', display_name: '', password: '', role: 'user' };
			await loadUsers();
		} catch (e) {
			addToast(`Couldn't create the user: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}

	async function changePassword(userId) {
		try {
			await api.resetUserPassword(userId, pwForm.new_password);
			addToast('Password reset. That user was signed out everywhere.', 'success');
			changingPw = null;
			pwForm = { new_password: '' };
		} catch (e) {
			addToast(`Couldn't reset the password: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}

	// Role / disabled changes; the server rejects demoting, disabling or deleting the last admin (or yourself).
	async function patchUser(user, patch) {
		try {
			await api.updateUser(user.id, patch);
			await loadUsers();
		} catch (e) {
			addToast(`Couldn't update the user: ${e?.message || 'no answer from the server'}`, 'error');
			await loadUsers();
		}
	}

	async function deleteUser(userId) {
		const u = users.find(x => x.id === userId);
		if (!(await confirmAction({ title: `Delete ${u?.username ? `"${u.username}"` : 'this user'}?`, body: 'Their sign-in, devices, playlists, favorites and listening history are deleted. The music library is not touched.', confirm: 'Delete user' }))) return;
		try {
			await api.deleteUser(userId);
			addToast('User deleted', 'success');
			await loadUsers();
		} catch (e) {
			addToast(`Couldn't delete the user: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}

	async function generateApiKey(userId) {
		try {
			await api.generateApiKey(userId);
			addToast('API key made. Copy it now.', 'success');
			await loadUsers();
		} catch (e) {
			addToast(`Couldn't make an API key: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}

	async function revokeApiKey(userId) {
		if (!(await confirmAction({ title: 'Revoke this API key?', body: 'Apps using it stop working until they get a new key.', confirm: 'Revoke key' }))) return;
		try {
			await api.revokeApiKey(userId);
			addToast('API key revoked', 'success');
			await loadUsers();
		} catch (e) {
			addToast(`Couldn't revoke the API key: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}

	function copyApiKey(key) {
		navigator.clipboard.writeText(key);
		addToast('API key copied to clipboard', 'success');
	}

	async function createBackup() {
		creatingBackup = true;
		try {
			const data = await api.createBackup();
			if (data.error) { addToast(data.error, 'error'); return; }
			addToast('Backup created', 'success');
			backups = await api.getBackups();
		} catch (e) { addToast(`Couldn't back up the database: ${e?.message || 'no answer from the server'}`, 'error'); }
		finally { creatingBackup = false; }
	}

	async function restoreBackup(filename) {
		if (!(await confirmAction({ title: `Restore ${filename}?`, body: 'The current database is backed up first, then replaced by this backup. Restart Zonik afterwards for it to take effect.', confirm: 'Restore backup' }))) return;
		try {
			const data = await api.restoreBackup(filename);
			if (data.error) { addToast(data.error, 'error'); return; }
			addToast(data.message, 'success');
		} catch (e) { addToast(`Couldn't restore the backup: ${e?.message || 'no answer from the server'}`, 'error'); }
	}

	let analysisStats = $state(null);

	// Load analysis stats
	function loadAnalysisStats() {
		fetch('/api/analysis/stats').then(r => r.json()).then(d => analysisStats = d).catch(() => {});
	}


	// inputClass imported from $lib/utils.js

	async function startLastfmAuth() {
		lastfmAuthLoading = true;
		try {
			const data = await api.getLastfmAuthUrl();
			if (data.error) {
				addToast(data.error, 'error');
			} else {
				window.open(data.url, '_blank');
				addToast('Authorize on Last.fm, then paste the token below', 'info');
			}
		} catch (e) {
			addToast(`Couldn't start linking Last.fm: ${e?.message || 'no answer from the server'}`, 'error');
		} finally {
			lastfmAuthLoading = false;
		}
	}

	async function submitLastfmToken() {
		if (!lastfmToken.trim()) return;
		try {
			const data = await api.lastfmCallback(lastfmToken.trim());
			if (data.error) {
				addToast(`Couldn't link Last.fm: ${data.error}`, 'error');
			} else {
				lastfmSession = { username: data.username || 'Authenticated', authenticated: true };
				lastfmToken = '';
				addToast(`Linked to Last.fm as ${data.username}`, 'success');
			}
		} catch (e) {
			addToast(`Couldn't link Last.fm: ${e?.message || 'no answer from the server'}`, 'error');
		}
	}
</script>

<!-- Test button with its result as a word beside it. -->
{#snippet testRow(svc)}
	<div class="flex items-center gap-3 flex-wrap mb-4">
		<Button variant="secondary" size="sm" loading={testResults[svc]?.status === 'testing'} onclick={() => testConnection(svc)}>Test connection</Button>
		{#if testResults[svc]}
			<Badge variant={testBadgeVariant(svc)} class="min-w-0">{testResults[svc].message}</Badge>
		{/if}
	</div>
{/snippet}

<div class="max-w-6xl">
	<PageHeader title="Settings" icon={Settings} color="var(--color-settings)"
		subtitle={openKey ? SECTIONS.find(x => x.key === openKey)?.label : ''} />

	<!-- Phone: /settings is an index of every section with its status; a section opens on its own
	     screen with a way back. Desktop: the same list down the side, one section beside it. -->
	<div class="grid grid-cols-1 md:grid-cols-[264px_minmax(0,1fr)] gap-6 items-start">
		<nav aria-label="Settings sections"
			class="{openKey ? 'hidden md:block' : 'block'} md:sticky md:top-0 bg-[var(--surface-container-low)] p-2 rounded-xl ghost-border">
			{#each SECTION_GROUPS as group}
				<p id="set-group-{group}" class="px-3 pt-3 pb-1 first:pt-1 text-xs font-semibold text-[var(--text-muted)]">{group}</p>
				<ul aria-labelledby="set-group-{group}">
					{#each SECTIONS.filter(x => x.group === group) as sec (sec.key)}
						{@const st = sectionStatus(sec.key)}
						{@const isActive = activeSection === sec.key}
						<li>
							<a href="/settings?section={sec.key}" onclick={(e) => { e.preventDefault(); showSection(sec.key); }}
								aria-current={isActive ? 'page' : undefined}
								class="relative flex items-center gap-3 min-h-[48px] md:min-h-[38px] px-3 rounded-lg text-[15px] md:text-sm font-medium transition-colors
									{isActive
										? 'md:bg-[var(--surface-container-high)] text-[var(--text-primary)]'
										: 'text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-container)]'}"
								style="--src: var(--src-{sec.source})">
								{#if isActive}
									<span class="hidden md:block absolute left-0 top-1/2 -translate-y-1/2 w-[3px] h-5 rounded-r" style="background: var(--src)"></span>
								{/if}
								<span class="flex-1 min-w-0 truncate">{sec.label}</span>
								{#if st.text}
									<Badge variant={STATUS_BADGE[st.tone]} size="sm" class="flex-shrink-0">{st.text}</Badge>
								{/if}
								<ChevronRight class="md:hidden w-4 h-4 flex-shrink-0 text-[var(--text-muted)]" aria-hidden="true" />
							</a>
						</li>
					{/each}
				</ul>
			{/each}
		</nav>

		<div bind:this={panelEl} tabindex="-1" role="region" class="min-w-0 outline-none {openKey ? 'block' : 'hidden md:block'}" aria-label={SECTIONS.find(x => x.key === activeSection)?.label}>
		<a href="/settings" onclick={backToIndex}
			class="md:hidden inline-flex items-center gap-1 min-h-[44px] -ml-1 pr-3 mb-2 text-sm font-semibold text-[var(--text-secondary)] hover:text-[var(--text-primary)]">
			<ChevronLeft class="w-5 h-5" aria-hidden="true" /> All settings
		</a>
		<div id="sec-library" class={activeSection === 'library' ? 'space-y-6' : 'hidden'}>
		<!-- 1. Library & storage -->
		<Section source={srcOf('library')} title="Library &amp; storage" aside="Set in zonik.toml">
			<p class="text-sm text-[var(--text-secondary)] mb-4">
				Folders, file naming and sharing on Soulseek.
				{#if stats}Your library has {stats.tracks?.toLocaleString()} tracks by {stats.artists?.toLocaleString()} artists on {stats.albums?.toLocaleString()} albums.{/if}
			</p>

			<div class="grid grid-cols-1 md:grid-cols-2 gap-3.5">
				<div>
					<label for="set-download-directory" class="block text-xs text-[var(--text-muted)] mb-1.5">Download folder</label>
					<input id="set-download-directory" type="text" bind:value={services.download_dir} oninput={markDirty}
						placeholder="/music/Downloads" class={inputClass} />
				</div>
				<div>
					<label for="set-cover-art-cache" class="block text-xs text-[var(--text-muted)] mb-1.5">Cover art cache</label>
					<input id="set-cover-art-cache" type="text" bind:value={services.cover_cache_dir} oninput={markDirty}
						placeholder="/opt/zonik/cache/covers" class={inputClass} />
				</div>
			</div>

			<div class="mt-3.5">
				<label for="set-file-naming-scheme" class="block text-xs text-[var(--text-muted)] mb-1.5">File naming scheme</label>
				<input id="set-file-naming-scheme" type="text" bind:value={services.naming_scheme} oninput={markDirty}
					placeholder={'{artist}/{album}/{track_number} - {title}'} class={inputClass} />
				<p class="mt-1.5 text-xs text-[var(--text-disabled)]">
					Variables: <code class="px-1 py-0.5 rounded bg-[var(--surface-container-high)] text-[var(--color-accent-light)]">{'{artist}'}</code>, <code class="px-1 py-0.5 rounded bg-[var(--surface-container-high)] text-[var(--color-accent-light)]">{'{album}'}</code>, <code class="px-1 py-0.5 rounded bg-[var(--surface-container-high)] text-[var(--color-accent-light)]">{'{track_number}'}</code>, <code class="px-1 py-0.5 rounded bg-[var(--surface-container-high)] text-[var(--color-accent-light)]">{'{title}'}</code> ; Rename and sort uses it
				</p>
			</div>

			<div class="mt-4 pt-4 border-t border-white/[0.04] flex items-center justify-between gap-4">
				<div>
					<span class="text-sm font-medium text-[var(--text-primary)]">Share library on Soulseek</span>
					<p class="text-xs text-[var(--text-muted)] mt-0.5">Let Soulseek users browse and download your music library</p>
				</div>
				<Toggle
					checked={services.slsk_share_library}
					ariaLabel="Share library on Soulseek"
					onchange={(v) => { services.slsk_share_library = v; markDirty(); }}
					color="var(--color-accent)"
				/>
			</div>

		</Section>

		</div>

		<div id="sec-soulseek" class={activeSection === 'soulseek' ? 'space-y-6' : 'hidden'}>
		<!-- 2. Soulseek -->
		<Section source={srcOf('soulseek')} title="Soulseek">
			{@render testRow('soulseek')}

			<div class="grid grid-cols-1 md:grid-cols-3 gap-3">
				<div>
					<label for="set-username" class="block text-xs text-[var(--text-muted)] mb-1">Username</label>
					<input id="set-username" type="text" bind:value={services.slsk_username} oninput={markDirty}
						placeholder="Soulseek username" class={inputClass} />
				</div>
				<div>
					<label for="set-password" class="block text-xs text-[var(--text-muted)] mb-1">Password</label>
					<div class="relative">
						<input id="set-password" type={showField.slsk_pass ? 'text' : 'password'} bind:value={services.slsk_password} oninput={markDirty}
							placeholder={services.has_slsk_password ? SECRET_SET : 'Soulseek password'} class="{inputClass} pr-11 md:pr-9" />
						<button aria-label="Show value" aria-pressed={!!showField.slsk_pass} type="button" onclick={() => toggleField('slsk_pass')}
							class="absolute right-0 top-1/2 -translate-y-1/2 w-11 h-11 md:w-9 md:h-9 grid place-items-center text-[var(--text-disabled)] hover:text-[var(--text-secondary)] transition-colors">
							{#if showField.slsk_pass}
								<EyeOff class="w-4 h-4" />
							{:else}
								<Eye class="w-4 h-4" />
							{/if}
						</button>
					</div>
				</div>
				<div>
					<label for="set-listen-port" class="block text-xs text-[var(--text-muted)] mb-1">Listen port</label>
					<input id="set-listen-port" type="number" bind:value={services.slsk_listen_port} oninput={markDirty}
						placeholder="2234" class={inputClass} />
				</div>
			</div>

			<div class="text-xs font-semibold text-[var(--text-muted)] mt-4 mb-2">Download settings</div>

			<div class="grid grid-cols-1 md:grid-cols-3 gap-3">
				<div>
					<label for="set-download-queue" class="block text-xs text-[var(--text-muted)] mb-1">Download queue</label>
					<select id="set-download-queue" bind:value={services.slsk_max_concurrent_downloads} onchange={markDirty} class={inputClass}>
						<option value={1}>1 at a time</option>
						<option value={2}>2 concurrent</option>
						<option value={3}>3 concurrent</option>
						<option value={4}>4 concurrent</option>
						<option value={6}>6 concurrent</option>
						<option value={8}>8 concurrent</option>
						<option value={10}>10 concurrent</option>
					</select>
				</div>
				<div>
					<label for="set-sources-per-track" class="block text-xs text-[var(--text-muted)] mb-1">Sources per track</label>
					<select id="set-sources-per-track" bind:value={services.slsk_parallel_sources} onchange={markDirty} class={inputClass}>
						<option value={1}>1 (sequential)</option>
						<option value={2}>2 sources</option>
						<option value={3}>3 sources</option>
						<option value={4}>4 sources</option>
						<option value={5}>5 sources</option>
					</select>
				</div>
				<div>
					<label for="set-source-strategy" class="block text-xs text-[var(--text-muted)] mb-1">Source strategy</label>
					<select id="set-source-strategy" bind:value={services.slsk_source_strategy} onchange={markDirty} class={inputClass}>
						<option value="first">First completed</option>
						<option value="best">Best quality</option>
					</select>
				</div>
			</div>
		</Section>

		</div>

		<div id="sec-lastfm" class={activeSection === 'lastfm' ? 'space-y-6' : 'hidden'}>
		<!-- 3. Last.fm -->
		<Section source={srcOf('lastfm')} title="Last.fm">
			<p class="text-sm text-[var(--text-secondary)] mb-3">Charts, similar tracks and track info now come from ListenBrainz, Deezer and MusicBrainz, because Last.fm reads need a Pro subscription. Last.fm is still used for scrobbling and favorites sync.</p>
			{@render testRow('lastfm')}

			<div class="grid grid-cols-1 md:grid-cols-3 gap-3">
				{#each [
					{ key: 'lastfm_read', bind: 'lastfm_api_key', label: 'Read API key', placeholder: 'Last.fm API key' },
					{ key: 'lastfm_write', bind: 'lastfm_write_api_key', label: 'Write API key', placeholder: 'Write API key' },
					{ key: 'lastfm_secret', bind: 'lastfm_write_api_secret', label: 'Write API secret', placeholder: 'Write API secret' },
				] as field}
					<div>
						<label for="set-{field.key}" class="block text-xs text-[var(--text-muted)] mb-1">{field.label}</label>
						<div class="relative">
							<input id="set-{field.key}" type={showField[field.key] ? 'text' : 'password'} bind:value={services[field.bind]} oninput={markDirty}
								placeholder={services['has_' + field.bind] ? SECRET_SET : field.placeholder} class="{inputClass} pr-11 md:pr-9" />
							<button aria-label="Show value" aria-pressed={!!showField[field.key]} type="button" onclick={() => toggleField(field.key)}
								class="absolute right-0 top-1/2 -translate-y-1/2 w-11 h-11 md:w-9 md:h-9 grid place-items-center text-[var(--text-disabled)] hover:text-[var(--text-secondary)] transition-colors">
								{#if showField[field.key]}
									<EyeOff class="w-4 h-4" />
								{:else}
									<Eye class="w-4 h-4" />
								{/if}
							</button>
						</div>
					</div>
				{/each}
			</div>

			<!-- Authentication -->
			<div class="text-xs font-semibold text-[var(--text-muted)] mt-4 mb-2">Authentication</div>
			<div class="flex items-center gap-3 flex-wrap">
				{#if lastfmSession.authenticated}
					<Badge variant="success">Linked as {lastfmSession.username}</Badge>
				{:else}
					<Badge variant="default">Not linked, so scrobbling and favorites sync are off</Badge>
				{/if}
				<button onclick={startLastfmAuth} disabled={lastfmAuthLoading}
					class="flex items-center gap-1.5 px-3 min-h-[44px] md:min-h-[32px] text-xs rounded-md bg-[var(--surface-container)] text-[var(--text-secondary)] hover:text-[var(--text-primary)] hover:bg-[var(--surface-container-high)] transition-colors">
					<ExternalLink class="w-3 h-3" />
					{lastfmSession.authenticated ? 'Link again' : 'Link Last.fm'}
				</button>
			</div>
			{#if !lastfmSession.authenticated}
				<div class="flex items-center gap-2 mt-2">
					<input type="text" bind:value={lastfmToken} aria-label="Last.fm token" placeholder="Paste the token from the Last.fm redirect address"
						class="{inputClass} flex-1 text-xs" />
					<button onclick={submitLastfmToken} disabled={!lastfmToken.trim()}
						class="flex items-center gap-1.5 px-3 min-h-[44px] md:min-h-[32px] text-xs rounded-md bg-green-600/20 text-green-400 hover:bg-green-600/30 transition-colors disabled:cursor-not-allowed disabled:!bg-[var(--disabled-fill)] disabled:!text-[var(--disabled-ink)]">
						<LogIn class="w-3 h-3" />
						Submit token
					</button>
				</div>
				<p class="text-xs text-[var(--text-disabled)] mt-1">Select Link Last.fm, allow access on Last.fm, then copy the <code>token</code> part of the address it sends you to and paste it above.</p>
			{/if}

			<ScheduleLink tasks={['lastfm_sync']} anchor="lastfm" class="mt-4" />
		</Section>

		</div>

		<div id="sec-listenbrainz" class={activeSection === 'listenbrainz' ? 'space-y-6' : 'hidden'}>
		<Section source={srcOf('listenbrainz')} title="ListenBrainz">
			<p class="text-sm text-[var(--text-secondary)] mb-3">Similar tracks, popularity and genre picks come from ListenBrainz. With your token, your plays are also sent there as listens (your own plays only, not other users').</p>
			{@render testRow('listenbrainz')}

			<div class="grid grid-cols-1 md:grid-cols-2 gap-3">
				<div>
					<label for="set-lb-token" class="block text-xs text-[var(--text-muted)] mb-1">User token</label>
					<div class="relative">
						<input id="set-lb-token" type={showField.listenbrainz ? 'text' : 'password'} bind:value={services.listenbrainz_token} oninput={markDirty}
							placeholder={services.has_listenbrainz_token ? SECRET_SET : 'ListenBrainz user token'} class="{inputClass} pr-11 md:pr-9" />
						<button aria-label="Show value" aria-pressed={!!showField.listenbrainz} type="button" onclick={() => toggleField('listenbrainz')}
							class="absolute right-0 top-1/2 -translate-y-1/2 w-11 h-11 md:w-9 md:h-9 grid place-items-center text-[var(--text-disabled)] hover:text-[var(--text-secondary)] transition-colors">
							{#if showField.listenbrainz}
								<EyeOff class="w-4 h-4" />
							{:else}
								<Eye class="w-4 h-4" />
							{/if}
						</button>
					</div>
				</div>
				<div>
					<label for="set-lb-user" class="block text-xs text-[var(--text-muted)] mb-1">Username</label>
					<input id="set-lb-user" type="text" bind:value={services.listenbrainz_username} oninput={markDirty}
						placeholder="Your ListenBrainz name" autocomplete="off" class={inputClass} />
				</div>
			</div>
			<p class="text-xs text-[var(--text-disabled)] mt-2">Your token is on
				<a href="https://listenbrainz.org/settings/" target="_blank" rel="noopener noreferrer" class="underline hover:text-[var(--text-secondary)]">listenbrainz.org, Settings, User token</a>.
				The account is free.</p>
		</Section>

		</div>

		<div id="sec-lidarr" class={activeSection === 'lidarr' ? 'space-y-6' : 'hidden'}>
		<!-- 4. Lidarr -->
		<Section source={srcOf('lidarr')} title="Lidarr">
			<div class="flex items-center justify-between gap-3 mb-3">
				<span class="text-sm text-[var(--text-secondary)]">Use Lidarr</span>
				<Toggle
					checked={services.lidarr_enabled}
					ariaLabel="Use Lidarr"
					onchange={(v) => { services.lidarr_enabled = v; markDirty(); }}
					color="var(--color-accent)"
				/>
			</div>
			{#if services.lidarr_enabled}
				{@render testRow('lidarr')}
			{/if}

			{#if services.lidarr_enabled}
				<div class="grid grid-cols-1 md:grid-cols-2 gap-3">
					<div>
						<label for="set-url" class="block text-xs text-[var(--text-muted)] mb-1">URL</label>
						<input id="set-url" type="text" bind:value={services.lidarr_url} oninput={markDirty}
							placeholder="http://host:8686" class={inputClass} />
					</div>
					<div>
						<label for="set-api-key" class="block text-xs text-[var(--text-muted)] mb-1">API key</label>
						<div class="relative">
							<input id="set-api-key" type={showField.lidarr ? 'text' : 'password'} bind:value={services.lidarr_api_key} oninput={markDirty}
								placeholder={services.has_lidarr_api_key ? SECRET_SET : 'Lidarr API key'} class="{inputClass} pr-11 md:pr-9" />
							<button aria-label="Show value" aria-pressed={!!showField.lidarr} type="button" onclick={() => toggleField('lidarr')}
								class="absolute right-0 top-1/2 -translate-y-1/2 w-11 h-11 md:w-9 md:h-9 grid place-items-center text-[var(--text-disabled)] hover:text-[var(--text-secondary)] transition-colors">
								{#if showField.lidarr}
									<EyeOff class="w-4 h-4" />
								{:else}
									<Eye class="w-4 h-4" />
								{/if}
							</button>
						</div>
					</div>
				</div>
			{:else}
				<p class="text-sm text-[var(--text-disabled)]">A second download source. Turn it on to set it up.</p>
			{/if}
		</Section>

		</div>

		<div id="sec-spotify" class={activeSection === 'spotify' ? 'space-y-6' : 'hidden'}>
		<!-- 5. Spotify -->
		<Section source={srcOf('spotify')} title="Spotify">
			<p class="text-sm text-[var(--text-secondary)] mb-3">For importing Spotify playlists. Get the ID and secret from the <a href="https://developer.spotify.com/dashboard" target="_blank" rel="noopener" class="zsrc-ink underline">Spotify developer dashboard</a>.</p>
			<div class="grid grid-cols-1 md:grid-cols-2 gap-3">
				<div>
					<label for="set-client-id" class="block text-xs text-[var(--text-muted)] mb-1.5">Client ID</label>
					<input id="set-client-id" type="text" bind:value={services.spotify_client_id} oninput={markDirty} placeholder="Spotify client ID" class={inputClass} />
				</div>
				<div>
					<label for="set-client-secret" class="block text-xs text-[var(--text-muted)] mb-1.5">Client secret</label>
					<div class="relative">
						<input id="set-client-secret" type={showField.spotify ? 'text' : 'password'} bind:value={services.spotify_client_secret} oninput={markDirty} placeholder={services.has_spotify_client_secret ? SECRET_SET : 'Spotify client secret'} class="{inputClass} pr-11 md:pr-9" />
						<button aria-label="Show value" aria-pressed={!!showField.spotify} type="button" onclick={() => toggleField('spotify')}
							class="absolute right-0 top-1/2 -translate-y-1/2 w-11 h-11 md:w-9 md:h-9 grid place-items-center text-[var(--text-disabled)] hover:text-[var(--text-secondary)] transition-colors">
							{#if showField.spotify}<EyeOff class="w-4 h-4" />{:else}<Eye class="w-4 h-4" />{/if}
						</button>
					</div>
				</div>
			</div>
		</Section>

		</div>

		<div id="sec-apple" class={activeSection === 'apple' ? 'space-y-6' : 'hidden'}>
		<!-- 6. Apple Music -->
		<Section source={srcOf('apple')} title="Apple Music">
			<p class="text-sm text-[var(--text-secondary)] mb-3">For importing Apple Music playlists. Requires a developer token from Apple.</p>
			<div>
				<label for="set-developer-token" class="block text-xs text-[var(--text-muted)] mb-1.5">Developer token</label>
				<div class="relative">
					<input id="set-developer-token" type={showField.apple ? 'text' : 'password'} bind:value={services.apple_music_developer_token} oninput={markDirty} placeholder="Apple Music developer JWT" class="{inputClass} pr-11 md:pr-9" />
					<button aria-label="Show value" aria-pressed={!!showField.apple} type="button" onclick={() => toggleField('apple')}
						class="absolute right-0 top-1/2 -translate-y-1/2 w-11 h-11 md:w-9 md:h-9 grid place-items-center text-[var(--text-disabled)] hover:text-[var(--text-secondary)] transition-colors">
						{#if showField.apple}<EyeOff class="w-4 h-4" />{:else}<Eye class="w-4 h-4" />{/if}
					</button>
				</div>
			</div>
		</Section>

		</div>

		<div id="sec-subsonic" class={activeSection === 'subsonic' ? 'space-y-6' : 'hidden'}>
		<!-- 7. Subsonic -->
		<Section source={srcOf('subsonic')} title="Subsonic">
			{@render testRow('subsonic')}
			<div class="space-y-3 text-sm">
				{#each [
					['Server name', 'Zonik'],
					['API version', '1.16.1 (OpenSubsonic)'],
					['Endpoint', '/rest/*'],
				] as [label, val]}
					<div class="flex items-center justify-between">
						<span class="text-[var(--text-secondary)]">{label}</span>
						<code class="text-[var(--color-accent-light)] text-xs font-code">{val}</code>
					</div>
				{/each}
			</div>
		</Section>

		</div>

		<div id="sec-users" class={activeSection === 'users' ? 'space-y-6' : 'hidden'}>
		<!-- 6. Users & access -->
		<Section source={srcOf('users')} title="Users &amp; access">

			<InvitesPanel />

			<div class="space-y-3">
				{#each users as user (user.id)}
					{@const isSelf = $currentUser?.id === user.id}
					<div class="bg-[var(--surface-container)] rounded-md px-3 py-2 {user.disabled ? 'opacity-60' : ''}">
						<div class="flex items-center justify-between gap-3 flex-wrap">
							<div class="flex items-center gap-2 min-w-0 flex-wrap">
								<span class="font-medium text-[var(--text-primary)]">{user.username}</span>
								{#if user.display_name}
									<span class="text-sm text-[var(--text-secondary)]">{user.display_name}</span>
								{/if}
								{#if isSelf}<Badge variant="default" size="sm">You</Badge>{/if}
								{#if user.disabled}
									<Badge variant="error" size="sm">Disabled</Badge>
								{:else}
									<Badge variant="success" size="sm">Active</Badge>
								{/if}
								{#if user.has_api_key}
									<Badge variant="success" size="sm">API key</Badge>
								{/if}
							</div>
							<div class="flex items-center gap-2 flex-wrap">
								<select aria-label="Role for {user.username}" value={user.role || (user.is_admin ? 'admin' : 'user')}
									disabled={isSelf}
									onchange={(e) => patchUser(user, { role: e.currentTarget.value })}
									class="{inputClass} !w-auto !py-1 text-xs">
									<option value="admin">Admin</option>
									<option value="user">User</option>
								</select>
								<label class="flex items-center gap-1.5 min-h-[44px] md:min-h-0 text-xs text-[var(--text-muted)]" title={isSelf ? 'You cannot disable yourself' : 'Disabled users cannot sign in'}>
									<input type="checkbox" checked={!!user.disabled} disabled={isSelf}
										onchange={(e) => patchUser(user, { disabled: e.currentTarget.checked })} /> Disabled
								</label>
								<Button variant="ghost" size="sm" onclick={() => { devicesOpen = devicesOpen === user.id ? null : user.id; }} title="Devices and sessions" aria-label="Devices and sessions for {user.username}" aria-expanded={devicesOpen === user.id}>
									<MonitorSmartphone class="w-3.5 h-3.5" />
								</Button>
								<Button variant="ghost" size="sm" onclick={() => { changingPw = changingPw === user.id ? null : user.id; pwForm = { new_password: '' }; }} title="Reset password" aria-label="Reset password for {user.username}" aria-expanded={changingPw === user.id}>
									<Key class="w-3.5 h-3.5" />
								</Button>
								{#if user.has_api_key}
									<Button variant="ghost" size="sm" onclick={() => copyApiKey(user.subsonic_api_key)} title="Copy API key" aria-label="Copy API key for {user.username}">
										<Copy class="w-3.5 h-3.5" />
									</Button>
									<Button variant="ghost" size="sm" onclick={() => revokeApiKey(user.id)} title="Revoke API key" aria-label="Revoke API key for {user.username}">
										<Shield class="w-3.5 h-3.5 text-red-400" />
									</Button>
								{:else}
									<Button variant="ghost" size="sm" onclick={() => generateApiKey(user.id)} title="Make an API key for the phone app" aria-label="Make an API key for {user.username}">
										<Shield class="w-3.5 h-3.5" />
									</Button>
								{/if}
								{#if !isSelf}
									<Button variant="ghost" size="sm" onclick={() => deleteUser(user.id)} title="Delete user" aria-label="Delete {user.username}">
										<Trash2 class="w-3.5 h-3.5 text-red-400" />
									</Button>
								{/if}
							</div>
						</div>
						<p class="mt-1 text-[11px] text-[var(--text-disabled)]">
							Last signed in: {user.last_login_at ? `${formatRelativeTime(user.last_login_at)} (${formatDateTime(user.last_login_at)})` : 'never'}
						</p>
						{#if user.has_api_key}
							<div class="mt-1.5 flex items-center gap-2">
								<code class="text-xs font-code text-[var(--text-muted)] bg-[var(--bg-primary)] px-2 py-0.5 rounded">
									{showField['apikey_' + user.id] ? user.subsonic_api_key : '\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022'}
								</code>
								<button aria-label="Show API key" aria-pressed={!!showField['apikey_' + user.id]} class="zbtn-hit grid place-items-center w-7 h-7 text-[var(--text-disabled)] hover:text-[var(--text-muted)]" onclick={() => toggleField('apikey_' + user.id)}>
									{#if showField['apikey_' + user.id]}
										<EyeOff class="w-3 h-3" />
									{:else}
										<Eye class="w-3 h-3" />
									{/if}
								</button>
							</div>
						{/if}
					</div>
					{#if devicesOpen === user.id}
						<UserDevices userId={user.id} />
					{/if}
					{#if changingPw === user.id}
						<div class="ml-3 flex gap-2 animate-fade-slide-in">
							<input type="password" aria-label="New password for {user.username}" placeholder="New password for {user.username} (at least 8 characters)" bind:value={pwForm.new_password} class={inputClass + ' flex-1'} />
							<Button variant="primary" size="sm" disabled={pwForm.new_password.length < 8} onclick={() => changePassword(user.id)}>Reset</Button>
						</div>
					{/if}
				{/each}
			</div>

			<!-- Add user -->
			<div class="mt-4 pt-4 ">
				<div class="flex gap-2 flex-wrap">
					<input type="text" aria-label="Username" placeholder="Username" bind:value={newUser.username} class={inputClass + ' flex-1 min-w-[8rem]'} />
					<input type="text" aria-label="Display name (optional)" placeholder="Display name (optional)" bind:value={newUser.display_name} class={inputClass + ' flex-1 min-w-[8rem]'} />
					<input type="password" aria-label="Password" placeholder="Password" bind:value={newUser.password} class={inputClass + ' flex-1 min-w-[8rem]'} />
					<select aria-label="Role" bind:value={newUser.role} class="{inputClass} !w-auto">
						<option value="user">User</option>
						<option value="admin">Admin</option>
					</select>
					<Button variant="primary" size="sm" disabled={!newUser.username || !newUser.password} onclick={addUser}>
						<Plus class="w-3.5 h-3.5" />
						Add user
					</Button>
				</div>
			</div>
		</Section>

		</div>

		<div id="sec-ai" class={activeSection === 'ai' ? 'space-y-6' : 'hidden'}>
		<!-- 7. AI assistant -->
		<Section source={srcOf('ai')} title="AI assistant">
			{@render testRow('claude')}
			<div class="space-y-3">
				<div class="grid grid-cols-1 md:grid-cols-2 gap-3">
					<div>
						<label for="set-claude-api-key" class="block text-xs text-[var(--text-muted)] mb-1">Claude API key</label>
						<div class="relative">
							<input id="set-claude-api-key" type={showField.claude_api_key ? 'text' : 'password'} bind:value={services.claude_api_key}
								oninput={() => dirty = true}
								placeholder={services.has_claude_api_key ? SECRET_SET : 'sk-ant-...'}
								class="{inputClass} pr-11 md:pr-9" />
							<button aria-label="Show value" aria-pressed={!!showField.claude_api_key} onclick={() => showField.claude_api_key = !showField.claude_api_key}
								class="absolute right-0 top-1/2 -translate-y-1/2 w-11 h-11 md:w-9 md:h-9 grid place-items-center text-[var(--text-disabled)] hover:text-[var(--text-secondary)] transition-colors">
								{#if showField.claude_api_key}
									<EyeOff class="w-4 h-4" />
								{:else}
									<Eye class="w-4 h-4" />
								{/if}
							</button>
						</div>
					</div>
					<div>
						<label for="set-model" class="block text-xs text-[var(--text-muted)] mb-1">Model</label>
						<select id="set-model" bind:value={services.claude_model} oninput={() => dirty = true}
							class={inputClass}>
							<!-- The current models. A model saved under an id not listed here (an older
							     or dated one) is shown as-is rather than being silently replaced by the
							     first option on the next save. -->
							{#if services.claude_model && !CLAUDE_MODELS.some((m) => m.id === services.claude_model)}
								<option value={services.claude_model}>{services.claude_model} (current)</option>
							{/if}
							{#each CLAUDE_MODELS as m}
								<option value={m.id}>{m.label}</option>
							{/each}
						</select>
					</div>
				</div>

				<!-- Usage stats -->
				{#if aiUsage && aiUsage.requests > 0}
					<div class="flex items-center gap-4 text-xs text-[var(--text-muted)] bg-[var(--surface-container)] rounded-lg px-3 py-2">
						<span>Since the last restart: <span class="text-[var(--text-secondary)] font-mono">{aiUsage.requests}</span> requests</span>
						<span><span class="text-[var(--text-secondary)] font-mono">{(aiUsage.input_tokens + aiUsage.output_tokens).toLocaleString()}</span> tokens</span>
						<span>~<span class="text-[var(--text-secondary)] font-mono">${aiUsage.estimated_cost_usd}</span></span>
						{#if aiUsage.errors > 0}
							<span class="text-red-400">{aiUsage.errors} errors</span>
						{/if}
					</div>
				{/if}

				<!-- Feature toggles -->
				<div class="text-xs font-semibold text-[var(--text-muted)] mt-4 mb-2">AI features</div>
				<div class="grid grid-cols-1 md:grid-cols-2 gap-2">
					{#each [
						{ key: 'ai_reranking', label: 'AI re-ranking', desc: 'Claude re-orders recommendations' },
						{ key: 'ai_search', label: 'Plain-language search', desc: 'Search in your own words' },
						{ key: 'ai_playlist_gen', label: 'AI playlists', desc: 'Make playlists from a description' },
						{ key: 'ai_explanations', label: 'Why this? explanations', desc: 'Explains each recommendation' },
						{ key: 'ai_auto_tagging', label: 'Genre suggestions', desc: 'Suggests genre tags' },
						{ key: 'ai_mood_tags', label: 'Mood tags', desc: 'Labels moods with the sound-alike model' },
						{ key: 'ai_insights', label: 'Listening insights', desc: 'A weekly summary of your listening' },
						{ key: 'ai_duplicate_resolver', label: 'Duplicate picker', desc: 'Picks the best copy of a duplicate' },
						{ key: 'ai_download_advisor', label: 'Download advisor', desc: 'Ranks Soulseek search results' },
						{ key: 'ai_playlist_curator', label: 'Playlist curator', desc: 'Ranks the playlists Discover finds' },
					] as toggle}
						<div class="flex items-center justify-between py-1.5 px-2.5 rounded-md bg-[var(--surface-container)]">
							<div class="min-w-0">
								<span class="text-sm text-[var(--text-secondary)]">{toggle.label}</span>
								<p class="text-xs text-[var(--text-disabled)] truncate">{toggle.desc}</p>
							</div>
							<div class="ml-3">
								<Toggle
									checked={services[toggle.key]}
									ariaLabel={toggle.label}
									onchange={(v) => { services[toggle.key] = v; markDirty(); }}
									color="var(--color-accent)"
								/>
							</div>
						</div>
					{/each}
				</div>
				<p class="text-xs text-[var(--text-disabled)]">These need a Claude API key, except Mood tags: it runs a sound-alike audio model on this server at no API cost, and uses Claude only to refine its labels.</p>
			</div>
		</Section>

		</div>

		<div id="sec-shuffle" class={activeSection === 'shuffle' ? 'space-y-6' : 'hidden'}>
		<Section source={srcOf('shuffle')} title="Shuffle Mix" aside="Saves automatically">
			<p class="text-sm text-[var(--text-secondary)] mb-4">
				How random mixes are picked: Shuffle Mix, genre mixes and anything else that asks for random songs, on every app.
				Changes save straight away and are the same settings as in the phone app.
				{#if shuffle?.library}
					Library: {shuffle.library.tracks.toLocaleString()} tracks, {shuffle.library.never_played.toLocaleString()} never played,
					{shuffle.library.new.toLocaleString()} new{#if shuffle.shuffle_cooldown_days > 0}, {shuffle.library.in_cooldown.toLocaleString()} cooling down{/if}.
				{/if}
			</p>
			{#if !shuffle}
				<Skeleton variant="list-item" count={3} tone="high" />
			{:else}
				{#snippet pick(key, label, hint)}
					<div>
						<label class="text-sm text-[var(--text-secondary)]" for={key}>{label}</label>
						<p class="text-xs text-[var(--text-disabled)] mb-1">{hint}</p>
						<select id={key} value={shuffle[key]} onchange={(e) => saveShuffle(key, Number(e.currentTarget.value))} class={inputClass}>
							{#each shuffleChoices(key) as [v, l]}<option value={v}>{l}</option>{/each}
						</select>
					</div>
				{/snippet}
				<div class="grid gap-4 sm:grid-cols-2">
					{@render pick('shuffle_new_arrival_percent', 'New arrivals', 'Share of each mix taken from recently added songs, so new downloads come up.')}
					{@render pick('shuffle_new_arrival_days', 'Counts as new for', 'How long after it was added a song still counts as new.')}
					{@render pick('shuffle_unplayed_percent', 'Never played', "Share of each mix taken from songs you haven't played yet.")}
					{@render pick('shuffle_cooldown_days', 'Rest recently played', 'Leave out songs played within this time. Used anyway if nothing else is left.')}
					{@render pick('shuffle_max_per_artist', 'Songs per artist', 'Most songs from one artist in each batch of the mix.')}
					{@render pick('shuffle_artist_gap', 'Space out artists', "An artist doesn't come back until this many other songs have played.")}
				</div>
				<div class="mt-4 flex items-center justify-between">
					<div>
						<span class="text-sm text-[var(--text-secondary)]">One song per album</span>
						<p class="text-xs text-[var(--text-disabled)]">Don't take two songs from the same album in one batch.</p>
					</div>
					<Toggle checked={shuffle.shuffle_one_per_album} ariaLabel="One song per album" onchange={(v) => saveShuffle('shuffle_one_per_album', v)} />
				</div>
			{/if}
		</Section>
		</div>

		<div id="sec-analysis" class={activeSection === 'analysis' ? 'space-y-6' : 'hidden'}>
		<!-- 8. Audio analysis -->
		<Section source={srcOf('analysis')} title="Audio analysis">
			{#if analysisStats}
				{@const total = analysisStats.total_tracks || 0}
				{@const done = analysisStats.analyzed || 0}
				<p class="text-sm text-[var(--text-primary)] mb-2">
					{#if !total}
						No tracks to analyze yet.
					{:else if done >= total}
						All {total.toLocaleString()} tracks are analyzed.
					{:else}
						{done.toLocaleString()} of {total.toLocaleString()} tracks analyzed ({Math.round((done / total) * 100)}%), {(total - done).toLocaleString()} to go.
					{/if}
				</p>
				{#if total && done < total}
					<div class="h-1.5 rounded-full bg-[var(--surface-container-highest)] mb-4 overflow-hidden" role="progressbar" aria-label="Tracks analyzed" aria-valuemin="0" aria-valuemax={total} aria-valuenow={done}>
						<div class="h-full rounded-full transition-[width]" style="background: var(--src); width: {(done / total) * 100}%"></div>
					</div>
				{/if}
			{/if}

			<p class="text-sm text-[var(--text-secondary)] mb-4">Audio analysis (Essentia) measures each track's BPM, key, energy, danceability and loudness. Music Map, sound-alike search and AI recommendations use it.</p>

			<ScheduleLink tasks={['audio_analysis', 'vibe_embeddings']} anchor="analysis" />
		</Section>

		</div>

		<div id="sec-database" class={activeSection === 'database' ? 'space-y-6' : 'hidden'}>
		<!-- 9. Database -->
		<Section source={srcOf('database')} title="Database">
			<div class="flex justify-end mb-3">
				<Button variant="secondary" size="sm" loading={creatingBackup} onclick={createBackup}>
					<Database class="w-3.5 h-3.5" />
					Back up now
				</Button>
			</div>
			{#if backups.length}
				<div class="space-y-2">
					{#each backups as backup}
						<div class="flex items-center justify-between text-sm bg-[var(--surface-container)] rounded-lg px-3 py-2">
							<div class="flex flex-col">
								<span class="font-code text-xs text-[var(--text-body)]">{backup.filename}</span>
								<span class="text-xs text-[var(--text-muted)]">
									{formatDateTime(backup.created_at)}, {(backup.size / 1024 / 1024).toFixed(1)} MB
								</span>
							</div>
							<button onclick={() => restoreBackup(backup.filename)}
								class="zbtn-hit grid place-items-center w-8 h-8 rounded-md text-[var(--text-muted)] hover:text-amber-400 transition-colors" title="Restore this backup" aria-label="Restore {backup.filename}">
								<RotateCcw class="w-4 h-4" />
							</button>
						</div>
					{/each}
				</div>
			{:else}
				<p class="text-sm text-[var(--text-muted)]">No backups yet. Back up now to keep a copy of the database.</p>
			{/if}
		</Section>

		</div>

		<div id="sec-about" class={activeSection === 'about' ? 'space-y-6' : 'hidden'}>
		<!-- 8. About & updates -->
		<Section source={srcOf('about')} title="About &amp; updates">
			<div class="flex items-center justify-between gap-3 mb-4 flex-wrap">
				<div class="flex items-center gap-3">
					<div>
						{#if versionInfo}
							<p class="text-sm text-[var(--text-secondary)]">{realVersion(versionInfo.version) ? `Zonik v${versionInfo.version}` : 'Version not recorded'}{#if realVersion(versionInfo.commit) || /^[0-9a-f]{7,}$/.test(versionInfo.commit || '')} <span class="font-code">({versionInfo.commit})</span>{/if}</p>
						{/if}
					</div>
				</div>
				{#if updateInfo?.update_available}
					<Badge variant="warning">Update available</Badge>
				{:else if updateInfo && !updateInfo.error}
					<Badge variant="success">Up to date</Badge>
				{/if}
			</div>

			<div class="space-y-4">
				{#if versionInfo}
					<div class="flex items-center justify-between text-sm">
						<span class="text-[var(--text-secondary)]">Current version</span>
						<span class="text-xs text-[var(--text-body)]">{realVersion(versionInfo.version) ? `v${versionInfo.version}` : 'Not recorded'}{#if /^[0-9a-f]{7,}$/.test(versionInfo.commit || '')} <span class="font-code">({versionInfo.commit})</span>{/if}</span>
					</div>
				{/if}

				{#if !upgrading}
					<div class="flex gap-2">
						<Button variant="secondary" size="sm" loading={checkingUpdates} onclick={checkForUpdates}>
							<RefreshCw class="w-3.5 h-3.5" />
							Check for updates
						</Button>
						{#if updateInfo?.update_available}
							<Button variant="primary" size="sm" onclick={triggerUpgrade}>
								Upgrade now
							</Button>
						{/if}
						<Button variant="ghost" size="sm" loading={restarting} onclick={restartApp}>
							<RotateCcw class="w-3.5 h-3.5" />
							Restart
						</Button>
					</div>
				{/if}

				{#if updateInfo?.error}
					<p class="text-sm text-red-400">{updateInfo.error}</p>
				{/if}

				{#if updateInfo?.update_available}
					<div class="bg-[var(--surface-container)] rounded-lg p-3 space-y-2">
						<div class="flex items-center justify-between text-sm">
							<span class="text-[var(--text-muted)]">Latest</span>
							<span class="font-code text-xs text-[var(--text-body)]">{updateInfo.latest_commit}</span>
						</div>
						<p class="text-sm text-[var(--text-body)]">{updateInfo.latest_message}</p>
						{#if updateInfo.ahead_by}
							<p class="text-xs text-[var(--text-muted)]">{updateInfo.ahead_by} commit{updateInfo.ahead_by > 1 ? 's' : ''} behind</p>
						{/if}
						{#if updateInfo.commits?.length}
							<div class="mt-2 space-y-1 max-h-32 overflow-y-auto">
								{#each updateInfo.commits as c}
									<div class="flex gap-2 text-xs">
										<span class="font-code text-[var(--color-accent-light)] shrink-0">{c.sha}</span>
										<span class="text-[var(--text-body)] truncate">{c.message}</span>
									</div>
								{/each}
							</div>
						{/if}
					</div>
				{/if}

				{#if upgrading || upgradeJob}
					<div class="space-y-3">
						<div>
							<div class="flex justify-between text-xs mb-1">
								<span class="text-blue-400">Upgrading</span>
								<span class="text-[var(--text-muted)] font-mono">{upgradeJob?.progress || 0}/5</span>
							</div>
							<div class="w-full bg-[var(--border-interactive)] rounded-full h-2">
								<div class="h-2 rounded-full transition-all duration-500
									{upgradeJob?.status === 'completed' ? 'bg-emerald-500' : upgradeJob?.status === 'failed' ? 'bg-red-500' : 'bg-blue-500'}"
									style="width: {((upgradeJob?.progress || 0) / 5) * 100}%"></div>
							</div>
						</div>

						{#if upgradeJob?.log}
							{@const logLines = (() => { try { return JSON.parse(upgradeJob.log); } catch { return []; } })()}
							<div class="bg-[var(--bg-primary)] rounded-lg p-3 max-h-48 overflow-y-auto font-code text-xs text-[var(--text-muted)] space-y-0.5 ghost-border">
								{#each logLines as line}
									<div class:text-emerald-400={line.includes('\u2713') || line.includes('upgraded')}
										 class:text-red-400={line.includes('Error') || line.includes('error')}
										 class:text-amber-400={line.startsWith('[')}>
										{line}
									</div>
								{/each}
							</div>
						{/if}

						{#if upgradeJob?.status === 'completed'}
							<p class="text-sm text-emerald-400">Upgrade finished. The page reloads in a few seconds.</p>
						{:else if upgradeJob?.status === 'failed'}
							<p class="text-sm text-red-400">Couldn't upgrade. The log above has the reason.</p>
						{/if}
					</div>
				{/if}

				<!-- Quick links -->
				<div class="flex gap-3 pt-2 flex-wrap">
					<a href="/pair"
						class="flex items-center gap-2 px-3 min-h-[44px] md:min-h-[36px] rounded-lg bg-[var(--surface-container)] hover:bg-[var(--surface-container-high)] transition-colors text-sm text-[var(--text-secondary)]">
						<Tv class="w-4 h-4 text-[var(--color-primary)]" />
						Pair a device
					</a>
					<a href="/app" target="_blank"
						class="flex items-center gap-2 px-3 min-h-[44px] md:min-h-[36px] rounded-lg bg-[var(--surface-container)] hover:bg-[var(--surface-container-high)] transition-colors text-sm text-[var(--text-secondary)]">
						<Smartphone class="w-4 h-4 text-[var(--color-discover)]" />
						Download the phone app
					</a>
				</div>
			</div>
		</Section>
		</div>
		</div>
	</div>
</div>

<svelte:window {onbeforeunload} />

<!-- Sticky save bar -->
{#if dirty}
	<div class="sticky bottom-0 left-0 right-0 bg-[var(--surface-2)] border-t border-[var(--grid)] px-4 py-3 flex items-center justify-between gap-3 z-10">
		<span class="text-sm text-[var(--ink-2)]">Unsaved changes. Save applies them in every section.</span>
		<div class="flex items-center gap-2">
			<Button variant="secondary" size="sm" disabled={saving} onclick={discardChanges}>Discard</Button>
			<Button variant="primary" size="sm" loading={saving} onclick={saveServices}>Save changes</Button>
		</div>
	</div>
{/if}
