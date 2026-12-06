<script>
	import { onMount, onDestroy } from 'svelte';
	import { FolderTree, Loader2, ShieldCheck, Search, Heart, AlertTriangle, Settings2, Archive, Download, ChevronDown } from 'lucide-svelte';
	import Toggle from '../../components/ui/Toggle.svelte';
	import PageHeader from '../../components/ui/PageHeader.svelte';
	import Section from '../../components/ui/Section.svelte';
	import Button from '../../components/ui/Button.svelte';
	import FilterPills from '../../components/ui/FilterPills.svelte';
	import { inputClass } from '$lib/utils.js';

	const COLOR = 'var(--color-tidy)';
	const PAGE = 200;

	let status = $state(null); // { state, done, total, error, summary }
	let rows = $state([]);
	let total = $state(0);
	let offset = $state(0);
	let filter = $state('move');
	let rule = $state('');
	let favoritesOnly = $state(false);
	let query = $state('');
	let poll = null;
	let searchTimer = null;

	// Settings
	let opts = $state(null);
	let defaults = $state(null);
	let excludeText = $state('');
	let settingsOpen = $state(false);
	let savingOpts = $state(false);

	// Backups
	let backups = $state([]);
	let backupState = $state(null);
	let backupDir = $state('');
	let backupPoll = null;

	const RULES = { album: 'Album', single: 'Singles', compilation: 'Compilation', untagged: 'Untagged', fixed: 'Name fix', excluded: 'Excluded', unreadable: 'Unreadable' };
	const NOTES = { conflict: 'Conflict', skip: 'Skipped', unchanged: 'Already right' };

	let summary = $derived(status?.summary);
	let building = $derived(status?.state === 'reading');

	async function loadStatus() {
		status = await fetch('/api/tidy/status').then((r) => r.json());
		if (building && !poll) poll = setInterval(tick, 1500);
	}

	async function tick() {
		await loadStatus();
		if (!building) {
			clearInterval(poll);
			poll = null;
			offset = 0;
			loadRows();
		}
	}

	async function loadRows() {
		const p = new URLSearchParams({ offset: String(offset), limit: String(PAGE) });
		if (filter) p.set('status', filter);
		if (rule) p.set('rule', rule);
		if (favoritesOnly) p.set('favorites', 'true');
		if (query.trim()) p.set('q', query.trim());
		const res = await fetch(`/api/tidy/plan?${p}`).then((r) => r.json());
		rows = res.moves;
		total = res.total;
	}

	async function buildPlan() {
		await fetch('/api/tidy/plan', { method: 'POST' });
		await loadStatus();
	}

	function refilter() {
		offset = 0;
		loadRows();
	}

	function onSearch() {
		clearTimeout(searchTimer);
		searchTimer = setTimeout(refilter, 250);
	}

	async function loadSettings() {
		const r = await fetch('/api/tidy/settings').then((x) => x.json());
		opts = r.settings;
		defaults = r.defaults;
		excludeText = (opts.exclude_folders || []).join('\n');
	}

	async function saveSettings() {
		savingOpts = true;
		try {
			const body = { ...opts, exclude_folders: excludeText.split('\n').map((x) => x.trim()).filter(Boolean) };
			const r = await fetch('/api/tidy/settings', {
				method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ settings: body }),
			}).then((x) => x.json());
			opts = r.settings;
			excludeText = opts.exclude_folders.join('\n');
			await buildPlan(); // tags are cached, so a rebuild after the first is quick
		} finally {
			savingOpts = false;
		}
	}

	function resetSettings() {
		opts = { ...defaults };
		excludeText = '';
	}

	async function loadBackups() {
		const r = await fetch('/api/tidy/backups').then((x) => x.json());
		backups = r.backups;
		backupState = r.state;
		backupDir = r.dir;
		if (backupState.state === 'running' && !backupPoll) backupPoll = setInterval(async () => {
			await loadBackups();
			if (backupState.state !== 'running') { clearInterval(backupPoll); backupPoll = null; }
		}, 2000);
	}

	async function takeBackup() {
		await fetch('/api/tidy/backups', { method: 'POST' });
		await loadBackups();
	}

	function fmtBytes(n) {
		if (!n) return '0 B';
		const u = ['B', 'KB', 'MB', 'GB', 'TB'];
		const i = Math.min(Math.floor(Math.log(n) / Math.log(1024)), u.length - 1);
		return `${(n / 1024 ** i).toFixed(i ? 1 : 0)} ${u[i]}`;
	}

	onMount(async () => {
		await Promise.all([loadStatus(), loadSettings(), loadBackups()]);
		if (summary) loadRows();
	});
	onDestroy(() => { clearInterval(poll); clearInterval(backupPoll); });

	const SELECTS = {
		untagged_mode: [['folder', 'Move to the untagged folder'], ['filename', 'Guess artist and title from the file name'], ['leave', 'Leave where they are']],
		split_artist_lists: [['known', 'Only at an artist the library knows'], ['always', 'Always (first name)'], ['never', 'Never']],
		disc_style: [['prefix', '2-03 - Title'], ['folder', 'Disc 2/03 - Title']],
		album_year_style: [['none', 'No year: Album'], ['suffix', 'After: Album (2022)'], ['prefix', 'Before: 2022 - Album']],
	};
	let fixOnly = $derived(opts?.mode === 'fix_names');

	function fmtTime(iso) {
		return iso ? new Date(iso).toLocaleString() : '';
	}
</script>


<div class="page-w space-y-4">
<PageHeader title="Library tidy" subtitle="Rename and move music files without losing favorites" icon={FolderTree} color={COLOR} />

<!-- Look C: three library sections (the dry-run note with the settings, Backups, then the plan
     with its moves). The number strip is gone; its counts sit in the filter chips and one
     sentence under the plan line (DESIGN.md rule 5). -->
<Section source="lib" icon={ShieldCheck} title="Dry run">
	<p class="text-sm text-[var(--ink)] font-medium">This is a dry run: nothing moves yet.</p>
	<p class="text-xs text-[var(--muted)] mt-1">
		The plan reads every file's tags and works out where it belongs: <code>Artist/Album/NN - Title</code>,
		<code>Artist/Singles/</code> for singles, <code>Various Artists/Album/</code> for compilations and
		<code>_Untagged/</code> for files with no artist. Tracks keep their ID when moved, so favorites, playlists and
		history stay with them.
	</p>

	{#if opts}
		<button class="zrow w-full justify-between text-left mt-2" style="border-top: 1px solid var(--grid)" onclick={() => (settingsOpen = !settingsOpen)} aria-expanded={settingsOpen}>
			<span class="flex items-center gap-2 text-sm font-semibold text-[var(--ink)]"><Settings2 class="w-4 h-4 text-[var(--muted)]" />Settings</span>
			<ChevronDown class="w-4 h-4 text-[var(--muted)] transition-transform {settingsOpen ? 'rotate-180' : ''}" />
		</button>
		{#if settingsOpen}
			<div class="mt-2 text-xs">
				<p class="font-semibold text-[var(--ink-2)] text-xs mb-2">Mode</p>
				<div class="grid sm:grid-cols-2 gap-2">
					{#each [['reorganise', 'Reorganise', 'Move every file into the layout below: Artist/Album/NN - Title, Singles, compilations.'], ['fix_names', 'Just fix bad names', 'Keep your folder structure. Only repair names that are wrong: odd or reserved characters, underscores, release junk and IDs, symbol-only folders.']] as [v, label, desc]}
						<button class="text-left rounded-lg border p-3 transition-colors {opts.mode === v ? 'border-[var(--color-tidy)] bg-[var(--surface-2)]' : 'border-[var(--grid)] hover:bg-[var(--surface-2)]'}" onclick={() => (opts.mode = v)}>
							<div class="text-sm font-medium text-[var(--ink)]">{label}</div>
							<div class="text-[var(--muted)] mt-0.5">{desc}</div>
						</button>
					{/each}
				</div>
			</div>
			<!-- Settings that "Just fix bad names" ignores are disabled, greyed text rather than
			     dimmed with opacity (DESIGN.md rule 11). -->
			<div class="grid md:grid-cols-2 xl:grid-cols-3 gap-x-8 gap-y-5 mt-5 text-xs">
				<div class="space-y-2 {fixOnly ? 'off' : ''}" title={fixOnly ? 'Not used when only fixing names' : ''}>
					<p class="font-semibold text-[var(--ink-2)] text-xs">Layout</p>
					<label class="block text-[var(--muted)]">Singles folder<input class="{inputClass} mt-1" disabled={fixOnly} bind:value={opts.singles_folder} /></label>
					<label class="block text-[var(--muted)]">Compilations folder<input class="{inputClass} mt-1" disabled={fixOnly} bind:value={opts.various_folder} /></label>
					<label class="block text-[var(--muted)]">Untagged folder<input class="{inputClass} mt-1" disabled={fixOnly} bind:value={opts.untagged_folder} /></label>
					<label class="block text-[var(--muted)]">Multi-disc albums
						<select class="{inputClass} mt-1" disabled={fixOnly} bind:value={opts.disc_style}>{#each SELECTS.disc_style as [v, l]}<option value={v}>{l}</option>{/each}</select></label>
					<label class="block text-[var(--muted)]">Year in album folders
						<select class="{inputClass} mt-1" disabled={fixOnly} bind:value={opts.album_year_style}>{#each SELECTS.album_year_style as [v, l]}<option value={v}>{l}</option>{/each}</select></label>
					<Toggle label="Keep file names that are already fine (06 Dreams stays 06 Dreams)" disabled={fixOnly} checked={opts.keep_clean_filenames} color={COLOR} onchange={(v) => (opts.keep_clean_filenames = v)} />
				</div>
				<div class="space-y-2 {fixOnly ? 'off' : ''}">
					<p class="font-semibold text-[var(--ink-2)] text-xs">Rules</p>
					<Toggle label="A single tagged as an album of its own name goes to Singles" disabled={fixOnly} checked={opts.singles_from_same_name_album} color={COLOR} onchange={(v) => (opts.singles_from_same_name_album = v)} />
					<Toggle label="Keep compilations together" disabled={fixOnly} checked={opts.detect_compilations} color={COLOR} onchange={(v) => (opts.detect_compilations = v)} />
					<label class="block text-[var(--muted)]">Files with no artist tag
						<select class="{inputClass} mt-1" disabled={fixOnly} bind:value={opts.untagged_mode}>{#each SELECTS.untagged_mode as [v, l]}<option value={v}>{l}</option>{/each}</select></label>
					<p class="font-semibold text-[var(--ink-2)] text-xs pt-2">Artist folders</p>
					<Toggle label="Use the album-artist tag" disabled={fixOnly} checked={opts.use_album_artist} color={COLOR} onchange={(v) => (opts.use_album_artist = v)} />
					<Toggle label="Drop featured guests (feat. X)" disabled={fixOnly} checked={opts.drop_featured} color={COLOR} onchange={(v) => (opts.drop_featured = v)} />
					<Toggle label="Merge folders that differ only by capitals" disabled={fixOnly} checked={opts.merge_case_variants} color={COLOR} onchange={(v) => (opts.merge_case_variants = v)} />
					<label class="block text-[var(--muted)]">Split lists like "Queen, Megan Thee Stallion"
						<select class="{inputClass} mt-1" disabled={fixOnly} bind:value={opts.split_artist_lists}>{#each SELECTS.split_artist_lists as [v, l]}<option value={v}>{l}</option>{/each}</select></label>
				</div>
				<div class="space-y-2">
					<p class="font-semibold text-[var(--ink-2)] text-xs">Names</p>
					<Toggle label="Plain ASCII punctuation (’ “ – to ' &quot; -)" checked={opts.ascii_punctuation} color={COLOR} onchange={(v) => (opts.ascii_punctuation = v)} />
					<Toggle label="Remove (Official Video) and YouTube IDs from titles" checked={opts.strip_video_clutter} color={COLOR} onchange={(v) => (opts.strip_video_clutter = v)} />
					<label class="block text-[var(--muted)]">Longest name (characters)<input type="number" min="40" max="200" class="{inputClass} mt-1 tabular-nums" bind:value={opts.max_name_length} /></label>
					<label class="block text-[var(--muted)]">Leave these folders alone (one per line)
						<textarea rows="3" class="{inputClass} mt-1 font-mono" placeholder="Audiobooks" bind:value={excludeText}></textarea></label>
				</div>
			</div>
			<div class="flex items-center gap-2 mt-4">
				<Button size="sm" disabled={savingOpts || building} onclick={saveSettings}>
					{#if savingOpts}<Loader2 class="w-3 h-3 animate-spin mr-1" />{/if}Save and rebuild plan
				</Button>
				<Button variant="ghost" size="sm" onclick={resetSettings}>Reset to defaults</Button>
			</div>
		{/if}
	{/if}
</Section>

<Section source="lib" icon={Archive} title="Backups" aside={backups.length ? `${backups.length} kept` : ''}>
	<div class="flex flex-wrap items-start justify-between gap-3 mb-3">
		<p class="text-xs text-[var(--muted)] flex-1 min-w-[16rem]">
			A backup records every file and folder on the music share, every track with its favorite, rating and playlists, the favorites
			list and the whole database. Take one before applying a tidy. To undo from one, run its <code>tidy-restore.py</code> on the
			server: it previews by default and needs <code>--apply</code> to act.
		</p>
		<Button variant="secondary" size="sm" disabled={backupState?.state === 'running'} onclick={takeBackup}>
			{#if backupState?.state === 'running'}<Loader2 class="w-3 h-3 animate-spin mr-1" />Backing up…{:else}Take a backup now{/if}
		</Button>
	</div>
	{#if backupState?.state === 'error'}<p class="text-xs text-[var(--crit-ink)] mb-2">Couldn't take the backup: {backupState.error}</p>{/if}
	{#if backups.length}
		<div>
			{#each backups as b (b.name)}
				<div class="zrow !block text-xs">
					<div class="flex flex-wrap items-center justify-between gap-2">
						<span class="font-medium text-[var(--ink)] tabular-nums">{b.summary ? new Date(b.summary.taken_at).toLocaleString() : b.name}</span>
						<span class="text-[var(--muted)] tabular-nums">
							{#if b.summary}{b.summary.db.tracks.toLocaleString()} tracks, {b.summary.db.favorites} favorites and {b.summary.disk.files.toLocaleString()} files; {/if}{fmtBytes(b.size)}
						</span>
					</div>
					<div class="flex flex-wrap gap-x-3 gap-y-1 mt-1">
						{#each b.files.filter((f) => f !== 'SHA256SUMS') as f}
							<a class="flex items-center gap-1 text-[var(--s1)] hover:underline" href={`/api/tidy/backups/${b.name}/${f}`}><Download class="w-3 h-3" />{f}</a>
						{/each}
					</div>
					<p class="mt-1 font-code text-[11px] text-[var(--muted)] [overflow-wrap:anywhere]" title="Restore command (run on the server)">python3 {b.path}/tidy-restore.py {b.path}</p>
				</div>
			{/each}
		</div>
	{:else}
		<p class="text-xs text-[var(--muted)]">No backups yet in {backupDir}.</p>
	{/if}
</Section>

<Section source="lib" icon={FolderTree} title="Plan">
	<div class="flex flex-wrap items-center justify-between gap-3">
		<div class="text-sm min-w-0 flex-1">
			{#if building}
				<span class="flex items-center gap-2 text-[var(--ink)] tabular-nums"><Loader2 class="w-4 h-4 animate-spin" />Reading tags… {status.done.toLocaleString()} of {status.total.toLocaleString()}</span>
				<div class="mt-2 h-1.5 w-72 max-w-full rounded bg-[var(--surface-2)] overflow-hidden">
					<div class="h-full transition-[width]" style="width: {status.total ? (100 * status.done) / status.total : 0}%; background: {COLOR}"></div>
				</div>
			{:else if status?.state === 'error'}
				<span class="text-[var(--crit-ink)]">Couldn't build the plan: {status.error}</span>
			{:else if summary}
				<!-- The two counts the old strip had that no chip carries (favorites moving,
				     compilations) ride on the plan line. -->
				<span class="text-[var(--muted)] tabular-nums">Plan built {fmtTime(summary.built_at)} for {summary.tracks.toLocaleString()} tracks: {summary.favorites_moving.toLocaleString()} favorites move, {(summary.rule.compilation ?? 0).toLocaleString()} tracks are in compilations.</span>
			{:else}
				<span class="text-[var(--muted)]">No plan yet. Building one reads every file's tags, which takes several minutes the first time.</span>
			{/if}
		</div>
		<Button variant="secondary" size="sm" disabled={building} onclick={buildPlan}>
			{summary ? 'Rebuild plan' : 'Build plan'}
		</Button>
	</div>

	{#if summary && !building}
		<div class="flex flex-wrap items-center gap-3 mt-4 mb-3">
			<FilterPills value={filter} onchange={(v) => { filter = v; refilter(); }} options={[
				{ value: 'move', label: 'To move', count: summary.status.move ?? 0, color: 'tidy' },
				{ value: 'conflict', label: 'Conflicts', count: summary.status.conflict ?? 0, color: 'tidy' },
				{ value: 'skip', label: 'Skipped', count: summary.status.skip ?? 0, color: 'tidy' },
				{ value: 'unchanged', label: 'Already right', count: summary.status.unchanged ?? 0, color: 'tidy' },
			]} />
			<select class="{inputClass} !w-auto" bind:value={rule} onchange={refilter} aria-label="Show one rule">
				<option value="">Every rule</option>
				{#each Object.entries(RULES) as [k, label]}<option value={k}>{label}</option>{/each}
			</select>
			<label class="flex items-center gap-1.5 text-xs text-[var(--ink-2)] cursor-pointer min-h-[44px]">
				<input type="checkbox" bind:checked={favoritesOnly} onchange={refilter} class="accent-[var(--color-accent)]" /> Favorites only
			</label>
			<label class="relative flex-1 min-w-[200px] max-w-md">
				<Search class="w-3.5 h-3.5 absolute left-2.5 top-1/2 -translate-y-1/2 text-[var(--muted)]" />
				<input class="{inputClass} pl-8" placeholder="Filter by path…" aria-label="Filter by path" bind:value={query} oninput={onSearch} />
			</label>
		</div>

		{#if filter === 'conflict' && total}
			<p class="text-xs text-[var(--warn-ink)] flex items-center gap-1.5 mb-2"><AlertTriangle class="w-3.5 h-3.5" />Conflicts are left where they are. Most are duplicate copies; clearing them on the Duplicates page resolves them.</p>
		{/if}

		<div>
			{#each rows as m (m.track_id)}
				<div class="zrow !block text-xs">
					<div class="flex items-center gap-x-2 gap-y-0.5 flex-wrap mb-1">
						<span class="font-semibold text-xs text-[var(--ink-2)]">{RULES[m.rule] ?? m.rule}</span>
						{#if m.status !== 'move'}
							<span class="inline-flex items-center gap-1 text-xs {m.status === 'conflict' ? 'text-[var(--warn-ink)] font-medium' : 'text-[var(--muted)]'}">{#if m.status === 'conflict'}<AlertTriangle class="w-3 h-3" />{/if}{NOTES[m.status] ?? m.status}{m.note ? `: ${m.note}` : ''}</span>
						{/if}
						{#if m.favorite}<Heart class="w-3 h-3 text-red-400 fill-current" aria-label="Favorite" />{/if}
						{#if m.playlists}<span class="text-xs text-[var(--muted)]">in {m.playlists} playlist{m.playlists > 1 ? 's' : ''}</span>{/if}
					</div>
					<!-- Paths wrap anywhere so the phone shows the whole rename, not one cut line. -->
					<div class="flex items-start gap-2 text-red-300/90 font-code" title={m.from}>
						<span class="w-3.5 flex-shrink-0 text-center font-bold text-red-400 select-none">−</span>
						<span class="min-w-0 [overflow-wrap:anywhere]">{m.from}</span>
					</div>
					{#if m.to !== m.from}
						<div class="flex items-start gap-2 text-emerald-300 font-code mt-0.5" title={m.to}>
							<span class="w-3.5 flex-shrink-0 text-center font-bold text-emerald-400 select-none">+</span>
							<span class="min-w-0 [overflow-wrap:anywhere]">{m.to}</span>
						</div>
					{/if}
				</div>
			{:else}
				<p class="text-sm text-[var(--muted)] py-4">Nothing matches.</p>
			{/each}
		</div>

		{#if total > PAGE}
			<div class="flex items-center justify-between mt-3 text-xs text-[var(--muted)] tabular-nums">
				<span>{(offset + 1).toLocaleString()}–{Math.min(offset + PAGE, total).toLocaleString()} of {total.toLocaleString()}</span>
				<div class="flex gap-2">
					<Button variant="ghost" size="sm" disabled={offset === 0} onclick={() => { offset = Math.max(0, offset - PAGE); loadRows(); }}>Previous</Button>
					<Button variant="ghost" size="sm" disabled={offset + PAGE >= total} onclick={() => { offset += PAGE; loadRows(); }}>Next</Button>
				</div>
			</div>
		{/if}
	{/if}
</Section>
</div>

<style>
	/* Settings that the chosen mode ignores: greyed labels, not opacity (rule 11). */
	.off :global(label), .off :global(p) { color: var(--disabled-ink); }
</style>
