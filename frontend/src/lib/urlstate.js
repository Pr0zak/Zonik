// View state that belongs in the URL (DESIGN.md rule 7: Back steps back within a page).
// Tabs, filters, page numbers and search live in query params; opening a drawer, sheet or
// detail view adds a shallow history entry, so the phone's back gesture closes it.
import { goto, pushState } from '$app/navigation';
import { page } from '$app/state';

/** Read a query param, with a fallback. */
export function qp(name, fallback = '') {
	return page.url.searchParams.get(name) ?? fallback;
}

/**
 * Set query params (null or '' removes one). push=true adds a history entry (tab changes);
 * push=false replaces the current one (typing in a search box, paging inside a list).
 */
export function setParams(params, { push = true } = {}) {
	const url = new URL(page.url);
	for (const [k, v] of Object.entries(params)) {
		if (v === null || v === undefined || v === '') url.searchParams.delete(k);
		else url.searchParams.set(k, String(v));
	}
	if (url.search === page.url.search) return Promise.resolve();
	return goto(url.pathname + url.search + url.hash, { replaceState: !push, noScroll: true, keepFocus: true });
}

/** Open an overlay (drawer, sheet, detail view) as a shallow history entry: page.state.overlay === key. */
export function openOverlay(key, data = {}) {
	pushState('', { ...page.state, overlay: key, ...data });
}

/** Close an overlay opened with openOverlay: go back if it is the current entry. */
export function closeOverlay(key) {
	if (page.state?.overlay === key) history.back();
}

/** True while the overlay with this key is open. Use in $derived. */
export function overlayOpen(key) {
	return page.state?.overlay === key;
}
