package com.zonik.app.media

import android.content.Intent
import android.net.Uri
import androidx.media3.common.Player
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.SettableFuture
import com.google.common.util.concurrent.ListenableFuture
import com.zonik.app.R
import com.zonik.app.data.db.ZonikDatabase
import com.zonik.app.data.repository.LibraryRepository
import com.zonik.app.data.repository.SettingsRepository
import com.zonik.core.model.Album
import com.zonik.core.model.Artist
import com.zonik.core.model.Genre
import com.zonik.core.model.Playlist
import com.zonik.core.model.Track
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.zonik.app.ui.util.isTvDevice
import okhttp3.OkHttpClient
import javax.inject.Inject

@OptIn(UnstableApi::class)
@AndroidEntryPoint
class ZonikMediaService : MediaLibraryService() {

    @Inject lateinit var libraryRepository: LibraryRepository
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var okHttpClient: OkHttpClient
    @Inject lateinit var database: ZonikDatabase
    @Inject lateinit var simpleCache: SimpleCache
    @Inject lateinit var offlineCacheManager: OfflineCacheManager
    @Inject lateinit var cachingDns: com.zonik.app.data.api.CachingDns
    @Inject lateinit var zonikApi: com.zonik.app.data.api.ZonikApi
    @Inject lateinit var phoneMixer: com.zonik.app.ai.PhoneMixer

    private var mediaLibrarySession: MediaLibrarySession? = null
    private var equalizer: android.media.audiofx.Equalizer? = null
    private var lastEqEnabled: Boolean? = null
    private var lastEqPreset: Int? = null
    private var lastEqBandLevels: String? = null
    private val preCacheScope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
    // Browse-tree lookups hit Room and the server. Media3 calls the library callbacks on the
    // main thread, so they resolve here and hand back a pending future instead of blocking it.
    private val browseScope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
    private var preCacheJob: Job? = null
    // Last-command-wins for PLAY_TRACKS. Resolving a queue is asynchronous now, so two play
    // requests a D-pad press apart would otherwise land on the player in whatever order their
    // DB lookups happened to finish — a 3-track Favorites mix can easily overtake a 100-track
    // Shuffle Mix and then be overwritten by it.
    private var playTracksJob: Job? = null
    // In-flight top-up of an endless Shuffle Mix; one at a time.
    private var endlessMixJob: Job? = null
    private var cacheDataSourceFactory: CacheDataSource.Factory? = null
    private val preCachingInProgress = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var isPlayerBuffering = false
    @Volatile private var bufferingStartTimeMs: Long = 0L
    @Volatile private var networkAvailable: Boolean = true
    private var connectivityManager: android.net.ConnectivityManager? = null
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private val starredTrackIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val markedForDeletionIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    // Main thread only.
    private val retryBackoff = RetryBackoff()
    private var retryJob: Job? = null
    // Scrobble tracking — fires regardless of UI state so Android Auto plays count.
    @Volatile private var scrobblePlayer: androidx.media3.exoplayer.ExoPlayer? = null
    private val scrobbleMainScope = CoroutineScope(Dispatchers.Main + kotlinx.coroutines.SupervisorJob())
    private val scrobbleIoScope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
    // Settings mirrored off DataStore. buildStreamUrlForTrack runs once per track, and a
    // blocking flow read per track is most of what makes building a 100-track queue slow.
    // Null means "not collected yet" — the first caller then falls back to a blocking read,
    // exactly as before.
    private val settingsScope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
    @Volatile private var cachedServerConfig: com.zonik.core.model.ServerConfig? = null
    @Volatile private var cachedWifiBitrate: Int? = null
    @Volatile private var cachedCellularBitrate: Int? = null
    @Volatile private var scrobbledTrackId: String? = null
    @Volatile private var nowPlayingPostedFor: String? = null
    private var scrobblePollJob: Job? = null
    private val pendingScrobbles = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, Long>>()
    private val toggleStarCommand = SessionCommand(ACTION_TOGGLE_STAR, Bundle.EMPTY)
    private val toggleDeleteCommand = SessionCommand(ACTION_TOGGLE_DELETE, Bundle.EMPTY)
    private val playTracksCommand = SessionCommand(ACTION_PLAY_TRACKS, Bundle.EMPTY)
    private val setEqCommand = SessionCommand(ACTION_SET_EQ, Bundle.EMPTY)
    private val getAudioSessionCommand = SessionCommand(ACTION_GET_AUDIO_SESSION, Bundle.EMPTY)
    private val toggleShuffleCommand = SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY)
    private val startRadioCommand = SessionCommand(ACTION_START_RADIO, Bundle.EMPTY)

    companion object {
        /** Audio session the player is using, for the TV's ambient visualizer to tap with
         *  android.media.audiofx.Visualizer. Same process, so no IPC needed. */
        @Volatile var currentAudioSessionId: Int = 0

        // Browse tree node IDs
        private const val ROOT_ID = "root"
        private const val RECENT_ID = "recent"
        private const val LIBRARY_ID = "library"
        private const val PLAYLISTS_ID = "playlists"
        private const val MIX_ID = "mix"
        private const val ARTISTS_ID = "artists"
        private const val ALBUMS_ID = "albums"
        private const val GENRES_ID = "genres"
        private const val SHUFFLE_MIX_ID = "shuffle_mix"
        private const val NEWLY_ADDED_ID = "newly_added"
        private const val FAVORITES_ID = "favorites"
        private const val NON_FAVORITES_ID = "non_favorites"
        private const val NEGLECTED_GEMS_ID = "neglected_gems"
        private const val RECENTLY_PLAYED_ID = "recently_played"
        private const val DOWNLOADED_ID = "downloaded"
        private const val DOWNLOADS_MIX_ID = "downloads_mix"

        // Custom session commands
        private const val ACTION_TOGGLE_STAR = "com.zonik.app.TOGGLE_STAR"
        private const val ACTION_TOGGLE_DELETE = "com.zonik.app.TOGGLE_DELETE"
        private const val ACTION_PLAY_TRACKS = "com.zonik.app.PLAY_TRACKS"
        private const val ACTION_SET_EQ = "com.zonik.app.SET_EQ"
        private const val ACTION_GET_AUDIO_SESSION = "com.zonik.app.GET_AUDIO_SESSION"
        private const val ACTION_TOGGLE_SHUFFLE = "com.zonik.app.TOGGLE_SHUFFLE"
        private const val ACTION_START_RADIO = "com.zonik.app.START_RADIO"
        private const val EXTRA_TRACK_IDS = "track_ids"
        private const val EXTRA_START_INDEX = "start_index"
        private const val EXTRA_ENDLESS_MIX = "endless_mix"

        // Endless Shuffle Mix: fetch another batch once this few tracks are left.
        private const val ENDLESS_MIX_LOW_WATER = 10
        private const val ENDLESS_MIX_BATCH = 50
        private const val EXTRA_EQ_ENABLED = "eq_enabled"
        private const val EXTRA_EQ_PRESET = "eq_preset"
        private const val EXTRA_EQ_BAND_LEVELS = "eq_band_levels"

        // Prefixes for dynamic node IDs
        private const val ARTIST_PREFIX = "artist:"
        private const val ALBUM_PREFIX = "album:"
        private const val GENRE_PREFIX = "genre:"
        private const val PLAYLIST_PREFIX = "playlist:"
        private const val TRACK_PREFIX = TRACK_ID_PREFIX

        // Android Auto: play a whole playlist/album, in order or shuffled. The suffix is
        // the collection's own id ("playlist:<id>" or "album:<id>").
        private const val PLAY_ALL_PREFIX = "playall:"
        private const val SHUFFLE_ALL_PREFIX = "shuffleall:"
        // A track listed inside a playlist/album carries its collection after this
        // separator, so tapping it plays the collection from that track instead of
        // queueing the single song: "track:<id>|in|playlist:<pid>".
        private const val IN_COLLECTION = "|in|"

        // Content style extras keys (Media3 / Android Auto)
        private const val CONTENT_STYLE_BROWSABLE_HINT =
            "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val CONTENT_STYLE_PLAYABLE_HINT =
            "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val CONTENT_STYLE_SUPPORTED =
            "android.media.browse.CONTENT_STYLE_SUPPORTED"
        // Groups consecutive items under a header row ("A", "B", …) in Android Auto lists.
        private const val CONTENT_STYLE_GROUP_TITLE_HINT =
            "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        private const val CONTENT_STYLE_GRID_ITEM_HINT_VALUE = 2
        private const val CONTENT_STYLE_LIST_ITEM_HINT_VALUE = 1
    }

    override fun onCreate() {
        super.onCreate()

        com.zonik.app.data.DebugLog.d("MediaService", "onCreate — setting up ExoPlayer with OkHttpDataSource (clean client)")

        settingsScope.launch { settingsRepository.serverConfig.collect { cachedServerConfig = it } }
        settingsScope.launch { settingsRepository.wifiBitrate.collect { cachedWifiBitrate = it } }
        settingsScope.launch { settingsRepository.cellularBitrate.collect { cachedCellularBitrate = it } }

        // Use a clean OkHttpClient without auth interceptor — auth is baked into URLs
        val streamClient = okhttp3.OkHttpClient.Builder()
            .connectionPool(okhttp3.ConnectionPool(5, 30, java.util.concurrent.TimeUnit.SECONDS))
            .dns(cachingDns)
            .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS) // 30s for transcode queue backpressure
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                val url = request.url.toString()
                val rangeHeader = request.header("Range") ?: "none"
                com.zonik.app.data.DebugLog.d("MediaService", "ExoPlayer fetching: ${com.zonik.app.data.DebugLog.sanitizeUrl(url)} Range=$rangeHeader")
                val response = chain.proceed(request)
                val acceptRanges = response.header("Accept-Ranges") ?: "unknown"
                val contentRange = response.header("Content-Range")
                com.zonik.app.data.DebugLog.d("MediaService", "ExoPlayer response: ${response.code} ${response.header("Content-Type")} len=${response.header("Content-Length") ?: "chunked"} accept-ranges=$acceptRanges${if (contentRange != null) " range=$contentRange" else ""}")
                response
            }
            .build()
        val upstreamFactory = OkHttpDataSource.Factory(streamClient)
        val cacheKeyFactory = androidx.media3.datasource.cache.CacheKeyFactory { dataSpec ->
            cacheKeyForUri(dataSpec.uri) ?: dataSpec.key ?: dataSpec.uri.toString()
        }
        val dataSourceFactory = CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setCacheKeyFactory(cacheKeyFactory)
        cacheDataSourceFactory = dataSourceFactory

        // Wrap with offline-aware factory: check offline dir first, then streaming cache
        val offlineAwareFactory = androidx.media3.datasource.DataSource.Factory {
            object : androidx.media3.datasource.DataSource {
                private var activeSource: androidx.media3.datasource.DataSource? = null
                private var fileSource: androidx.media3.datasource.FileDataSource? = null
                private var cacheSource: androidx.media3.datasource.DataSource? = null

                override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
                    val trackId = dataSpec.uri.getQueryParameter("id")
                    if (trackId != null) {
                        val offlineFile = offlineCacheManager.getOfflineFile(trackId)
                        if (offlineFile != null) {
                            val fileDs = androidx.media3.datasource.FileDataSource()
                            val fileSpec = dataSpec.buildUpon()
                                .setUri(android.net.Uri.fromFile(offlineFile))
                                .build()
                            fileSource = fileDs
                            activeSource = fileDs
                            return fileDs.open(fileSpec)
                        }
                    }
                    val ds = dataSourceFactory.createDataSource()
                    cacheSource = ds
                    activeSource = ds
                    return ds.open(dataSpec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    return activeSource?.read(buffer, offset, length) ?: -1
                }

                override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
                    // No-op — individual sources handle their own listeners
                }

                override fun getUri(): android.net.Uri? = activeSource?.uri

                override fun close() {
                    activeSource?.close()
                    activeSource = null
                    fileSource = null
                    cacheSource = null
                }
            }
        }

        // Buffer config tuned for low-latency transcoding server
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000,   // min buffer: 15s (reduced from 30s — server now uses low-latency transcoding)
                120_000,  // max buffer: 2 min
                1_500,    // buffer for playback: 1.5s (faster start with server flush_packets)
                5_000     // buffer for playback after rebuffer: 5s (reduced — pre-cache now yields to playback)
            )
            .build()

        // Aggressive retry policy for network errors (tunnels, dead zones)
        val resilientErrorPolicy = object : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val error = loadErrorInfo.exception
                // Handle HTTP errors
                if (error is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                    // 416 Range Not Satisfiable — clear stale cache and retry from start
                    if (error.responseCode == 416 && loadErrorInfo.errorCount <= 3) {
                        val cacheKey = cacheKeyForUri(error.dataSpec.uri)
                        if (cacheKey != null) {
                            try { simpleCache.removeResource(cacheKey) } catch (_: Exception) {}
                        }
                        com.zonik.app.data.DebugLog.d("MediaService", "416 Range error — cleared cache for $cacheKey, retrying (attempt ${loadErrorInfo.errorCount})")
                        return 500L
                    }
                    // Give up on other 4xx (auth, not found)
                    if (error.responseCode in 400..499) return C.TIME_UNSET
                }
                // UnknownHostException — DNS failure (Tailscale flap, VPN drop). Cap low, floor delay high.
                if (error is java.net.UnknownHostException || error?.cause is java.net.UnknownHostException) {
                    if (loadErrorInfo.errorCount > 3) return C.TIME_UNSET
                    val delay = minOf(4_000L * loadErrorInfo.errorCount, 16_000L)
                    com.zonik.app.data.DebugLog.d("MediaService", "DNS failure — retry ${loadErrorInfo.errorCount}/3 in ${delay}ms")
                    return delay
                }
                // Retry IO errors with exponential backoff up to 16s, max 10 retries
                if (error is java.io.IOException && loadErrorInfo.errorCount <= 10) {
                    val delay = minOf(1000L * (1L shl (loadErrorInfo.errorCount - 1)), 16_000L)
                    com.zonik.app.data.DebugLog.d("MediaService", "Retry ${loadErrorInfo.errorCount}/10 in ${delay}ms: ${error.message}")
                    return delay
                }
                return C.TIME_UNSET
            }

            override fun getMinimumLoadableRetryCount(dataType: Int): Int = 10
        }

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(offlineAwareFactory)
                    .setLoadErrorHandlingPolicy(resilientErrorPolicy)
            )
            .setLoadControl(loadControl)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true // handleAudioFocus
            )
            .setHandleAudioBecomingNoisy(true)
            .build()

        currentAudioSessionId = player.audioSessionId
        com.zonik.app.data.DebugLog.d("MediaService", "Audio session ID: ${player.audioSessionId}")

        // Make the player visible to the scrobble helpers — needs main-thread reads.
        scrobblePlayer = player

        // Network connectivity callback for auto-resume after connection loss
        val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        networkAvailable = cm.activeNetwork != null
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                networkAvailable = true
                mainHandler.post {
                    val state = player.playbackState
                    val bufferingFor = if (state == androidx.media3.common.Player.STATE_BUFFERING && bufferingStartTimeMs > 0) {
                        System.currentTimeMillis() - bufferingStartTimeMs
                    } else 0L
                    val shouldResume = player.playerError != null
                        || (state == androidx.media3.common.Player.STATE_BUFFERING && bufferingFor > 10_000L)
                    com.zonik.app.data.DebugLog.d("MediaService", "Network available — state=$state error=${player.playerError != null} bufferingFor=${bufferingFor}ms resume=$shouldResume")
                    if (shouldResume) {
                        com.zonik.app.data.DebugLog.d("MediaService", "Auto-resuming after network reconnect")
                        retryBackoff.reset()
                        player.prepare()
                    }
                }
            }

            override fun onLost(network: android.net.Network) {
                networkAvailable = cm.activeNetwork != null
                com.zonik.app.data.DebugLog.d("MediaService", "Network lost (available=$networkAvailable)")
            }
        }
        connectivityManager = cm
        networkCallback = cb
        val networkRequest = android.net.NetworkRequest.Builder()
            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(networkRequest, cb)

        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                com.zonik.app.data.DebugLog.e("MediaService", "ExoPlayer error: ${error.errorCodeName} - ${error.message}")
                com.zonik.app.data.DebugLog.e("MediaService", "Cause: ${error.cause?.javaClass?.simpleName}: ${error.cause?.message}")
                error.cause?.cause?.let {
                    com.zonik.app.data.DebugLog.e("MediaService", "Root cause: ${it.javaClass.simpleName}: ${it.message}")
                }
                // Auto-retry on IO/network errors
                if (error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                    || error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                    || error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED) {
                    com.zonik.app.data.DebugLog.d("MediaService", "IO error at index=${player.currentMediaItemIndex} pos=${player.currentPosition}")
                    scheduleRetry(player)
                }
                // 416 Range Not Satisfiable — clear stale cache for this track and retry
                if (error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) {
                    val cause = error.cause
                    if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException && cause.responseCode == 416) {
                        val streamUri = player.currentMediaItem?.requestMetadata?.mediaUri
                            ?: player.currentMediaItem?.localConfiguration?.uri
                        val cacheKey = cacheKeyForUri(streamUri)
                        if (cacheKey != null) {
                            com.zonik.app.data.DebugLog.d("MediaService", "416 error — clearing cache for $cacheKey and retrying")
                            simpleCache.removeResource(cacheKey)
                        }
                        scheduleRetry(player)
                    }
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) retryBackoff.reset() else retryJob?.cancel()
                val why = when (reason) {
                    androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "asked for by ${lastController()}"
                    androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "another app took the sound"
                    androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "headphones or Bluetooth disconnected"
                    androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote"
                    androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "end of track"
                    androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "held back too long"
                    else -> "reason $reason"
                }
                com.zonik.app.data.DebugLog.d("MediaService", "${if (playWhenReady) "Play" else "Pause"}: $why, at ${player.currentPosition / 1000}s, output=${audioOutputs()}")
            }

            override fun onPlaybackSuppressionReasonChanged(reason: Int) {
                val why = when (reason) {
                    androidx.media3.common.Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "over"
                    androidx.media3.common.Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "another app has the sound for a moment"
                    else -> "reason $reason"
                }
                com.zonik.app.data.DebugLog.d("MediaService", "Playback held: $why")
            }

            override fun onPositionDiscontinuity(
                oldPosition: androidx.media3.common.Player.PositionInfo,
                newPosition: androidx.media3.common.Player.PositionInfo,
                reason: Int
            ) {
                // Skipping away from a track that failed: the next one may be on the phone.
                if (reason == androidx.media3.common.Player.DISCONTINUITY_REASON_SEEK
                    && oldPosition.mediaItemIndex != newPosition.mediaItemIndex
                    && player.playerError != null && player.playWhenReady) {
                    retryBackoff.reset()
                    player.prepare()
                }
            }

            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                // Update custom buttons for the new track
                // A preview isn't a library track: no star button, no now-playing.
                val trackId = mediaItem?.mediaId?.takeUnless { isPreviewId(it) }?.removePrefix(TRACK_PREFIX) ?: ""
                mediaLibrarySession?.setCustomLayout(buildCustomLayout(trackId))
                // Pre-cache upcoming tracks (skip during playlist setup)
                if (reason == androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                    || reason == androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                    preCacheUpcoming(player)
                }
                // New track is current — clear the "already scrobbled" flag and post now-playing.
                if (trackId.isNotEmpty() && trackId != scrobbledTrackId) {
                    scrobbledTrackId = null
                }
                postNowPlaying()
                maybeExtendEndlessMix(player)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    retryBackoff.reset()
                    startScrobblePoll()
                } else {
                    stopScrobblePoll()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val state = when (playbackState) {
                    androidx.media3.common.Player.STATE_IDLE -> "IDLE"
                    androidx.media3.common.Player.STATE_BUFFERING -> "BUFFERING"
                    androidx.media3.common.Player.STATE_READY -> "READY"
                    androidx.media3.common.Player.STATE_ENDED -> "ENDED"
                    else -> "UNKNOWN"
                }
                com.zonik.app.data.DebugLog.d("MediaService", "ExoPlayer state: $state")
                val nowBuffering = playbackState == androidx.media3.common.Player.STATE_BUFFERING
                if (nowBuffering && !isPlayerBuffering) {
                    bufferingStartTimeMs = System.currentTimeMillis()
                } else if (!nowBuffering) {
                    bufferingStartTimeMs = 0L
                }
                isPlayerBuffering = nowBuffering
                // Cancel pre-caching when player is buffering to free bandwidth
                if (isPlayerBuffering) {
                    preCacheJob?.cancel()
                }
            }
        })

        val callback = BrowseTreeCallback()

        val sessionActivityIntent = android.content.Intent(this, com.zonik.app.MainActivity::class.java).apply {
            putExtra("SHOW_NOW_PLAYING", true)
        }
        val pendingIntent = android.app.PendingIntent.getActivity(
            this, 0, sessionActivityIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )

        // Pre-populate starred and marked-for-deletion track IDs from DB
        // On TV, defer to background to speed up startup (only needed for Android Auto custom buttons)
        val isTv = packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
            || packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEVISION)
        if (isTv) {
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                database.trackDao().getStarred().forEach { starredTrackIds.add(it.id) }
                database.trackDao().getMarkedForDeletionIds().forEach { markedForDeletionIds.add(it) }
                com.zonik.app.data.DebugLog.d("MediaService", "Loaded ${starredTrackIds.size} starred, ${markedForDeletionIds.size} marked for deletion (deferred)")
            }
        } else {
            runBlocking {
                database.trackDao().getStarred().forEach { starredTrackIds.add(it.id) }
                database.trackDao().getMarkedForDeletionIds().forEach { markedForDeletionIds.add(it) }
            }
            com.zonik.app.data.DebugLog.d("MediaService", "Loaded ${starredTrackIds.size} starred, ${markedForDeletionIds.size} marked for deletion")
        }

        // Restore equalizer settings
        try {
            val eqEnabled = runBlocking { settingsRepository.eqEnabled.first() }
            val eqPreset = runBlocking { settingsRepository.eqPreset.first() }
            val eqBandLevels = runBlocking { settingsRepository.eqBandLevels.first() }
            applyEqualizer(player.audioSessionId, eqEnabled, eqPreset, eqBandLevels)
        } catch (e: Exception) {
            com.zonik.app.data.DebugLog.w("MediaService", "EQ init failed: ${e.message}")
        }

        mediaLibrarySession = MediaLibrarySession.Builder(this, player, callback)
            .setSessionActivity(pendingIntent)
            .setSessionExtras(Bundle().apply {
                putInt("audio_session_id", player.audioSessionId)
            })
            .build()

        loadSavedQueue()
    }

    /**
     * Try again after a network error, waiting longer each time. Not while paused (the saved
     * queue loads paused at startup; pressing play prepares the player again) and not without a
     * network (its return resumes playback). After about ten minutes it pauses.
     */
    private fun scheduleRetry(player: androidx.media3.common.Player) {
        retryJob?.cancel()
        if (!player.playWhenReady || !networkAvailable) {
            com.zonik.app.data.DebugLog.d("MediaService", "Not retrying now: playWhenReady=${player.playWhenReady} network=$networkAvailable")
            return
        }
        val waitMs = retryBackoff.nextDelayMs(android.os.SystemClock.elapsedRealtime())
        if (waitMs == null) {
            com.zonik.app.data.DebugLog.w("MediaService", "Giving up on retries; pausing")
            player.pause()
            return
        }
        com.zonik.app.data.DebugLog.d("MediaService", "Retrying in ${waitMs}ms")
        retryJob = scrobbleMainScope.launch {
            kotlinx.coroutines.delay(waitMs)
            if (player.playerError != null && player.playWhenReady) player.prepare()
        }
    }

    /** Runs a star or delete-mark change off the main thread, where a slow or missing server
     *  froze the app and the car screen, then redraws the buttons if it was saved. */
    private fun toggleOnServer(
        session: MediaSession,
        trackId: String,
        ids: MutableSet<String>,
        what: String,
        change: suspend (wasOn: Boolean) -> Boolean
    ): ListenableFuture<SessionResult> {
        val future = SettableFuture.create<SessionResult>()
        val wasOn = trackId in ids
        scrobbleMainScope.launch {
            val saved = try {
                withContext(Dispatchers.IO) { change(wasOn) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                com.zonik.app.data.DebugLog.e("MediaService", "$what toggle failed", e)
                false
            }
            if (saved) {
                if (wasOn) ids.remove(trackId) else ids.add(trackId)
                com.zonik.app.data.DebugLog.d("MediaService", "$what toggled for $trackId: ${!wasOn}")
                // The track may have changed while the server answered.
                resolveCurrentTrackId(session)?.let { session.setCustomLayout(buildCustomLayout(it)) }
            }
            future.set(SessionResult(if (saved) SessionResult.RESULT_SUCCESS else SessionResult.RESULT_ERROR_IO))
        }.invokeOnCompletion {
            if (!future.isDone) future.set(SessionResult(SessionResult.RESULT_INFO_SKIPPED))
        }
        return future
    }

    /**
     * Put the last saved queue into the player, paused, as soon as the service starts.
     *
     * Android Auto asks for playback resumption only when it sends play to an empty player,
     * and it does not always do that: the phone log from 2026-12-14 shows the car reconnecting
     * at 18:02, two minutes after a Shuffle mix was saved, with no resumption request, so the
     * car showed nothing and the mix had to be started again. With the queue already loaded,
     * the car shows the last track and its play button continues from where it stopped.
     * Skipped on TV, where the phone-side restore is skipped too (the user just shuffles).
     */
    private fun loadSavedQueue() {
        if (isTvDevice()) return
        browseScope.launch {
            val saved = try {
                resumptionItems(shuffleFallback = false)
            } catch (e: Exception) {
                com.zonik.app.data.DebugLog.w("MediaService", "Loading saved queue failed: ${e.message}")
                null
            } ?: return@launch
            withContext(Dispatchers.Main) {
                val player = mediaLibrarySession?.player ?: return@withContext
                // Something else (the car, the phone app) may have started a queue meanwhile.
                if (player.mediaItemCount > 0) return@withContext
                player.setMediaItems(saved.mediaItems, saved.startIndex, saved.startPositionMs)
                player.prepare()
                com.zonik.app.data.DebugLog.d("MediaService", "Loaded saved queue, paused: ${saved.mediaItems.size} tracks, index=${saved.startIndex}")
            }
        }
    }

    /** The app whose play or pause is being handled: this one, Android's controls, a car, a watch. */
    private fun lastController(): String =
        mediaLibrarySession?.controllerForCurrentRequest?.packageName ?: "this app"

    /** Where the sound goes, by kind of device only (no names), for the log. */
    private fun audioOutputs(): String = try {
        getSystemService(android.media.AudioManager::class.java)
            .getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
            .mapNotNull {
                when (it.type) {
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER -> "bluetooth"
                    android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired"
                    android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
                    else -> null
                }
            }.distinct().joinToString("+")
    } catch (_: Exception) { "unknown" }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaLibrarySession?.player
        savePlaybackState(player)
        // Swiping the task away is not a stop command, and TV is no different from the phone:
        // a mediaPlayback foreground service is exactly the component meant to outlive its
        // activity. Only an idle session gets torn down.
        //
        // playWhenReady alone is not "still playing" — ExoPlayer leaves it true when the queue
        // runs out, so a finished album would look active and keep the service alive forever.
        // isPlaying is the opposite mistake: it goes false during a mid-track rebuffer, which
        // would kill the music on a network hiccup.
        val stillPlaying = player != null
            && player.playWhenReady
            && player.mediaItemCount > 0
            && player.playbackState != androidx.media3.common.Player.STATE_ENDED
            && player.playbackState != androidx.media3.common.Player.STATE_IDLE
        if (!stillPlaying) {
            player?.stop()
            stopSelf()
        }
    }

    override fun onDestroy() {
        savePlaybackState(mediaLibrarySession?.player)
        stopScrobblePoll()
        settingsScope.cancel()
        browseScope.cancel()
        scrobbleMainScope.cancel()
        scrobbleIoScope.cancel()
        scrobblePlayer = null
        // Unregister network callback
        networkCallback?.let { cb ->
            try { connectivityManager?.unregisterNetworkCallback(cb) } catch (_: Exception) {}
        }
        networkCallback = null
        preCacheJob?.cancel()
        preCacheScope.cancel()
        equalizer?.release()
        equalizer = null
        mediaLibrarySession?.run {
            player.release()
            release()
        }
        mediaLibrarySession = null
        super.onDestroy()
    }

    private fun startScrobblePoll() {
        if (scrobblePollJob?.isActive == true) return
        scrobblePollJob = scrobbleMainScope.launch {
            while (true) {
                kotlinx.coroutines.delay(5_000L)
                checkScrobbleThreshold()
            }
        }
    }

    private fun stopScrobblePoll() {
        scrobblePollJob?.cancel()
        scrobblePollJob = null
    }

    // Reads player state on the main thread; fires the server scrobble on IO.
    private fun checkScrobbleThreshold() {
        val player = scrobblePlayer ?: return
        val mediaId = player.currentMediaItem?.mediaId ?: return
        if (isPreviewId(mediaId)) return
        val trackId = mediaId.removePrefix(TRACK_PREFIX)
        if (trackId.isEmpty() || trackId == scrobbledTrackId) return
        val duration = player.duration
        val position = player.currentPosition
        if (duration <= 0 || position <= duration / 2) return
        scrobbledTrackId = trackId
        val capturedTime = System.currentTimeMillis()
        scrobbleIoScope.launch {
            flushPendingScrobbles()
            try {
                libraryRepository.scrobble(trackId, capturedTime)
                com.zonik.app.data.DebugLog.d("MediaService", "Scrobbled: $trackId")
            } catch (e: Exception) {
                pendingScrobbles.add(trackId to capturedTime)
                com.zonik.app.data.DebugLog.w("MediaService", "Scrobble queued offline: ${e.message}")
            }
        }
    }

    private fun postNowPlaying() {
        val player = scrobblePlayer ?: return
        val mediaId = player.currentMediaItem?.mediaId ?: return
        if (isPreviewId(mediaId)) return
        val trackId = mediaId.removePrefix(TRACK_PREFIX)
        if (trackId.isEmpty() || trackId == nowPlayingPostedFor) return
        nowPlayingPostedFor = trackId
        scrobbleIoScope.launch {
            flushPendingScrobbles()
            try {
                libraryRepository.scrobbleNowPlaying(trackId)
            } catch (_: Exception) { }
        }
    }

    private suspend fun flushPendingScrobbles() {
        while (pendingScrobbles.isNotEmpty()) {
            val entry = pendingScrobbles.peek() ?: break
            try {
                libraryRepository.scrobble(entry.first, entry.second)
                pendingScrobbles.poll()
            } catch (_: Exception) {
                return
            }
        }
    }

    private fun savePlaybackState(player: androidx.media3.common.Player?) {
        if (player == null || player.mediaItemCount == 0) return
        try {
            // Previews are transient stand-ins, not tracks — leave them out and
            // shift the saved index past any that came before the current item.
            val ids = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
            val trackIds = ids.filterNot { isPreviewId(it) }.map { it.removePrefix(TRACK_PREFIX) }
            if (trackIds.isEmpty()) return
            val current = player.currentMediaItemIndex
            val index = (current - ids.take(current.coerceAtLeast(0)).count { isPreviewId(it) })
                .coerceIn(0, trackIds.lastIndex)
            val position = player.currentPosition.coerceAtLeast(0L)
            val endlessMix = isEndlessMix(player.currentMediaItem)
            runBlocking {
                settingsRepository.savePlaybackState(trackIds, index, position, endlessMix)
            }
            com.zonik.app.data.DebugLog.d("MediaService", "Saved playback state: ${trackIds.size} tracks, index=$index, pos=${position}ms")
        } catch (e: Exception) {
            com.zonik.app.data.DebugLog.w("MediaService", "Failed to save playback state: ${e.message}")
        }
    }

    // -- Helpers --

    private fun getServerUrl(): String? {
        return runBlocking {
            settingsRepository.serverConfig.firstOrNull()?.url?.trimEnd('/')
        }
    }

    private fun coverArtUri(coverArtId: String?): Uri? {
        if (coverArtId == null) return null
        // Use ContentProvider URI so Android Auto and other external processes
        // can fetch artwork without needing cleartext HTTP access
        return com.zonik.app.data.CoverArtProvider.buildUri(coverArtId)
    }

    private fun cacheKeyForUri(uri: Uri?): String? {
        val id = uri?.getQueryParameter("id") ?: return null
        val maxBitRate = uri.getQueryParameter("maxBitRate")
        return "${id}_${maxBitRate ?: "raw"}"
    }

    private fun buildStreamUrlForTrack(trackId: String): String {
        val config = cachedServerConfig ?: runBlocking { settingsRepository.serverConfig.first() }
            ?: return "http://localhost/rest/stream.view?id=$trackId"
        // Apply smart bitrate based on network type. isUnmeteredNetwork() counts Ethernet and
        // anything the system marks unmetered — a wired Google TV reports no WIFI transport and
        // used to get the cellular bitrate on a gigabit link.
        val bitrate = if (isUnmeteredNetwork()) {
            cachedWifiBitrate ?: runBlocking { settingsRepository.wifiBitrate.first() }
        } else {
            cachedCellularBitrate ?: runBlocking { settingsRepository.cellularBitrate.first() }
        }
        val bitrateParam = if (bitrate > 0) "&maxBitRate=$bitrate" else ""
        return com.zonik.core.auth.SubsonicAuth.appendTo(
            "${config.url.trimEnd('/')}/rest/stream.view?id=$trackId${bitrateParam}&estimateContentLength=true",
            config, "ZonikApp"
        )
    }

    private fun buildAuthenticatedUrl(baseUrl: String): String {
        val config = runBlocking {
            settingsRepository.serverConfig.first()
        } ?: return baseUrl
        return com.zonik.core.auth.SubsonicAuth.appendTo(baseUrl, config, "ZonikApp")
    }

    private fun applyEqualizer(audioSessionId: Int, enabled: Boolean, preset: Int, bandLevelsStr: String?) {
        // Skip if settings unchanged
        if (enabled == lastEqEnabled && preset == lastEqPreset && bandLevelsStr == lastEqBandLevels && equalizer != null) return
        lastEqEnabled = enabled
        lastEqPreset = preset
        lastEqBandLevels = bandLevelsStr
        try {
            if (equalizer == null) {
                equalizer = android.media.audiofx.Equalizer(0, audioSessionId)
            }
            val eq = equalizer ?: return
            if (!enabled) {
                eq.enabled = false
                return
            }
            if (bandLevelsStr != null) {
                // Custom band levels
                val levels = bandLevelsStr.split(",").mapNotNull { it.toShortOrNull() }
                for (i in levels.indices) {
                    if (i < eq.numberOfBands) {
                        eq.setBandLevel(i.toShort(), levels[i])
                    }
                }
            } else if (preset >= 0 && preset < eq.numberOfPresets) {
                eq.usePreset(preset.toShort())
            }
            eq.enabled = true
            com.zonik.app.data.DebugLog.d("MediaService", "EQ applied: enabled=$enabled preset=$preset custom=${bandLevelsStr != null}")
        } catch (e: Exception) {
            com.zonik.app.data.DebugLog.w("MediaService", "EQ failed: ${e.message}")
        }
    }

    private fun gridExtras(): Bundle = Bundle().apply {
        putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_GRID_ITEM_HINT_VALUE)
        putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
    }

    private fun listExtras(): Bundle = Bundle().apply {
        putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
        putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
    }

    /** Artwork for a bundled drawable, which Android Auto loads straight from our resources. */
    private fun iconUri(resId: Int): Uri = Uri.parse("android.resource://$packageName/$resId")

    /** Header a sorted list is grouped under: the first letter, or "#" for anything else. */
    private fun groupLetter(name: String): String {
        val c = name.trim().removePrefix("The ").removePrefix("the ").firstOrNull()?.uppercaseChar() ?: return "#"
        return if (c in 'A'..'Z') c.toString() else "#"
    }

    private fun withGroup(item: MediaItem, group: String): MediaItem {
        val extras = Bundle(item.mediaMetadata.extras ?: Bundle.EMPTY)
        extras.putString(CONTENT_STYLE_GROUP_TITLE_HINT, group)
        return item.buildUpon()
            .setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build())
            .build()
    }

    /** Sorts by name (ignoring a leading "The") and tags each item with its A–Z header. */
    private fun <T> alphabetised(items: List<T>, name: (T) -> String, toItem: (T) -> MediaItem): List<MediaItem> =
        items
            .sortedBy { name(it).trim().removePrefix("The ").removePrefix("the ").lowercase() }
            .map { withGroup(toItem(it), groupLetter(name(it))) }

    private fun buildBrowsableItem(
        id: String,
        title: String,
        subtitle: String? = null,
        artworkUri: Uri? = null,
        extras: Bundle? = null
    ): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
        if (subtitle != null) metadata.setSubtitle(subtitle)
        if (artworkUri != null) metadata.setArtworkUri(artworkUri)
        if (extras != null) metadata.setExtras(extras)
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(metadata.build())
            .build()
    }

    private fun buildPlayableItem(
        id: String,
        title: String,
        artist: String? = null,
        album: String? = null,
        subtitle: String? = null,
        artworkUri: Uri? = null,
        trackNumber: Int? = null
    ): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        if (artist != null) metadata.setArtist(artist)
        if (album != null) metadata.setAlbumTitle(album)
        if (subtitle != null) metadata.setSubtitle(subtitle)
        if (artworkUri != null) metadata.setArtworkUri(artworkUri)
        if (trackNumber != null) metadata.setTrackNumber(trackNumber)
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(metadata.build())
            .build()
    }

    private fun buildStarButton(isStarred: Boolean): CommandButton {
        val icon = if (isStarred) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
        val iconRes = if (isStarred) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline
        return CommandButton.Builder(icon)
            .setDisplayName(if (isStarred) "Unstar" else "Star")
            .setIconResId(iconRes)
            .setSessionCommand(toggleStarCommand)
            .setEnabled(true)
            .build()
    }

    private fun buildDeleteButton(isMarked: Boolean): CommandButton {
        val iconRes = if (isMarked) R.drawable.ic_delete_filled else R.drawable.ic_delete_outline
        return CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setDisplayName(if (isMarked) "Unmark" else "Mark for Deletion")
            .setIconResId(iconRes)
            .setSessionCommand(toggleDeleteCommand)
            .setEnabled(true)
            .build()
    }

    private fun buildShuffleButton(isShuffled: Boolean): CommandButton {
        return CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setDisplayName(if (isShuffled) "Shuffle On" else "Shuffle Off")
            .setIconResId(R.drawable.ic_shuffle)
            .setSessionCommand(toggleShuffleCommand)
            .setEnabled(true)
            .build()
    }

    private fun buildRadioButton(): CommandButton {
        return CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setDisplayName("Start Radio")
            .setIconResId(R.drawable.ic_radio)
            .setSessionCommand(startRadioCommand)
            .setEnabled(true)
            .build()
    }

    private fun buildCustomLayout(trackId: String): List<CommandButton> {
        val isStarred = trackId.isNotBlank() && trackId in starredTrackIds
        val isMarked = trackId.isNotBlank() && trackId in markedForDeletionIds
        val isShuffled = mediaLibrarySession?.player?.shuffleModeEnabled ?: false
        return listOf(buildStarButton(isStarred), buildDeleteButton(isMarked), buildShuffleButton(isShuffled), buildRadioButton())
    }

    /**
     * Builds a fully-resolved MediaItem for a Track with stream URL, artwork, and metadata.
     * Used by onAddMediaItems when resolving browse-tree or mix items for playback.
     */
    private fun buildFullMediaItem(track: Track): MediaItem {
        val streamUrl = buildStreamUrlForTrack(track.id)
        val artUri = coverArtUri(track.coverArt)
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(streamUrl)
            .setRequestMetadata(
                MediaItem.RequestMetadata.Builder()
                    .setMediaUri(Uri.parse(streamUrl))
                    .build()
            )
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .setAlbumTitle(track.album)
                    .setArtworkUri(artUri)
                    .setTrackNumber(track.track)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build()
            )
            .build()
    }

    /**
     * Positional stand-in for a track ID with no local row. Sync is manual, so the DB lags the
     * server; dropping the item instead would slide every later index — and the requested start
     * index with it. It still plays: the stream URL only needs the ID.
     *
     * The display fields come from the caller when it has them (PLAY_TRACKS ships them beside
     * the ids). Everything outside this process — notification, lock screen, Android Auto, Wear,
     * the TV system transport — renders the session's metadata, so leaving them empty would show
     * a nameless entry rather than merely a locally-unknown one.
     */
    private fun buildFallbackMediaItem(
        trackId: String,
        title: String? = null,
        artist: String? = null,
        album: String? = null,
        coverArt: String? = null,
    ): MediaItem {
        val streamUrl = buildStreamUrlForTrack(trackId)
        return MediaItem.Builder()
            .setMediaId(trackId)
            .setUri(streamUrl)
            .setRequestMetadata(
                MediaItem.RequestMetadata.Builder()
                    .setMediaUri(Uri.parse(streamUrl))
                    .build()
            )
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title?.takeIf { it.isNotBlank() } ?: "Unknown track")
                    .setArtist(artist?.takeIf { it.isNotBlank() })
                    .setAlbumTitle(album?.takeIf { it.isNotBlank() })
                    .setArtworkUri(coverArt?.takeIf { it.isNotBlank() }?.let { coverArtUri(it) })
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build()
            )
            .build()
    }

    private fun albumToMediaItem(album: Album): MediaItem =
        buildBrowsableItem(
            id = "$ALBUM_PREFIX${album.id}",
            title = album.name,
            subtitle = album.artist,
            artworkUri = coverArtUri(album.coverArt),
            extras = gridExtras()
        )

    private fun artistToMediaItem(artist: Artist): MediaItem =
        buildBrowsableItem(
            id = "$ARTIST_PREFIX${artist.id}",
            title = artist.name,
            subtitle = "${artist.albumCount} albums",
            artworkUri = coverArtUri(artist.coverArt)
        )

    // One tap plays a shuffle of the genre. It used to open a folder of 50 random tracks
    // that reshuffled on every visit, so the list moved under your finger.
    private fun genreToMediaItem(genre: Genre): MediaItem =
        buildPlayableItem(
            id = "$GENRE_PREFIX${genre.name}",
            title = genre.name,
            subtitle = "Shuffle · ${genre.songCount} songs"
        )

    private fun playlistToMediaItem(playlist: Playlist): MediaItem =
        withPlayable(
            buildBrowsableItem(
                id = "$PLAYLIST_PREFIX${playlist.id}",
                title = playlist.name,
                subtitle = "${playlist.songCount} songs",
                artworkUri = coverArtUri(playlist.coverArt)
            )
        )

    /** Browsable and playable at once: Android Auto then offers a play action on the row
     *  itself, and playing it queues the whole collection. */
    private fun withPlayable(item: MediaItem): MediaItem =
        item.buildUpon()
            .setMediaMetadata(item.mediaMetadata.buildUpon().setIsPlayable(true).build())
            .build()

    /** "Play all" and "Shuffle" rows shown at the top of a playlist or album. */
    private fun collectionActions(collectionId: String, count: Int): List<MediaItem> = listOf(
        buildPlayableItem(
            id = "$PLAY_ALL_PREFIX$collectionId", title = "Play all",
            subtitle = "$count songs in order", artworkUri = iconUri(R.drawable.ic_auto_playlists)
        ),
        buildPlayableItem(
            id = "$SHUFFLE_ALL_PREFIX$collectionId", title = "Shuffle",
            subtitle = "$count songs shuffled", artworkUri = iconUri(R.drawable.ic_auto_shuffle)
        ),
    )

    /** A track row inside a collection: tapping it plays the collection from this track. */
    private fun trackInCollection(track: Track, collectionId: String): MediaItem {
        val item = trackToMediaItem(track)
        return item.buildUpon().setMediaId("${item.mediaId}$IN_COLLECTION$collectionId").build()
    }

    private fun collectionTracks(collectionId: String): List<Track> = runBlocking {
        when {
            collectionId.startsWith(PLAYLIST_PREFIX) ->
                libraryRepository.getPlaylistTracks(collectionId.removePrefix(PLAYLIST_PREFIX))
            collectionId.startsWith(ALBUM_PREFIX) ->
                libraryRepository.getAlbumDetail(collectionId.removePrefix(ALBUM_PREFIX)).second
            else -> emptyList()
        }
    }

    private fun isCollectionPlay(id: String): Boolean =
        id.startsWith(PLAY_ALL_PREFIX) || id.startsWith(SHUFFLE_ALL_PREFIX) || id.contains(IN_COLLECTION) ||
            id.startsWith(PLAYLIST_PREFIX)

    /** Expand a collection play request into the queue and the index to start at. */
    private fun resolveCollectionPlay(id: String): Pair<List<MediaItem>, Int> {
        return when {
            id.contains(IN_COLLECTION) -> {
                val (trackPart, collectionId) = id.split(IN_COLLECTION, limit = 2)
                val trackId = trackPart.removePrefix(TRACK_PREFIX)
                val tracks = collectionTracks(collectionId)
                val start = tracks.indexOfFirst { it.id == trackId }.coerceAtLeast(0)
                if (collectionId.startsWith(PLAYLIST_PREFIX) && tracks.isNotEmpty()) {
                    // Playlists shuffle by default: the tapped track, then the rest shuffled.
                    val rest = tracks.filterIndexed { i, _ -> i != start }.shuffled()
                    (listOf(tracks[start]) + rest).map { buildFullMediaItem(it) } to 0
                } else tracks.map { buildFullMediaItem(it) } to start
            }
            id.startsWith(SHUFFLE_ALL_PREFIX) ->
                collectionTracks(id.removePrefix(SHUFFLE_ALL_PREFIX)).shuffled().map { buildFullMediaItem(it) } to 0
            id.startsWith(PLAY_ALL_PREFIX) ->
                collectionTracks(id.removePrefix(PLAY_ALL_PREFIX)).map { buildFullMediaItem(it) } to 0
            // The playlist row itself: shuffled by default ("Play all" plays it in order).
            else -> collectionTracks(id).shuffled().map { buildFullMediaItem(it) } to 0
        }
    }

    private fun trackToMediaItem(track: Track): MediaItem =
        buildPlayableItem(
            id = "$TRACK_PREFIX${track.id}",
            title = track.title,
            artist = track.artist,
            album = track.album,
            artworkUri = coverArtUri(track.coverArt),
            trackNumber = track.track
        )

    /** Tags items as belonging to an endless Shuffle Mix. The tag lives on the items rather
     *  than in a service flag, so any other queue replacing the mix ends it automatically. */
    private fun asEndlessMix(items: List<MediaItem>): List<MediaItem> = items.map { item ->
        val extras = Bundle(item.mediaMetadata.extras ?: Bundle.EMPTY)
        extras.putBoolean(EXTRA_ENDLESS_MIX, true)
        item.buildUpon()
            .setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build())
            .build()
    }

    private fun isEndlessMix(item: MediaItem?): Boolean =
        item?.mediaMetadata?.extras?.getBoolean(EXTRA_ENDLESS_MIX) == true

    /** When an endless Shuffle Mix is down to its last few tracks, append another batch of
     *  random songs, leaving out anything already in the queue. Called on the main thread. */
    private fun maybeExtendEndlessMix(player: androidx.media3.common.Player) {
        if (!isEndlessMix(player.currentMediaItem)) return
        val remaining = player.mediaItemCount - player.currentMediaItemIndex - 1
        if (remaining > ENDLESS_MIX_LOW_WATER) return
        if (endlessMixJob?.isActive == true) return
        val queued = (0 until player.mediaItemCount).mapTo(HashSet()) { player.getMediaItemAt(it).mediaId }
        endlessMixJob = scrobbleMainScope.launch {
            val items = withContext(Dispatchers.IO) {
                libraryRepository.getRandomSongs(count = ENDLESS_MIX_BATCH)
                    .filter { it.id !in queued }
                    .map { buildFullMediaItem(it) }
            }
            // A different queue may have replaced the mix while we were fetching.
            if (items.isEmpty() || !isEndlessMix(player.currentMediaItem)) return@launch
            player.addMediaItems(asEndlessMix(items))
            com.zonik.app.data.DebugLog.d("MediaService", "Endless mix: appended ${items.size} tracks (${player.mediaItemCount} queued)")
        }
    }

    /** The saved queue (or a fresh Shuffle mix when none) for [BrowseTreeCallback.onPlaybackResumption]. */
    private suspend fun resumptionItems(shuffleFallback: Boolean = true): MediaSession.MediaItemsWithStartPosition? {
        val savedTrackIds = settingsRepository.lastQueueTrackIds.first()
        val savedIndex = settingsRepository.lastQueueIndex.first()
        val savedPosition = settingsRepository.lastQueuePositionMs.first()
        val savedEndlessMix = settingsRepository.lastQueueEndlessMix.first()

        if (savedTrackIds.isNotEmpty()) {
            // Padded so the resumed timeline keeps one slot per saved id — the saved
            // index was recorded against that list, and dropping a track the DB no
            // longer has would resume on the wrong song.
            val resolved = libraryRepository.getTracksByIdsPadded(savedTrackIds)
            if (resolved.any { it != null }) {
                val startIndex = savedIndex.coerceIn(0, resolved.size - 1)
                com.zonik.app.data.DebugLog.d("MediaService", "Resuming: ${resolved.size} tracks, index=$startIndex, position=${savedPosition}ms, mix=$savedEndlessMix")
                val items = resolved.mapIndexed { i, track ->
                    track?.let { buildFullMediaItem(it) } ?: buildFallbackMediaItem(savedTrackIds[i])
                }
                return MediaSession.MediaItemsWithStartPosition(
                    if (savedEndlessMix) asEndlessMix(items) else items, startIndex, savedPosition
                )
            }
        }

        if (!shuffleFallback) return null
        com.zonik.app.data.DebugLog.d("MediaService", "No saved queue — falling back to shuffle")
        val tracks = libraryRepository.getRandomSongs(count = 100)
        return MediaSession.MediaItemsWithStartPosition(
            asEndlessMix(tracks.map { buildFullMediaItem(it) }), 0, 0L
        )
    }

    // -- Callback --

    private inner class BrowseTreeCallback : MediaLibrarySession.Callback {

        /**
         * Playback resumption: when Android Auto starts and wants to resume music.
         * Restores the last queue, track, and position. Falls back to shuffle if no saved state.
         *
         * Runs off the main thread and answers through the future. It used to do all of this
         * inside runBlocking on the main thread, including the network call for the shuffle
         * fallback, so a slow or unreachable server as the car connected froze the session
         * and Android Auto showed nothing playing. A resumed Shuffle mix keeps its mark, so it
         * goes on topping itself up instead of stopping at the end of the saved tracks.
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            com.zonik.app.data.DebugLog.d("MediaService", "Playback resumption requested by ${controller.packageName}")
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            browseScope.launch {
                future.set(
                    try {
                        resumptionItems() ?: MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L)
                    } catch (e: Exception) {
                        com.zonik.app.data.DebugLog.w("MediaService", "Playback resumption failed: ${e.message}")
                        MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L)
                    }
                )
            }
            return future
        }

        /**
         * Handle setMediaItems calls — intercept Mix items from Android Auto.
         * Android Auto uses playFromMediaId() which maps to onSetMediaItems with INDEX_UNSET.
         * We must resolve the tracks AND set startIndex=0 explicitly.
         */
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            // A playlist/album (or a track inside one) played from Android Auto: queue the
            // whole collection, starting at the tapped track.
            if (mediaItems.size == 1 && isCollectionPlay(mediaItems[0].mediaId)) {
                val id = mediaItems[0].mediaId
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                browseScope.launch {
                    try {
                        val (items, start) = resolveCollectionPlay(id)
                        com.zonik.app.data.DebugLog.d("MediaService", "onSetMediaItems: collection $id -> ${items.size} items from $start")
                        future.set(MediaSession.MediaItemsWithStartPosition(items, start, 0L))
                    } catch (e: Exception) {
                        com.zonik.app.data.DebugLog.w("MediaService", "Collection $id failed: ${e.message}")
                        future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                    }
                }
                return future
            }

            // Mixes (Shuffle, Favorites, a genre, …) arrive as a single id and need the server
            // or the DB to expand, so that happens off the main thread.
            if (mediaItems.size == 1 && isMixId(mediaItems[0].mediaId)) {
                val id = mediaItems[0].mediaId
                com.zonik.app.data.DebugLog.d("MediaService", "onSetMediaItems: resolving mix $id")
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                browseScope.launch {
                    try {
                        val built = (resolveMixTracks(id) ?: emptyList()).map { buildFullMediaItem(it) }
                        val resolved = if (id == SHUFFLE_MIX_ID) asEndlessMix(built) else built
                        future.set(MediaSession.MediaItemsWithStartPosition(resolved, 0, 0L))
                    } catch (e: Exception) {
                        com.zonik.app.data.DebugLog.w("MediaService", "Mix $id failed: ${e.message}")
                        future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                    }
                }
                return future
            }

            // "Play <something> on Zonik": Media3 hands playFromSearch over as a single
            // item that carries nothing but the spoken query.
            voiceQuery(mediaItems)?.let { query ->
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                browseScope.launch {
                    val items = try { voicePlayItems(query) } catch (e: Exception) {
                        com.zonik.app.data.DebugLog.w("MediaService", "Voice search failed: ${e.message}")
                        emptyList()
                    }
                    future.set(MediaSession.MediaItemsWithStartPosition(items, 0, 0L))
                }
                return future
            }

            // "Get: <song>" from Auto search: start the download, play the preview.
            if (mediaItems.size == 1 && mediaItems[0].mediaId.startsWith(GET_ID_PREFIX)) {
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                browseScope.launch {
                    val items = try { listOfNotNull(startCatalogGet(mediaItems[0])) } catch (e: Exception) {
                        com.zonik.app.data.DebugLog.w("MediaService", "Auto get failed: ${e.message}")
                        emptyList()
                    }
                    future.set(MediaSession.MediaItemsWithStartPosition(items, 0, 0L))
                }
                return future
            }

            // Resolve ALL items here to avoid per-item onAddMediaItems IPC reordering.
            // Reconstruct URIs from requestMetadata.mediaUri (survives IPC).
            val resolved = mediaItems.map { item ->
                val uri = item.requestMetadata.mediaUri ?: item.localConfiguration?.uri
                if (uri != null) {
                    item.buildUpon().setUri(uri).build()
                } else {
                    val rawId = item.mediaId
                    val trackId = if (rawId.startsWith(TRACK_PREFIX)) rawId.removePrefix(TRACK_PREFIX) else rawId
                    val track = runBlocking { database.trackDao().getById(trackId)?.toDomain() }
                    if (track != null) {
                        buildFullMediaItem(track)
                    } else {
                        // Rebuild rather than buildUpon: a browse-tree item's mediaId is
                        // "track:<id>", and that prefix must not reach the timeline — the queue
                        // mirror and the persisted queue both read mediaIds back as track ids.
                        buildFallbackMediaItem(
                            trackId,
                            title = item.mediaMetadata.title?.toString(),
                            artist = item.mediaMetadata.artist?.toString(),
                            album = item.mediaMetadata.albumTitle?.toString(),
                        )
                    }
                }
            }
            val actualStart = if (startIndex >= 0 && startIndex < resolved.size) startIndex else 0
            com.zonik.app.data.DebugLog.d("MediaService", "onSetMediaItems: resolved ${resolved.size} items, startIndex=$actualStart")
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(resolved, actualStart, startPositionMs.coerceAtLeast(0L))
            )
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            if (mediaItems.size == 1 && isCollectionPlay(mediaItems[0].mediaId)) {
                val id = mediaItems[0].mediaId
                val future = SettableFuture.create<MutableList<MediaItem>>()
                browseScope.launch {
                    future.set(
                        try {
                            val (items, start) = resolveCollectionPlay(id)
                            // Adding a single track from a collection adds that track only.
                            (if (id.contains(IN_COLLECTION)) items.drop(start).take(1) else items).toMutableList()
                        } catch (e: Exception) {
                            com.zonik.app.data.DebugLog.w("MediaService", "Collection $id failed: ${e.message}")
                            mutableListOf()
                        }
                    )
                }
                return future
            }
            if (mediaItems.size == 1 && isMixId(mediaItems[0].mediaId)) {
                val id = mediaItems[0].mediaId
                com.zonik.app.data.DebugLog.d("MediaService", "onAddMediaItems: resolving $id")
                val future = SettableFuture.create<MutableList<MediaItem>>()
                browseScope.launch {
                    future.set(
                        try {
                            (resolveMixTracks(id) ?: emptyList()).map { buildFullMediaItem(it) }.toMutableList()
                        } catch (e: Exception) {
                            com.zonik.app.data.DebugLog.w("MediaService", "Mix $id failed: ${e.message}")
                            mutableListOf()
                        }
                    )
                }
                return future
            }

            voiceQuery(mediaItems)?.let { query ->
                val future = SettableFuture.create<MutableList<MediaItem>>()
                browseScope.launch {
                    future.set(
                        try { voicePlayItems(query).toMutableList() } catch (e: Exception) {
                            com.zonik.app.data.DebugLog.w("MediaService", "Voice search failed: ${e.message}")
                            mutableListOf()
                        }
                    )
                }
                return future
            }

            if (mediaItems.size == 1 && mediaItems[0].mediaId.startsWith(GET_ID_PREFIX)) {
                val future = SettableFuture.create<MutableList<MediaItem>>()
                browseScope.launch {
                    future.set(
                        try { listOfNotNull(startCatalogGet(mediaItems[0])).toMutableList() } catch (e: Exception) {
                            com.zonik.app.data.DebugLog.w("MediaService", "Auto get failed: ${e.message}")
                            mutableListOf()
                        }
                    )
                }
                return future
            }

            // Media3 strips localConfiguration (URI) during controller→service IPC.
            // Reconstruct the stream URL from requestMetadata.mediaUri (set by PlaybackManager).
            // If that's also null, the mediaId is a track ID — build the stream URL from it.
            val resolved = mediaItems.map { item ->
                val uri = item.requestMetadata.mediaUri
                    ?: item.localConfiguration?.uri
                if (uri != null) {
                    item.buildUpon().setUri(uri).build()
                } else {
                    // Strip track: prefix if present (browse tree items use "track:{id}")
                    val rawId = item.mediaId
                    val trackId = if (rawId.startsWith(TRACK_PREFIX)) rawId.removePrefix(TRACK_PREFIX) else rawId
                    // Look up track in DB for full metadata (artwork, etc.)
                    val track = runBlocking { database.trackDao().getById(trackId)?.toDomain() }
                    if (track != null) {
                        com.zonik.app.data.DebugLog.d("MediaService", "onAddMediaItems: resolved track '${track.title}' from DB")
                        buildFullMediaItem(track)
                    } else {
                        com.zonik.app.data.DebugLog.d("MediaService", "onAddMediaItems: built stream URL for $trackId (no DB match)")
                        // Same reason as onSetMediaItems: strip the browse prefix off the id
                        // that lands on the timeline, keeping the browse item's own metadata.
                        buildFallbackMediaItem(
                            trackId,
                            title = item.mediaMetadata.title?.toString(),
                            artist = item.mediaMetadata.artist?.toString(),
                            album = item.mediaMetadata.albumTitle?.toString(),
                        )
                    }
                }
            }.toMutableList()
            com.zonik.app.data.DebugLog.d("MediaService", "onAddMediaItems: ${resolved.size} items, first URI: ${com.zonik.app.data.DebugLog.sanitizeUrl(resolved.firstOrNull()?.localConfiguration?.uri?.toString())}")
            return Futures.immediateFuture(resolved)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val extras = Bundle().apply {
                putBoolean(CONTENT_STYLE_SUPPORTED, true)
                putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_GRID_ITEM_HINT_VALUE)
                putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
            }
            val rootItem = MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("Zonik")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        .setExtras(extras)
                        .build()
                )
                .build()
            val resultParams = LibraryParams.Builder().setExtras(extras).build()
            return Futures.immediateFuture(LibraryResult.ofItem(rootItem, resultParams))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            browseScope.launch {
                future.set(
                    try {
                        LibraryResult.ofItemList(resolveChildren(parentId, page, pageSize), params)
                    } catch (e: Exception) {
                        com.zonik.app.data.DebugLog.w("MediaService", "Browse $parentId failed: ${e.message}")
                        LibraryResult.ofError(LibraryResult.RESULT_ERROR_IO)
                    }
                )
            }
            return future
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            return try {
                val item = resolveItem(mediaId)
                if (item != null) {
                    Futures.immediateFuture(LibraryResult.ofItem(item, null))
                } else {
                    Futures.immediateFuture(
                        LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
                    )
                }
            } catch (e: Exception) {
                Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_IO))
            }
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            // Auto calls this for every keystroke of a typed search as well as for
            // "search Zonik for …", so it only ever lists results — never plays.
            // "Play …" by voice arrives through onSetMediaItems with a search query.
            val future = SettableFuture.create<LibraryResult<Void>>()
            browseScope.launch {
                val results = try {
                    searchResultItems(query)
                } catch (e: Exception) {
                    com.zonik.app.data.DebugLog.w("MediaService", "Search failed: ${e.message}")
                    listOf(messageItem("Search failed — can't reach your Zonik server"))
                }
                withContext(Dispatchers.Main) {
                    session.notifySearchResultChanged(browser, query, results.size, params)
                }
                future.set(LibraryResult.ofVoid())
            }
            return future
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            browseScope.launch {
                future.set(
                    try {
                        // Cached: reuses what onSearch just found instead of searching twice.
                        val results = searchResultItems(query)
                        val start = page * pageSize
                        val end = minOf(start + pageSize, results.size)
                        val paged = if (start < results.size) results.subList(start, end) else emptyList()
                        LibraryResult.ofItemList(ImmutableList.copyOf(paged), params)
                    } catch (e: Exception) {
                        com.zonik.app.data.DebugLog.w("MediaService", "Search results failed: ${e.message}")
                        LibraryResult.ofError(LibraryResult.RESULT_ERROR_IO)
                    }
                )
            }
            return future
        }

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                .buildUpon()
                .add(toggleStarCommand)
                .add(toggleDeleteCommand)
                .add(playTracksCommand)
                .add(setEqCommand)
                .add(toggleShuffleCommand)
                .add(startRadioCommand)
                .add(getAudioSessionCommand)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setCustomLayout(buildCustomLayout(""))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == ACTION_TOGGLE_SHUFFLE) {
                val player = session.player
                player.shuffleModeEnabled = !player.shuffleModeEnabled
                com.zonik.app.data.DebugLog.d("MediaService", "Shuffle toggled: ${player.shuffleModeEnabled}")
                val trackId = player.currentMediaItem?.mediaId?.removePrefix(TRACK_PREFIX) ?: ""
                session.setCustomLayout(buildCustomLayout(trackId))
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            if (customCommand.customAction == ACTION_SET_EQ) {
                val enabled = args.getBoolean(EXTRA_EQ_ENABLED, false)
                val preset = args.getInt(EXTRA_EQ_PRESET, 0)
                val bandLevels = args.getString(EXTRA_EQ_BAND_LEVELS)
                val audioSessionId = (session.player as? ExoPlayer)?.audioSessionId ?: 0
                applyEqualizer(audioSessionId, enabled, preset, bandLevels)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            if (customCommand.customAction == ACTION_GET_AUDIO_SESSION) {
                val audioSessionId = (session.player as? ExoPlayer)?.audioSessionId ?: 0
                val result = Bundle().apply { putInt("audio_session_id", audioSessionId) }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, result))
            }

            if (customCommand.customAction == ACTION_START_RADIO) {
                val trackId = resolveCurrentTrackId(session) ?: return Futures.immediateFuture(
                    SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE)
                )
                com.zonik.app.data.DebugLog.d("MediaService", "START_RADIO for track $trackId")
                try {
                    val track = runBlocking { database.trackDao().getById(trackId)?.toDomain() }
                        ?: return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                    val radioTracks = runBlocking {
                        libraryRepository.startRadio(track.id, track.genre, track.artistId)
                    }
                    if (radioTracks.isEmpty()) {
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                    }
                    val mediaItems = radioTracks.map { buildFullMediaItem(it) }
                    val player = session.player
                    player.setMediaItems(mediaItems, 0, 0)
                    player.prepare()
                    player.play()
                    com.zonik.app.data.DebugLog.d("MediaService", "START_RADIO: playing ${mediaItems.size} radio tracks")
                } catch (e: Exception) {
                    com.zonik.app.data.DebugLog.e("MediaService", "START_RADIO failed", e)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_IO))
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            if (customCommand.customAction == ACTION_PLAY_TRACKS) {
                val trackIds = args.getStringArrayList(EXTRA_TRACK_IDS)
                val startIndex = args.getInt(EXTRA_START_INDEX, 0)
                if (trackIds.isNullOrEmpty()) {
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                }
                val startPaused = args.getBoolean("start_paused", false)
                val endlessMix = args.getBoolean(EXTRA_ENDLESS_MIX, false)
                // Optional display fields, one per id. Absent for older controllers, so every
                // read below is index-checked rather than assumed parallel.
                val titles = args.getStringArrayList("track_titles")
                val artists = args.getStringArrayList("track_artists")
                val albums = args.getStringArrayList("track_albums")
                val coverArts = args.getStringArrayList("track_cover_art")
                com.zonik.app.data.DebugLog.d("MediaService", "PLAY_TRACKS: ${trackIds.size} tracks, startIndex=$startIndex")

                // onCustomCommand arrives on the player's application thread — the main thread —
                // and the player is confined to it. Resolving the queue here meant one blocking
                // Room query plus two blocking DataStore reads per track, so pressing play on a
                // 100-track mix froze the UI for a second or more. Resolve on IO, return a
                // pending future, and touch the player only after coming back to main.
                val future = SettableFuture.create<SessionResult>()
                // Supersede any resolve still in flight: the newest play request is the one the
                // user is waiting on, and abandoning the older one also drops its remaining DB
                // and URL-signing work instead of racing it onto the player.
                playTracksJob?.cancel()
                playTracksJob = scrobbleMainScope.launch {
                    try {
                        val mediaItems = withContext(Dispatchers.IO) {
                            val byId = libraryRepository.getTracksByIds(trackIds).associateBy { it.id }
                            // One item per requested ID. Silently dropping IDs with no local row
                            // used to slide every later index — and startIndex with it — so on an
                            // album with one unscanned track, tapping track 6 started track 7.
                            trackIds.mapIndexed { i, id ->
                                byId[id]?.let { buildFullMediaItem(it) } ?: buildFallbackMediaItem(
                                    trackId = id,
                                    title = titles?.getOrNull(i),
                                    artist = artists?.getOrNull(i),
                                    album = albums?.getOrNull(i),
                                    coverArt = coverArts?.getOrNull(i),
                                )
                            }
                        }
                        // withContext returning is not itself a cancellation check for what
                        // follows, so this is what actually keeps a superseded resolve off the
                        // player.
                        ensureActive()
                        val safeStart = startIndex.coerceIn(0, mediaItems.size - 1)
                        val player = session.player
                        if (startPaused) player.playWhenReady = false
                        player.setMediaItems(if (endlessMix) asEndlessMix(mediaItems) else mediaItems, safeStart, 0)
                        player.prepare()
                        if (!startPaused) player.play()
                        com.zonik.app.data.DebugLog.d("MediaService", "PLAY_TRACKS: set ${mediaItems.size} items, playing from $safeStart${if (startPaused) " (paused)" else ""}")

                        // Pre-cache upcoming tracks in background after playback starts
                        val factory = cacheDataSourceFactory
                        if (factory != null && networkAvailable) {
                            preCacheJob?.cancel()
                            preCachingInProgress.clear()
                            preCacheJob = preCacheScope.launch {
                                val readAhead = settingsRepository.cacheReadAhead.first()
                                if (readAhead <= 0) return@launch
                                // Cache from safeStart+1 onward (current track streams via CacheDataSource which auto-caches)
                                val preCacheCount = minOf(readAhead, trackIds.size - safeStart - 1)
                                for (i in 1..preCacheCount) {
                                    if (isPlayerBuffering) break // Yield to active playback
                                    if (!networkAvailable) break // Don't burn retries during outage
                                    val idx = safeStart + i
                                    if (idx >= trackIds.size) break
                                    val id = trackIds[idx]
                                    val streamUrl = buildStreamUrlForTrack(id)
                                    val streamUri = android.net.Uri.parse(streamUrl)
                                    val cacheKey = cacheKeyForUri(streamUri) ?: id
                                    if (simpleCache.getCachedBytes(cacheKey, 0, Long.MAX_VALUE) > 0) continue
                                    if (!preCachingInProgress.add(cacheKey)) continue
                                    try {
                                        com.zonik.app.data.DebugLog.d("MediaService", "PLAY_TRACKS: pre-caching track $i/$preCacheCount ($cacheKey)")
                                        val dataSpec = DataSpec(streamUri)
                                        val dataSource = factory.createDataSource()
                                        CacheWriter(dataSource, dataSpec, null, null).cache()
                                        com.zonik.app.data.DebugLog.d("MediaService", "PLAY_TRACKS: cached $cacheKey")
                                        preCachingInProgress.remove(cacheKey)
                                    } catch (e: Exception) {
                                        preCachingInProgress.remove(cacheKey)
                                        if (e is kotlinx.coroutines.CancellationException) throw e
                                        com.zonik.app.data.DebugLog.w("MediaService", "PLAY_TRACKS: pre-cache failed: ${e.message}")
                                    }
                                }
                            }
                        }
                        future.set(SessionResult(SessionResult.RESULT_SUCCESS))
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        // Superseded by a newer request — report a skip rather than handing the
                        // controller a cancelled future.
                        future.set(SessionResult(SessionResult.RESULT_INFO_SKIPPED))
                        throw e
                    } catch (e: Exception) {
                        com.zonik.app.data.DebugLog.e("MediaService", "PLAY_TRACKS failed", e)
                        future.set(SessionResult(SessionResult.RESULT_ERROR_IO))
                    }
                }
                // Dispatchers.Main is not .immediate, so the body above always waits for the
                // next main-loop message. If the service is destroyed in that window the scope
                // is cancelled before the body — and its catch — ever runs, leaving the
                // controller holding a future that never completes.
                playTracksJob?.invokeOnCompletion {
                    if (!future.isDone) future.set(SessionResult(SessionResult.RESULT_INFO_SKIPPED))
                }
                return future
            }

            val trackId = resolveCurrentTrackId(session) ?: return Futures.immediateFuture(
                SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE)
            )

            if (customCommand.customAction == ACTION_TOGGLE_STAR) {
                return toggleOnServer(session, trackId, starredTrackIds, "Star") { wasOn ->
                    if (wasOn) libraryRepository.unstar(trackId) else libraryRepository.star(trackId)
                }
            }

            if (customCommand.customAction == ACTION_TOGGLE_DELETE) {
                return toggleOnServer(session, trackId, markedForDeletionIds, "Delete mark") { wasOn ->
                    if (wasOn) libraryRepository.unmarkForDeletion(trackId) else libraryRepository.markForDeletion(trackId)
                }
            }

            return super.onCustomCommand(session, controller, customCommand, args)
        }
    }

    /** Resolves the current track ID from the player, falling back to DB lookup by metadata */
    private fun resolveCurrentTrackId(session: MediaSession): String? {
        val player = session.player
        if (player.mediaItemCount == 0) return null
        val currentItem = player.currentMediaItem ?: return null
        if (isPreviewId(currentItem.mediaId)) return null  // not a library track yet
        var trackId = currentItem.mediaId.removePrefix(TRACK_PREFIX)
        if (trackId.isBlank()) {
            val title = currentItem.mediaMetadata.title?.toString()
            val artist = currentItem.mediaMetadata.artist?.toString()
            if (title != null) {
                val match = runBlocking {
                    if (artist != null) database.trackDao().findByTitleAndArtist(title, artist)
                    else database.trackDao().findByTitle(title)
                }
                trackId = match?.id ?: ""
            }
        }
        if (trackId.isBlank()) {
            com.zonik.app.data.DebugLog.w("MediaService", "Could not determine current track ID")
            return null
        }
        return trackId
    }

    private fun preCacheUpcoming(player: androidx.media3.common.Player) {
        preCacheJob?.cancel()
        if (isPlayerBuffering) return // Don't pre-cache while player is buffering
        if (!networkAvailable) return // Don't pre-cache when offline
        val factory = cacheDataSourceFactory ?: return
        val allUpcoming = mutableListOf<Uri>()
        try {
            val currentIndex = player.currentMediaItemIndex
            val itemCount = player.mediaItemCount
            if (itemCount == 0) return
            val maxPossible = minOf(5, itemCount - currentIndex - 1) // Cap at 5 to avoid server transcode queue overload
            if (maxPossible <= 0) return
            for (i in 1..maxPossible) {
                val idx = currentIndex + i
                if (idx >= itemCount) break
                val item = player.getMediaItemAt(idx)
                val uri = item.requestMetadata.mediaUri ?: item.localConfiguration?.uri
                if (uri != null) allUpcoming.add(uri)
            }
        } catch (e: Exception) {
            com.zonik.app.data.DebugLog.w("MediaService", "Pre-cache setup failed: ${e.message}")
        }
        if (allUpcoming.isEmpty()) return

        preCacheJob = preCacheScope.launch {
            val readAhead = settingsRepository.cacheReadAhead.first()
            if (readAhead <= 0) return@launch
            val upcoming = allUpcoming.take(readAhead)
            for (uri in upcoming) {
                if (isPlayerBuffering) break // Yield to active playback
                if (!networkAvailable) break // Don't burn retries during outage
                val cacheKey = cacheKeyForUri(uri) ?: continue
                try {
                    if (simpleCache.getCachedBytes(cacheKey, 0, Long.MAX_VALUE) > 0) continue
                    if (!preCachingInProgress.add(cacheKey)) continue // Already caching this track
                    com.zonik.app.data.DebugLog.d("MediaService", "Pre-caching track: $cacheKey")
                    val dataSpec = DataSpec(uri)
                    val dataSource = factory.createDataSource()
                    val writer = CacheWriter(dataSource, dataSpec, null, null)
                    writer.cache()
                    com.zonik.app.data.DebugLog.d("MediaService", "Pre-cached track: $cacheKey")
                    preCachingInProgress.remove(cacheKey)
                } catch (e: Exception) {
                    preCachingInProgress.remove(cacheKey)
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    com.zonik.app.data.DebugLog.w("MediaService", "Pre-cache failed: ${e.message}")
                }
            }
        }
    }

    // -- Browse tree resolution --

    private fun resolveChildren(parentId: String, page: Int, pageSize: Int): ImmutableList<MediaItem> {
        val items: List<MediaItem> = when (parentId) {
            ROOT_ID -> rootChildren()
            RECENT_ID -> recentChildren()
            LIBRARY_ID -> libraryChildren()
            PLAYLISTS_ID -> playlistsChildren()
            MIX_ID -> mixChildren()
            ARTISTS_ID -> artistsChildren()
            ALBUMS_ID -> albumsChildren()
            GENRES_ID -> genresChildren()
            DOWNLOADED_ID -> downloadedChildren()
            RECENTLY_PLAYED_ID -> recentlyPlayedChildren()
            else -> dynamicChildren(parentId)
        }
        val start = page * pageSize
        val end = minOf(start + pageSize, items.size)
        if (start >= items.size) return ImmutableList.of()
        return ImmutableList.copyOf(items.subList(start, end))
    }

    private fun rootChildren(): List<MediaItem> {
        val tabOrder = runBlocking {
            settingsRepository.autoTabOrder.first()
        }
        val tabMap = mapOf(
            "mix" to buildBrowsableItem(id = MIX_ID, title = "Mix", artworkUri = iconUri(R.drawable.ic_auto_shuffle), extras = listExtras()),
            "recent" to buildBrowsableItem(id = RECENT_ID, title = "Recently added", artworkUri = iconUri(R.drawable.ic_auto_recent), extras = gridExtras()),
            "library" to buildBrowsableItem(id = LIBRARY_ID, title = "Library", artworkUri = iconUri(R.drawable.ic_auto_library), extras = listExtras()),
            "playlists" to buildBrowsableItem(id = PLAYLISTS_ID, title = "Playlists", artworkUri = iconUri(R.drawable.ic_auto_playlists), extras = listExtras())
        )
        return tabOrder.mapNotNull { tabMap[it] }
    }

    private fun recentChildren(): List<MediaItem> {
        val albums = runBlocking {
            libraryRepository.getRecentAlbums(50).firstOrNull() ?: emptyList()
        }
        return albums.map { albumToMediaItem(it) }
    }

    private fun libraryChildren(): List<MediaItem> {
        val downloadedCount = offlineCacheManager.offlineTrackIds.value.size
        return listOf(
            // First, because it is what still works in a dead zone.
            buildBrowsableItem(
                id = DOWNLOADED_ID,
                title = "Downloaded",
                subtitle = if (downloadedCount > 0) "$downloadedCount tracks · plays without signal"
                else "Nothing downloaded yet",
                artworkUri = iconUri(R.drawable.ic_auto_downloaded),
                extras = listExtras()
            ),
            buildBrowsableItem(
                id = ARTISTS_ID,
                title = "Artists",
                extras = gridExtras()
            ),
            buildBrowsableItem(
                id = ALBUMS_ID,
                title = "Albums",
                extras = gridExtras()
            ),
            buildBrowsableItem(
                id = GENRES_ID,
                title = "Genres",
                extras = listExtras()
            )
        )
    }

    private fun artistsChildren(): List<MediaItem> {
        val artists = runBlocking {
            libraryRepository.getArtists().firstOrNull() ?: emptyList()
        }
        return alphabetised(artists, { it.name }) { artistToMediaItem(it) }
    }

    private fun albumsChildren(): List<MediaItem> {
        val albums = runBlocking {
            libraryRepository.getAlbums().firstOrNull() ?: emptyList()
        }
        return alphabetised(albums, { it.name }) { albumToMediaItem(it) }
    }

    private fun downloadedChildren(): List<MediaItem> {
        val tracks = runBlocking {
            libraryRepository.getOfflineCachedTracks().firstOrNull() ?: emptyList()
        }
        if (tracks.isEmpty()) return emptyList()
        val shuffle = buildPlayableItem(
            id = DOWNLOADS_MIX_ID,
            title = "Shuffle downloads",
            subtitle = "${tracks.size} tracks",
            artworkUri = iconUri(R.drawable.ic_auto_shuffle)
        )
        return listOf(shuffle) + alphabetised(tracks, { it.title }) { trackToMediaItem(it) }
    }

    private fun recentlyPlayedChildren(): List<MediaItem> {
        val albums = runBlocking { libraryRepository.getRecentlyPlayedAlbums(30) }
        return albums.map { albumToMediaItem(it) }
    }

    private fun genresChildren(): List<MediaItem> {
        val genres = runBlocking {
            libraryRepository.getGenres()
        }
        return genres.map { genreToMediaItem(it) }
    }

    private fun playlistsChildren(): List<MediaItem> {
        val playlists = runBlocking {
            libraryRepository.getPlaylists()
        }
        return playlists.map { playlistToMediaItem(it) }
    }

    private fun mixChildren(): List<MediaItem> {
        return listOf(
            buildPlayableItem(id = SHUFFLE_MIX_ID, title = "Shuffle mix", subtitle = "Endless random mix", artworkUri = iconUri(R.drawable.ic_auto_shuffle)),
            buildBrowsableItem(id = RECENTLY_PLAYED_ID, title = "Recently played", subtitle = "Albums you've been listening to", artworkUri = iconUri(R.drawable.ic_auto_history), extras = gridExtras()),
            buildPlayableItem(id = FAVORITES_ID, title = "Favorites", subtitle = "Starred tracks, shuffled", artworkUri = iconUri(R.drawable.ic_auto_favorite)),
            buildPlayableItem(id = NEGLECTED_GEMS_ID, title = "Neglected gems", subtitle = "Starred, never played", artworkUri = iconUri(R.drawable.ic_auto_gems)),
            buildPlayableItem(id = NEWLY_ADDED_ID, title = "Newly added", subtitle = "Newest 100 tracks", artworkUri = iconUri(R.drawable.ic_auto_recent)),
            buildPlayableItem(id = NON_FAVORITES_ID, title = "Non-favorites", subtitle = "Unstarred tracks, shuffled", artworkUri = iconUri(R.drawable.ic_auto_favorite_border))
        )
    }

    private fun isMixId(id: String): Boolean =
        id in setOf(SHUFFLE_MIX_ID, NEGLECTED_GEMS_ID, NEWLY_ADDED_ID, FAVORITES_ID, NON_FAVORITES_ID, DOWNLOADS_MIX_ID) ||
            id.startsWith(GENRE_PREFIX)

    /** Returns tracks for mix-type IDs, or null if not a mix ID */
    private fun resolveMixTracks(id: String): List<Track>? {
        return runBlocking {
            when (id) {
                SHUFFLE_MIX_ID -> libraryRepository.getRandomSongs(count = 100)
                NEGLECTED_GEMS_ID -> libraryRepository.getNeglectedGems(count = 100)
                NEWLY_ADDED_ID -> {
                    libraryRepository.getRecentTracks(limit = 100).first()
                }
                FAVORITES_ID -> {
                    val starred = libraryRepository.getStarredTracks()
                    starred.shuffled()
                }
                NON_FAVORITES_ID -> {
                    val unstarred = libraryRepository.getUnstarredTracks()
                    unstarred.shuffled().take(100)
                }
                DOWNLOADS_MIX_ID -> {
                    (libraryRepository.getOfflineCachedTracks().firstOrNull() ?: emptyList()).shuffled()
                }
                else -> if (id.startsWith(GENRE_PREFIX)) {
                    libraryRepository.getRandomSongs(count = 100, genre = id.removePrefix(GENRE_PREFIX))
                } else null
            }
        }
    }

    private fun dynamicChildren(parentId: String): List<MediaItem> {
        return when {
            parentId.startsWith(ARTIST_PREFIX) -> {
                val artistId = parentId.removePrefix(ARTIST_PREFIX)
                val (_, albums) = runBlocking {
                    libraryRepository.getArtistDetail(artistId)
                }
                albums.map { albumToMediaItem(it) }
            }

            parentId.startsWith(ALBUM_PREFIX) -> {
                val albumId = parentId.removePrefix(ALBUM_PREFIX)
                val (_, tracks) = runBlocking {
                    libraryRepository.getAlbumDetail(albumId)
                }
                collectionActions(parentId, tracks.size) + tracks.map { trackInCollection(it, parentId) }
            }

            parentId.startsWith(GENRE_PREFIX) -> {
                val genre = parentId.removePrefix(GENRE_PREFIX)
                val tracks = runBlocking {
                    libraryRepository.getRandomSongs(count = 50, genre = genre)
                }
                tracks.map { trackToMediaItem(it) }
            }

            parentId.startsWith(PLAYLIST_PREFIX) -> {
                val playlistId = parentId.removePrefix(PLAYLIST_PREFIX)
                val tracks = runBlocking {
                    libraryRepository.getPlaylistTracks(playlistId)
                }
                collectionActions(parentId, tracks.size) + tracks.map { trackInCollection(it, parentId) }
            }

            else -> emptyList()
        }
    }

    private fun resolveItem(mediaId: String): MediaItem? {
        return when {
            mediaId == ROOT_ID -> buildBrowsableItem(id = ROOT_ID, title = "Zonik")
            mediaId == RECENT_ID -> buildBrowsableItem(id = RECENT_ID, title = "Recently added")
            mediaId == LIBRARY_ID -> buildBrowsableItem(id = LIBRARY_ID, title = "Library")
            mediaId == PLAYLISTS_ID -> buildBrowsableItem(id = PLAYLISTS_ID, title = "Playlists")
            mediaId == MIX_ID -> buildBrowsableItem(id = MIX_ID, title = "Mix")
            mediaId == ARTISTS_ID -> buildBrowsableItem(id = ARTISTS_ID, title = "Artists")
            mediaId == ALBUMS_ID -> buildBrowsableItem(id = ALBUMS_ID, title = "Albums")
            mediaId == GENRES_ID -> buildBrowsableItem(id = GENRES_ID, title = "Genres")
            mediaId == DOWNLOADED_ID -> buildBrowsableItem(id = DOWNLOADED_ID, title = "Downloaded")
            mediaId == RECENTLY_PLAYED_ID -> buildBrowsableItem(id = RECENTLY_PLAYED_ID, title = "Recently played")
            mediaId == DOWNLOADS_MIX_ID -> buildPlayableItem(id = DOWNLOADS_MIX_ID, title = "Shuffle downloads")
            mediaId == SHUFFLE_MIX_ID -> buildPlayableItem(id = SHUFFLE_MIX_ID, title = "Shuffle")
            mediaId == NEGLECTED_GEMS_ID -> buildPlayableItem(id = NEGLECTED_GEMS_ID, title = "Neglected gems")
            mediaId == NEWLY_ADDED_ID -> buildPlayableItem(id = NEWLY_ADDED_ID, title = "Newly added")
            mediaId == FAVORITES_ID -> buildPlayableItem(id = FAVORITES_ID, title = "Favorites")
            mediaId == NON_FAVORITES_ID -> buildPlayableItem(id = NON_FAVORITES_ID, title = "Non-favorites")
            mediaId.startsWith(PLAY_ALL_PREFIX) -> buildPlayableItem(id = mediaId, title = "Play all")
            mediaId.startsWith(SHUFFLE_ALL_PREFIX) -> buildPlayableItem(id = mediaId, title = "Shuffle")
            mediaId.startsWith(TRACK_PREFIX) -> {
                // For individual tracks, return a minimal playable item
                buildPlayableItem(id = mediaId, title = mediaId.substringBefore(IN_COLLECTION).removePrefix(TRACK_PREFIX))
            }
            mediaId.startsWith(ALBUM_PREFIX) -> {
                buildBrowsableItem(id = mediaId, title = mediaId.removePrefix(ALBUM_PREFIX))
            }
            mediaId.startsWith(ARTIST_PREFIX) -> {
                buildBrowsableItem(id = mediaId, title = mediaId.removePrefix(ARTIST_PREFIX))
            }
            mediaId.startsWith(GENRE_PREFIX) -> {
                buildPlayableItem(id = mediaId, title = mediaId.removePrefix(GENRE_PREFIX))
            }
            mediaId.startsWith(PLAYLIST_PREFIX) -> {
                withPlayable(buildBrowsableItem(id = mediaId, title = mediaId.removePrefix(PLAYLIST_PREFIX)))
            }
            else -> null
        }
    }
    // --- Voice / text search (Android Auto) ---

    /**
     * Recent search results by query, shared while still in flight. Auto repeats the same
     * search several times per keystroke and follows every onSearch with onGetSearchResult;
     * without this each one hit search3 and the catalog again.
     */
    private val searchCache = object : LinkedHashMap<String, Pair<Long, kotlinx.coroutines.Deferred<List<MediaItem>>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, kotlinx.coroutines.Deferred<List<MediaItem>>>>) = size > 8
    }
    private val searchCacheTtlMs = 60_000L

    private val voiceGenres = listOf(
        "rock", "pop", "jazz", "electronic", "hip hop", "classical", "metal", "country", "r&b",
        "indie", "punk", "blues", "folk", "dance", "ambient", "reggae", "soul", "funk"
    )
    private val voiceFiller = setOf("play", "some", "me", "a", "the", "music", "songs", "song", "tracks", "mix", "radio")

    /**
     * The genre a query asks for, only when that's all it asks for — "rock",
     * "play some jazz", "metal music". Matching any substring used to turn
     * "Metallica" into a metal mix and "Daft Punk" into a punk mix.
     */
    private fun genreRequest(lowerQuery: String): String? {
        val rest = lowerQuery.replace("hip-hop", "hip hop")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() && it !in voiceFiller }
            .joinToString(" ")
        return voiceGenres.firstOrNull { it == rest }
    }

    /** A visible, non-playable row — how Auto shows "no results" or an error. */
    private fun messageItem(text: String): MediaItem =
        MediaItem.Builder()
            .setMediaId("msg:${text.hashCode()}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(text)
                    .setIsPlayable(false)
                    .setIsBrowsable(false)
                    .build()
            )
            .build()

    /** The spoken query of a playFromSearch request, or null for any other request. */
    private fun voiceQuery(mediaItems: List<MediaItem>): String? =
        mediaItems.singleOrNull()?.requestMetadata?.searchQuery

    /** Search-result rows: library albums, artists and tracks, then catalog "Get:" rows. */
    private suspend fun searchResultItems(query: String): List<MediaItem> {
        val now = System.currentTimeMillis()
        val pending = synchronized(searchCache) {
            searchCache[query]?.takeIf { now - it.first < searchCacheTtlMs }?.second
                ?: browseScope.async { findSearchResults(query) }.also { searchCache[query] = now to it }
        }
        return try { pending.await() } catch (e: Exception) {
            // Don't keep a failure around — the next keystroke or retry searches again.
            synchronized(searchCache) { if (searchCache[query]?.second === pending) searchCache.remove(query) }
            throw e
        }
    }

    private suspend fun findSearchResults(query: String): List<MediaItem> {
        val (artists, albums, tracks) = libraryRepository.search(query)
        val results = mutableListOf<MediaItem>()
        albums.forEach { results.add(albumToMediaItem(it)) }
        artists.forEach { results.add(artistToMediaItem(it)) }
        tracks.forEach { results.add(trackToMediaItem(it)) }
        results.addAll(catalogItems(query, tracks.map { it.id }.toSet()))
        return results.ifEmpty { listOf(messageItem("No matches for \u201C$query\u201D")) }
    }

    /**
     * What to play for "play <query>" by voice: a shuffle for no query, favorites, a genre
     * mix, then the artist, album or track the query names. Failing a clear match, the best
     * library tracks; for a kind of music ("something calm"), an AI mix; failing those, the catalog's top song — played if the library has it,
     * otherwise downloaded with its preview playing meanwhile.
     */
    private suspend fun voicePlayItems(query: String): List<MediaItem> {
        val lowerQuery = query.lowercase().trim()
        val log = { msg: String -> com.zonik.app.data.DebugLog.d("MediaService", "Voice search: $msg") }

        if (lowerQuery.isEmpty()) {
            log("empty query → shuffle mix")
            return asEndlessMix(libraryRepository.getRandomSongs(count = 100).map { buildFullMediaItem(it) })
        }

        if (lowerQuery in listOf("favorites", "favourites", "starred", "liked", "my favorites", "my favourites")) {
            log("'$query' → favorites")
            return libraryRepository.getStarredTracks().shuffled().map { buildFullMediaItem(it) }
        }

        // Genre requests: "rock", "play some jazz"
        genreRequest(lowerQuery)?.let { genre ->
            val tracks = libraryRepository.getRandomSongs(count = 100, genre = genre)
            if (tracks.isNotEmpty()) {
                log("'$query' → genre mix '$genre'")
                return tracks.map { buildFullMediaItem(it) }
            }
        }

        val (artists, albums, tracks) = libraryRepository.search(query)
        val names = { name: String -> name.lowercase().let { it.contains(lowerQuery) || lowerQuery.contains(it) } }

        artists.firstOrNull()?.takeIf { names(it.name) }?.let { topArtist ->
            val (_, artistAlbums) = libraryRepository.getArtistDetail(topArtist.id)
            val artistTracks = artistAlbums.flatMap { libraryRepository.getAlbumDetail(it.id).second }.take(100)
            if (artistTracks.isNotEmpty()) {
                log("'$query' → artist '${topArtist.name}'")
                return artistTracks.map { buildFullMediaItem(it) }
            }
        }

        albums.firstOrNull()?.takeIf { names(it.name) }?.let { topAlbum ->
            val albumTracks = libraryRepository.getAlbumDetail(topAlbum.id).second
            if (albumTracks.isNotEmpty()) {
                log("'$query' → album '${topAlbum.name}'")
                return albumTracks.map { buildFullMediaItem(it) }
            }
        }

        if (tracks.isNotEmpty()) {
            log("'$query' → ${tracks.size} tracks, first '${tracks.first().title}'")
            return tracks.take(50).map { buildFullMediaItem(it) }
        }

        if (com.zonik.app.ai.MixRequest.wantsMix(query)) {
            aiMix(query).takeIf { it.isNotEmpty() }?.let { mix ->
                log("'$query' → AI mix of ${mix.size}")
                return mix.map { buildFullMediaItem(it) }
            }
        }

        // Nothing in the library: ask the catalog (with AI help for vague requests).
        val catalog = try { zonikApi.searchCatalog(query, limit = 10, ai = true).tracks } catch (e: Exception) {
            com.zonik.app.data.DebugLog.w("MediaService", "Voice catalog search failed: ${e.message}")
            emptyList()
        }
        val top = catalog.firstOrNull() ?: run { log("'$query' → no matches"); return emptyList() }
        if (top.inLibrary && top.trackId != null) {
            libraryRepository.fetchTrack(top.trackId)?.let {
                log("'$query' → catalog match in library '${it.title}'")
                return listOf(buildFullMediaItem(it))
            }
        }
        log("'$query' → getting '${top.artist} - ${top.title}'")
        return listOfNotNull(startCatalogGet(top))
    }

    /**
     * A mix for a vague request. Android may refuse the phone's own AI while the app isn't on
     * the phone's screen, which is usual in the car; the server makes the mix then.
     */
    private suspend fun aiMix(query: String): List<Track> {
        phoneMixer.mix(query, size = 50, timeoutMs = 8_000L)?.let { return it.tracks }
        return try {
            val ids = zonikApi.voicePlaylist(com.zonik.app.data.api.VoicePlaylistRequest(prompt = query)).trackIds
            libraryRepository.getTracksByIds(ids)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.zonik.app.data.DebugLog.w("MediaService", "Voice mix failed: ${e.message}")
            emptyList()
        }
    }

    // --- "Get" from Android Auto: catalog songs you don't have ---

    /** Catalog songs offered in search results, by their get: media id. */
    private val catalogOffers = java.util.concurrent.ConcurrentHashMap<String, com.zonik.app.data.api.CatalogTrack>()

    /** Downloads started from Auto, by preview media id → job id. */
    private val autoGets = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    private val maxCatalogOffers = 5

    /**
     * Search-result rows for songs the library doesn't have: "Get: <title>". Owned songs the
     * library search missed (a typo) come back as ordinary playable tracks. Empty when the
     * catalog is unreachable — library results still show.
     */
    private suspend fun catalogItems(query: String, shownTrackIds: Set<String>): List<MediaItem> {
        if (query.isBlank()) return emptyList()
        val response = try { zonikApi.searchCatalog(query, limit = 10) } catch (e: Exception) {
            com.zonik.app.data.DebugLog.w("MediaService", "Catalog search failed: ${e.message}")
            return emptyList()
        }
        val out = mutableListOf<MediaItem>()
        for (t in response.tracks) {
            if (t.inLibrary) {
                val id = t.trackId ?: continue
                if (id in shownTrackIds) continue
                libraryRepository.fetchTrack(id)?.let { out.add(trackToMediaItem(it)) }
                continue
            }
            if (out.count { it.mediaId.startsWith(GET_ID_PREFIX) } >= maxCatalogOffers) continue
            val mediaId = GET_ID_PREFIX + t.key.hashCode().toUInt().toString(16)
            catalogOffers[mediaId] = t
            out.add(
                MediaItem.Builder()
                    .setMediaId(mediaId)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle("Get: ${t.title}")
                            .setArtist(t.artist)
                            .setSubtitle(if (t.previewUrl != null) "Not in your library · plays a preview while it downloads"
                                else "Not in your library · tap to download")
                            .setArtworkUri(t.coverUrl?.let { Uri.parse(it) })
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .build()
                    )
                    .build()
            )
        }
        return out
    }

    /**
     * Start downloading a "Get:" song and return what to play meanwhile: the real track when
     * the library already has it, else its 30 s preview (null when there is none — the real
     * track then starts playing by itself once it arrives).
     */
    private suspend fun startCatalogGet(item: MediaItem): MediaItem? =
        startCatalogGet(
            catalogOffers[item.mediaId] ?: com.zonik.app.data.api.CatalogTrack(
                // The offer map doesn't survive a service restart; the row's own metadata does.
                title = item.mediaMetadata.title?.toString()?.removePrefix("Get: ").orEmpty(),
                artist = item.mediaMetadata.artist?.toString().orEmpty()
            )
        )

    private suspend fun startCatalogGet(t: com.zonik.app.data.api.CatalogTrack): MediaItem? {
        if (t.title.isBlank() || t.artist.isBlank()) return null
        com.zonik.app.data.DebugLog.d("MediaService", "Auto get: ${t.artist} - ${t.title}")
        val response = zonikApi.triggerDownload(
            com.zonik.app.data.api.DownloadTriggerRequest(artist = t.artist, track = t.title)
        )
        if (response.status == "in_library" && response.trackId != null) {
            return libraryRepository.fetchTrack(response.trackId)?.let { buildFullMediaItem(it) }
        }
        val previewId = PREVIEW_ID_PREFIX + (response.jobId ?: t.key.hashCode().toString())
        val preview = previewItem(previewId, t, when {
            response.error == "blacklisted" -> "Blocked by the download blacklist"
            response.error != null -> "Couldn't get it: ${response.error}"
            response.jobId == null -> "Couldn't start the download"
            else -> "Preview · getting the full track…"
        })
        response.jobId?.let { watchAutoGet(previewId, it, t) }
        return preview
    }

    private fun previewItem(mediaId: String, t: com.zonik.app.data.api.CatalogTrack, status: String): MediaItem? {
        val url = t.previewUrl ?: return null
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(url)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(t.title)
                    .setArtist(t.artist)
                    .setAlbumTitle(status)
                    .setSubtitle(status)
                    .setArtworkUri(t.coverUrl?.let { Uri.parse(it) })
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .build()
            )
            .build()
    }

    /**
     * Poll the download and, when it lands, swap the preview for the real track — and play
     * it if the preview is current or the queue has run out. A failure relabels the preview.
     */
    private fun watchAutoGet(previewId: String, jobId: String, t: com.zonik.app.data.api.CatalogTrack) {
        autoGets[previewId]?.cancel()
        autoGets[previewId] = browseScope.launch {
            try {
                val deadline = System.currentTimeMillis() + 20 * 60_000L
                while (System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(4_000)
                    val job = try { zonikApi.getJob(jobId) } catch (e: Exception) {
                        com.zonik.app.data.DebugLog.w("MediaService", "Auto get $jobId poll failed: ${e.message}")
                        continue
                    }
                    when (job.status) {
                        "completed" -> {
                            val track = job.trackId?.let { libraryRepository.fetchTrack(it) } ?: return@launch
                            com.zonik.app.data.DebugLog.d("MediaService", "Auto get done: ${track.title}")
                            val full = buildFullMediaItem(track)
                            withContext(Dispatchers.Main) { swapPreview(previewId, full, play = true) }
                            return@launch
                        }
                        "failed" -> {
                            com.zonik.app.data.DebugLog.w("MediaService", "Auto get failed: ${job.error}")
                            previewItem(previewId, t, "Couldn't get the full track: ${job.error ?: "download failed"}")
                                ?.let { relabeled -> withContext(Dispatchers.Main) { swapPreview(previewId, relabeled, play = false) } }
                            return@launch
                        }
                    }
                }
            } finally {
                autoGets.remove(previewId)
            }
        }
    }

    private fun swapPreview(previewId: String, replacement: MediaItem, play: Boolean) {
        val player = mediaLibrarySession?.player ?: return
        val index = (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == previewId }
        if (index == null) {
            // No preview (none existed, or the listener moved on). Start the track only if
            // nothing else is playing — never interrupt what they chose since.
            if (play && (player.mediaItemCount == 0 || player.playbackState == Player.STATE_ENDED)) {
                player.setMediaItem(replacement)
                player.prepare()
                player.play()
            }
            return
        }
        val wasCurrent = index == player.currentMediaItemIndex
        val ended = player.playbackState == Player.STATE_ENDED
        // Respect a pause: the real track is queued in place but only starts if
        // the listener was playing (or the preview simply ran out).
        val resume = player.playWhenReady
        player.replaceMediaItem(index, replacement)
        if (play && (wasCurrent || ended)) {
            player.seekTo(index, 0L)
            player.prepare()
            if (resume) player.play()
        }
    }
}
