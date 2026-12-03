package com.zonik.app.ui.screens.library

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zonik.app.ui.theme.ZonikShapes
import androidx.hilt.navigation.compose.hiltViewModel
import kotlinx.coroutines.launch
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zonik.app.data.repository.LibraryRepository
import com.zonik.app.data.repository.SyncManager
import com.zonik.app.media.PlaybackManager
import com.zonik.core.model.Album
import com.zonik.core.model.Artist
import com.zonik.core.model.Genre
import com.zonik.core.model.Playlist
import com.zonik.core.model.Track
import com.zonik.app.ui.components.CoverArt
import com.zonik.app.ui.components.TrackDetailsSheet
import com.zonik.app.ui.util.formatDuration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class TrackSort(val label: String) {
    TITLE("Title"),
    ARTIST("Artist"),
    ALBUM("Album"),
    DURATION("Duration"),
    RECENT("Recently Added")
}

enum class AlbumSort(val label: String) {
    NAME("Name"),
    ARTIST("Artist"),
    YEAR("Year"),
    RECENT("Recently Added")
}

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val playbackManager: PlaybackManager,
    private val syncManager: SyncManager,
    accountManager: com.zonik.app.data.auth.AccountManager,
) : ViewModel() {

    /** Owner-only tools (Flagged, Mark for deletion) show only when this is true. */
    val isAdmin: StateFlow<Boolean> = accountManager.isAdmin

    val syncState = syncManager.syncState

    fun syncNow() {
        syncManager.startSync()
    }

    val artists = libraryRepository.getArtists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val albums = libraryRepository.getAlbums()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val tracks = libraryRepository.getAllTracks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val tracksRecentFirst = libraryRepository.getAllTracksRecentFirst()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _trackSort = MutableStateFlow(TrackSort.RECENT)
    val trackSort: StateFlow<TrackSort> = _trackSort.asStateFlow()

    private val _trackSortAsc = MutableStateFlow(false)
    val trackSortAsc: StateFlow<Boolean> = _trackSortAsc.asStateFlow()

    private val _trackFormatFilter = MutableStateFlow<String?>(null)
    val trackFormatFilter: StateFlow<String?> = _trackFormatFilter.asStateFlow()

    private val _albumSort = MutableStateFlow(AlbumSort.RECENT)
    val albumSort: StateFlow<AlbumSort> = _albumSort.asStateFlow()

    private val _albumSortAsc = MutableStateFlow(false)
    val albumSortAsc: StateFlow<Boolean> = _albumSortAsc.asStateFlow()

    fun setTrackSort(sort: TrackSort) {
        if (_trackSort.value == sort) {
            _trackSortAsc.value = !_trackSortAsc.value
        } else {
            _trackSort.value = sort
            _trackSortAsc.value = sort != TrackSort.RECENT
        }
    }

    fun setTrackFormatFilter(format: String?) {
        _trackFormatFilter.value = format
    }

    fun setAlbumSort(sort: AlbumSort) {
        if (_albumSort.value == sort) {
            _albumSortAsc.value = !_albumSortAsc.value
        } else {
            _albumSort.value = sort
            _albumSortAsc.value = sort != AlbumSort.RECENT
        }
    }

    private val _favorites = MutableStateFlow<List<Track>>(emptyList())
    val favorites: StateFlow<List<Track>> = _favorites.asStateFlow()

    private val _isLoadingFavorites = MutableStateFlow(false)
    val isLoadingFavorites: StateFlow<Boolean> = _isLoadingFavorites.asStateFlow()

    private val _genres = MutableStateFlow<List<Genre>>(emptyList())
    val genres: StateFlow<List<Genre>> = _genres.asStateFlow()

    private val _isLoadingGenres = MutableStateFlow(false)
    val isLoadingGenres: StateFlow<Boolean> = _isLoadingGenres.asStateFlow()

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()

    private val _isLoadingPlaylists = MutableStateFlow(false)
    val isLoadingPlaylists: StateFlow<Boolean> = _isLoadingPlaylists.asStateFlow()

    // A failed load is not "none": these say why, and the tab offers Retry.
    private val _favoritesError = MutableStateFlow<String?>(null)
    val favoritesError: StateFlow<String?> = _favoritesError.asStateFlow()
    private val _playlistsError = MutableStateFlow<String?>(null)
    val playlistsError: StateFlow<String?> = _playlistsError.asStateFlow()

    val flaggedTracks = libraryRepository.getTracksMarkedForDeletion()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val offlineTracks = libraryRepository.getOfflineCachedTracks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _isDeleting = MutableStateFlow(false)
    val isDeleting: StateFlow<Boolean> = _isDeleting.asStateFlow()

    private val _deleteResult = MutableStateFlow<String?>(null)
    val deleteResult: StateFlow<String?> = _deleteResult.asStateFlow()

    init {
        loadFavorites()
        loadGenres()
        loadPlaylists()
    }

    /** Plays [list] from [index], so playback continues through the list it was tapped in. */
    fun playFrom(list: List<Track>, index: Int, source: String) {
        playbackManager.playFrom(list, index, source)
    }

    fun playAllTracks() {
        val allTracks = tracks.value
        if (allTracks.isNotEmpty()) {
            playbackManager.playTracks(allTracks, startIndex = 0)
        }
    }

    fun shuffleAllTracks() {
        val allTracks = tracks.value
        if (allTracks.isNotEmpty()) {
            playbackManager.playTracks(allTracks.shuffled(), startIndex = 0)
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
        }
    }

    fun loadFavorites() {
        viewModelScope.launch {
            _isLoadingFavorites.value = true
            _favoritesError.value = null
            try {
                _favorites.value = libraryRepository.getStarredTracks()
            } catch (e: Exception) {
                _favoritesError.value = e.message ?: "The server didn't answer"
            } finally {
                _isLoadingFavorites.value = false
            }
        }
    }

    fun playAllFavorites() {
        val favs = _favorites.value
        if (favs.isNotEmpty()) {
            playbackManager.playTracks(favs, startIndex = 0)
        }
    }

    fun shuffleFavorites() {
        val favs = _favorites.value
        if (favs.isNotEmpty()) {
            playbackManager.playTracks(favs.shuffled(), startIndex = 0)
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

    fun playGenre(genre: String) {
        viewModelScope.launch {
            try {
                val tracks = libraryRepository.getRandomSongs(count = 100, genre = genre)
                if (tracks.isNotEmpty()) {
                    playbackManager.setShuffleEnabled(true)
                    playbackManager.playTracks(tracks)
                }
            } catch (_: Exception) {}
        }
    }

    fun playPlaylist(playlistId: String) {
        viewModelScope.launch {
            try {
                val tracks = libraryRepository.getPlaylistTracks(playlistId)
                if (tracks.isNotEmpty()) {
                    playbackManager.playTracks(tracks)
                }
            } catch (_: Exception) {}
        }
    }

    private fun loadGenres() {
        viewModelScope.launch {
            _isLoadingGenres.value = true
            try {
                _genres.value = libraryRepository.getGenres()
            } catch (_: Exception) {
                _genres.value = emptyList()
            } finally {
                _isLoadingGenres.value = false
            }
        }
    }

    fun loadPlaylists() {
        viewModelScope.launch {
            _isLoadingPlaylists.value = true
            _playlistsError.value = null
            try {
                _playlists.value = libraryRepository.getPlaylists()
            } catch (e: Exception) {
                _playlistsError.value = e.message ?: "The server didn't answer"
            } finally {
                _isLoadingPlaylists.value = false
            }
        }
    }

    fun deleteAllFlagged() {
        val trackIds = flaggedTracks.value.map { it.id }
        if (trackIds.isEmpty()) return
        viewModelScope.launch {
            _isDeleting.value = true
            try {
                libraryRepository.deleteTracksFromServer(trackIds)
                _deleteResult.value = "Deleted ${trackIds.size} tracks from server"
            } catch (e: Exception) {
                _deleteResult.value = "Delete failed: ${e.message}"
            } finally {
                _isDeleting.value = false
            }
        }
    }

    fun clearDeleteResult() {
        _deleteResult.value = null
    }
}

/** In display order: the tabs people use most first; Flagged is the owner's and shows only for them. */
enum class LibraryTab(val label: String) {
    TRACKS("Tracks"),
    ALBUMS("Albums"),
    ARTISTS("Artists"),
    PLAYLISTS("Playlists"),
    FAVORITES("Favorites"),
    GENRES("Genres"),
    OFFLINE("Offline"),
    FLAGGED("Flagged")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    onNavigateToAlbum: (String) -> Unit,
    onNavigateToArtist: (String) -> Unit,
    onNavigateToPlaylist: (String) -> Unit = {},
    requestedTab: LibraryTab? = null,
    onTabConsumed: () -> Unit = {},
    viewModel: LibraryViewModel = hiltViewModel()
) {
    val artists by viewModel.artists.collectAsStateWithLifecycle()
    val albums by viewModel.albums.collectAsStateWithLifecycle()
    val tracks by viewModel.tracks.collectAsStateWithLifecycle()
    val favorites by viewModel.favorites.collectAsStateWithLifecycle()
    val isLoadingFavorites by viewModel.isLoadingFavorites.collectAsStateWithLifecycle()
    val genres by viewModel.genres.collectAsStateWithLifecycle()
    val isLoadingGenres by viewModel.isLoadingGenres.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val isLoadingPlaylists by viewModel.isLoadingPlaylists.collectAsStateWithLifecycle()
    val favoritesError by viewModel.favoritesError.collectAsStateWithLifecycle()
    val playlistsError by viewModel.playlistsError.collectAsStateWithLifecycle()
    val tracksRecentFirst by viewModel.tracksRecentFirst.collectAsStateWithLifecycle()
    val flaggedTracks by viewModel.flaggedTracks.collectAsStateWithLifecycle()
    val offlineTracks by viewModel.offlineTracks.collectAsStateWithLifecycle()
    val isDeleting by viewModel.isDeleting.collectAsStateWithLifecycle()
    val deleteResult by viewModel.deleteResult.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val trackSort by viewModel.trackSort.collectAsStateWithLifecycle()
    val trackSortAsc by viewModel.trackSortAsc.collectAsStateWithLifecycle()
    val albumSort by viewModel.albumSort.collectAsStateWithLifecycle()
    val albumSortAsc by viewModel.albumSortAsc.collectAsStateWithLifecycle()

    val isAdmin by viewModel.isAdmin.collectAsStateWithLifecycle()
    val tabs = remember(isAdmin) { LibraryTab.entries.filter { isAdmin || it != LibraryTab.FLAGGED } }
    var selectedTabName by rememberSaveable { mutableStateOf(LibraryTab.TRACKS.name) }
    val selectedTab = tabs.indexOfFirst { it.name == selectedTabName }.coerceAtLeast(0)

    LaunchedEffect(requestedTab) {
        if (requestedTab != null) {
            selectedTabName = requestedTab.name
            onTabConsumed()
        }
    }

    com.zonik.app.ui.theme.WithNeutralScheme {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding()
    ) {
        // M3 small top app bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Your library",
                style = MaterialTheme.typography.titleLarge
            )
            Spacer(modifier = Modifier.weight(1f))
            com.zonik.app.voice.VoiceMicButton()
            com.zonik.app.ui.components.SyncStatusAction(syncState = syncState, onSync = viewModel::syncNow)
        }

            ScrollableTabRow(selectedTabIndex = selectedTab, edgePadding = 0.dp) {
                tabs.forEachIndexed { index, tab ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTabName = tab.name },
                        text = { Text(tab.label) }
                    )
                }
            }

            // The pull starts a background sync and springs back; the top bar shows its progress.
            PullToRefreshBox(
                isRefreshing = false,
                onRefresh = viewModel::syncNow,
                modifier = Modifier.fillMaxSize()
            ) {
                when (tabs[selectedTab]) {
                    LibraryTab.ARTISTS -> ArtistsTab(
                        artists = artists,
                        onArtistClick = onNavigateToArtist
                    )
                    LibraryTab.ALBUMS -> AlbumsTab(
                        albums = albums,
                        onAlbumClick = onNavigateToAlbum,
                        albumSort = albumSort,
                        albumSortAsc = albumSortAsc,
                        onSetSort = viewModel::setAlbumSort
                    )
                    LibraryTab.TRACKS -> TracksTab(
                        tracks = tracks,
                        tracksRecentFirst = tracksRecentFirst,
                        trackSort = trackSort,
                        trackSortAsc = trackSortAsc,
                        onSetSort = viewModel::setTrackSort,
                        onPlayAll = viewModel::playAllTracks,
                        onShuffleAll = viewModel::shuffleAllTracks,
                        onPlay = { list, index -> viewModel.playFrom(list, index, "Tracks") },
                        onPlayNext = viewModel::playNext,
                        onAddToQueue = viewModel::addToQueue,
                        onStartRadio = viewModel::startRadio,
                        onToggleMarkForDeletion = if (isAdmin) viewModel::toggleMarkForDeletion else null
                    )
                    LibraryTab.FAVORITES -> if (favoritesError != null && favorites.isEmpty()) LoadError(
                        what = "favorites", reason = favoritesError!!, onRetry = viewModel::loadFavorites
                    ) else FavoritesTab(
                        favorites = favorites,
                        isLoading = isLoadingFavorites,
                        viewModel = viewModel
                    )
                    LibraryTab.GENRES -> GenresTab(
                        genres = genres,
                        isLoading = isLoadingGenres,
                        onPlayGenre = viewModel::playGenre
                    )
                    LibraryTab.PLAYLISTS -> if (playlistsError != null && playlists.isEmpty()) LoadError(
                        what = "playlists", reason = playlistsError!!, onRetry = viewModel::loadPlaylists
                    ) else PlaylistsTab(
                        playlists = playlists,
                        isLoading = isLoadingPlaylists,
                        onPlayPlaylist = viewModel::playPlaylist,
                        onOpenPlaylist = onNavigateToPlaylist
                    )
                    LibraryTab.FLAGGED -> FlaggedTab(
                        tracks = flaggedTracks,
                        isDeleting = isDeleting,
                        deleteResult = deleteResult,
                        viewModel = viewModel
                    )
                    LibraryTab.OFFLINE -> OfflineTab(
                        tracks = offlineTracks,
                        viewModel = viewModel
                    )
                }
            }
    }
    }
}

@Composable
private fun ArtistsTab(
    artists: List<Artist>,
    onArtistClick: (String) -> Unit
) {
    if (artists.isEmpty()) {
        EmptyState(message = "No artists found")
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp)
    ) {
        items(artists, key = { it.id }) { artist ->
            ListItem(
                headlineContent = {
                    Text(
                        text = artist.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                supportingContent = {
                    Text(
                        text = "${artist.albumCount} album${if (artist.albumCount != 1) "s" else ""}"
                    )
                },
                leadingContent = {
                    CoverArt(
                        coverArtId = artist.coverArt,
                        contentDescription = artist.name,
                        modifier = Modifier.size(48.dp)
                    )
                },
                modifier = Modifier.clickable { onArtistClick(artist.id) }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlbumsTab(
    albums: List<Album>,
    onAlbumClick: (String) -> Unit,
    albumSort: AlbumSort,
    albumSortAsc: Boolean,
    onSetSort: (AlbumSort) -> Unit
) {
    if (albums.isEmpty()) {
        EmptyState(message = "No albums found")
        return
    }

    val sortedAlbums = remember(albums, albumSort, albumSortAsc) {
        val sorted = when (albumSort) {
            AlbumSort.NAME -> albums.sortedBy { it.name.lowercase() }
            AlbumSort.ARTIST -> albums.sortedBy { it.artist.lowercase() }
            AlbumSort.YEAR -> albums.sortedBy { it.year ?: 0 }
            AlbumSort.RECENT -> albums.sortedByDescending { it.created ?: "" }
        }
        // RECENT is newest first already, so descending keeps it and ascending reverses it;
        // the other sorts are ascending already.
        if (albumSort == AlbumSort.RECENT) { if (albumSortAsc) sorted.reversed() else sorted }
        else if (albumSortAsc) sorted else sorted.reversed()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        FlowRow(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            AlbumSort.entries.forEach { sort ->
                val selected = albumSort == sort
                FilterChip(
                    selected = selected,
                    onClick = { onSetSort(sort) },
                    label = { Text(sort.label, style = MaterialTheme.typography.labelMedium) },
                    shape = RoundedCornerShape(20.dp),
                    trailingIcon = if (selected) {
                        {
                            Icon(
                                if (albumSortAsc) Icons.Default.ArrowUpward else Icons.Default.ArrowDownward,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    } else null
                )
            }
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(sortedAlbums, key = { it.id }) { album ->
                AlbumGridCard(
                    album = album,
                    onClick = { onAlbumClick(album.id) }
                )
            }
        }
    }
}

@Composable
private fun AlbumGridCard(
    album: Album,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = ZonikShapes.cardShape
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            CoverArt(
                coverArtId = album.coverArt,
                contentDescription = null,
                size = 400,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(ZonikShapes.coverArtShape)
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = album.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = album.artist,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            album.year?.let { year ->
                Text(
                    text = year.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun GenresTab(
    genres: List<Genre>,
    isLoading: Boolean,
    onPlayGenre: (String) -> Unit
) {
    if (isLoading) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator()
        }
        return
    }

    if (genres.isEmpty()) {
        EmptyState(message = "No genres found")
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp)
    ) {
        items(genres, key = { it.name }) { genre ->
            ListItem(
                headlineContent = {
                    Text(
                        text = genre.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                supportingContent = {
                    Text(
                        text = "${genre.songCount} song${if (genre.songCount != 1) "s" else ""} · " +
                            "${genre.albumCount} album${if (genre.albumCount != 1) "s" else ""}"
                    )
                },
                trailingContent = {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = "Play",
                        tint = MaterialTheme.colorScheme.primary
                    )
                },
                modifier = Modifier.clickable { onPlayGenre(genre.name) }
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun TracksTab(
    tracks: List<Track>,
    tracksRecentFirst: List<Track>,
    trackSort: TrackSort,
    trackSortAsc: Boolean,
    onSetSort: (TrackSort) -> Unit,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
    onPlay: (List<Track>, Int) -> Unit,
    onPlayNext: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    onStartRadio: (Track) -> Unit,
    onToggleMarkForDeletion: ((Track) -> Unit)? = null
) {
    if (tracks.isEmpty()) {
        EmptyState(message = "No tracks found")
        return
    }

    // Apply sort
    val sortedTracks = remember(tracks, tracksRecentFirst, trackSort, trackSortAsc) {
        val sorted = when (trackSort) {
            TrackSort.TITLE -> tracks.sortedBy { it.title.lowercase() }
            TrackSort.ARTIST -> tracks.sortedBy { it.artist.lowercase() }
            TrackSort.ALBUM -> tracks.sortedWith(compareBy({ it.album.lowercase() }, { it.track ?: 0 }))
            TrackSort.DURATION -> tracks.sortedBy { it.duration }
            TrackSort.RECENT -> tracksRecentFirst
        }
        if (trackSort == TrackSort.RECENT) { if (trackSortAsc) sorted.reversed() else sorted }
        else if (trackSortAsc) sorted else sorted.reversed()
    }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    // Build letter index for alpha scroll (only when sorted by title or artist)
    val letterIndex = remember(sortedTracks, trackSort) {
        if (trackSort != TrackSort.RECENT && trackSort != TrackSort.DURATION) {
            val map = mutableMapOf<Char, Int>()
            val headerOffset = 2 // the Play all row, then the count-and-sort row
            sortedTracks.forEachIndexed { index, track ->
                val letter = when (trackSort) {
                    TrackSort.TITLE -> track.title.firstOrNull()?.uppercaseChar() ?: '#'
                    TrackSort.ARTIST -> track.artist.firstOrNull()?.uppercaseChar() ?: '#'
                    TrackSort.ALBUM -> track.album.firstOrNull()?.uppercaseChar() ?: '#'
                    else -> '#'
                }
                val ch = if (letter.isLetter()) letter else '#'
                if (ch !in map) map[ch] = index + headerOffset
            }
            map
        } else emptyMap()
    }

    val hasAlphaBar = letterIndex.isNotEmpty()
    // Hoist the alternating row backgrounds so they're computed once, not per row.
    val rowBgEven = Color.White.copy(alpha = 0.03f)
    val rowBgOdd = Color.Transparent
    Box(modifier = Modifier.fillMaxSize()) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 0.dp, top = 4.dp, end = if (hasAlphaBar) 28.dp else 0.dp, bottom = 4.dp)
    ) {
        // Play All / Shuffle row
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onPlayAll,
                    shape = ZonikShapes.buttonShape,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Play all")
                }
                FilledTonalButton(
                    onClick = onShuffleAll,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Shuffle")
                }
            }
        }

        // Count and sort share one line; the five sort chips used to wrap onto two rows
        // and push the list down before the first track.
        item {
            var sortMenuOpen by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "%,d tracks".format(sortedTracks.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Box {
                    TextButton(onClick = { sortMenuOpen = true }) {
                        Icon(Icons.Default.Sort, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(trackSort.label)
                        Icon(
                            if (trackSortAsc) Icons.Default.ArrowUpward else Icons.Default.ArrowDownward,
                            contentDescription = if (trackSortAsc) "ascending" else "descending",
                            modifier = Modifier.padding(start = 4.dp).size(16.dp)
                        )
                    }
                    DropdownMenu(expanded = sortMenuOpen, onDismissRequest = { sortMenuOpen = false }) {
                        TrackSort.entries.forEach { sort ->
                            val selected = trackSort == sort
                            DropdownMenuItem(
                                text = { Text(sort.label) },
                                onClick = { onSetSort(sort); sortMenuOpen = false },
                                trailingIcon = if (selected) {
                                    {
                                        Icon(
                                            if (trackSortAsc) Icons.Default.ArrowUpward else Icons.Default.ArrowDownward,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                } else null
                            )
                        }
                    }
                }
            }
        }

        itemsIndexed(sortedTracks, key = { _, track -> track.id }) { index, track ->
            var showMenu by remember { mutableStateOf(false) }
            var showDetails by remember { mutableStateOf(false) }
            val rowBg = if (index % 2 == 0) rowBgEven else rowBgOdd

            Box {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = rowBg),
                    headlineContent = {
                        Text(
                            text = track.title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (track.markedForDeletion) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurface
                        )
                    },
                    supportingContent = {
                        Text(
                            text = "${track.artist} · ${track.album}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingContent = {
                        CoverArt(
                            coverArtId = track.coverArt,
                            contentDescription = null,
                            modifier = Modifier.size(56.dp).clip(RoundedCornerShape(10.dp))
                        )
                    },
                    trailingContent = {
                        Column(horizontalAlignment = Alignment.End) {
                            val durationLabel = remember(track.duration) { formatDuration(track.duration) }
                            Text(
                                text = durationLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            track.suffix?.uppercase()?.let { fmt ->
                                Surface(
                                    shape = MaterialTheme.shapes.extraSmall,
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    modifier = Modifier.padding(top = 2.dp)
                                ) {
                                    Text(
                                        text = fmt,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                    },
                    modifier = Modifier.combinedClickable(
                        onClick = { onPlay(sortedTracks, index) },
                        onLongClick = { showMenu = true }
                    )
                )

                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("Play") },
                        onClick = { showMenu = false; onPlay(sortedTracks, index) },
                        leadingIcon = { Icon(Icons.Default.PlayArrow, contentDescription = null) }
                    )
                    DropdownMenuItem(
                        text = { Text("Play next") },
                        onClick = { showMenu = false; onPlayNext(track) },
                        leadingIcon = { Icon(Icons.Default.QueuePlayNext, contentDescription = null) }
                    )
                    DropdownMenuItem(
                        text = { Text("Add to queue") },
                        onClick = { showMenu = false; onAddToQueue(track) },
                        leadingIcon = { Icon(Icons.Default.AddToQueue, contentDescription = null) }
                    )
                    DropdownMenuItem(
                        text = { Text("Start radio") },
                        onClick = { showMenu = false; onStartRadio(track) },
                        leadingIcon = { Icon(Icons.Default.Sensors, contentDescription = null) }
                    )
                    DropdownMenuItem(
                        text = { Text("Track details") },
                        onClick = { showMenu = false; showDetails = true },
                        leadingIcon = { Icon(Icons.Default.Info, contentDescription = null) }
                    )
                    if (onToggleMarkForDeletion != null) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                if (track.markedForDeletion) "Unmark for deletion" else "Mark for deletion",
                                color = if (!track.markedForDeletion) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                            )
                        },
                        onClick = { showMenu = false; onToggleMarkForDeletion(track) },
                        leadingIcon = {
                            Icon(
                                if (track.markedForDeletion) Icons.Default.RestoreFromTrash else Icons.Default.DeleteOutline,
                                contentDescription = null,
                                tint = if (!track.markedForDeletion) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    )
                    }
                }

                if (showDetails) {
                    TrackDetailsSheet(track = track, onDismiss = { showDetails = false })
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(80.dp))
        }
    }

    // Alpha scroll sidebar — draggable (hidden on TV, not usable with D-pad)
    if (letterIndex.isNotEmpty() && !com.zonik.app.ui.util.isTv()) {
        val letters = letterIndex.keys.sorted()
        var isDragging by remember { mutableStateOf(false) }
        var activeLetter by remember { mutableStateOf<Char?>(null) }

        Column(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 2.dp)
                .background(
                    MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)
                )
                .padding(vertical = 4.dp)
                .pointerInput(letters) {
                    detectVerticalDragGestures(
                        onDragStart = { offset ->
                            isDragging = true
                            val letterHeight = size.height.toFloat() / letters.size
                            val index = (offset.y / letterHeight).toInt().coerceIn(0, letters.lastIndex)
                            val letter = letters[index]
                            activeLetter = letter
                            letterIndex[letter]?.let { idx ->
                                coroutineScope.launch { listState.scrollToItem(idx) }
                            }
                        },
                        onDragEnd = {
                            isDragging = false
                            activeLetter = null
                        },
                        onDragCancel = {
                            isDragging = false
                            activeLetter = null
                        },
                        onVerticalDrag = { _, _ ->
                            // handled via pointer position in onDragStart-like logic below
                        }
                    )
                }
                .pointerInput(letters) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (isDragging && event.changes.isNotEmpty()) {
                                val y = event.changes.first().position.y
                                val letterHeight = size.height.toFloat() / letters.size
                                val index = (y / letterHeight).toInt().coerceIn(0, letters.lastIndex)
                                val letter = letters[index]
                                if (letter != activeLetter) {
                                    activeLetter = letter
                                    letterIndex[letter]?.let { idx ->
                                        coroutineScope.launch { listState.scrollToItem(idx) }
                                    }
                                }
                            }
                        }
                    }
                },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            letters.forEach { letter ->
                Text(
                    text = letter.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (letter == activeLetter) androidx.compose.ui.text.font.FontWeight.Bold else null,
                    color = if (letter == activeLetter) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clickable {
                            letterIndex[letter]?.let { index ->
                                coroutineScope.launch { listState.scrollToItem(index) }
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 1.dp)
                )
            }
        }

        // Show active letter indicator while dragging
        if (isDragging && activeLetter != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(64.dp)
                    .background(
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.9f),
                        shape = androidx.compose.foundation.shape.CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = activeLetter.toString(),
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    }
    } // close Box
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FavoritesTab(
    favorites: List<Track>,
    isLoading: Boolean,
    viewModel: LibraryViewModel
) {
    if (isLoading) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator()
        }
        return
    }

    if (favorites.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.Default.FavoriteBorder,
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "No favorites yet",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Star tracks to see them here",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    val rowBgEven = Color.White.copy(alpha = 0.03f)
    val rowBgOdd = Color.Transparent
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 4.dp)
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = { viewModel.playAllFavorites() },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Play all")
                }
                FilledTonalButton(
                    onClick = { viewModel.shuffleFavorites() },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Shuffle")
                }
            }
        }

        item {
            Text(
                text = "${favorites.size} starred track${if (favorites.size != 1) "s" else ""}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }

        itemsIndexed(favorites, key = { _, track -> track.id }) { index, track ->
            var showMenu by remember { mutableStateOf(false) }
            val rowBg = if (index % 2 == 0) rowBgEven else rowBgOdd

            Box {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = rowBg),
                    headlineContent = {
                        Text(
                            text = track.title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (track.markedForDeletion) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurface
                        )
                    },
                    supportingContent = {
                        Text(
                            text = "${track.artist} · ${track.album}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingContent = {
                        CoverArt(
                            coverArtId = track.coverArt,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp)
                        )
                    },
                    trailingContent = {
                        Icon(
                            Icons.Default.Favorite,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    modifier = Modifier.combinedClickable(
                        onClick = { viewModel.playFrom(favorites, index, "Favorites") },
                        onLongClick = { showMenu = true }
                    )
                )

                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("Play") },
                        onClick = { showMenu = false; viewModel.playFrom(favorites, index, "Favorites") },
                        leadingIcon = { Icon(Icons.Default.PlayArrow, contentDescription = null) }
                    )
                    DropdownMenuItem(
                        text = { Text("Play next") },
                        onClick = { showMenu = false; viewModel.playNext(track) },
                        leadingIcon = { Icon(Icons.Default.QueuePlayNext, contentDescription = null) }
                    )
                    DropdownMenuItem(
                        text = { Text("Add to queue") },
                        onClick = { showMenu = false; viewModel.addToQueue(track) },
                        leadingIcon = { Icon(Icons.Default.AddToQueue, contentDescription = null) }
                    )
                    DropdownMenuItem(
                        text = { Text("Start radio") },
                        onClick = { showMenu = false; viewModel.startRadio(track) },
                        leadingIcon = { Icon(Icons.Default.Sensors, contentDescription = null) }
                    )
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(80.dp))
        }
    }
}

@Composable
private fun PlaylistsTab(
    playlists: List<Playlist>,
    isLoading: Boolean,
    onPlayPlaylist: (String) -> Unit,
    onOpenPlaylist: (String) -> Unit = {}
) {
    if (isLoading) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator()
        }
        return
    }

    if (playlists.isEmpty()) {
        EmptyState(message = "No playlists found")
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp)
    ) {
        items(playlists, key = { it.id }) { playlist ->
            ListItem(
                headlineContent = {
                    Text(
                        text = playlist.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                supportingContent = {
                    Text(
                        text = "${playlist.songCount} track${if (playlist.songCount != 1) "s" else ""}"
                    )
                },
                leadingContent = {
                    CoverArt(
                        coverArtId = playlist.coverArt,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp)
                    )
                },
                // The row opens the playlist; the button keeps one-tap play.
                trailingContent = {
                    IconButton(onClick = { onPlayPlaylist(playlist.id) }) {
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = "Play ${playlist.name}",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                modifier = Modifier.clickable { onOpenPlaylist(playlist.id) }
            )
        }
    }
}

@Composable
private fun LoadError(what: String, reason: String, onRetry: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "Couldn't load your $what",
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = reason,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(12.dp))
            FilledTonalButton(onClick = onRetry) { Text("Retry") }
        }
    }
}

@Composable
private fun EmptyState(message: String) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun FlaggedTab(
    tracks: List<Track>,
    isDeleting: Boolean,
    deleteResult: String?,
    viewModel: LibraryViewModel
) {
    var showConfirmDialog by remember { mutableStateOf(false) }

    if (deleteResult != null) {
        LaunchedEffect(deleteResult) {
            kotlinx.coroutines.delay(3000)
            viewModel.clearDeleteResult()
        }
    }

    if (tracks.isEmpty() && !isDeleting) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = if (deleteResult != null) deleteResult else "No flagged tracks",
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (deleteResult != null) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    if (showConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmDialog = false },
            title = { Text("Delete ${tracks.size} tracks?") },
            text = { Text("This will permanently delete these tracks from the Zonik server. This cannot be undone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirmDialog = false
                        viewModel.deleteAllFlagged()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    val rowBgEven = Color.White.copy(alpha = 0.03f)
    val rowBgOdd = Color.Transparent
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 4.dp)
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { showConfirmDialog = true },
                    enabled = !isDeleting,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.weight(1f)
                ) {
                    if (isDeleting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onError
                        )
                    } else {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (isDeleting) "Deleting..." else "Delete All from Server")
                }
            }
        }

        if (deleteResult != null) {
            item {
                Text(
                    text = deleteResult,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
        }

        item {
            Text(
                text = "${tracks.size} flagged track${if (tracks.size != 1) "s" else ""}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }

        itemsIndexed(tracks, key = { _, track -> track.id }) { index, track ->
            val rowBg = if (index % 2 == 0) rowBgEven else rowBgOdd
            ListItem(
                colors = ListItemDefaults.colors(containerColor = rowBg),
                leadingContent = {
                    CoverArt(
                        coverArtId = track.coverArt,
                        contentDescription = track.title,
                        size = 48,
                        modifier = Modifier.clip(ZonikShapes.coverArtShape)
                    )
                },
                headlineContent = {
                    Text(
                        text = track.title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.error
                    )
                },
                supportingContent = {
                    Text(
                        text = "${track.artist} · ${track.album}",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall
                    )
                },
                trailingContent = {
                    IconButton(onClick = { viewModel.toggleMarkForDeletion(track) }) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Unflag",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            )
        }
    }
}

@Composable
private fun OfflineTab(
    tracks: List<Track>,
    viewModel: LibraryViewModel
) {
    if (tracks.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.Default.CloudDone,
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "No offline tracks",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Enable offline caching in Settings",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    Column {
        Text(
            text = "${tracks.size} tracks available offline",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 80.dp)
        ) {
            itemsIndexed(tracks, key = { _, it -> it.id }) { index, track ->
                ListItem(
                    headlineContent = {
                        Text(
                            text = track.title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    supportingContent = {
                        Text(
                            text = "${track.artist} · ${track.album}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall
                        )
                    },
                    leadingContent = {
                        Icon(
                            Icons.Default.CloudDone,
                            contentDescription = "Offline",
                            tint = Color(0xFF4CAF50),
                            modifier = Modifier.size(24.dp)
                        )
                    },
                    modifier = Modifier.clickable { viewModel.playFrom(tracks, index, "Offline") }
                )
            }
        }
    }
}
