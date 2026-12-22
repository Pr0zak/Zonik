/**
 * Schedule helper functions — shared across Library, Discover, Analysis, Playlists, Settings pages.
 */
import { jobTypeLabel } from './utils.js';

export function createScheduleHelpers(getSchedTasks, setSchedTask, addToast) {
	/** Save `body` for a task. The page shows the new values at once; if the server does not
	 *  take them, the old ones come back and a message says so. Resolves true when saved. */
	async function save(name, body, patch) {
		const t = getSchedTasks()[name];
		if (!t) return false;
		const before = Object.fromEntries(Object.keys(patch).map((k) => [k, t[k]]));
		setSchedTask(name, { ...t, ...patch });
		try {
			const res = await fetch(`/api/schedule/${name}`, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
			if (!res.ok) throw new Error(`the server answered ${res.status}`);
			return true;
		} catch (e) {
			setSchedTask(name, { ...getSchedTasks()[name], ...before });
			addToast(`Couldn't save ${t.label || jobTypeLabel(name)}: ${e?.message || 'no answer from the server'}`, 'error');
			return false;
		}
	}

	async function toggleSched(name) {
		const enabled = !getSchedTasks()[name]?.enabled;
		return save(name, { enabled }, { enabled });
	}

	async function updateSched(name, updates) {
		return save(name, updates, updates);
	}

	async function runSched(name) {
		const label = name === 'library_scan' ? 'Library scan' : (getSchedTasks()[name]?.label || jobTypeLabel(name));
		try {
			const res = await fetch(`/api/schedule/${name}/run`, { method: 'POST' });
			if (!res.ok) throw new Error(`the server answered ${res.status}`);
			addToast(`${label} started`, 'success');
		} catch (e) { addToast(`Couldn't start ${label}: ${e?.message || 'no answer from the server'}`, 'error'); }
	}

	async function toggleAutoDownload(name) {
		return updateSchedConfig(name, { auto_download: !getSchedTasks()[name]?.config?.auto_download }, true);
	}

	/** `only` sends just the changed keys; the server merges them into the task's config. */
	async function updateSchedConfig(name, configUpdates, only = false) {
		const config = { ...getSchedTasks()[name]?.config, ...configUpdates };
		return save(name, { config: only ? configUpdates : config }, { config });
	}

	return { toggleSched, updateSched, runSched, toggleAutoDownload, updateSchedConfig };
}
