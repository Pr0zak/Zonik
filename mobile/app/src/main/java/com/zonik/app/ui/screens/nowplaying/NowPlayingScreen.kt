package com.zonik.app.ui.screens.nowplaying

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.palette.graphics.Palette
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.zonik.app.data.repository.LibraryRepository
import com.zonik.app.media.PlaybackManager
import com.zonik.core.model.Track
import com.zonik.app.ui.components.CoverArt
import com.zonik.app.ui.theme.ZonikShapes
import com.zonik.app.ui.theme.WithAlbumScheme
import com.zonik.app.ui.util.formatDurationMs
import com.zonik.app.ui.util.formatFileSize
import com.zonik.app.ui.util.formatDuration
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

// --- ViewModel ---

enum class RepeatState { OFF, ALL, ONE }

@HiltViewModel
class NowPlayingViewModel @Inject constructor(
    private val playbackManager: PlaybackManager,
    private val libraryRepository: LibraryRepository,
    private val settingsRepository: com.zonik.app.data.repository.SettingsRepository,
    private val database: com.zonik.app.data.db.ZonikDatabase,
    private val waveformManager: com.zonik.app.media.WaveformManager,
    private val offlineCacheManager: com.zonik.app.media.OfflineCacheManager,
    accountManager: com.zonik.app.data.auth.AccountManager,
) : ViewModel() {

    /** Mark for deletion is the owner's tool; family users don't get the bin. */
    val isAdmin: StateFlow<Boolean> = accountManager.isAdmin

    /** Where the queue came from ("Shuffle Mix", "Favorites"…), null when not known. */
    val queueSource: StateFlow<String?> = playbackManager.queueSource

    val currentTrack: StateFlow<Track?> = playbackManager.currentTrack
    val isPlaying: StateFlow<Boolean> = playbackManager.isPlaying
    val queue: StateFlow<List<Track>> = playbackManager.queue
    val isCasting: StateFlow<Boolean> = playbackManager.castManager.isCasting
    val castDeviceName: StateFlow<String?> = playbackManager.castManager.castDeviceName
    val isBuffering: StateFlow<Boolean> = playbackManager.isBuffering
    val playbackError: StateFlow<String?> = playbackManager.playbackError
    val waveform: StateFlow<FloatArray?> = waveformManager.currentWaveform
    val waveformEnabled: StateFlow<Boolean> = settingsRepository.visualizerEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun getCastContext() = playbackManager.castManager.getCastContext()

    private val _shuffleEnabled = MutableStateFlow(false)
    val shuffleEnabled: StateFlow<Boolean> = _shuffleEnabled.asStateFlow()

    private val _repeatState = MutableStateFlow(RepeatState.OFF)
    val repeatState: StateFlow<RepeatState> = _repeatState.asStateFlow()

    private val _isStarred = MutableStateFlow(false)
    val isStarred: StateFlow<Boolean> = _isStarred.asStateFlow()

    private val _isMarkedForDeletion = MutableStateFlow(false)
    val isMarkedForDeletion: StateFlow<Boolean> = _isMarkedForDeletion.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    val keepScreenOn: StateFlow<Boolean> = settingsRepository.keepScreenOn
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    init {
        viewModelScope.launch {
            currentTrack.collect { track ->
                if (track != null) {
                    val starred = database.trackDao().isStarred(track.id)
                    _isStarred.value = starred ?: false
                    val dbTrack = database.trackDao().getById(track.id)
                    _isMarkedForDeletion.value = dbTrack?.markedForDeletion ?: false
                    // Load waveform for current track
                    if (waveformEnabled.value) {
                        waveformManager.loadWaveform(track.id)
                    }
                } else {
                    _isStarred.value = false
                    _isMarkedForDeletion.value = false
                    waveformManager.clear()
                }
            }
        }
        // Also reload waveform when the setting is toggled on
        viewModelScope.launch {
            waveformEnabled.collect { enabled ->
                val track = currentTrack.value
                if (enabled && track != null) {
                    waveformManager.loadWaveform(track.id)
                } else if (!enabled) {
                    waveformManager.clear()
                }
            }
        }
    }

    fun togglePlayPause() = playbackManager.togglePlayPause()
    fun skipNext() = playbackManager.skipNext()
    fun skipPrevious() = playbackManager.skipPrevious()
    fun seekTo(positionMs: Long) = playbackManager.seekTo(positionMs)
    fun skipToIndex(index: Int) = playbackManager.skipToIndex(index)
    fun getCurrentPosition(): Long = playbackManager.getCurrentPosition()
    fun getDuration(): Long = playbackManager.getDuration()

    val offlineTrackIds: StateFlow<Set<String>> = offlineCacheManager.offlineTrackIds
    val downloadStates: StateFlow<Map<String, com.zonik.app.media.DownloadState>> = offlineCacheManager.downloadStates

    fun cacheQueueOffline() {
        val trackIds = queue.value.map { it.id }
        if (trackIds.isNotEmpty()) {
            offlineCacheManager.downloadTracks(trackIds)
        }
    }

    fun cancelQueueDownloads() {
        offlineCacheManager.cancelDownloads()
    }

    fun toggleShuffle() {
        val newValue = !_shuffleEnabled.value
        _shuffleEnabled.value = newValue
        playbackManager.setShuffleEnabled(newValue)
    }

    fun cycleRepeat() {
        val next = when (_repeatState.value) {
            RepeatState.OFF -> RepeatState.ALL
            RepeatState.ALL -> RepeatState.ONE
            RepeatState.ONE -> RepeatState.OFF
        }
        _repeatState.value = next
        val mode = when (next) {
            RepeatState.OFF -> androidx.media3.common.Player.REPEAT_MODE_OFF
            RepeatState.ALL -> androidx.media3.common.Player.REPEAT_MODE_ALL
            RepeatState.ONE -> androidx.media3.common.Player.REPEAT_MODE_ONE
        }
        playbackManager.setRepeatMode(mode)
    }

    fun toggleStar() {
        val track = currentTrack.value ?: return
        val newValue = !_isStarred.value
        _isStarred.value = newValue
        viewModelScope.launch {
            val saved = if (newValue) libraryRepository.star(track.id) else libraryRepository.unstar(track.id)
            if (!saved && currentTrack.value?.id == track.id) _isStarred.value = !newValue
        }
    }

    fun toggleMarkForDeletion() {
        val track = currentTrack.value ?: return
        val newValue = !_isMarkedForDeletion.value
        _isMarkedForDeletion.value = newValue
        viewModelScope.launch {
            val saved = if (newValue) libraryRepository.markForDeletion(track.id) else libraryRepository.unmarkForDeletion(track.id)
            if (!saved && currentTrack.value?.id == track.id) _isMarkedForDeletion.value = !newValue
        }
    }

    fun cyclePlaybackSpeed() {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val currentIndex = speeds.indexOf(_playbackSpeed.value)
        val nextIndex = if (currentIndex == -1 || currentIndex == speeds.lastIndex) 0 else currentIndex + 1
        _playbackSpeed.value = speeds[nextIndex]
        playbackManager.setPlaybackSpeed(speeds[nextIndex])
    }

    private val _isLoadingRadio = MutableStateFlow(false)
    val isLoadingRadio: StateFlow<Boolean> = _isLoadingRadio.asStateFlow()

    fun startRadio() {
        val track = currentTrack.value ?: return
        if (_isLoadingRadio.value) return
        _isLoadingRadio.value = true
        viewModelScope.launch {
            try {
                val radioTracks = libraryRepository.startRadio(track.id, track.genre, track.artistId)
                if (radioTracks.isNotEmpty()) {
                    playbackManager.playTracks(radioTracks)
                }
            } catch (e: Exception) {
                com.zonik.app.data.DebugLog.e("NowPlaying", "Start radio failed", e)
            } finally {
                _isLoadingRadio.value = false
            }
        }
    }

    // --- Lyrics: fetched on demand when the lyrics view is open, kept per song ---
    private val lyricsCache = mutableMapOf<String, Lyrics>()
    private val _lyrics = MutableStateFlow<Lyrics?>(null)
    val lyrics: StateFlow<Lyrics?> = _lyrics.asStateFlow()

    /** [refresh] asks the server to look a miss up again now (the "Search again" button). */
    fun loadLyrics(trackId: String, refresh: Boolean = false) {
        if (refresh) lyricsCache.remove(trackId)
        lyricsCache[trackId]?.let { _lyrics.value = it; return }
        _lyrics.value = Lyrics(trackId, LyricsStatus.LOADING)
        viewModelScope.launch {
            val r = libraryRepository.getTrackLyrics(trackId, refresh)
            val result = when {
                r == null -> Lyrics(trackId, LyricsStatus.FAILED)
                // The server says "found" (older notes said "ready"; accept both).
                (r.status == "found" || r.status == "ready") && r.lines.any { it.text.isNotBlank() } ->
                    Lyrics(trackId, LyricsStatus.READY, r.synced && r.lines.any { it.ms >= 0 }, r.lines.map { LyricLine(it.ms, it.text) })
                r.status == "pending" -> Lyrics(trackId, LyricsStatus.FAILED)
                else -> Lyrics(trackId, LyricsStatus.NONE)
            }
            // A pending or failed lookup may succeed later; only keep answers.
            if (result.status == LyricsStatus.READY || result.status == LyricsStatus.NONE) lyricsCache[trackId] = result
            if (currentTrack.value?.id == trackId) _lyrics.value = result
        }
    }

    // --- Queue editing ---
    val canEditQueue: Boolean get() = playbackManager.canEditQueue
    fun moveQueueItem(from: Int, to: Int) = playbackManager.moveQueueItem(from, to)
    fun removeQueueItem(index: Int): Track? = playbackManager.removeQueueItem(index)
    fun insertQueueItem(index: Int, track: Track) = playbackManager.insertQueueItem(index, track)
    fun clearUpNext(): Int = playbackManager.clearUpNext()
}

enum class LyricsStatus { LOADING, READY, NONE, FAILED }
data class LyricLine(val ms: Long, val text: String)
data class Lyrics(val trackId: String, val status: LyricsStatus, val synced: Boolean = false, val lines: List<LyricLine> = emptyList())

// --- Screen ---

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingScreen(
    onBack: () -> Unit,
    viewModel: NowPlayingViewModel = hiltViewModel()
) {
    val currentTrack by viewModel.currentTrack.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val queue by viewModel.queue.collectAsStateWithLifecycle()
    val shuffleEnabled by viewModel.shuffleEnabled.collectAsStateWithLifecycle()
    val repeatState by viewModel.repeatState.collectAsStateWithLifecycle()
    val isStarred by viewModel.isStarred.collectAsStateWithLifecycle()
    val isMarkedForDeletion by viewModel.isMarkedForDeletion.collectAsStateWithLifecycle()
    val playbackSpeed by viewModel.playbackSpeed.collectAsStateWithLifecycle()
    val isCasting by viewModel.isCasting.collectAsStateWithLifecycle()
    val castDeviceName by viewModel.castDeviceName.collectAsStateWithLifecycle()
    val keepScreenOn by viewModel.keepScreenOn.collectAsStateWithLifecycle()
    val isBuffering by viewModel.isBuffering.collectAsStateWithLifecycle()
    val playbackError by viewModel.playbackError.collectAsStateWithLifecycle()
    val isLoadingRadio by viewModel.isLoadingRadio.collectAsStateWithLifecycle()
    val waveform by viewModel.waveform.collectAsStateWithLifecycle()
    val waveformEnabled by viewModel.waveformEnabled.collectAsStateWithLifecycle()
    val isAdmin by viewModel.isAdmin.collectAsStateWithLifecycle()
    val queueSource by viewModel.queueSource.collectAsStateWithLifecycle()

    // Keep screen on while Now Playing is visible (if enabled in settings)
    val activity = LocalContext.current as? android.app.Activity
    DisposableEffect(keepScreenOn, isPlaying) {
        if (keepScreenOn && isPlaying) {
            activity?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            activity?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var isSeeking by remember { mutableStateOf(false) }
    var seekPosition by remember { mutableFloatStateOf(0f) }
    var showQueue by remember { mutableStateOf(false) }
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    val lyrics by viewModel.lyrics.collectAsStateWithLifecycle()
    LaunchedEffect(currentTrack?.id, showLyrics) {
        val id = currentTrack?.id
        if (showLyrics && id != null) viewModel.loadLyrics(id)
    }

    // Palette colors extracted from cover art
    var dominantColor by remember { mutableStateOf(Color(0xFF0B0E11)) }
    var accentColor by remember { mutableStateOf(Color(0xFF00BFA5)) }

    val animatedDominant by animateColorAsState(
        targetValue = dominantColor,
        animationSpec = tween(800),
        label = "dominantColor"
    )
    val animatedAccent by animateColorAsState(
        targetValue = accentColor,
        animationSpec = tween(800),
        label = "accentColor"
    )

    // Extract palette from cover art
    val context = LocalContext.current
    LaunchedEffect(currentTrack?.coverArt) {
        val coverArtId = currentTrack?.coverArt ?: return@LaunchedEffect
        val imageUrl = "http://localhost/rest/getCoverArt.view?id=$coverArtId&size=300"
        try {
            val request = ImageRequest.Builder(context)
                .data(imageUrl)
                .allowHardware(false)
                .build()
            val result = context.imageLoader.execute(request)
            if (result is SuccessResult) {
                val bitmap = (result.drawable as? BitmapDrawable)?.bitmap ?: return@LaunchedEffect
                val palette = Palette.from(bitmap).generate()
                val dominant = Color(palette.getDarkMutedColor(0xFF1A1A2E.toInt()))
                dominantColor = dominant
                // The accent colours the artist name and the toggles: keep it readable on the
                // darkened backdrop whatever the cover gives.
                accentColor = com.zonik.app.ui.theme.readableOn(
                    Color(palette.getVibrantColor(0xFF7C4DFF.toInt())),
                    androidx.compose.ui.graphics.lerp(dominant, Color.Black, 0.6f)
                )
            }
        } catch (_: Exception) {}
    }

    // Position polling — 100ms for smooth seek bar.
    // Only poll while playing; the effect re-keys on isPlaying so it
    // restarts on resume and suspends entirely (no 10Hz CPU wakeups) when paused.
    LaunchedEffect(isPlaying, currentTrack) {
        if (isPlaying) {
            while (isActive) {
                if (!isSeeking) {
                    positionMs = viewModel.getCurrentPosition()
                    durationMs = viewModel.getDuration()
                }
                delay(100L)
            }
        } else {
            // Capture a final snapshot so the bar reflects the paused position.
            if (!isSeeking) {
                positionMs = viewModel.getCurrentPosition()
                durationMs = viewModel.getDuration()
            }
        }
    }

    val track = currentTrack

    // Swipe down to dismiss — smooth animated offset
    val dragOffset = remember { Animatable(0f) }
    val dismissThreshold = 300f
    val coroutineScope = rememberCoroutineScope()

    val isTvDevice = com.zonik.app.ui.util.isTv()

    WithAlbumScheme(coverArtId = track?.coverArt) {
    // Full screen with blurred background
    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(
                if (!isTvDevice) Modifier.graphicsLayer {
                    val offset = dragOffset.value.coerceAtLeast(0f)
                    translationY = offset
                    alpha = 1f - (offset / (dismissThreshold * 3f))
                } else Modifier
            )
            .then(
                if (!isTvDevice) Modifier.pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragEnd = {
                            coroutineScope.launch {
                                if (dragOffset.value > dismissThreshold) {
                                    onBack()
                                } else {
                                    dragOffset.animateTo(0f, androidx.compose.animation.core.spring(
                                        dampingRatio = 0.7f,
                                        stiffness = 400f
                                    ))
                                }
                            }
                        },
                        onDragCancel = {
                            coroutineScope.launch {
                                dragOffset.animateTo(0f, androidx.compose.animation.core.spring())
                            }
                        },
                        onVerticalDrag = { _, dragAmount ->
                            coroutineScope.launch {
                                dragOffset.snapTo((dragOffset.value + dragAmount).coerceAtLeast(0f))
                            }
                        }
                    )
                } else Modifier
            )
            .background(Color.Black)
    ) {
        // Blurred album art background
        if (track?.coverArt != null) {
            CoverArt(
                coverArtId = track.coverArt,
                contentDescription = null,
                modifier = Modifier
                    .fillMaxSize()
                    .blur(80.dp),
                size = 150
            )
            // Dark overlay for readability
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                animatedDominant.copy(alpha = 0.7f),
                                Color.Black.copy(alpha = 0.85f),
                                Color.Black.copy(alpha = 0.95f)
                            )
                        )
                    )
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                animatedDominant.copy(alpha = 0.5f),
                                Color.Black
                            )
                        )
                    )
            )
        }

        // Content
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top bar: ChevDown + center "PLAYING FROM ALBUM / album title" + spacer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.Default.KeyboardArrowDown,
                        contentDescription = "Collapse",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(28.dp)
                    )
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.weight(1f)
                ) {
                    // The queue's real source; an album when every song in it is from one album.
                    val fromAlbum = queue.isNotEmpty() && queue.all { it.albumId == queue.first().albumId }
                    val playingFrom = queueSource
                        ?: if (fromAlbum) (track?.album ?: "") else "Your queue"
                    Text(
                        text = "Playing from",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = playingFrom,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.size(48.dp))
            }

            Spacer(modifier = Modifier.weight(0.4f))

            // Album art — large, centered, rounded with glow; the lyrics take its place when on.
            if (showLyrics) {
                LyricsPanel(
                    lyrics = lyrics?.takeIf { it.trackId == track?.id },
                    positionMs = positionMs,
                    accent = animatedAccent,
                    onSeek = { ms -> viewModel.seekTo(ms); positionMs = ms },
                    onSearchAgain = { track?.id?.let { viewModel.loadLyrics(it, refresh = true) } },
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                        .aspectRatio(1f),
                    contentAlignment = Alignment.Center
                ) {
                    // Glow layer behind album art
                    CoverArt(
                        coverArtId = track?.coverArt,
                        contentDescription = null,
                        modifier = Modifier
                            .matchParentSize()
                            .blur(50.dp)
                            .alpha(0.5f),
                        size = 300
                    )
                    // Main album art with shadow-like border
                    CoverArt(
                        coverArtId = track?.coverArt,
                        contentDescription = track?.album,
                        modifier = Modifier
                            .matchParentSize()
                            .clip(RoundedCornerShape(28.dp)),
                        size = 600
                    )
                }
            }

            Spacer(modifier = Modifier.weight(0.4f))

            // Track info in a glass card
            Surface(
                color = Color.White.copy(alpha = 0.06f),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)
                ) {
                    // Format badge inline with title
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = track?.title ?: "",
                            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                            color = Color.White,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (track?.suffix != null) {
                            Spacer(modifier = Modifier.width(8.dp))
                            val isLossless = track.suffix?.lowercase() in listOf("flac", "alac")
                            val tertiary = MaterialTheme.colorScheme.tertiary
                            Surface(
                                color = if (isLossless) tertiary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.10f),
                                shape = RoundedCornerShape(999.dp)
                            ) {
                                Text(
                                    text = listOfNotNull(
                                        track.suffix?.uppercase(),
                                        track.bitRate?.let { "${it}k" }
                                    ).joinToString(" "),
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (isLossless) tertiary else Color.White.copy(alpha = 0.75f),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = track?.artist ?: "",
                        style = MaterialTheme.typography.titleMedium,
                        color = animatedAccent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text(
                        text = buildString {
                            append(track?.album ?: "")
                            track?.year?.let { append(" · "); append(it) }
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White.copy(alpha = 0.5f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Seek bar — waveform or standard slider
            val sliderValue = if (isSeeking) {
                seekPosition
            } else if (durationMs > 0) {
                positionMs.toFloat() / durationMs.toFloat()
            } else {
                0f
            }

            val showWaveform = waveformEnabled && waveform != null && !isCasting

            Box(modifier = Modifier.fillMaxWidth()) {
                // Waveform visualization behind the slider
                if (showWaveform) {
                    com.zonik.app.ui.components.WaveformBars(
                        waveform = waveform!!,
                        progress = sliderValue,
                        activeColor = animatedAccent,
                        inactiveColor = Color.White.copy(alpha = 0.15f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(40.dp)
                            .align(Alignment.Center)
                    )
                }

                Slider(
                    value = sliderValue,
                    onValueChange = { value ->
                        isSeeking = true
                        seekPosition = value
                    },
                    onValueChangeFinished = {
                        val seekMs = (seekPosition * durationMs).toLong()
                        viewModel.seekTo(seekMs)
                        positionMs = seekMs
                        isSeeking = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                    thumb = {
                        Box(
                            modifier = Modifier.size(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(14.dp)
                                    .background(Color.White, CircleShape)
                            )
                        }
                    },
                    track = { sliderState ->
                        if (showWaveform) {
                            // Invisible track — waveform replaces it visually
                            Spacer(modifier = Modifier.fillMaxWidth().height(4.dp))
                        } else {
                            SliderDefaults.Track(
                                sliderState = sliderState,
                                colors = SliderDefaults.colors(
                                    activeTrackColor = animatedAccent,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.12f)
                                ),
                                thumbTrackGapSize = 0.dp,
                                drawStopIndicator = null
                            )
                        }
                    },
                    colors = SliderDefaults.colors(
                        activeTrackColor = animatedAccent,
                        inactiveTrackColor = Color.White.copy(alpha = 0.12f)
                    )
                )
            }

            // Time labels
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val displayPos = if (isSeeking) (seekPosition * durationMs).toLong() else positionMs
                // 12 sp+ with tabular figures: the elapsed time is read, and must not jitter.
                Text(
                    text = formatDurationMs(displayPos),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = Color.White.copy(alpha = 0.6f)
                )
                Text(
                    text = formatDurationMs(durationMs),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = Color.White.copy(alpha = 0.6f)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Primary controls — larger, more breathing room
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { viewModel.toggleShuffle() },
                    modifier = Modifier.semantics { stateDescription = if (shuffleEnabled) "On" else "Off" }
                ) {
                    Icon(
                        Icons.Default.Shuffle,
                        contentDescription = "Shuffle",
                        tint = if (shuffleEnabled) animatedAccent else Color.White.copy(alpha = 0.4f),
                        modifier = Modifier.size(24.dp)
                    )
                }

                IconButton(
                    onClick = { viewModel.skipPrevious() },
                    modifier = Modifier.size(60.dp)
                ) {
                    Icon(
                        Icons.Default.SkipPrevious,
                        contentDescription = "Previous",
                        tint = Color.White,
                        modifier = Modifier.size(40.dp)
                    )
                }

                // Play/Pause — palette primary with glow
                val primary = MaterialTheme.colorScheme.primary
                val onPrimary = MaterialTheme.colorScheme.onPrimary
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .clip(CircleShape)
                        .background(primary)
                        .clickable(role = Role.Button) { viewModel.togglePlayPause() },
                    contentAlignment = Alignment.Center
                ) {
                    if (isBuffering) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(36.dp),
                            strokeWidth = 3.dp,
                            color = onPrimary
                        )
                    } else {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = onPrimary,
                            modifier = Modifier.size(40.dp)
                        )
                    }
                }

                IconButton(
                    onClick = { viewModel.skipNext() },
                    modifier = Modifier.size(60.dp)
                ) {
                    Icon(
                        Icons.Default.SkipNext,
                        contentDescription = "Next",
                        tint = Color.White,
                        modifier = Modifier.size(40.dp)
                    )
                }

                IconButton(
                    onClick = { viewModel.cycleRepeat() },
                    modifier = Modifier.semantics {
                        stateDescription = when (repeatState) {
                            RepeatState.ONE -> "Repeat one song"
                            RepeatState.OFF -> "Off"
                            else -> "Repeat all"
                        }
                    }
                ) {
                    Icon(
                        imageVector = when (repeatState) {
                            RepeatState.ONE -> Icons.Default.RepeatOne
                            else -> Icons.Default.Repeat
                        },
                        contentDescription = "Repeat",
                        tint = if (repeatState != RepeatState.OFF) animatedAccent else Color.White.copy(alpha = 0.4f),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Secondary controls — glass pill bar
            Surface(
                color = Color.White.copy(alpha = 0.06f),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { viewModel.toggleStar() },
                        modifier = Modifier.semantics { stateDescription = if (isStarred) "On" else "Off" }
                    ) {
                        Icon(
                            imageVector = if (isStarred) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = "Favorite",
                            tint = if (isStarred) animatedAccent else Color.White.copy(alpha = 0.5f)
                        )
                    }

                    // Owner only: a family listener shouldn't find a bin next to the heart.
                    if (isAdmin) IconButton(onClick = { viewModel.toggleMarkForDeletion() }) {
                        Icon(
                            imageVector = if (isMarkedForDeletion) Icons.Default.Delete else Icons.Default.DeleteOutline,
                            contentDescription = if (isMarkedForDeletion) "Unmark for deletion" else "Mark for deletion",
                            tint = if (isMarkedForDeletion) MaterialTheme.colorScheme.error else Color.White.copy(alpha = 0.5f)
                        )
                    }

                    // Lyrics: swaps the cover for the words. Dim once we know the song has none.
                    val noLyrics = lyrics?.trackId == track?.id && lyrics?.status == LyricsStatus.NONE
                    IconButton(
                        onClick = { showLyrics = !showLyrics },
                        modifier = Modifier.semantics { stateDescription = if (showLyrics) "On" else "Off" }
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lyrics,
                            contentDescription = "Lyrics",
                            tint = when {
                                showLyrics -> animatedAccent
                                noLyrics -> Color.White.copy(alpha = 0.25f)
                                else -> Color.White.copy(alpha = 0.5f)
                            }
                        )
                    }

                    // Start Radio button
                    IconButton(
                        onClick = { viewModel.startRadio() },
                        enabled = !isLoadingRadio && track != null
                    ) {
                        if (isLoadingRadio) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = Color.White.copy(alpha = 0.5f)
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Sensors,
                                contentDescription = "Start radio",
                                tint = Color.White.copy(alpha = 0.5f)
                            )
                        }
                    }

                    // Cast button
                    val activityContext = LocalContext.current
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { _ ->
                            androidx.mediarouter.app.MediaRouteButton(activityContext).apply {
                                try {
                                    com.google.android.gms.cast.framework.CastButtonFactory.setUpMediaRouteButton(activityContext, this)
                                } catch (e: Exception) {
                                    com.zonik.app.data.DebugLog.w("NowPlaying", "Cast button setup failed: ${e.message}")
                                }
                            }
                        },
                        modifier = Modifier.size(48.dp)
                    )

                    IconButton(onClick = { showQueue = !showQueue }) {
                        Icon(
                            Icons.AutoMirrored.Filled.QueueMusic,
                            contentDescription = "Queue",
                            tint = if (showQueue) animatedAccent else Color.White.copy(alpha = 0.5f)
                        )
                    }
                }
            }

            // Casting indicator
            if (isCasting && castDeviceName != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    color = animatedAccent.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Cast,
                            contentDescription = null,
                            tint = animatedAccent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Casting to $castDeviceName",
                            style = MaterialTheme.typography.labelMedium,
                            color = animatedAccent
                        )
                    }
                }
            }

            // Connection error banner
            if (playbackError != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (playbackError?.contains("retrying") == true || playbackError?.contains("Slow") == true) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(
                            text = playbackError ?: "",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }

        // Queue bottom sheet: drag ≡ to reorder, swipe left to remove (with Undo), Clear.
        if (showQueue) {
            ModalBottomSheet(
                onDismissRequest = { showQueue = false },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
            ) {
                QueueSheet(
                    queue = queue,
                    currentId = track?.id,
                    source = queueSource,
                    viewModel = viewModel
                )
            }
        }
    }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.5f))
        Text(value, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.9f))
    }
}

/** The words of the song, scrolling with it when they are synced; a tap on a line seeks there. */
@Composable
private fun LyricsPanel(
    lyrics: Lyrics?,
    positionMs: Long,
    accent: Color,
    onSeek: (Long) -> Unit,
    onSearchAgain: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        when (lyrics?.status) {
            null, LyricsStatus.LOADING -> CircularProgressIndicator(color = accent)
            LyricsStatus.NONE, LyricsStatus.FAILED -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    if (lyrics.status == LyricsStatus.NONE) "No lyrics found for this song" else "Couldn't load the lyrics",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = onSearchAgain) { Text("Search again", color = accent) }
            }
            LyricsStatus.READY -> {
                val lines = lyrics.lines
                val current = if (lyrics.synced) lines.indexOfLast { it.ms in 0..positionMs } else -1
                val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                LaunchedEffect(current) {
                    if (current >= 0) listState.animateScrollToItem((current - 2).coerceAtLeast(0))
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(vertical = 12.dp)
                ) {
                    itemsIndexed(lines) { i, line ->
                        val past = lyrics.synced && i < current
                        val parsed = remember(line.text) { Karaoke.parse(line.text.ifBlank { "\u266A" }) }
                        val ink = MaterialTheme.colorScheme.onSurface
                        // The line being sung fills in word by word (estimated from line times
                        // unless the lyrics carry word stamps); the rest waits half-lit.
                        val shown: androidx.compose.ui.text.AnnotatedString =
                            if (lyrics.synced && i == current) {
                                val next = lines.getOrNull(i + 1)?.ms ?: -1L
                                val n = Karaoke.filled(parsed, line.ms, next, positionMs)
                                androidx.compose.ui.text.buildAnnotatedString {
                                    withStyle(androidx.compose.ui.text.SpanStyle(color = accent)) { append(parsed.text.take(n)) }
                                    withStyle(androidx.compose.ui.text.SpanStyle(color = ink.copy(alpha = 0.6f))) { append(parsed.text.drop(n)) }
                                }
                            } else androidx.compose.ui.text.AnnotatedString(parsed.text)
                        Text(
                            text = shown,
                            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                            color = when {
                                !lyrics.synced -> ink
                                i == current -> ink
                                past -> ink.copy(alpha = 0.35f)
                                else -> ink.copy(alpha = 0.55f)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (lyrics.synced && line.ms >= 0) Modifier.clickable { onSeek(line.ms) } else Modifier)
                        )
                    }
                }
            }
        }
    }
}

private data class QItem(val key: String, val track: Track)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun QueueSheet(
    queue: List<Track>,
    currentId: String?,
    source: String?,
    viewModel: NowPlayingViewModel
) {
    val offlineIds by viewModel.offlineTrackIds.collectAsStateWithLifecycle()
    val downloadStates by viewModel.downloadStates.collectAsStateWithLifecycle()
    val canEdit = viewModel.canEditQueue
    val scope = rememberCoroutineScope()

    // A local copy the drag reorders live; the player is told once, when the finger lifts.
    var items by remember(queue) { mutableStateOf(queue.mapIndexed { i, t -> QItem("$i-${t.id}", t) }) }
    val currentIndex = items.indexOfFirst { it.track.id == currentId }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var dragFrom by remember { mutableIntStateOf(-1) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val rowPx = with(androidx.compose.ui.platform.LocalDensity.current) { 64.dp.toPx() }

    var undo by remember { mutableStateOf<Pair<Int, Track>?>(null) }
    LaunchedEffect(undo) { if (undo != null) { delay(5000); undo = null } }

    val upNext = if (currentIndex >= 0) items.drop(currentIndex + 1) else items
    val minutesLeft = (upNext.sumOf { it.track.duration } + 59) / 60

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Up next", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = listOfNotNull(
                        source?.let { "Playing from $it" },
                        "${upNext.size} song${if (upNext.size == 1) "" else "s"}, $minutesLeft min"
                    ).joinToString(" \u00b7 "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            // Keep the queue on the phone (toggles between download and cancel).
            val allCached = queue.isNotEmpty() && queue.all { it.id in offlineIds }
            val anyDownloading = downloadStates.values.any { it == com.zonik.app.media.DownloadState.DOWNLOADING || it == com.zonik.app.media.DownloadState.QUEUED }
            IconButton(
                onClick = { if (anyDownloading) viewModel.cancelQueueDownloads() else viewModel.cacheQueueOffline() },
                enabled = !allCached
            ) {
                Icon(
                    when { allCached -> Icons.Default.CloudDone; anyDownloading -> Icons.Default.Close; else -> Icons.Default.CloudDownload },
                    contentDescription = when { allCached -> "Queue saved offline"; anyDownloading -> "Stop saving offline"; else -> "Save queue offline" },
                    tint = if (allCached) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (canEdit && upNext.isNotEmpty()) {
                TextButton(onClick = { viewModel.clearUpNext() }) { Text("Clear") }
            }
        }
        HorizontalDivider(color = Color.White.copy(alpha = 0.06f))

        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        LaunchedEffect(Unit) {
            if (currentIndex > 0) listState.scrollToItem((currentIndex - 1).coerceAtLeast(0))
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.85f),
            contentPadding = PaddingValues(bottom = 32.dp)
        ) {
            itemsIndexed(items, key = { _, it -> it.key }) { index, item ->
                val isCurrent = index == currentIndex
                val isPast = currentIndex >= 0 && index < currentIndex
                val dragging = item.key == draggingKey
                val dismissState = rememberSwipeToDismissBoxState(
                    confirmValueChange = { value ->
                        if (value == SwipeToDismissBoxValue.EndToStart) {
                            val at = items.indexOfFirst { it.key == item.key }
                            val removed = viewModel.removeQueueItem(at)
                            if (removed != null) undo = at to removed
                            removed != null
                        } else false
                    }
                )
                val row: @Composable () -> Unit = {
                    QueueRow(
                        track = item.track,
                        isCurrent = isCurrent,
                        isPast = isPast,
                        offline = item.track.id in offlineIds,
                        downloading = downloadStates[item.track.id] == com.zonik.app.media.DownloadState.DOWNLOADING,
                        onClick = { viewModel.skipToIndex(index) },
                        handle = if (canEdit && !isCurrent) Modifier.pointerInput(item.key) {
                            detectDragGestures(
                                onDragStart = {
                                    draggingKey = item.key
                                    dragFrom = items.indexOfFirst { it.key == item.key }
                                    dragOffset = 0f
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dragOffset += amount.y
                                    val cur = items.indexOfFirst { it.key == item.key }
                                    // Never move past the song that is playing.
                                    val target = when {
                                        dragOffset > rowPx / 2 && cur < items.lastIndex -> cur + 1
                                        dragOffset < -rowPx / 2 && cur > 0 -> cur - 1
                                        else -> cur
                                    }
                                    if (target != cur && target != items.indexOfFirst { it.track.id == currentId }) {
                                        items = items.toMutableList().apply { add(target, removeAt(cur)) }
                                        dragOffset += if (target > cur) -rowPx else rowPx
                                    }
                                },
                                onDragEnd = {
                                    val to = items.indexOfFirst { it.key == item.key }
                                    if (dragFrom >= 0 && to >= 0 && to != dragFrom) viewModel.moveQueueItem(dragFrom, to)
                                    draggingKey = null; dragOffset = 0f; dragFrom = -1
                                },
                                onDragCancel = {
                                    items = queue.mapIndexed { i, t -> QItem("$i-${t.id}", t) }
                                    draggingKey = null; dragOffset = 0f; dragFrom = -1
                                }
                            )
                        } else null
                    )
                }
                Box(
                    modifier = Modifier
                        .then(if (dragging) Modifier.zIndex(1f).graphicsLayer { translationY = dragOffset; shadowElevation = 8f } else Modifier.animateItem())
                ) {
                    if (canEdit && !isCurrent) {
                        SwipeToDismissBox(
                            state = dismissState,
                            enableDismissFromStartToEnd = false,
                            backgroundContent = {
                                Row(
                                    modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.errorContainer).padding(end = 24.dp),
                                    horizontalArrangement = Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Remove", color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.labelLarge)
                                    Spacer(Modifier.width(8.dp))
                                    Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
                                }
                            }
                        ) { row() }
                    } else row()
                }
            }
        }

        undo?.let { (at, t) ->
            Surface(color = MaterialTheme.colorScheme.inverseSurface, shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Removed \u201c${t.title}\u201d", color = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { viewModel.insertQueueItem(at, t); undo = null }) {
                        Text("Undo", color = MaterialTheme.colorScheme.inversePrimary)
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueRow(
    track: Track,
    isCurrent: Boolean,
    isPast: Boolean,
    offline: Boolean,
    downloading: Boolean,
    onClick: () -> Unit,
    handle: Modifier?
) {
    val accent = MaterialTheme.colorScheme.primary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .background(if (isCurrent) accent.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(start = 20.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CoverArt(coverArtId = track.coverArt, contentDescription = null,
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).alpha(if (isPast) 0.5f else 1f), size = 100)
        Column(Modifier.weight(1f).padding(start = 12.dp, end = 8.dp)) {
            Text(
                track.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = if (isCurrent) FontWeight.Bold else null),
                color = when { isCurrent -> accent; isPast -> MaterialTheme.colorScheme.onSurfaceVariant; else -> MaterialTheme.colorScheme.onSurface }
            )
            Text(
                if (isCurrent) "Now playing" else track.artist, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        when {
            offline -> Icon(Icons.Default.CloudDone, contentDescription = "Saved offline", modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
            downloading -> CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = accent)
        }
        if (isCurrent) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.GraphicEq, contentDescription = null, tint = accent)
            }
        } else if (handle != null) {
            Box(Modifier.size(48.dp).then(handle), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.DragHandle, contentDescription = "Drag to reorder ${track.title}",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else Spacer(Modifier.width(12.dp))
    }
}
