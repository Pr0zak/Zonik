/** Library-scale lengths: "18d 0h", "3h 12m", "45m". formatDuration is for track lengths. */
export function formatLongDuration(seconds) {
	if (!seconds || seconds <= 0) return '0m';
	const d = Math.floor(seconds / 86400);
	const h = Math.floor((seconds % 86400) / 3600);
	const m = Math.floor((seconds % 3600) / 60);
	if (d > 0) return `${d}d ${h}h`;
	if (h > 0) return `${h}h ${m}m`;
	return `${m}m`;
}

export function formatDuration(seconds) {
	if (!seconds) return '0:00';
	const m = Math.floor(seconds / 60);
	const s = Math.floor(seconds % 60);
	return `${m}:${s.toString().padStart(2, '0')}`;
}

export function formatSize(bytes) {
	if (!bytes) return '0 B';
	const units = ['B', 'KB', 'MB', 'GB'];
	let i = 0;
	let size = bytes;
	while (size >= 1024 && i < units.length - 1) {
		size /= 1024;
		i++;
	}
	return `${size.toFixed(1)} ${units[i]}`;
}

/**
 * Parse an ISO timestamp from the API as UTC.
 * Backend stores UTC but .isoformat() omits the Z suffix.
 */
export function parseUTC(iso) {
	if (!iso) return null;
	// If it already ends with Z or has timezone offset, leave it
	if (iso.endsWith('Z') || /[+-]\d{2}:\d{2}$/.test(iso)) return new Date(iso);
	return new Date(iso + 'Z');
}

export function formatDate(iso) {
	if (!iso) return '';
	return parseUTC(iso).toLocaleDateString();
}

export function formatDateTime(iso) {
	if (!iso) return '';
	return parseUTC(iso).toLocaleString();
}

export function formatSpeed(bytesPerSec) {
	if (!bytesPerSec || bytesPerSec <= 0) return '';
	const units = ['B/s', 'KB/s', 'MB/s', 'GB/s'];
	let i = 0;
	let speed = bytesPerSec;
	while (speed >= 1024 && i < units.length - 1) {
		speed /= 1024;
		i++;
	}
	return `${speed.toFixed(1)} ${units[i]}`;
}

export function formatETA(seconds) {
	if (seconds == null || seconds <= 0) return '';
	if (seconds < 60) return `${Math.round(seconds)}s`;
	if (seconds < 3600) return `${Math.floor(seconds / 60)}m ${Math.round(seconds % 60)}s`;
	return `${Math.floor(seconds / 3600)}h ${Math.floor((seconds % 3600) / 60)}m`;
}

/** A version string worth showing ("0.58.0"), or null for "unknown" and other placeholders. */
export function realVersion(v) {
	return typeof v === 'string' && /^\d+\.\d+/.test(v) ? v : null;
}

export const inputClass = 'w-full bg-[var(--bg-primary)] border border-[var(--control-edge)] rounded-md px-3 py-1.5 min-h-[44px] md:min-h-0 text-base md:text-sm text-[var(--text-body)] placeholder-[var(--text-disabled)] focus:border-[var(--s1)]';

export function formatRelativeTime(iso) {
	if (!iso) return '';
	const diff = Date.now() - parseUTC(iso).getTime();
	if (diff < 0) return 'just now';
	const mins = Math.floor(diff / 60000);
	if (mins < 1) return 'just now';
	if (mins < 60) return `${mins}m ago`;
	const hrs = Math.floor(mins / 60);
	if (hrs < 24) return `${hrs}h ago`;
	const days = Math.floor(hrs / 24);
	if (days < 30) return `${days}d ago`;
	const months = Math.floor(days / 30);
	if (months < 12) return `${months}mo ago`;
	return `${Math.floor(months / 12)}y ago`;
}

export function coverUrl(id, size) {
	if (!id) return null;
	return size ? `/rest/getCoverArt?id=${id}&size=${size}` : `/rest/getCoverArt?id=${id}`;
}

export function debounce(fn, ms = 300) {
	let timer;
	return (...args) => {
		clearTimeout(timer);
		timer = setTimeout(() => fn(...args), ms);
	};
}

/** A clock time in the viewer's zone, 24 h: "03:00". */
function clock(d) {
	return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false });
}

/** "Today 03:00", "Tomorrow 01:00", "Wed 01:00" (within a week) or "Sun, Dec 7". */
export function formatWhen(iso) {
	if (!iso) return '';
	const d = parseUTC(iso);
	const day = (x) => new Date(x.getFullYear(), x.getMonth(), x.getDate()).getTime();
	const days = Math.round((day(d) - day(new Date())) / 86400000);
	if (days === 0) return `Today ${clock(d)}`;
	if (days === 1) return `Tomorrow ${clock(d)}`;
	if (days === -1) return `Yesterday ${clock(d)}`;
	if (days > 1 && days < 7) return `${d.toLocaleDateString([], { weekday: 'short' })} ${clock(d)}`;
	return d.toLocaleDateString([], { weekday: 'short', month: 'short', day: 'numeric' });
}

/**
 * A countdown that always carries its date (DESIGN.md rule 3): "In 2 h · Today 03:00",
 * "In 3 days · Sun, Dec 7", "Due now · Today 06:00".
 */
export function formatCountdown(iso) {
	if (!iso) return '';
	const ms = parseUTC(iso).getTime() - Date.now();
	const mins = Math.round(ms / 60000);
	let lead;
	if (mins <= 1) lead = 'Due now';
	else if (mins < 60) lead = `In ${mins} min`;
	else if (mins < 48 * 60) {
		const h = Math.floor(mins / 60), m = mins % 60;
		lead = m >= 5 && h < 6 ? `In ${h} h ${m} min` : `In ${Math.round(mins / 60)} h`;
	} else lead = `In ${Math.round(mins / 1440)} days`;
	return `${lead} · ${formatWhen(iso)}`;
}

/**
 * Names for background job types. Scheduled tasks use the Schedule page's task names (the
 * server's TASK_LABELS); the rest are sentence case. Unknown types fall back to their key with
 * every underscore turned into a space and the first letter capitalised.
 */
const JOB_TYPE_LABELS = {
	library_scan: 'Library Scan',
	enrichment: 'Metadata Enrichment',
	lastfm_top_tracks: 'Top Charts Sync',
	discover_similar: 'Similar Track Discovery',
	discover_artists: 'Similar Artist Discovery',
	lastfm_sync: 'Last.fm Love Sync',
	playlist_weekly_top: 'Weekly Top Playlist',
	playlist_weekly_discover: 'Weekly Discovery Mix',
	playlist_favorites: 'Favorites Playlist',
	playlist_unfavorites: 'Non-Favorites Playlist',
	audio_analysis: 'Audio Analysis',
	vibe_embeddings: 'Vibe Embeddings',
	recommendation_refresh: 'Music Discovery AI',
	upgrade_scan: 'Quality Upgrade Scan',
	remix_discovery: 'Remix Discovery',
	download_cleanup: 'Download Cleanup',
	job_cleanup: 'Job History Cleanup',
	lyrics_fetch: 'Lyrics Fetch',
	download: 'Download',
	bulk_download: 'Bulk download',
	upgrade: 'Quality upgrade',
};

export function jobTypeLabel(type) {
	if (!type) return 'Job';
	if (JOB_TYPE_LABELS[type]) return JOB_TYPE_LABELS[type];
	const s = String(type).replace(/_/g, ' ');
	return s.charAt(0).toUpperCase() + s.slice(1);
}

/**
 * Soulseek's state in one set of words: "Not set up", "Connecting", "Connected", "Disconnected".
 * Takes the `soulseek` block of /api/download/status or /api/download/soulseek-stats.
 */
export function soulseekState(s) {
	if (!s) return 'Not set up';
	if (s.connected) return 'Connected';
	if (s.reconnecting) return 'Connecting';
	if (!s.username && !s.disconnected_since) return 'Not set up';
	return 'Disconnected';
}

/**
 * A service health check ({status, message} from /api/config/health) in words: "Working",
 * "Not set up", "Off", "Error", or the check's own message for other warnings.
 */
export function healthStatusLabel(status, message = '') {
	const m = String(message || '').toLowerCase();
	if (status === 'ok') return 'Working';
	if (m.includes('not configured')) return 'Not set up';
	if (m.includes('disabled')) return 'Off';
	if (status === 'error') return 'Error';
	if (status === 'warning') return message || 'Needs a look';
	return status ? jobTypeLabel(status) : 'Unknown';
}
