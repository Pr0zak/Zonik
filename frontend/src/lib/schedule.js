/**
 * Schedule helper functions — shared across Library, Discover, Analysis, Playlists, Settings pages.
 */
import { jobTypeLabel } from './utils.js';

export function createScheduleHelpers(getSchedTasks, setSchedTask, addToast) {
	async function toggleSched(name) {
		const t = getSchedTasks()[name];
		if (!t) return;
		const newEnabled = !t.enabled;
		await fetch(`/api/schedule/${name}`, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ enabled: newEnabled }) });
		setSchedTask(name, { ...t, enabled: newEnabled });
	}

	async function updateSched(name, updates) {
		await fetch(`/api/schedule/${name}`, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(updates) });
		setSchedTask(name, { ...getSchedTasks()[name], ...updates });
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
		const t = getSchedTasks()[name];
		if (!t) return;
		const current = t.config?.auto_download || false;
		const newConfig = { auto_download: !current };
		await fetch(`/api/schedule/${name}`, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ config: newConfig }) });
		setSchedTask(name, { ...t, config: { ...t.config, ...newConfig } });
	}

	async function updateSchedConfig(name, configUpdates) {
		const t = getSchedTasks()[name];
		if (!t) return;
		const newConfig = { ...t.config, ...configUpdates };
		await fetch(`/api/schedule/${name}`, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ config: newConfig }) });
		setSchedTask(name, { ...t, config: newConfig });
	}

	return { toggleSched, updateSched, runSched, toggleAutoDownload, updateSchedConfig };
}
