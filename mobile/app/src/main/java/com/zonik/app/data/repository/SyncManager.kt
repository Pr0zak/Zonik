package com.zonik.app.data.repository

import com.zonik.app.data.DebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

data class SyncState(
    val isSyncing: Boolean = false,
    val phase: String = "",
    val detail: String = "",
    val error: String? = null,
    val artistCount: Int = 0,
    val albumCount: Int = 0,
    val trackCount: Int = 0,
    val playlistCount: Int = 0,
    val lastSyncResult: String? = null,
    /** Bumped when a sync someone asked for ends, so the UI can show "Updated" once. */
    val finishedAt: Long = 0L,
)

@Singleton
class SyncManager @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val settingsRepository: SettingsRepository,
    private val offlineCacheManager: com.zonik.app.media.OfflineCacheManager
) {
    private val _syncState = MutableStateFlow(SyncState())
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    /** Lives as long as the app process, so a sync started from a screen keeps going after
     *  the user leaves that screen (a screen's viewModelScope would cancel it). */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Starts a manual sync in the background and returns at once; the UI follows
     *  [syncState]. A second call while one runs is a no-op (see [fullSync]). */
    fun startSync() {
        appScope.launch { fullSync() }
    }

    /**
     * Returns true when the sync completed, was skipped as unnecessary, or another sync was
     * already running. [background] syncs
     * (the scheduled worker) run silently: no "Sync complete" banner, and a failure is logged
     * rather than shown as an error on screen, since nobody asked for it and the worker will
     * retry.
     *
     * With [onlyIfChanged], the server's library fingerprint is checked first and the sync is
     * skipped when it matches the one from the last completed sync — a few hundred bytes
     * instead of ~20 s of paging through the whole library. A manual "Sync now" leaves it off
     * and always syncs. Play counts are not in the fingerprint (they change every song), so a
     * sync still runs at least once every [MAX_SKIP_AGE_MS] to bring those up to date.
     */
    suspend fun fullSync(background: Boolean = false, onlyIfChanged: Boolean = false): Boolean {
        // Atomically claim the sync slot: only the caller that flips isSyncing
        // false -> true proceeds; concurrent callers see it already running and bail.
        var claimed = false
        _syncState.update { current ->
            if (current.isSyncing) {
                current
            } else {
                claimed = true
                SyncState(isSyncing = true, phase = "Syncing artists…")
            }
        }
        // Another sync already holds the slot; it will bring the library up to date, so
        // this request counts as handled (the worker must not retry over it).
        if (!claimed) return true

        // Everything past the claim runs under this try/finally: whatever happens —
        // a failure, or the worker being cancelled while it checks for changes — the
        // slot is released. Before, a cancellation during the version check left
        // isSyncing stuck true, so the TV showed "syncing" forever and every later
        // sync bailed.
        try {
            return runClaimedSync(background, onlyIfChanged)
        } finally {
            if (_syncState.value.isSyncing) {
                _syncState.value = _syncState.value.copy(isSyncing = false, phase = "", detail = "")
            }
        }
    }

    private suspend fun runClaimedSync(background: Boolean, onlyIfChanged: Boolean): Boolean {
        var serverVersion: String? = null
        if (onlyIfChanged) {
            _syncState.value = _syncState.value.copy(phase = "Checking for changes…")
            serverVersion = libraryRepository.getLibraryVersion()
            val tag = serverVersion?.let { "${serverTag()}|$it" }
            val lastTag = settingsRepository.lastSyncedLibraryVersion.first()
            val lastSync = settingsRepository.lastSyncTime.first()
            val fresh = System.currentTimeMillis() - lastSync < MAX_SKIP_AGE_MS
            if (tag != null && tag == lastTag && fresh) {
                DebugLog.d("Sync", "Library unchanged since last sync; skipping")
                _syncState.value = _syncState.value.copy(
                    isSyncing = false,
                    phase = "",
                    detail = "",
                    lastSyncResult = if (background) null else "Library up to date",
                    finishedAt = if (background) _syncState.value.finishedAt else System.currentTimeMillis()
                )
                return true
            }
        } else {
            serverVersion = libraryRepository.getLibraryVersion()
        }
        _syncState.value = _syncState.value.copy(phase = "Syncing artists…")

        DebugLog.d("Sync", "Starting full sync (search3 method)")

        try {
            // Artists via search3 empty query
            val artistCount = libraryRepository.syncArtists { fetched ->
                _syncState.value = _syncState.value.copy(
                    detail = "$fetched artists fetched…"
                )
            }
            DebugLog.d("Sync", "Artists synced: $artistCount")

            // Albums via search3 empty query
            _syncState.value = _syncState.value.copy(
                phase = "Syncing albums…",
                artistCount = artistCount
            )
            val albumCount = libraryRepository.syncAlbums { fetched ->
                _syncState.value = _syncState.value.copy(
                    detail = "$artistCount artists \u00b7 $fetched albums fetched…"
                )
            }
            DebugLog.d("Sync", "Albums synced: $albumCount")

            // Tracks via search3 empty query (bulk, not per-album)
            _syncState.value = _syncState.value.copy(
                phase = "Syncing tracks…",
                albumCount = albumCount
            )
            val trackCount = libraryRepository.syncAllTracks { fetched ->
                _syncState.value = _syncState.value.copy(
                    detail = "$artistCount artists \u00b7 $albumCount albums \u00b7 $fetched tracks fetched…"
                )
            }
            DebugLog.d("Sync", "Tracks synced: $trackCount")

            // Playlists
            _syncState.value = _syncState.value.copy(
                phase = "Syncing playlists…",
                trackCount = trackCount
            )
            val playlistCount = libraryRepository.syncPlaylists()
            DebugLog.d("Sync", "Playlists synced: $playlistCount")

            settingsRepository.updateLastSyncTime(System.currentTimeMillis())
            // Taken BEFORE the sync started, so a change that lands mid-sync shows up as a
            // different fingerprint next time rather than being marked as already fetched.
            settingsRepository.setLastSyncedLibraryVersion(serverVersion?.let { "${serverTag()}|$it" })

            // Auto-cache favorites for offline if enabled
            try {
                val cacheEnabled = settingsRepository.offlineCacheEnabled.first()
                val cacheFavs = settingsRepository.autoCacheFavorites.first()
                if (cacheEnabled && cacheFavs) {
                    val starredTracks = libraryRepository.getStarredTracks()
                    if (starredTracks.isNotEmpty()) {
                        offlineCacheManager.downloadTracks(starredTracks.map { it.id })
                        DebugLog.d("Sync", "Queued ${starredTracks.size} starred tracks for offline cache")
                    }
                }
            } catch (e: Exception) {
                DebugLog.w("Sync", "Offline cache of favorites failed: ${e.message}")
            }

            val summary = "$artistCount artists \u00b7 $albumCount albums \u00b7 $trackCount tracks \u00b7 $playlistCount playlists"
            DebugLog.d("Sync", "Sync complete: $summary")
            _syncState.value = SyncState(
                isSyncing = false,
                artistCount = artistCount,
                albumCount = albumCount,
                trackCount = trackCount,
                playlistCount = playlistCount,
                lastSyncResult = if (background) null else "Sync complete: $summary",
                finishedAt = if (background) _syncState.value.finishedAt else System.currentTimeMillis()
            )
            return true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            DebugLog.e("Sync", "Sync failed", e)
            _syncState.value = if (background) {
                _syncState.value.copy(isSyncing = false)
            } else {
                _syncState.value.copy(
                    isSyncing = false,
                    error = e.message?.takeIf { it.isNotBlank() } ?: "Sync failed",
                    lastSyncResult = e.message?.takeIf { it.isNotBlank() }?.let { "Sync failed: $it" } ?: "Sync failed",
                    finishedAt = System.currentTimeMillis()
                )
            }
            return false
        }
    }

    private suspend fun serverTag(): String =
        settingsRepository.serverConfig.first()?.let { "${it.url}#${it.username}" } ?: ""

    fun clearError() {
        _syncState.value = _syncState.value.copy(error = null)
    }

    private companion object {
        /** However unchanged the library looks, sync at least this often (play counts). */
        const val MAX_SKIP_AGE_MS = 24L * 60 * 60 * 1000
    }
}
