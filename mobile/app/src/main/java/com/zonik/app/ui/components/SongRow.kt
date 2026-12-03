package com.zonik.app.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddToQueue
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.QueuePlayNext
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zonik.app.ui.util.formatDuration
import com.zonik.app.ui.util.tvFocusHighlight
import com.zonik.core.model.Track

/** The id of the song the player has loaded; every [SongRow] marks it. Provided by MainScreen. */
val LocalNowPlayingId = compositionLocalOf<String?> { null }

private val LOSSLESS = setOf("flac", "alac", "wav", "aiff", "aif", "ape", "wv", "dsf", "dff")

fun isLossless(suffix: String?): Boolean = suffix?.lowercase() in LOSSLESS

/** What a song's menu can do. A null handler leaves its item out. */
@Immutable
data class SongActions(
    val onPlayNext: ((Track) -> Unit)? = null,
    val onAddToQueue: ((Track) -> Unit)? = null,
    val onStartRadio: ((Track) -> Unit)? = null,
    val onGoToArtist: ((String) -> Unit)? = null,
    val onGoToAlbum: ((String) -> Unit)? = null,
    /** Owner only: callers pass null for family accounts. */
    val onToggleMarkForDeletion: ((Track) -> Unit)? = null,
)

sealed interface SongLeading {
    data object Cover : SongLeading
    data class Number(val n: Int?) : SongLeading
}

/**
 * One song in any list. The song that is playing is tinted and shows moving-bars; the ⋮ button
 * (or a long press) opens the song menu; a format badge appears only for lossless files, since
 * MP3/M4A on every row was noise.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SongRow(
    track: Track,
    onClick: () -> Unit,
    actions: SongActions,
    modifier: Modifier = Modifier,
    leading: SongLeading = SongLeading.Cover,
    subtitle: String? = "${track.artist} · ${track.album}",
    backgroundColor: Color = Color.Transparent,
) {
    val playing = LocalNowPlayingId.current == track.id
    val accent = MaterialTheme.colorScheme.primary
    var showMenu by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }
    val duration = remember(track.duration) { formatDuration(track.duration) }

    Box(modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .background(if (playing) accent.copy(alpha = 0.12f) else backgroundColor)
                .tvFocusHighlight()
                .combinedClickable(onClick = onClick, onLongClick = { showMenu = true })
                .semantics { if (playing) stateDescription = "Playing" }
                .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (leading) {
                SongLeading.Cover -> Box(contentAlignment = Alignment.Center) {
                    CoverArt(
                        coverArtId = track.coverArt,
                        contentDescription = null,
                        modifier = Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)),
                    )
                    if (playing) Box(
                        Modifier.matchParentSize().clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.45f)),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Default.GraphicEq, contentDescription = null, tint = accent) }
                }
                is SongLeading.Number -> Box(Modifier.width(28.dp)) {
                    if (playing) Icon(Icons.Default.GraphicEq, contentDescription = null, tint = accent, modifier = Modifier.size(20.dp))
                    else Text(
                        leading.n?.toString() ?: "-",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
                Text(
                    text = track.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (playing) FontWeight.SemiBold else null,
                    color = when {
                        track.markedForDeletion -> MaterialTheme.colorScheme.error
                        playing -> accent
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
                if (!subtitle.isNullOrBlank()) Text(
                    text = subtitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isLossless(track.suffix)) Text(
                track.suffix!!.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(end = 8.dp),
            )
            Text(duration, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { contentDescription = "More for ${track.title}" },
                    )
                }
                SongMenu(track, showMenu, { showMenu = false }, onClick, actions, onDetails = { showDetails = true })
            }
        }
    }
    if (showDetails) TrackDetailsSheet(track = track, onDismiss = { showDetails = false })
}

@Composable
private fun SongMenu(
    track: Track,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onPlay: () -> Unit,
    actions: SongActions,
    onDetails: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        actions.onPlayNext?.let { f ->
            DropdownMenuItem(text = { Text("Play next") }, onClick = { onDismiss(); f(track) },
                leadingIcon = { Icon(Icons.Default.QueuePlayNext, null) })
        }
        actions.onAddToQueue?.let { f ->
            DropdownMenuItem(text = { Text("Add to queue") }, onClick = { onDismiss(); f(track) },
                leadingIcon = { Icon(Icons.Default.AddToQueue, null) })
        }
        actions.onStartRadio?.let { f ->
            DropdownMenuItem(text = { Text("Start radio") }, onClick = { onDismiss(); f(track) },
                leadingIcon = { Icon(Icons.Default.Sensors, null) })
        }
        val artistId = track.artistId
        if (actions.onGoToArtist != null && artistId != null) {
            DropdownMenuItem(text = { Text("Go to artist") }, onClick = { onDismiss(); actions.onGoToArtist.invoke(artistId) },
                leadingIcon = { Icon(Icons.Default.Person, null) })
        }
        val albumId = track.albumId
        if (actions.onGoToAlbum != null && albumId != null) {
            DropdownMenuItem(text = { Text("Go to album") }, onClick = { onDismiss(); actions.onGoToAlbum.invoke(albumId) },
                leadingIcon = { Icon(Icons.Default.Album, null) })
        }
        DropdownMenuItem(text = { Text("Song details") }, onClick = { onDismiss(); onDetails() },
            leadingIcon = { Icon(Icons.Default.Info, null) })
        actions.onToggleMarkForDeletion?.let { f ->
            val marked = track.markedForDeletion
            val c = if (marked) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
            DropdownMenuItem(
                text = { Text(if (marked) "Unmark for deletion" else "Mark for deletion", color = c) },
                onClick = { onDismiss(); f(track) },
                leadingIcon = { Icon(if (marked) Icons.Default.RestoreFromTrash else Icons.Default.DeleteOutline, null, tint = c) },
            )
        }
    }
}
