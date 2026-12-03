package com.zonik.app.screenshots

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import coil.Coil
import com.android.ide.common.rendering.api.SessionParams
import com.zonik.app.data.repository.SyncState
import com.zonik.app.ui.screens.home.HomeContent
import com.zonik.app.ui.screens.library.AlbumDetailContent
import com.zonik.app.ui.screens.library.ArtistDetailContent
import com.zonik.app.ui.screens.library.TrackSort
import com.zonik.app.ui.screens.library.TracksTab
import com.zonik.app.ui.screens.playlists.PlaylistListScreen
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.zonik.app.ui.theme.WithNeutralScheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class ScreensTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6,
        theme = "android:Theme.Material.NoActionBar",
        renderingMode = SessionParams.RenderingMode.SHRINK,
        showSystemUi = false,
    )

    @Before
    fun images() {
        Coil.setImageLoader(fakeImageLoader(paparazzi.context))
    }

    @Test
    fun home() = homeWith(SyncState())

    @Test
    fun homeUpdating() = homeWith(SyncState(isSyncing = true, phase = "Syncing tracks..."))

    @Test
    fun homeUpdateFailed() = homeWith(SyncState(error = "timeout", finishedAt = 1L))

    private fun homeWith(state: SyncState) = paparazzi.snapshot {
        Screen {
            HomeContent(
                syncState = state,
                jumpBackIn = SampleData.artistAlbums.take(4),
                newAlbums = SampleData.artistAlbums.drop(1),
                mostPlayed = SampleData.artistAlbums.reversed(),
                onShuffleMix = {}, onNeglectedGems = {}, onShuffleRecentlyAdded = {},
                onShuffleNewestByYear = {}, onSyncNow = {},
                onNavigateToLibraryFavorites = {}, onNavigateToLibraryAlbums = {}, onOpenAlbum = {},
            )
        }
    }

    @Test
    fun artist() = paparazzi.snapshot {
        Screen {
            ArtistDetailContent(
                artist = com.zonik.core.model.Artist("ar0", "Aurora Fields", albumCount = 5, coverArt = "ar0"),
                albums = SampleData.artistAlbums,
                onAlbumClick = {},
                info = com.zonik.app.data.repository.ArtistInfo(
                    bio = "Aurora Fields is a made-up indie pop band used for these screenshots. Their songs mix dream pop textures with folk songwriting, and this paragraph is long enough to show how the biography is cut after four lines with a More button to open the rest.",
                    bioUrl = "https://en.wikipedia.org/wiki/Example",
                    similar = listOf("Juniper Lane", "Echo Canyon", "Marisol Vega", "Cold Harbour").mapIndexed { i, n ->
                        com.zonik.core.model.Artist("s$i", n, coverArt = "s$i")
                    }
                ),
                topSongs = SampleData.albumTracks.take(5),
            )
        }
    }

    @Test
    fun album() = paparazzi.snapshot {
        Screen {
            AlbumDetailContent(
                moreByArtist = SampleData.artistAlbums.drop(1),
                album = SampleData.album, tracks = SampleData.albumTracks,
                onPlayAll = {}, onShuffle = {}, onStar = {}, onTrackClick = {},
                onPlayNext = {}, onAddToQueue = {}, onGoToArtist = {},
                onToggleMarkForDeletion = {}, onStartRadio = {},
            )
        }
    }

    @Test
    fun playlists() = paparazzi.snapshot {
        Screen {
            PlaylistListScreen(playlists = SampleData.playlists, isLoading = false, error = null, onPlaylistClick = {})
        }
    }

    @Test
    fun libraryTracks() = paparazzi.snapshot {
        Screen {
            TracksTab(
                tracks = SampleData.tracks, tracksRecentFirst = SampleData.tracks,
                trackSort = TrackSort.entries.first(), trackSortAsc = true,
                onSetSort = {}, onPlayAll = {}, onShuffleAll = {}, onPlay = { _, _ -> },
                onPlayNext = {}, onAddToQueue = {}, onStartRadio = {}, onToggleMarkForDeletion = {},
            )
        }
    }
}

@Composable
private fun Screen(content: @Composable () -> Unit) {
    // Surface supplies the content colour the app's Scaffolds normally provide.
    // Inspection mode makes Coil draw each image's placeholder synchronously (the stand-in
    // cover from fakeImageLoader), where an async load would miss Paparazzi's single frame.
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalInspectionMode provides true,
        com.zonik.app.ui.components.LocalNowPlayingId provides "a2",
    ) {
        WithNeutralScheme {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { content() }
        }
    }
}
