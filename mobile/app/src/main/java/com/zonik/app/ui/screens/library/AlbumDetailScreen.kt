package com.zonik.app.ui.screens.library

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import kotlinx.coroutines.flow.stateIn
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zonik.app.data.repository.LibraryRepository
import com.zonik.app.media.PlaybackManager
import com.zonik.core.model.Album
import com.zonik.core.model.Track
import com.zonik.app.ui.components.CoverArt
import com.zonik.app.ui.theme.ZonikColors
import com.zonik.app.ui.theme.ZonikShapes
import com.zonik.app.ui.util.formatDuration
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AlbumDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val libraryRepository: LibraryRepository,
    private val playbackManager: PlaybackManager,
    private val offlineCacheManager: com.zonik.app.media.OfflineCacheManager,
    accountManager: com.zonik.app.data.auth.AccountManager,
) : ViewModel() {

    /** Mark for deletion is the owner's tool. */
    val isAdmin = accountManager.isAdmin

    private val albumId: String = checkNotNull(savedStateHandle["albumId"])

    private val _album = MutableStateFlow<Album?>(null)
    val album: StateFlow<Album?> = _album.asStateFlow()

    private val _tracks = MutableStateFlow<List<Track>>(emptyList())
    val tracks: StateFlow<List<Track>> = _tracks.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** The artist's other albums, for the "More by" row under the tracks. */
    private val _moreByArtist = MutableStateFlow<List<Album>>(emptyList())
    val moreByArtist: StateFlow<List<Album>> = _moreByArtist.asStateFlow()

    /** Whether the whole album is kept on the phone, on its way, or not. */
    val offlineState: StateFlow<AlbumOffline> = kotlinx.coroutines.flow.combine(
        _tracks, offlineCacheManager.offlineTrackIds, offlineCacheManager.downloadStates
    ) { tracks, saved, states ->
        when {
            tracks.isEmpty() -> AlbumOffline.NONE
            tracks.all { it.id in saved } -> AlbumOffline.SAVED
            tracks.any { states[it.id] == com.zonik.app.media.DownloadState.QUEUED ||
                states[it.id] == com.zonik.app.media.DownloadState.DOWNLOADING } -> AlbumOffline.SAVING
            else -> AlbumOffline.NONE
        }
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5000), AlbumOffline.NONE)

    fun toggleOffline() {
        val ids = _tracks.value.map { it.id }
        if (offlineState.value == AlbumOffline.SAVED) ids.forEach(offlineCacheManager::removeTrack)
        else offlineCacheManager.downloadTracks(ids)
    }

    init {
        loadAlbumDetail()
    }

    private fun loadAlbumDetail() {
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val (album, tracks) = libraryRepository.getAlbumDetail(albumId)
                _album.value = album
                _tracks.value = tracks
                album.artistId?.let { artistId ->
                    launch {
                        _moreByArtist.value = try {
                            libraryRepository.getArtistDetail(artistId).second
                                .filter { it.id != album.id }
                                .sortedByDescending { it.year ?: 0 }
                        } catch (_: Exception) { emptyList() }
                    }
                }
            } catch (e: Exception) {
                _error.value = e.message ?: "Couldn't load album"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun playAll() {
        val tracks = _tracks.value
        if (tracks.isNotEmpty()) {
            playbackManager.playTracks(tracks, startIndex = 0)
        }
    }

    fun shuffle() {
        val tracks = _tracks.value
        if (tracks.isNotEmpty()) {
            playbackManager.playTracks(tracks.shuffled(), startIndex = 0)
        }
    }

    fun playFromTrack(index: Int) {
        val tracks = _tracks.value
        if (index in tracks.indices) {
            playbackManager.playTracks(tracks, startIndex = index)
        }
    }

    fun playNext(track: Track) {
        playbackManager.playNext(track)
    }

    fun addToQueue(track: Track) {
        playbackManager.addToQueue(track)
    }

    fun toggleMarkForDeletion(track: Track) {
        viewModelScope.launch {
            if (track.markedForDeletion) {
                libraryRepository.unmarkForDeletion(track.id)
            } else {
                libraryRepository.markForDeletion(track.id)
            }
            // Refresh tracks to reflect the change
            _tracks.value = _tracks.value.map {
                if (it.id == track.id) it.copy(markedForDeletion = !track.markedForDeletion) else it
            }
        }
    }

    fun startRadio(track: Track) {
        viewModelScope.launch {
            try {
                val radioTracks = libraryRepository.startRadio(track.id, track.genre, track.artistId)
                if (radioTracks.isNotEmpty()) {
                    playbackManager.playTracks(radioTracks)
                }
            } catch (_: Exception) {}
        }
    }

    fun star() {
        viewModelScope.launch {
            val currentAlbum = _album.value ?: return@launch
            try {
                val saved = if (currentAlbum.starred) {
                    libraryRepository.unstar(currentAlbum.id, isAlbum = true)
                } else {
                    libraryRepository.star(currentAlbum.id, isAlbum = true)
                }
                if (saved) _album.value = currentAlbum.copy(starred = !currentAlbum.starred)
            } catch (_: Exception) {
                // Silently fail
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun AlbumDetailScreen(
    onNavigateBack: () -> Unit,
    onNavigateToArtist: (String) -> Unit,
    onNavigateToAlbum: (String) -> Unit = {},
    viewModel: AlbumDetailViewModel = hiltViewModel()
) {
    val album by viewModel.album.collectAsStateWithLifecycle()
    val tracks by viewModel.tracks.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                windowInsets = WindowInsets.statusBars,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent
                )
            )
        }
    ) { padding ->
        when {
            isLoading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }
            error != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = error ?: "Error",
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
            else -> {
                val isAdmin by viewModel.isAdmin.collectAsStateWithLifecycle()
                val moreByArtist by viewModel.moreByArtist.collectAsStateWithLifecycle()
                val offlineState by viewModel.offlineState.collectAsStateWithLifecycle()
                AlbumDetailContent(
                    moreByArtist = moreByArtist,
                    onAlbumClick = onNavigateToAlbum,
                    offlineState = offlineState,
                    onToggleOffline = viewModel::toggleOffline,
                    album = album,
                    tracks = tracks,
                    onPlayAll = viewModel::playAll,
                    onShuffle = viewModel::shuffle,
                    onStar = viewModel::star,
                    onTrackClick = viewModel::playFromTrack,
                    onPlayNext = viewModel::playNext,
                    onAddToQueue = viewModel::addToQueue,
                    onGoToArtist = onNavigateToArtist,
                    onToggleMarkForDeletion = if (isAdmin) viewModel::toggleMarkForDeletion else null,
                    onStartRadio = viewModel::startRadio,
                    modifier = Modifier.padding(padding)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AlbumDetailContent(
    album: Album?,
    tracks: List<Track>,
    onPlayAll: () -> Unit,
    onShuffle: () -> Unit,
    onStar: () -> Unit,
    onTrackClick: (Int) -> Unit,
    onPlayNext: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    onGoToArtist: (String) -> Unit,
    onToggleMarkForDeletion: ((Track) -> Unit)?,
    onStartRadio: (Track) -> Unit,
    modifier: Modifier = Modifier,
    moreByArtist: List<Album> = emptyList(),
    onAlbumClick: (String) -> Unit = {},
    offlineState: AlbumOffline = AlbumOffline.NONE,
    onToggleOffline: () -> Unit = {},
) {
    LazyColumn(
        modifier = modifier.fillMaxSize()
    ) {
        // Album header
        item {
            AlbumHeader(album = album, onStar = onStar, onGoToArtist = onGoToArtist)
        }

        // Action buttons
        item {
            ActionButtons(
                onPlayAll = onPlayAll,
                onShuffle = onShuffle,
                onStar = onStar,
                isStarred = album?.starred == true,
                offlineState = offlineState,
                onToggleOffline = onToggleOffline
            )
        }

        // Track list
        val actions = com.zonik.app.ui.components.SongActions(
            onPlayNext = onPlayNext, onAddToQueue = onAddToQueue, onStartRadio = onStartRadio,
            onGoToArtist = onGoToArtist, onToggleMarkForDeletion = onToggleMarkForDeletion,
        )
        itemsIndexed(tracks, key = { _, track -> track.id }) { index, track ->
            com.zonik.app.ui.components.SongRow(
                track = track,
                onClick = { onTrackClick(index) },
                actions = actions,
                leading = com.zonik.app.ui.components.SongLeading.Number(track.track),
                // On a single-artist album the artist is already in the header; repeating it on
                // every row is noise. Compilations and featured artists still show it.
                subtitle = track.artist.takeIf { it.isNotBlank() && it != album?.artist },
                backgroundColor = if (index % 2 == 0) Color.White.copy(alpha = 0.03f) else Color.Transparent,
            )
        }

        if (moreByArtist.isNotEmpty()) {
            item {
                Text(
                    text = "More by ${album?.artist.orEmpty()}",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp)
                )
                androidx.compose.foundation.lazy.LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(moreByArtist.size, key = { moreByArtist[it].id }) { i ->
                        val a = moreByArtist[i]
                        Column(
                            modifier = Modifier
                                .width(132.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onAlbumClick(a.id) }
                        ) {
                            CoverArt(
                                coverArtId = a.coverArt,
                                contentDescription = null,
                                modifier = Modifier.size(132.dp).clip(RoundedCornerShape(12.dp))
                            )
                            Text(a.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                            Text(a.year?.toString() ?: "", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }

        // Bottom spacing for mini player
        item {
            Spacer(modifier = Modifier.height(80.dp))
        }
    }
}

@Composable
private fun AlbumHeader(album: Album?, onStar: () -> Unit, onGoToArtist: (String) -> Unit = {}) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Album art with glow effect
        Box(
            contentAlignment = Alignment.Center
        ) {
            // Glow layer (blurred, semi-transparent copy behind)
            CoverArt(
                coverArtId = album?.coverArt,
                contentDescription = null,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp)
                    .aspectRatio(1f)
                    .blur(40.dp)
                    .graphicsLayer(alpha = 0.4f),
                size = 600
            )
            // Main album art
            CoverArt(
                coverArtId = album?.coverArt,
                contentDescription = album?.name,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp)
                    .aspectRatio(1f)
                    .clip(ZonikShapes.coverArtLargeShape),
                size = 600
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = album?.name ?: "",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(modifier = Modifier.height(4.dp))

        val artistId = album?.artistId
        Text(
            text = (album?.artist ?: "") + if (artistId != null) "  \u203a" else "",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (artistId != null) Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClickLabel = "Open artist") { onGoToArtist(artistId) }
                .padding(horizontal = 8.dp, vertical = 6.dp) else Modifier
        )

        val details = buildList {
            album?.year?.let { add(it.toString()) }
            album?.genre?.let { add(it) }
            album?.let {
                add("${it.songCount} track${if (it.songCount != 1) "s" else ""}")
                add(formatDuration(it.duration))
            }
        }

        if (details.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = details.joinToString(" \u00b7 "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ActionButtons(
    onPlayAll: () -> Unit,
    onShuffle: () -> Unit,
    onStar: () -> Unit,
    isStarred: Boolean,
    offlineState: AlbumOffline = AlbumOffline.NONE,
    onToggleOffline: () -> Unit = {}
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Play all in the album scheme's primary, whose text colour is picked for contrast (the
        // old fixed gradient with white text measured 2.5:1).
        Button(
            onClick = onPlayAll,
            shape = ZonikShapes.buttonShape
        ) {
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text("Play all")
        }
        // Shuffle
        FilledTonalButton(onClick = onShuffle) {
            Icon(
                imageVector = Icons.Default.Shuffle,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text("Shuffle")
        }
        // Star in circular surface
        Surface(
            onClick = onStar,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(40.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (isStarred) Icons.Default.Star else Icons.Default.StarBorder,
                    contentDescription = if (isStarred) "Unstar" else "Star",
                    tint = if (isStarred) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        // Keep the whole album on the phone for listening without a connection.
        IconButton(onClick = onToggleOffline, enabled = offlineState != AlbumOffline.SAVING) {
            when (offlineState) {
                AlbumOffline.SAVING -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                AlbumOffline.SAVED -> Icon(Icons.Default.DownloadDone, contentDescription = "Saved offline, tap to remove",
                    tint = MaterialTheme.colorScheme.primary)
                AlbumOffline.NONE -> Icon(Icons.Default.DownloadForOffline, contentDescription = "Keep offline",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

enum class AlbumOffline { NONE, SAVING, SAVED }

