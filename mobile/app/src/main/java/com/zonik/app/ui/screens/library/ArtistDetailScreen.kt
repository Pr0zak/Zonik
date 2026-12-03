package com.zonik.app.ui.screens.library

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.zonik.app.data.repository.ArtistInfo
import com.zonik.app.data.repository.LibraryRepository
import com.zonik.app.media.PlaybackManager
import com.zonik.app.ui.components.CoverArt
import com.zonik.app.ui.components.SongActions
import com.zonik.app.ui.components.SongRow
import com.zonik.core.model.Album
import com.zonik.core.model.Artist
import com.zonik.core.model.Track
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ArtistDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val libraryRepository: LibraryRepository,
    private val playbackManager: PlaybackManager,
) : ViewModel() {

    private val artistId: String = checkNotNull(savedStateHandle["artistId"])

    private val _artist = MutableStateFlow<Artist?>(null)
    val artist: StateFlow<Artist?> = _artist.asStateFlow()

    private val _albums = MutableStateFlow<List<Album>>(emptyList())
    val albums: StateFlow<List<Album>> = _albums.asStateFlow()

    private val _info = MutableStateFlow<ArtistInfo?>(null)
    val info: StateFlow<ArtistInfo?> = _info.asStateFlow()

    private val _topSongs = MutableStateFlow<List<Track>>(emptyList())
    val topSongs: StateFlow<List<Track>> = _topSongs.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    init {
        loadArtistDetail()
    }

    private fun loadArtistDetail() {
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val (artist, albums) = libraryRepository.getArtistDetail(artistId)
                _artist.value = artist
                _albums.value = albums.sortedByDescending { it.year ?: 0 }
                // The extras load after the page shows; each is optional.
                launch { _info.value = libraryRepository.getArtistInfo(artistId) }
                launch { _topSongs.value = libraryRepository.getArtistTopSongs(artist, 5) }
            } catch (e: Exception) {
                _error.value = e.message ?: "Failed to load artist"
            } finally {
                _isLoading.value = false
            }
        }
    }

    private fun playArtist(shuffled: Boolean) {
        viewModelScope.launch {
            val tracks = libraryRepository.getArtistTracks(artistId)
            if (tracks.isEmpty()) return@launch
            val ordered = if (shuffled) tracks.shuffled()
                else tracks.sortedWith(compareByDescending<Track> { it.year ?: 0 }.thenBy { it.album }.thenBy { it.track ?: 0 })
            playbackManager.playFrom(ordered, 0, _artist.value?.name ?: "Artist")
        }
    }

    fun play() = playArtist(shuffled = false)
    fun shuffle() = playArtist(shuffled = true)

    fun radio() {
        viewModelScope.launch {
            val seed = _topSongs.value.firstOrNull() ?: libraryRepository.getArtistTracks(artistId).firstOrNull() ?: return@launch
            try {
                val radio = libraryRepository.startRadio(seed.id, seed.genre, artistId)
                if (radio.isNotEmpty()) playbackManager.playTracks(radio)
            } catch (_: Exception) {}
        }
    }

    fun playTopSong(index: Int) {
        val songs = _topSongs.value
        if (index in songs.indices) playbackManager.playFrom(songs, index, "${_artist.value?.name ?: "Artist"}: top songs")
    }

    val songActions = SongActions(
        onPlayNext = playbackManager::playNext,
        onAddToQueue = playbackManager::addToQueue,
        onStartRadio = { track ->
            viewModelScope.launch {
                try {
                    val radio = libraryRepository.startRadio(track.id, track.genre, track.artistId)
                    if (radio.isNotEmpty()) playbackManager.playTracks(radio)
                } catch (_: Exception) {}
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtistDetailScreen(
    onNavigateBack: () -> Unit,
    onNavigateToAlbum: (String) -> Unit,
    onNavigateToArtist: (String) -> Unit = {},
    viewModel: ArtistDetailViewModel = hiltViewModel()
) {
    val artist by viewModel.artist.collectAsStateWithLifecycle()
    val albums by viewModel.albums.collectAsStateWithLifecycle()
    val info by viewModel.info.collectAsStateWithLifecycle()
    val topSongs by viewModel.topSongs.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        when {
            isLoading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            error != null -> Text(
                text = error ?: "Unknown error",
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.align(Alignment.Center)
            )
            else -> ArtistDetailContent(
                artist = artist,
                albums = albums,
                info = info,
                topSongs = topSongs,
                onAlbumClick = onNavigateToAlbum,
                onArtistClick = onNavigateToArtist,
                onPlay = viewModel::play,
                onShuffle = viewModel::shuffle,
                onRadio = viewModel::radio,
                onTopSongClick = viewModel::playTopSong,
                songActions = viewModel.songActions.copy(onGoToAlbum = onNavigateToAlbum),
            )
        }
        // Back sits over the photo.
        IconButton(
            onClick = onNavigateBack,
            modifier = Modifier
                .statusBarsPadding()
                .padding(4.dp)
                .background(Color.Black.copy(alpha = 0.35f), CircleShape)
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
        }
    }
}

@Composable
internal fun ArtistDetailContent(
    artist: Artist?,
    albums: List<Album>,
    onAlbumClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    info: ArtistInfo? = null,
    topSongs: List<Track> = emptyList(),
    onArtistClick: (String) -> Unit = {},
    onPlay: () -> Unit = {},
    onShuffle: () -> Unit = {},
    onRadio: () -> Unit = {},
    onTopSongClick: (Int) -> Unit = {},
    songActions: SongActions = SongActions(),
) {
    val songCount = albums.sumOf { it.songCount }
    LazyColumn(modifier = modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
        item {
            // The artist's photo when the server has one, otherwise their newest cover.
            Box(Modifier.fillMaxWidth().height(320.dp)) {
                CoverArt(
                    coverArtId = artist?.coverArt ?: albums.firstOrNull()?.coverArt,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    size = 800
                )
                Box(Modifier.fillMaxSize().background(
                    Brush.verticalGradient(0.35f to Color.Transparent, 1f to MaterialTheme.colorScheme.surface)
                ))
                Column(Modifier.align(Alignment.BottomStart).padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(
                        text = artist?.name.orEmpty(),
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() }
                    )
                    Text(
                        text = buildList {
                            add("${albums.size} album${if (albums.size != 1) "s" else ""}")
                            if (songCount > 0) add("$songCount song${if (songCount != 1) "s" else ""}")
                        }.joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(onClick = onPlay, shape = RoundedCornerShape(12.dp)) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp)); Text("Play")
                }
                FilledTonalButton(onClick = onShuffle) {
                    Icon(Icons.Default.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp)); Text("Shuffle")
                }
                FilledTonalButton(onClick = onRadio) {
                    Icon(Icons.Default.Sensors, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp)); Text("Radio")
                }
            }
        }

        info?.bio?.let { bio ->
            item { Bio(bio, info.bioUrl) }
        }

        if (topSongs.isNotEmpty()) {
            item { SectionHeading("Your top songs") }
            itemsIndexed(topSongs, key = { _, t -> "top-${t.id}" }) { i, t ->
                SongRow(
                    track = t,
                    onClick = { onTopSongClick(i) },
                    actions = songActions,
                    subtitle = t.album,
                )
            }
        }

        if (albums.isNotEmpty()) {
            item {
                SectionHeading("Albums")
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(albums, key = { it.id }) { album -> ArtistAlbumCard(album) { onAlbumClick(album.id) } }
                }
            }
        }

        val similar = info?.similar.orEmpty()
        if (similar.isNotEmpty()) {
            item {
                SectionHeading("Similar artists in your library")
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(similar, key = { it.id }) { a ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .width(84.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onArtistClick(a.id) }
                        ) {
                            CoverArt(
                                coverArtId = a.coverArt,
                                contentDescription = null,
                                modifier = Modifier.size(76.dp).clip(CircleShape)
                            )
                            Text(
                                a.name, style = MaterialTheme.typography.labelMedium, maxLines = 2,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Bio(bio: String, url: String?) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            text = bio,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = if (expanded) Int.MAX_VALUE else 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clickable { expanded = !expanded }
        )
        Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                Text(if (expanded) "Less" else "More")
            }
            if (url != null) {
                Spacer(Modifier.width(12.dp))
                TextButton(onClick = {
                    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
                }) { Text("From Wikipedia") }
            }
        }
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)
            .semantics { heading() }
    )
}

@Composable
private fun ArtistAlbumCard(album: Album, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .width(140.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
    ) {
        CoverArt(
            coverArtId = album.coverArt,
            contentDescription = null,
            modifier = Modifier.size(140.dp).clip(RoundedCornerShape(14.dp))
        )
        Text(album.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
        Text(
            listOfNotNull(album.year?.toString(), "${album.songCount} songs").joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
