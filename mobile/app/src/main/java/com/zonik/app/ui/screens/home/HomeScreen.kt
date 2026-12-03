package com.zonik.app.ui.screens.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.zonik.app.ui.theme.ZonikShapes
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.zonik.app.data.DebugLog
import com.zonik.app.data.repository.LibraryRepository
import com.zonik.app.data.repository.SyncManager
import com.zonik.app.data.repository.SyncState
import com.zonik.app.media.PlaybackManager
import com.zonik.core.model.Track
import com.zonik.app.ui.components.CoverArt
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.zonik.app.ui.util.formatDuration
import com.zonik.app.ui.util.tvFocusHighlight
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val playbackManager: PlaybackManager,
    private val syncManager: SyncManager,
    accountManager: com.zonik.app.data.auth.AccountManager,
) : ViewModel() {

    /** Mark for deletion is the owner's; family users don't see it. */
    val isAdmin = accountManager.isAdmin

    val recentTracks = libraryRepository.getRecentTracks(limit = 10)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val recentlyPlayed = playbackManager.recentlyPlayed

    /** Newest albums in the local copy of the library (works offline). */
    val newAlbums = libraryRepository.getRecentAlbums(limit = 12)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _jumpBackIn = kotlinx.coroutines.flow.MutableStateFlow<List<com.zonik.core.model.Album>>(emptyList())
    /** Albums this user played lately (server's "recent" list). */
    val jumpBackIn = _jumpBackIn.asStateFlow()

    private val _mostPlayed = kotlinx.coroutines.flow.MutableStateFlow<List<com.zonik.core.model.Album>>(emptyList())
    /** This user's most played albums (server's "frequent" list). */
    val mostPlayed = _mostPlayed.asStateFlow()

    /** Fetches the two per-user album lists; called when Home shows and after a song changes. */
    fun refreshAlbumLists() {
        viewModelScope.launch {
            libraryRepository.getRecentlyPlayedAlbums(12).let { if (it.isNotEmpty()) _jumpBackIn.value = it }
            libraryRepository.getMostPlayedAlbums(12).let { if (it.isNotEmpty()) _mostPlayed.value = it }
        }
    }

    init { refreshAlbumLists() }

    val syncState = syncManager.syncState

    fun syncNow() {
        syncManager.startSync()
    }

    fun shuffleMix() {
        viewModelScope.launch {
            try {
                DebugLog.d("HomeViewModel", "Starting shuffle mix")
                val tracks = libraryRepository.getRandomSongs(count = 100)
                if (tracks.isNotEmpty()) {
                    playbackManager.setShuffleEnabled(false)
                    playbackManager.playTracks(tracks, endlessMix = true)
                    DebugLog.d("HomeViewModel", "Shuffle mix started with ${tracks.size} tracks")
                } else {
                    DebugLog.w("HomeViewModel", "Shuffle mix: no tracks returned")
                }
            } catch (e: Exception) {
                DebugLog.e("HomeViewModel", "Shuffle mix failed", e)
            }
        }
    }

    fun neglectedGems() {
        viewModelScope.launch {
            try {
                DebugLog.d("HomeViewModel", "Starting neglected gems")
                val tracks = libraryRepository.getNeglectedGems(count = 100)
                if (tracks.isNotEmpty()) {
                    playbackManager.setShuffleEnabled(false)
                    playbackManager.playTracks(tracks)
                    DebugLog.d("HomeViewModel", "Neglected gems started with ${tracks.size} tracks")
                } else {
                    DebugLog.w("HomeViewModel", "Neglected gems: no tracks returned")
                }
            } catch (e: Exception) {
                DebugLog.e("HomeViewModel", "Neglected gems failed", e)
            }
        }
    }

    fun shuffleRecentlyAdded() {
        viewModelScope.launch {
            try {
                val tracks = libraryRepository.getRecentlyAddedTracks(limit = 100).shuffled()
                if (tracks.isNotEmpty()) {
                    playbackManager.setShuffleEnabled(false)
                    playbackManager.playTracks(tracks)
                }
            } catch (e: Exception) {
                DebugLog.e("HomeViewModel", "Shuffle recently-added failed", e)
            }
        }
    }

    fun shuffleNewestByYear() {
        viewModelScope.launch {
            try {
                val tracks = libraryRepository.getNewestByYearTracks(limit = 100).shuffled()
                if (tracks.isNotEmpty()) {
                    playbackManager.setShuffleEnabled(false)
                    playbackManager.playTracks(tracks)
                }
            } catch (e: Exception) {
                DebugLog.e("HomeViewModel", "Shuffle newest-by-year failed", e)
            }
        }
    }


    /** Plays [list] from [index], so playback carries on through the list it was tapped in. */
    fun playFrom(list: List<Track>, index: Int, source: String) {
        playbackManager.playFrom(list, index, source)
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

    fun startRadio(track: Track) {
        viewModelScope.launch {
            try {
                val radioTracks = libraryRepository.startRadio(track.id, track.genre, track.artistId)
                if (radioTracks.isNotEmpty()) {
                    playbackManager.playTracks(radioTracks)
                }
            } catch (e: Exception) {
                DebugLog.e("HomeViewModel", "Start radio failed", e)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onNavigateToLibraryTracks: (() -> Unit)? = null,
    onNavigateToLibraryFavorites: (() -> Unit)? = null,
    onNavigateToAlbum: ((String) -> Unit)? = null,
    onNavigateToLibraryAlbums: (() -> Unit)? = null,
    viewModel: HomeViewModel = hiltViewModel()
) {
    val recentlyPlayed by viewModel.recentlyPlayed.collectAsStateWithLifecycle()
    val newAlbums by viewModel.newAlbums.collectAsStateWithLifecycle()
    val jumpBackIn by viewModel.jumpBackIn.collectAsStateWithLifecycle()
    val mostPlayed by viewModel.mostPlayed.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()

    // The per-user lists move as you listen: refresh them when the last played song changes.
    val lastPlayedId = recentlyPlayed.firstOrNull()?.id
    LaunchedEffect(lastPlayedId) { if (lastPlayedId != null) viewModel.refreshAlbumLists() }

    // Until the server answers, "Jump back in" is built from the songs played on this phone.
    val jumpAlbums = jumpBackIn.ifEmpty {
        recentlyPlayed.filter { it.albumId != null }.distinctBy { it.albumId }.map {
            com.zonik.core.model.Album(id = it.albumId!!, name = it.album, artist = it.artist, artistId = it.artistId, coverArt = it.coverArt)
        }
    }

    val featuredCoverArt = recentlyPlayed.firstOrNull()?.coverArt ?: newAlbums.firstOrNull()?.coverArt

    com.zonik.app.ui.theme.WithAlbumScheme(coverArtId = featuredCoverArt) {
        // The pull starts a background sync and springs back; the top bar shows its progress.
        PullToRefreshBox(
            isRefreshing = false,
            onRefresh = { viewModel.syncNow(); viewModel.refreshAlbumLists() },
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                HomeContent(
                    syncState = syncState,
                    jumpBackIn = jumpAlbums,
                    newAlbums = newAlbums,
                    mostPlayed = mostPlayed,
                    onShuffleMix = viewModel::shuffleMix,
                    onNeglectedGems = viewModel::neglectedGems,
                    onShuffleRecentlyAdded = viewModel::shuffleRecentlyAdded,
                    onShuffleNewestByYear = viewModel::shuffleNewestByYear,
                    onSyncNow = viewModel::syncNow,
                    onNavigateToLibraryFavorites = onNavigateToLibraryFavorites ?: onNavigateToLibraryTracks,
                    onNavigateToLibraryAlbums = onNavigateToLibraryAlbums,
                    onOpenAlbum = { id -> onNavigateToAlbum?.invoke(id) },
                )
            }
        }
    }
}

@Composable
internal fun HomeContent(
    syncState: SyncState,
    jumpBackIn: List<com.zonik.core.model.Album>,
    newAlbums: List<com.zonik.core.model.Album>,
    mostPlayed: List<com.zonik.core.model.Album>,
    onShuffleMix: () -> Unit,
    onNeglectedGems: () -> Unit,
    onShuffleRecentlyAdded: () -> Unit,
    onShuffleNewestByYear: () -> Unit,
    onSyncNow: () -> Unit,
    onNavigateToLibraryFavorites: (() -> Unit)?,
    onNavigateToLibraryAlbums: (() -> Unit)?,
    onOpenAlbum: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
    ) {
        // Top app bar — titleLg + sync action
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Zonik",
                style = MaterialTheme.typography.titleLarge
            )
            Spacer(modifier = Modifier.weight(1f))
            com.zonik.app.voice.VoiceMicButton()
            com.zonik.app.ui.components.SyncStatusAction(syncState = syncState, onSync = onSyncNow)
        }

        // Greeting
        Text(
            text = remember { greetingForNow() },
            style = MaterialTheme.typography.headlineLarge,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp)
        )

        // Shuffle Mix leads: it's the one-tap "just play something", and it never runs out.
        ShuffleTile(
            title = "Shuffle Mix",
            sub = "Endless random mix from your library",
            icon = Icons.Default.Shuffle,
            onClick = onShuffleMix,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        )
        Spacer(modifier = Modifier.height(12.dp))
        // The four other shortcuts share one row.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ShortcutTile("Favorites", "Your starred songs", Icons.Default.Favorite, onNavigateToLibraryFavorites ?: {}, Modifier.weight(1f))
            ShortcutTile("Gems", "Neglected gems: starred, rarely played", Icons.Default.AutoAwesome, onNeglectedGems, Modifier.weight(1f))
            ShortcutTile("Newest", "Shuffle the newest 100 songs", Icons.Default.Update, onShuffleRecentlyAdded, Modifier.weight(1f))
            ShortcutTile("By year", "Shuffle new releases, newest year first", Icons.Default.CalendarMonth, onShuffleNewestByYear, Modifier.weight(1f))
        }

        if (jumpBackIn.isNotEmpty()) {
            SectionTitle(text = "Jump back in")
            AlbumShelf(jumpBackIn, onOpenAlbum)
        }

        if (newAlbums.isNotEmpty()) {
            SectionTitle(
                text = "New in your library",
                actionLabel = if (onNavigateToLibraryAlbums != null) "All albums" else null,
                onAction = onNavigateToLibraryAlbums
            )
            AlbumShelf(newAlbums, onOpenAlbum)
        }

        if (mostPlayed.isNotEmpty()) {
            SectionTitle(text = "Your most played")
            AlbumShelf(mostPlayed, onOpenAlbum)
        }

        if (newAlbums.isEmpty()) {
            if (syncState.isSyncing) {
                Text(
                    text = "Getting your library from the server. You can play music meanwhile.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(32.dp)
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "No albums yet",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(onClick = onSyncNow) {
                            Icon(Icons.Default.Refresh, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Update library")
                        }
                    }
                }
            }
        }

        // MainScreen already pads the page by the dock's measured height; this is breathing room.
        Spacer(modifier = Modifier.height(24.dp))
    }
}

/** A row of album covers; a tap opens the album. */
@Composable
private fun AlbumShelf(albums: List<com.zonik.core.model.Album>, onOpen: (String) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(albums.size, key = { albums[it].id }) { i ->
            val album = albums[i]
            Column(
                modifier = Modifier
                    .width(140.dp)
                    .tvFocusHighlight(RoundedCornerShape(14.dp))
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onOpen(album.id) }
            ) {
                CoverArt(
                    coverArtId = album.coverArt,
                    contentDescription = null,
                    modifier = Modifier
                        .size(140.dp)
                        .clip(RoundedCornerShape(14.dp))
                )
                Text(
                    text = album.name,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp)
                )
                Text(
                    text = album.artist.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 4.dp, top = 20.dp, bottom = if (actionLabel != null) 4.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f).semantics { heading() }
        )
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) {
                Text(actionLabel)
                Icon(Icons.Default.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
}

private fun greetingForNow(): String =
    when (java.time.LocalTime.now().hour) {
        in 5..11 -> "Good morning"
        in 12..17 -> "Good afternoon"
        else -> "Good evening"
    }

/** Shuffle Mix: the one wide tile, icon beside the words. */
@Composable
private fun ShuffleTile(
    title: String,
    sub: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        modifier = modifier
    ) {
        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF0D0A18).copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(sub, style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.78f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A small shortcut: icon over a one-word label; TalkBack reads the full description. */
@Composable
private fun ShortcutTile(
    label: String,
    description: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = Color.White,
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = description }
    ) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
        }
    }
}
