package com.zonik.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.zonik.app.data.repository.SyncState
import kotlinx.coroutines.delay

private enum class SyncLook { IDLE, UPDATING, UPDATED, UP_TO_DATE, FAILED }

/**
 * The library sync, shown in a top bar instead of a banner: a refresh button when idle,
 * "Updating" while a sync runs (it runs in the background; the user can keep browsing),
 * "Updated" for a few seconds when one the user asked for finishes, and "Update failed"
 * until the user taps it to try again or another sync starts. The counts and the error
 * text live on Settings → Sync.
 */
@Composable
fun SyncStatusAction(syncState: SyncState, onSync: () -> Unit) {
    // The "Updated" note shows once per finished sync, then the refresh button comes back.
    var shownFinish by remember { mutableStateOf(syncState.finishedAt) }
    val freshFinish = syncState.finishedAt != 0L && syncState.finishedAt != shownFinish
    LaunchedEffect(syncState.finishedAt) {
        if (syncState.finishedAt != 0L && syncState.error == null) {
            delay(4_000)
            shownFinish = syncState.finishedAt
        }
    }

    val look = when {
        syncState.isSyncing -> SyncLook.UPDATING
        syncState.error != null && syncState.finishedAt != 0L -> SyncLook.FAILED
        freshFinish && syncState.lastSyncResult == "Library up to date" -> SyncLook.UP_TO_DATE
        freshFinish -> SyncLook.UPDATED
        else -> SyncLook.IDLE
    }

    AnimatedContent(
        targetState = look,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        contentAlignment = Alignment.CenterEnd,
        label = "sync-status",
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) { state ->
        when (state) {
            SyncLook.IDLE -> IconButton(onClick = onSync) {
                Icon(Icons.Default.Refresh, contentDescription = "Update library")
            }
            SyncLook.UPDATING -> StatusLabel {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text("Updating", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SyncLook.UPDATED, SyncLook.UP_TO_DATE -> StatusLabel {
                Icon(Icons.Default.CheckCircle, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Text(if (state == SyncLook.UPDATED) "Updated" else "Up to date",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SyncLook.FAILED -> TextButton(onClick = onSync) {
                Icon(Icons.Default.ErrorOutline, contentDescription = null,
                    tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                Text("Update failed, retry", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 6.dp))
            }
        }
    }
}

@Composable
private fun StatusLabel(content: @Composable () -> Unit) {
    Row(
        modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}
