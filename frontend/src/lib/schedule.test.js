import { afterEach, describe, expect, it, vi } from 'vitest';
import { createScheduleHelpers } from './schedule.js';

function setup(response) {
	const tasks = { scan: { label: 'Library scan', enabled: false, config: { mode: 'a', auto_download: false } } };
	const toasts = [];
	const calls = [];
	vi.stubGlobal('fetch', async (url, opts) => {
		calls.push(JSON.parse(opts.body));
		if (response instanceof Error) throw response;
		return response;
	});
	const h = createScheduleHelpers(() => tasks, (n, v) => { tasks[n] = v; }, (m, type) => toasts.push([type, m]));
	return { tasks, toasts, calls, h };
}

afterEach(() => vi.unstubAllGlobals());

describe('schedule helpers', () => {
	it('keeps a saved change', async () => {
		const { tasks, toasts, calls, h } = setup({ ok: true });
		expect(await h.toggleSched('scan')).toBe(true);
		await h.toggleAutoDownload('scan');
		expect(tasks.scan.enabled).toBe(true);
		expect(tasks.scan.config).toEqual({ mode: 'a', auto_download: true });
		expect(calls).toEqual([{ enabled: true }, { config: { auto_download: true } }]);
		expect(toasts).toEqual([]);
	});

	it.each([[{ ok: false, status: 500 }], [new Error('offline')]])('puts the old value back when saving fails', async (response) => {
		const { tasks, toasts, h } = setup(response);
		expect(await h.toggleSched('scan')).toBe(false);
		await h.updateSchedConfig('scan', { mode: 'b' });
		await h.toggleAutoDownload('scan');
		expect(tasks.scan.enabled).toBe(false);
		expect(tasks.scan.config).toEqual({ mode: 'a', auto_download: false });
		expect(toasts).toHaveLength(3);
		expect(toasts[0][0]).toBe('error');
	});
});
