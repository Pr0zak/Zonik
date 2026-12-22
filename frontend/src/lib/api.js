import { notifyUnauthorized } from './auth.js';

const BASE_URL = '/api';

async function request(path, options = {}) {
	const { signal, ...rest } = options;
	const res = await fetch(`${BASE_URL}${path}`, {
		headers: { 'Content-Type': 'application/json', ...rest.headers },
		...rest,
		...(signal ? { signal } : {}),
	});
	if (res.status === 401 && !path.startsWith('/auth/')) notifyUnauthorized();
	if (!res.ok) {
		let detail;
		try { detail = (await res.json()).detail; } catch {}
		throw new Error(detail || `the server answered ${res.status}`);
	}
	return res.json();
}

function buildUrl(path, params = {}) {
	const clean = Object.fromEntries(Object.entries(params).filter(([, v]) => v !== undefined && v !== null));
	const qs = new URLSearchParams(clean).toString();
	return qs ? `${path}?${qs}` : path;
}

// `&since=<ISO>` (URL-encoded) or '' — for the string-built download routes.
function sinceParam(since) {
	return since ? `&since=${encodeURIComponent(since)}` : '';
}

export const api = {
	// TV visualizer (Google TV app): shared settings and per-effect stats
	getTvVisualizerConfig: () => request('/tv/visualizer/config'),
	putTvVisualizerConfig: (body) => request('/tv/visualizer/config', { method: 'PUT', body: JSON.stringify(body) }),
	getTvVisualizerStats: (days = 30) => request(`/tv/visualizer/stats?days=${days}`),

	// Library
	getStats: () => request('/library/stats'),
	scanLibrary: () => request('/library/scan', { method: 'POST' }),
	getRecent: (limit = 20) => request(`/library/recent?limit=${limit}`),
	getGenres: () => request('/library/genres'),

	// Tracks
	getTracks: (params = {}, signal) => request(buildUrl('/tracks', params), { signal }),
	getTrack: (id) => request(`/tracks/${id}`),
	deleteTrack: (id) => request(`/tracks/${id}`, { method: 'DELETE' }),
	updateTrack: (id, data) => request(`/tracks/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
	recordPlay: (id) => request(`/tracks/${id}/play`, { method: 'POST' }),
	bulkDeleteTracks: (ids) => request('/tracks/bulk-delete', { method: 'POST', body: JSON.stringify({ track_ids: ids }) }),
	bulkAnalyzeTracks: (ids) => request('/tracks/bulk-analyze', { method: 'POST', body: JSON.stringify({ track_ids: ids }) }),

	// Artists & Albums
	getArtists: (params = {}) => request(buildUrl('/library/artists', params)),
	getAlbums: (params = {}) => request(buildUrl('/library/albums', params)),

	// Favorites
	getFavorites: (offset = 0, limit = 25) => request(`/favorites?offset=${offset}&limit=${limit}`),
	getFavoriteIds: () => request('/favorites/ids'),
	star: (data) => request('/favorites/star', { method: 'POST', body: JSON.stringify(data) }),
	unstar: (data) => request('/favorites/unstar', { method: 'POST', body: JSON.stringify(data) }),
	importFavorites: (tracks) => request('/favorites/import', { method: 'POST', body: JSON.stringify({ tracks }) }),

	// Playlists
	getPlaylists: () => request('/playlists'),
	getPlaylist: (id) => request(`/playlists/${id}`),
	createPlaylist: (data) => request('/playlists', { method: 'POST', body: JSON.stringify(data) }),
	updatePlaylist: (id, data) => request(`/playlists/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
	deletePlaylist: (id) => request(`/playlists/${id}`, { method: 'DELETE' }),

	// Jobs
	getJobs: (params = {}) => request(buildUrl('/jobs', params)),
	getActiveJobs: () => request('/jobs/active'),
	getJob: (id) => request(`/jobs/${id}`),
	retryJob: (id) => request(`/jobs/${id}/retry`, { method: 'POST' }),
	cancelJob: (id) => request(`/jobs/${id}/cancel`, { method: 'POST' }),
	// Full detail for one job (R2: parsed timeline, funnel, ledger, peers).
	getJobDetail: (id) => request(`/jobs/${encodeURIComponent(id)}?detail=1`),
	// Remove one finished download row on the server ({deleted:1} | {error}).
	deleteJob: (id) => request(`/jobs/${encodeURIComponent(id)}`, { method: 'DELETE' }),
	// Blacklist the track, drop its retry ledger row, skip pending upgrades.
	stopTrying: (id, remove = false) =>
		request(`/jobs/${encodeURIComponent(id)}/stop-trying`, { method: 'POST', body: JSON.stringify({ remove }) }),

	// Discovery / Similar
	getSimilarTracks: (artist, track, limit = 20) =>
		request(`/discovery/similar-by-track?artist=${encodeURIComponent(artist)}&track=${encodeURIComponent(track)}&limit=${limit}`),
	echoMatch: (trackId, limit = 20) =>
		request('/analysis/echo-match', { method: 'POST', body: JSON.stringify({ track_id: trackId, limit }) }),

	// Transfers
	cancelTransfer: (username, filename) =>
		request('/download/cancel-transfer', { method: 'POST', body: JSON.stringify({ username, filename }) }),
	getDownloadHistory: (offset = 0, limit = 20, status = null, reason = null, timeframe = null, since = null) =>
		request(`/jobs?type=download,bulk_download&offset=${offset}&limit=${limit}`
			+ (status ? `&status=${status}` : '') + (reason ? `&reason=${reason}` : '') + (timeframe ? `&timeframe=${timeframe}` : '')
			+ sinceParam(since)),
	getDownloadFailures: (since = null) => request('/jobs/failures?type=download,bulk_download' + sinceParam(since)),
	retryFailedDownloads: (reason = null, since = null) =>
		request('/jobs/retry-failed?type=download,bulk_download' + (reason ? `&reason=${reason}` : '') + sinceParam(since), { method: 'POST' }),
	clearDownloadHistory: (status = null, reason = null, since = null) =>
		request('/jobs/clear?type=download,bulk_download' + (status ? `&status=${status}` : '') + (reason ? `&reason=${reason}` : '') + sinceParam(since), { method: 'DELETE' }),

	// Downloads page: live status, counts, summary
	getDownloadStatus: () => request('/download/status'),
	getSoulseekStats: () => request('/download/soulseek-stats'),
	getJobCounts: (type = 'download,bulk_download', since = null) => request(buildUrl('/jobs/counts', { type, since })),
	getJobsSummary: (since = null, type = 'download,bulk_download') => request(buildUrl('/jobs/summary', { type, since })),

	// Download retry ledger (backoff schedule)
	getDownloadAttempts: (dueBefore = null, limit = 200) =>
		request(buildUrl('/download/attempts', { due_before: dueBefore, limit })),
	getAttemptsSummary: (dueBefore = null) => request(buildUrl('/download/attempts/summary', { due_before: dueBefore })),
	runDueRetries: (dueBefore = null) =>
		request(buildUrl('/download/attempts/run', { due_before: dueBefore }), { method: 'POST' }),

	// Failure incidents (restart / outage / cancel waves)
	getIncidents: (since = null, type = 'download,bulk_download') => request(buildUrl('/jobs/incidents', { type, since })),
	retryIncident: (id, since = null) =>
		request(buildUrl(`/jobs/incidents/${encodeURIComponent(id)}/retry`, { since }), { method: 'POST' }),
	dismissIncident: (id, since = null) =>
		request(buildUrl(`/jobs/incidents/${encodeURIComponent(id)}/dismiss`, { since }), { method: 'POST' }),

	// Failed tracks, runs, batches (Release 2)
	getFailedTracks: (since = null, cls = null, type = 'download,bulk_download') =>
		request(buildUrl('/jobs/failed-tracks', { type, since, class: cls })),
	getDownloadRuns: (since = null, type = 'download,bulk_download') => request(buildUrl('/jobs/runs', { type, since })),
	getDownloadRunItems: (run, type = 'download,bulk_download') => request(buildUrl('/jobs/runs/items', { run, type })),
	getDownloadBatches: () => request('/download/batches'),
	cancelBatch: (id) => request(`/download/batches/${encodeURIComponent(id)}/cancel`, { method: 'POST' }),

	// Start downloads: one track (same body as the page's trigger fetch) or a labelled batch.
	triggerDownload: (body) => request('/download/trigger', { method: 'POST', body: JSON.stringify(body) }),
	bulkDownload: (tracks, { source = null, label = null } = {}) =>
		request('/download/bulk', { method: 'POST', body: JSON.stringify({ tracks, source, label }) }),

	// Blacklist
	getBlacklist: () => request('/download/blacklist'),
	addToBlacklist: (artist, track = null, reason = null) =>
		request('/download/blacklist', { method: 'POST', body: JSON.stringify({ artist, track, reason }) }),
	removeFromBlacklist: (id) => request(`/download/blacklist/${encodeURIComponent(id)}`, { method: 'DELETE' }),

	// Ratings
	setRating: (trackId, rating) => request(`/tracks/${trackId}/rating?rating=${rating}`, { method: 'PUT' }),

	// Play History
	getPlayHistory: (period = '7d') => request(`/library/stats/play-history?period=${period}`),

	// Remixes
	getRemixes: (artist, track, limit = 30) =>
		request(`/discovery/remixes?artist=${encodeURIComponent(artist)}&track=${encodeURIComponent(track)}&limit=${limit}`),

	// Duplicates
	getDuplicates: () => request('/library/duplicates'),
	getDuplicateArtists: () => request('/library/duplicates/artists'),
	removeDuplicates: (removeIds, deleteFiles = false) =>
		request('/library/cleanup/duplicates', { method: 'POST', body: JSON.stringify({ remove_ids: removeIds, delete_files: deleteFiles }) }),

	// Recommendations
	getRecommendations: (params = {}) => request(buildUrl('/recommendations', params)),
	refreshRecommendations: (limit = 100, useClaude = false) =>
		request('/recommendations/refresh', { method: 'POST', body: JSON.stringify({ limit, use_claude: useClaude }) }),
	submitFeedback: (recommendationId, action) =>
		request('/recommendations/feedback', { method: 'POST', body: JSON.stringify({ recommendation_id: recommendationId, action }) }),
	getTasteProfile: () => request('/recommendations/profile'),

	// Upgrades
	getUpgrades: (params = {}) => request(buildUrl('/upgrades', params)),
	getUpgradeStats: () => request('/upgrades/stats'),
	scanUpgrades: (data) => request('/upgrades/scan', { method: 'POST', body: JSON.stringify(data) }),
	startUpgrades: (data = {}) => request('/upgrades/start', { method: 'POST', body: JSON.stringify(data) }),
	skipUpgrade: (id) => request(`/upgrades/${id}/skip`, { method: 'POST' }),
	retryUpgrade: (id) => request(`/upgrades/${id}/retry`, { method: 'POST' }),
	clearUpgrades: (status = 'completed') => request(`/upgrades/clear?status=${status}`, { method: 'DELETE' }),

	// Remix Suggestions
	getRemixSuggestions: (params = {}) => request(buildUrl('/discovery/remix-suggestions', params)),

	// Music Map
	getMapGraph: (params = {}) => request(buildUrl('/map/graph', params)),
	getSoundscape: () => request('/map/soundscape'),
	getMapRegions: () => request('/map/regions'),
	getMapAlbums: () => request('/map/albums'),
	getArtistWeb: () => request('/map/artist-web'),
	getTracksOf: (ids) => request('/map/tracks-of', { method: 'POST', body: JSON.stringify(ids) }),
	recomputeSoundscape: () => request('/map/soundscape/recompute', { method: 'POST' }),
	locateSoundscape: (query, k = 12) => request('/map/soundscape/locate', { method: 'POST', body: JSON.stringify({ query, k }) }),
	getListeningClock: () => request('/map/listening-clock'),
	getNeglectedGems: (limit = 40) => request(`/map/neglected-gems?limit=${limit}`),
	dismissGem: (trackId) => request('/map/gems/dismiss', { method: 'POST', body: JSON.stringify({ track_id: trackId }) }),
	getAudioFeatures: () => request('/map/audio-features'),
	getStreakCalendar: () => request('/map/streak-calendar'),
	getMapHealth: () => request('/map/health'),
	getTasteRiver: (weeks = 52) => request(`/map/taste-river?weeks=${weeks}`),
	getGenreFlow: (days = 90) => request(`/map/genre-flow?days=${days}`),
	getRotation: (days = 30) => request(`/map/rotation?days=${days}`),
	getTrail: (hours = 0) => request(`/map/trail?hours=${hours}`),
	getTrackListening: (id) => request(`/map/track/${encodeURIComponent(id)}/listening`),
	startAnalysis: () => request('/analysis/start', { method: 'POST' }),
	startEmbeddings: () => request('/analysis/embeddings/start', { method: 'POST' }),
	sonicPath: (start_id, end_id, steps = 12) => request('/map/sonic-path', { method: 'POST', body: JSON.stringify({ start_id, end_id, steps }) }),

	// Config
	getServices: () => request('/config/services'),
	getShuffleSettings: () => request('/config/shuffle'),
	putShuffleSettings: (body) => request('/config/shuffle', { method: 'PUT', body: JSON.stringify(body) }),
	saveServices: (data) => request('/config/services', { method: 'PUT', body: JSON.stringify(data) }),
	getVersion: () => request('/config/version'),
	checkUpdates: () => request('/config/updates'),
	restart: () => request('/config/restart', { method: 'POST' }),
	upgrade: () => request('/config/upgrade', { method: 'POST' }),
	testService: (service) => request(`/config/test/${service}`, { method: 'POST' }),
	getBackups: () => request('/config/backups'),
	createBackup: () => request('/config/backup', { method: 'POST' }),
	restoreBackup: (filename) => request(`/config/restore/${filename}`, { method: 'POST' }),

	// Users
	getUsers: () => request('/users'),
	createUser: (data) => request('/users', { method: 'POST', body: JSON.stringify(data) }),
	updateUser: (id, data) => request(`/users/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
	resetUserPassword: (id, new_password) => request(`/users/${id}/reset-password`, { method: 'POST', body: JSON.stringify({ new_password }) }),
	deleteUser: (id) => request(`/users/${id}`, { method: 'DELETE' }),
	// Invites + per-user devices (admin)
	getInvites: (includeUsed = false) => request(`/users/invites?include_used=${includeUsed ? 'true' : 'false'}`),
	createInvite: (data) => request('/users/invites', { method: 'POST', body: JSON.stringify(data) }),
	revokeInvite: (id) => request(`/users/invites/${encodeURIComponent(id)}`, { method: 'DELETE' }),
	inviteQrUrl: (id) => `/api/users/invites/${encodeURIComponent(id)}/qr.svg`,
	getUserDevices: (userId) => request(`/users/${userId}/devices`),
	revokeUserDevice: (userId, deviceId) => request(`/users/${userId}/devices/${encodeURIComponent(deviceId)}`, { method: 'DELETE' }),
	changePassword: (id, data) => request(`/users/${id}/password`, { method: 'PUT', body: JSON.stringify(data) }),
	generateApiKey: (id) => request(`/users/${id}/api-key`, { method: 'POST' }),
	revokeApiKey: (id) => request(`/users/${id}/api-key`, { method: 'DELETE' }),

	// Schedule
	getSchedule: () => request('/schedule'),

	// AI Usage
	getAIUsage: () => request('/config/ai-usage'),
	getAIUsageDashboard: (days = 30) => request(`/ai-usage/dashboard?days=${days}`),

	// Discovery Search (Deezer / iTunes catalog)
	discoverySearch: (q, limit = 5, signal) => request(buildUrl('/discovery/search', { q, limit }), { signal }),

	// P2P Search (Soulseek)
	p2pSearch: (data, signal) => request('/download/search', { method: 'POST', body: JSON.stringify(data), signal }),

	// AI Search
	aiSearch: (query, limit = 50, signal) => request('/search/ai', { method: 'POST', body: JSON.stringify({ query, limit }), signal }),
	detectNL: (query) => request('/search/detect-nl', { method: 'POST', body: JSON.stringify({ query }) }),

	// AI Playlist Generation
	aiGeneratePlaylist: (prompt, name = null, limit = 30) =>
		request('/playlists/ai-generate', { method: 'POST', body: JSON.stringify({ prompt, name, limit }) }),

	// Job Dashboard
	getJobDashboard: () => request('/jobs/dashboard'),

	// AI Features
	explainRecommendation: (id) => request(`/recommendations/${id}/explain`, { method: 'POST' }),
	aiTagTracks: (trackIds) => request('/tracks/ai-tag', { method: 'POST', body: JSON.stringify({ track_ids: trackIds }) }),
	applyAITags: (tags) => request('/tracks/ai-tag/apply', { method: 'POST', body: JSON.stringify({ tags }) }),
	getInsights: () => request('/library/stats/insights'),
	aiResolveDuplicates: () => request('/library/duplicates/ai-resolve', { method: 'POST' }),

	// Mood Tags
	tagMoods: (trackIds) => request('/tracks/ai-moods', { method: 'POST', body: JSON.stringify({ track_ids: trackIds }) }),
	getMoods: (trackIds = null) => request(buildUrl('/tracks/moods', { track_ids: trackIds?.join(',') })),

	// Playlist Discovery
	discoverPlaylists: (limit = 10) =>
		request('/discovery/playlists', { method: 'POST', body: JSON.stringify({ limit }) }),
	aiRankPlaylists: (playlists) =>
		request('/discovery/playlists/ai-rank', { method: 'POST', body: JSON.stringify(playlists) }),
	aiReviewImport: (tracks) =>
		request('/playlists/import/ai-review', { method: 'POST', body: JSON.stringify({ tracks }) }),

	// Playlist Import
	fetchExternalPlaylist: (url, source = null) =>
		request('/playlists/import/fetch', { method: 'POST', body: JSON.stringify({ url, source }) }),
	searchExternalPlaylists: (query, sources = null, limit = 10) =>
		request('/playlists/import/search', { method: 'POST', body: JSON.stringify({ query, sources, limit }) }),
	importExternalPlaylist: (name, tracks, downloadMissing = false) =>
		request('/playlists/import/import', { method: 'POST', body: JSON.stringify({ name, tracks, download_missing: downloadMissing }) }),

	// App Logs
	getAppLogs: (params = {}) => request(buildUrl('/logs/app', params)),
	getAppLog: (id) => request(`/logs/app/${id}`),
	deleteAppLog: (id) => request(`/logs/app/${id}`, { method: 'DELETE' }),
};
