package com.zonik.app.ui.screens.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zonik.app.data.api.AppUpdate
import com.zonik.app.data.api.LogUploader
import com.zonik.app.data.api.ShuffleSettings
import com.zonik.app.data.api.ZonikApi
import com.zonik.app.data.api.UpdateChecker
import com.zonik.app.data.repository.LibraryRepository
import com.zonik.app.data.repository.SettingsRepository
import com.zonik.app.data.repository.SyncManager
import com.zonik.app.media.PlaybackManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import com.zonik.core.auth.describe
import javax.inject.Inject

data class LibraryStats(
    val trackCount: Int = 0,
    val albumCount: Int = 0,
    val artistCount: Int = 0,
    val genreCount: Int = 0,
    val totalDurationSeconds: Long = 0L,
    val totalSizeBytes: Long = 0L
)

data class AccountInfo(
    val displayName: String,
    val username: String,
    val role: String?,
    val usesDeviceToken: Boolean,
)

/** Steps of Settings → Pair a TV. */
sealed interface PairTvState {
    data class Entering(val code: String = "", val error: String? = null) : PairTvState
    data class Working(val code: String, val message: String) : PairTvState
    data class Confirm(val code: String, val deviceLabel: String, val platform: String?, val pairAs: String) : PairTvState
    data class Done(val deviceLabel: String) : PairTvState
}

data class SettingsUiState(
    val serverUrl: String = "",
    val username: String = "",
    val isLoggedIn: Boolean = false,
    val syncIntervalMinutes: Int = 60,
    val wifiOnly: Boolean = true,
    val lastSyncTime: Long = 0L,
    val wifiBitrate: Int = 0,
    val cellularBitrate: Int = 192,
    val cacheSizeBytes: Long = 0L,
    val maxCacheSizeMb: Int = 500,
    val coverArtCacheSizeMb: Int = 250,
    val cacheReadAhead: Int = 3,
    val keepScreenOn: Boolean = false,
    val adaptiveBitrate: Boolean = true,
    val libraryStats: LibraryStats = LibraryStats(),
    val serverVersion: String = "",
    val serverType: String? = null,
    val eqEnabled: Boolean = false,
    val eqPreset: Int = 0,
    val eqBandLevels: String? = null,
    val visualizerEnabled: Boolean = false,
    val offlineCacheEnabled: Boolean = false,
    val autoCacheQueue: Boolean = true,
    val autoCacheFavorites: Boolean = true,
    val offlineStorageLimitMb: Int = 2048,
    val offlineStorageUsedBytes: Long = 0L
)

@androidx.annotation.OptIn(UnstableApi::class)
@HiltViewModel
class SettingsViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: Context,
    private val settingsRepository: SettingsRepository,
    private val libraryRepository: LibraryRepository,
    private val updateChecker: UpdateChecker,
    private val syncManager: SyncManager,
    private val logUploader: LogUploader,
    private val simpleCache: SimpleCache,
    private val playbackManager: PlaybackManager,
    private val offlineCacheManager: com.zonik.app.media.OfflineCacheManager,
    private val zonikApi: ZonikApi,
    private val accountManager: com.zonik.app.data.auth.AccountManager,
    private val phoneAi: com.zonik.app.ai.PhoneAi,
) : ViewModel() {

    // --- Phone AI ---

    val phoneAiState = phoneAi.state
    val phoneAiMixes: StateFlow<Boolean> = settingsRepository.phoneAiMixes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    fun setPhoneAiMixes(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setPhoneAiMixes(enabled) }
    }

    fun checkPhoneAi() {
        viewModelScope.launch { phoneAi.refresh() }
    }

    fun downloadPhoneAi() = phoneAi.download()

    // --- Account ---

    private val _account = MutableStateFlow<AccountInfo?>(null)
    /** Who is signed in; null until loaded. */
    val account: StateFlow<AccountInfo?> = _account.asStateFlow()

    fun refreshAccount() {
        viewModelScope.launch {
            val config = accountManager.config() ?: run { _account.value = null; return@launch }
            val base = AccountInfo(
                displayName = config.username,
                username = config.username,
                role = null,
                usesDeviceToken = config.hasDeviceToken,
            )
            _account.value = _account.value?.takeIf { it.username == config.username }
                ?.copy(usesDeviceToken = config.hasDeviceToken) ?: base
            when (val r = accountManager.me()) {
                is com.zonik.core.auth.AuthResult.Ok -> _account.value = base.copy(
                    displayName = r.value.shownName,
                    username = r.value.username,
                    role = r.value.role,
                )
                // Older servers have no /api/auth/me: the saved username is all there is.
                else -> com.zonik.app.data.DebugLog.d("Account", "Account details unavailable: ${r.describe()}")
            }
        }
    }

    // --- Pair a TV ---

    private val _pairTv = MutableStateFlow<PairTvState?>(null)
    /** The "Pair a TV" dialog; null when closed. */
    val pairTv: StateFlow<PairTvState?> = _pairTv.asStateFlow()

    fun openPairTv() { _pairTv.value = PairTvState.Entering() }
    fun closePairTv() { _pairTv.value = null }

    fun lookUpPairCode(raw: String) {
        val code = raw.filter { it.isDigit() }
        if (code.length != 6) {
            _pairTv.value = PairTvState.Entering(code, "Enter the 6-digit code shown on the TV")
            return
        }
        _pairTv.value = PairTvState.Working(code, "Looking up the code…")
        viewModelScope.launch {
            val r = accountManager.pairInfo(code)
            _pairTv.value = when {
                r is com.zonik.core.auth.AuthResult.Ok && r.value.isPending -> PairTvState.Confirm(
                    code = code,
                    deviceLabel = r.value.label?.takeIf { it.isNotBlank() } ?: "A device",
                    platform = r.value.platform,
                    pairAs = _account.value?.displayName ?: accountManager.config()?.username ?: "you",
                )
                r is com.zonik.core.auth.AuthResult.Ok -> PairTvState.Entering(code, "Code expired or invalid. Check the TV for a new one.")
                r is com.zonik.core.auth.AuthResult.Http && r.code == 404 ->
                    PairTvState.Entering(code, "This server can't approve pairing from the app yet. Update the server, or open its /pair page.")
                else -> PairTvState.Entering(code, r.describe())
            }
        }
    }

    fun approvePairCode(code: String) {
        val confirm = _pairTv.value as? PairTvState.Confirm
        _pairTv.value = PairTvState.Working(code, "Pairing…")
        viewModelScope.launch {
            val r = accountManager.approvePair(code)
            _pairTv.value = when (r) {
                is com.zonik.core.auth.AuthResult.Ok -> PairTvState.Done(r.value.device?.label ?: confirm?.deviceLabel ?: "The TV")
                is com.zonik.core.auth.AuthResult.Http -> PairTvState.Entering(
                    code,
                    when (r.code) {
                        404 -> "Code expired or invalid. Check the TV for a new one."
                        409 -> "That code was already used."
                        401 -> "Your sign-in wasn't accepted. Sign out and in again."
                        else -> r.describe()
                    }
                )
                is com.zonik.core.auth.AuthResult.Failure -> PairTvState.Entering(code, r.describe())
            }
        }
    }

    private val _wearPairStatus = MutableStateFlow<String?>(null)
    val wearPairStatus: StateFlow<String?> = _wearPairStatus.asStateFlow()

    fun pairWatch() {
        viewModelScope.launch {
            com.zonik.app.data.DebugLog.d("WearPair", "pairWatch() invoked")
            _wearPairStatus.value = "Looking for watch…"
            try {
                val config = settingsRepository.serverConfig.first()
                if (config == null) {
                    com.zonik.app.data.DebugLog.w("WearPair", "No server config")
                    _wearPairStatus.value = "Log in first"
                    return@launch
                }
                val nodeClient = com.google.android.gms.wearable.Wearable.getNodeClient(appContext)
                val nodes: List<com.google.android.gms.wearable.Node> = try {
                    nodeClient.connectedNodes.await()
                } catch (e: Exception) {
                    com.zonik.app.data.DebugLog.e("WearPair", "connectedNodes failed: ${e.message}", e)
                    _wearPairStatus.value = "Couldn't reach watch${e.message?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()}"
                    return@launch
                }
                com.zonik.app.data.DebugLog.d(
                    "WearPair",
                    "Connected nodes: ${nodes.size} (" +
                        nodes.joinToString { "${it.displayName}/${it.id}/nearby=${it.isNearby}" } + ")"
                )
                val reachable = nodes.filter { it.isNearby }
                val target = reachable.firstOrNull() ?: nodes.firstOrNull()
                if (target == null) {
                    com.zonik.app.data.DebugLog.w("WearPair", "No paired watch found")
                    _wearPairStatus.value = "No watch paired (open the Wear OS app first)"
                    return@launch
                }
                // The watch gets a device token of its own when the server can mint one, so it
                // shows up (and can be revoked) separately; otherwise the phone's own login.
                // apiKey always goes along for watch builds that predate device tokens.
                _wearPairStatus.value = "Preparing a login for ${target.displayName}…"
                val watchToken = accountManager.mintWatchToken(config, target.displayName ?: "Wear OS watch")
                val payload = kotlinx.serialization.json.Json.encodeToString(
                    WirePairPayload.serializer(),
                    WirePairPayload(
                        url = config.url,
                        username = config.username,
                        apiKey = config.apiKey,
                        deviceToken = watchToken ?: config.deviceToken,
                    )
                ).toByteArray(Charsets.UTF_8)
                val messageClient = com.google.android.gms.wearable.Wearable.getMessageClient(appContext)
                com.zonik.app.data.DebugLog.d(
                    "WearPair",
                    "Sending ${payload.size}B to ${target.displayName} (${target.id})",
                )
                messageClient.sendMessage(target.id, "/zonik/pair", payload).await()
                com.zonik.app.data.DebugLog.d("WearPair", "sendMessage acked")
                _wearPairStatus.value = "Sent to ${target.displayName}" +
                    if (watchToken != null) " with its own login" else " (using this phone's login)"
            } catch (e: Exception) {
                com.zonik.app.data.DebugLog.e("WearPair", "pairWatch failed: ${e.message}", e)
                _wearPairStatus.value = "Send failed${e.message?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()}"
            }
        }
    }

    @kotlinx.serialization.Serializable
    private data class WirePairPayload(
        val url: String,
        val username: String,
        val apiKey: String,
        val deviceToken: String? = null,
    )

    private val _isUploadingLogsToServer = MutableStateFlow(false)
    val isUploadingLogsToServer: StateFlow<Boolean> = _isUploadingLogsToServer.asStateFlow()

    private val _serverUploadResult = MutableStateFlow<String?>(null)
    val serverUploadResult: StateFlow<String?> = _serverUploadResult.asStateFlow()

    fun uploadLogsToServer() {
        viewModelScope.launch {
            _isUploadingLogsToServer.value = true
            _serverUploadResult.value = null
            val id = logUploader.uploadLogsToServer()
            _serverUploadResult.value = if (id != null) "Uploaded (ID: $id)" else "Upload failed"
            _isUploadingLogsToServer.value = false
        }
    }

    private val _availableUpdate = MutableStateFlow<AppUpdate?>(null)
    val availableUpdate: StateFlow<AppUpdate?> = _availableUpdate.asStateFlow()

    private val _isCheckingUpdate = MutableStateFlow(false)
    val isCheckingUpdate: StateFlow<Boolean> = _isCheckingUpdate.asStateFlow()

    private val _updateProgress = MutableStateFlow<Float?>(null)
    val updateProgress: StateFlow<Float?> = _updateProgress.asStateFlow()

    private val _serverVersion = MutableStateFlow("")
    private val _serverType = MutableStateFlow<String?>(null)

    private val _cacheSizeBytes = MutableStateFlow(0L)

    // Backing state for offline storage usage; folded into uiState but also
    // exposed standalone for SettingsScreen's direct collectors.
    private val _offlineStorageUsedBytes = MutableStateFlow(0L)
    val offlineStorageUsedBytes: StateFlow<Long> = _offlineStorageUsedBytes.asStateFlow()

    // Offline cache settings — single source of truth is uiState, but these
    // standalone projections back existing SettingsScreen collectors.
    val offlineCacheEnabled = settingsRepository.offlineCacheEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val autoCacheQueue = settingsRepository.autoCacheQueue
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val autoCacheFavorites = settingsRepository.autoCacheFavorites
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val offlineStorageLimitMb = settingsRepository.offlineStorageLimitMb
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 2048)

    init {
        refreshAccount()
        checkForUpdate()
        fetchServerInfo()
        refreshCacheSize()
    }

    // Shuffle Mix settings live on the server (shared with the web UI and every client),
    // so they are fetched and saved directly rather than kept in SettingsRepository.
    private val _shuffleSettings = MutableStateFlow<ShuffleSettings?>(null)
    /** Null while loading or when the server can't be reached. */
    val shuffleSettings: StateFlow<ShuffleSettings?> = _shuffleSettings.asStateFlow()

    private val _shuffleError = MutableStateFlow<String?>(null)
    val shuffleError: StateFlow<String?> = _shuffleError.asStateFlow()

    // After the two flows above: initialisers run top to bottom, and an earlier init
    // block would start the load while they are still null.
    init { loadShuffleSettings() }

    fun loadShuffleSettings() {
        viewModelScope.launch {
            try {
                _shuffleSettings.value = zonikApi.getShuffleSettings()
                _shuffleError.value = null
            } catch (e: Exception) {
                com.zonik.app.data.DebugLog.w("Settings", "getShuffleSettings failed: ${e.message}")
                _shuffleError.value = "Couldn't load from the server"
            }
        }
    }

    /** Saves one changed setting; [change] carries only that field. */
    fun updateShuffle(change: ShuffleSettings) {
        viewModelScope.launch {
            try {
                _shuffleSettings.value = zonikApi.putShuffleSettings(change)
                _shuffleError.value = null
            } catch (e: Exception) {
                com.zonik.app.data.DebugLog.w("Settings", "putShuffleSettings failed: ${e.message}")
                _shuffleError.value = "Couldn't save — check the server connection"
            }
        }
    }

    private fun refreshCacheSize() {
        viewModelScope.launch(Dispatchers.IO) {
            _cacheSizeBytes.value = simpleCache.cacheSpace
        }
    }

    private fun fetchServerInfo() {
        viewModelScope.launch {
            try {
                val (version, serverVersion, type) = libraryRepository.getServerInfo()
                _serverVersion.value = serverVersion ?: version
                _serverType.value = type
            } catch (_: Exception) {
                _serverVersion.value = "Unknown"
            }
        }
    }

    fun checkForUpdate() {
        viewModelScope.launch {
            _isCheckingUpdate.value = true
            _availableUpdate.value = updateChecker.checkForUpdate()
            _isCheckingUpdate.value = false
        }
    }

    fun downloadUpdate() {
        val update = _availableUpdate.value ?: return
        viewModelScope.launch {
            _updateProgress.value = 0f
            val success = updateChecker.downloadAndInstall(update) { progress ->
                _updateProgress.value = progress
            }
            if (!success) _updateProgress.value = null
        }
    }

    private val libraryStats: Flow<LibraryStats> = combine(
        libraryRepository.trackCount(),
        libraryRepository.albumCount(),
        libraryRepository.artistCount(),
        libraryRepository.genreCount(),
        libraryRepository.totalDuration(),
        libraryRepository.totalSize()
    ) { values ->
        LibraryStats(
            trackCount = values[0] as Int,
            albumCount = values[1] as Int,
            artistCount = values[2] as Int,
            genreCount = values[3] as Int,
            totalDurationSeconds = values[4] as Long,
            totalSizeBytes = values[5] as Long
        )
    }

    // --- Type-safe intermediate groups, each combined from a handful of sources ---

    private data class ServerGroup(
        val serverConfig: com.zonik.core.model.ServerConfig?,
        val isLoggedIn: Boolean,
        val serverVersion: String,
        val serverType: String?,
        val libraryStats: LibraryStats
    )

    private val serverGroup: Flow<ServerGroup> = combine(
        settingsRepository.serverConfig,
        settingsRepository.isLoggedIn,
        _serverVersion,
        _serverType,
        libraryStats
    ) { config, loggedIn, version, type, stats ->
        ServerGroup(
            serverConfig = config,
            isLoggedIn = loggedIn,
            serverVersion = version,
            serverType = type,
            libraryStats = stats
        )
    }

    private data class PlaybackGroup(
        val syncIntervalMinutes: Int,
        val wifiOnly: Boolean,
        val lastSyncTime: Long,
        val wifiBitrate: Int,
        val cellularBitrate: Int,
        val cacheReadAhead: Int,
        val keepScreenOn: Boolean,
        val adaptiveBitrate: Boolean,
        val eqEnabled: Boolean,
        val eqPreset: Int,
        val eqBandLevels: String?,
        val visualizerEnabled: Boolean
    )

    private val playbackGroup: Flow<PlaybackGroup> = combine(
        combine(
            settingsRepository.syncIntervalMinutes,
            settingsRepository.wifiOnly,
            settingsRepository.lastSyncTime,
            settingsRepository.wifiBitrate,
            settingsRepository.cellularBitrate
        ) { syncInterval, wifiOnly, lastSync, wifiBr, cellBr ->
            arrayOf<Any?>(syncInterval, wifiOnly, lastSync, wifiBr, cellBr)
        },
        settingsRepository.cacheReadAhead,
        settingsRepository.keepScreenOn,
        settingsRepository.adaptiveBitrate,
        combine(
            settingsRepository.eqEnabled,
            settingsRepository.eqPreset,
            settingsRepository.eqBandLevels,
            settingsRepository.visualizerEnabled
        ) { eqOn, eqPreset, eqBands, vizOn ->
            arrayOf<Any?>(eqOn, eqPreset, eqBands, vizOn)
        }
    ) { sync, readAhead, screenOn, adaptive, eq ->
        PlaybackGroup(
            syncIntervalMinutes = sync[0] as Int,
            wifiOnly = sync[1] as Boolean,
            lastSyncTime = sync[2] as Long,
            wifiBitrate = sync[3] as Int,
            cellularBitrate = sync[4] as Int,
            cacheReadAhead = readAhead,
            keepScreenOn = screenOn,
            adaptiveBitrate = adaptive,
            eqEnabled = eq[0] as Boolean,
            eqPreset = eq[1] as Int,
            eqBandLevels = eq[2] as String?,
            visualizerEnabled = eq[3] as Boolean
        )
    }

    private data class CacheGroup(
        val cacheSizeBytes: Long,
        val maxCacheSizeMb: Int,
        val coverArtCacheSizeMb: Int,
        val offlineCacheEnabled: Boolean,
        val autoCacheQueue: Boolean,
        val autoCacheFavorites: Boolean,
        val offlineStorageLimitMb: Int,
        val offlineStorageUsedBytes: Long
    )

    private val cacheGroup: Flow<CacheGroup> = combine(
        _cacheSizeBytes,
        settingsRepository.audioCacheSizeMb,
        settingsRepository.coverArtCacheSizeMb,
        settingsRepository.offlineCacheEnabled,
        settingsRepository.autoCacheQueue,
        settingsRepository.autoCacheFavorites,
        settingsRepository.offlineStorageLimitMb,
        _offlineStorageUsedBytes
    ) { values ->
        CacheGroup(
            cacheSizeBytes = values[0] as Long,
            maxCacheSizeMb = values[1] as Int,
            coverArtCacheSizeMb = values[2] as Int,
            offlineCacheEnabled = values[3] as Boolean,
            autoCacheQueue = values[4] as Boolean,
            autoCacheFavorites = values[5] as Boolean,
            offlineStorageLimitMb = values[6] as Int,
            offlineStorageUsedBytes = values[7] as Long
        )
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        serverGroup,
        playbackGroup,
        cacheGroup
    ) { server, playback, cache ->
        SettingsUiState(
            serverUrl = server.serverConfig?.url ?: "",
            username = server.serverConfig?.username ?: "",
            isLoggedIn = server.isLoggedIn,
            syncIntervalMinutes = playback.syncIntervalMinutes,
            wifiOnly = playback.wifiOnly,
            lastSyncTime = playback.lastSyncTime,
            wifiBitrate = playback.wifiBitrate,
            cellularBitrate = playback.cellularBitrate,
            cacheSizeBytes = cache.cacheSizeBytes,
            maxCacheSizeMb = cache.maxCacheSizeMb,
            coverArtCacheSizeMb = cache.coverArtCacheSizeMb,
            cacheReadAhead = playback.cacheReadAhead,
            keepScreenOn = playback.keepScreenOn,
            adaptiveBitrate = playback.adaptiveBitrate,
            libraryStats = server.libraryStats,
            serverVersion = server.serverVersion,
            serverType = server.serverType,
            eqEnabled = playback.eqEnabled,
            eqPreset = playback.eqPreset,
            eqBandLevels = playback.eqBandLevels,
            visualizerEnabled = playback.visualizerEnabled,
            offlineCacheEnabled = cache.offlineCacheEnabled,
            autoCacheQueue = cache.autoCacheQueue,
            autoCacheFavorites = cache.autoCacheFavorites,
            offlineStorageLimitMb = cache.offlineStorageLimitMb,
            offlineStorageUsedBytes = cache.offlineStorageUsedBytes
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SettingsUiState())

    fun setSyncInterval(minutes: Int) {
        viewModelScope.launch { settingsRepository.setSyncInterval(minutes) }
    }

    fun setWifiOnly(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setWifiOnly(enabled) }
    }

    val syncState = syncManager.syncState

    fun syncNow() {
        syncManager.startSync()
    }

    fun setWifiBitrate(bitrate: Int) {
        viewModelScope.launch { settingsRepository.setWifiBitrate(bitrate) }
    }

    fun setCellularBitrate(bitrate: Int) {
        viewModelScope.launch { settingsRepository.setCellularBitrate(bitrate) }
    }

    fun clearCache() {
        viewModelScope.launch(Dispatchers.IO) {
            simpleCache.keys.toList().forEach { key ->
                simpleCache.removeResource(key)
            }
            refreshCacheSize()
        }
    }

    fun setAudioCacheSizeMb(sizeMb: Int) {
        viewModelScope.launch { settingsRepository.setAudioCacheSizeMb(sizeMb) }
    }

    fun setCoverArtCacheSizeMb(sizeMb: Int) {
        viewModelScope.launch { settingsRepository.setCoverArtCacheSizeMb(sizeMb) }
    }

    fun clearCoverArtCache(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val cacheDir = context.cacheDir.resolve("coil_cache")
            if (cacheDir.exists()) {
                cacheDir.deleteRecursively()
            }
        }
    }

    fun setCacheReadAhead(count: Int) {
        viewModelScope.launch { settingsRepository.setCacheReadAhead(count) }
    }

    fun setKeepScreenOn(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setKeepScreenOn(enabled) }
    }

    fun setAdaptiveBitrate(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAdaptiveBitrate(enabled) }
    }

    val autoTabOrder = settingsRepository.autoTabOrder
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), listOf("mix", "recent", "library", "playlists"))

    fun setAutoTabOrder(order: List<String>) {
        viewModelScope.launch { settingsRepository.setAutoTabOrder(order) }
    }

    fun moveAutoTab(from: Int, to: Int) {
        val current = autoTabOrder.value.toMutableList()
        if (from in current.indices && to in current.indices) {
            val item = current.removeAt(from)
            current.add(to, item)
            viewModelScope.launch { settingsRepository.setAutoTabOrder(current) }
        }
    }

    /** Signs out: clears the saved login and revokes this device's token (best effort). */
    fun disconnect() {
        accountManager.signOut()
    }

    private val _connectionTestResult = MutableStateFlow<String?>(null)
    val connectionTestResult: StateFlow<String?> = _connectionTestResult.asStateFlow()

    private val _isTestingConnection = MutableStateFlow(false)
    val isTestingConnection: StateFlow<Boolean> = _isTestingConnection.asStateFlow()

    fun testConnection() {
        viewModelScope.launch {
            _isTestingConnection.value = true
            _connectionTestResult.value = null
            try {
                val response = libraryRepository.ping()
                _connectionTestResult.value = if (response) "Connected" else "Auth failed"
            } catch (e: Exception) {
                _connectionTestResult.value = "Failed${e.message?.takeIf { it.isNotBlank() }?.let { ": ${it.take(50)}" }.orEmpty()}"
            }
            _isTestingConnection.value = false
        }
    }

    fun clearConnectionTestResult() {
        _connectionTestResult.value = null
    }

    fun updateServerUrl(url: String) {
        viewModelScope.launch {
            val config = settingsRepository.serverConfig.first() ?: return@launch
            settingsRepository.saveServerConfig(config.copy(url = url.trimEnd('/')))
        }
    }

    fun updateUsername(username: String) {
        viewModelScope.launch {
            val config = settingsRepository.serverConfig.first() ?: return@launch
            settingsRepository.saveServerConfig(config.copy(username = username))
        }
    }

    fun updateApiKey(apiKey: String) {
        viewModelScope.launch {
            val config = settingsRepository.serverConfig.first() ?: return@launch
            // Typing a key means "sign in with this key": drop the device token so it is used.
            settingsRepository.saveServerConfig(config.copy(apiKey = apiKey, deviceToken = null))
        }
    }

    fun setVisualizerEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setVisualizerEnabled(enabled)
        }
    }

    fun setEqEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setEqEnabled(enabled)
            playbackManager.applyEqualizerSettings(enabled, uiState.value.eqPreset, uiState.value.eqBandLevels)
        }
    }

    fun setEqPreset(preset: Int) {
        viewModelScope.launch {
            settingsRepository.setEqPreset(preset)
            settingsRepository.setEqBandLevels(null) // Clear custom when selecting preset
            playbackManager.applyEqualizerSettings(uiState.value.eqEnabled, preset, null)
        }
    }

    /** Switches to the Custom preset starting from a flat curve, so the band sliders show. */
    fun useCustomEq() {
        viewModelScope.launch {
            val flat = List(5) { 0 }.joinToString(",")
            settingsRepository.setEqBandLevels(flat)
            settingsRepository.setEqPreset(-1)
            playbackManager.applyEqualizerSettings(uiState.value.eqEnabled, -1, flat)
        }
    }

    fun setEqBandLevel(band: Int, level: Short) {
        viewModelScope.launch {
            val current = uiState.value.eqBandLevels?.split(",")?.mapNotNull { it.toShortOrNull() }?.toMutableList()
                ?: MutableList(5) { 0.toShort() }
            if (band in current.indices) {
                current[band] = level
            }
            val levelsStr = current.joinToString(",")
            settingsRepository.setEqBandLevels(levelsStr)
            settingsRepository.setEqPreset(-1) // Custom
            playbackManager.applyEqualizerSettings(uiState.value.eqEnabled, -1, levelsStr)
        }
    }

    init {
        refreshOfflineStorageSize()
        // Auto-refresh storage size when offline track set changes
        viewModelScope.launch(Dispatchers.IO) {
            offlineCacheManager.offlineTrackIds.collect {
                _offlineStorageUsedBytes.value = offlineCacheManager.getStorageUsedBytes()
            }
        }
    }

    fun refreshOfflineStorageSize() {
        viewModelScope.launch(Dispatchers.IO) {
            _offlineStorageUsedBytes.value = offlineCacheManager.getStorageUsedBytes()
        }
    }

    fun setOfflineCacheEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setOfflineCacheEnabled(enabled) }
    }

    fun setAutoCacheQueue(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAutoCacheQueue(enabled) }
    }

    fun setAutoCacheFavorites(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAutoCacheFavorites(enabled) }
    }

    fun setOfflineStorageLimitMb(sizeMb: Int) {
        viewModelScope.launch { settingsRepository.setOfflineStorageLimitMb(sizeMb) }
    }

    fun clearOfflineCache() {
        offlineCacheManager.clearAll()
        viewModelScope.launch(Dispatchers.IO) {
            _offlineStorageUsedBytes.value = offlineCacheManager.getStorageUsedBytes()
        }
    }
}
