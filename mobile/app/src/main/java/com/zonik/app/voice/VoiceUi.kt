package com.zonik.app.voice

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel

/**
 * Mic IconButton for the Home/Library top bar. Tap to start a voice request —
 * requests RECORD_AUDIO on first use, then opens the recognizer (auto-ends on
 * silence). Shares the [VoicePlaylistManager] singleton with [VoiceOverlay].
 */
@Composable
fun VoiceMicButton(
    modifier: Modifier = Modifier,
    viewModel: VoiceViewModel? = null,
) {
    // Previews and screenshot tests have no ViewModelStoreOwner for Hilt to use.
    if (viewModel == null && androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner.current == null) {
        IconButton(modifier = modifier, onClick = {}) {
            Icon(Icons.Filled.Mic, contentDescription = "Voice playlist")
        }
        return
    }
    VoiceMicButtonImpl(modifier, viewModel ?: hiltViewModel())
}

@Composable
private fun VoiceMicButtonImpl(
    modifier: Modifier,
    viewModel: VoiceViewModel,
) {
    val context = LocalContext.current
    var pendingStart by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && pendingStart) viewModel.startListening()
        pendingStart = false
    }

    IconButton(
        modifier = modifier,
        onClick = {
            val granted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                viewModel.startListening()
            } else {
                pendingStart = true
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    ) {
        Icon(Icons.Filled.Mic, contentDescription = "Voice playlist")
    }
}

/**
 * App-root overlay that renders the current voice-playlist [VoiceState] over any
 * screen: Listening → Curating → Picked, or a Failed card with a dismiss. Hidden
 * when state is null. Hosted once at the navigation root.
 */
@Composable
fun VoiceOverlay(
    viewModel: VoiceViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val s = state ?: return

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            .clickable(
                enabled = s is VoiceState.Failed || s is VoiceState.Listening ||
                    s is VoiceState.Missing || s is VoiceState.Getting,
                onClick = { viewModel.dismiss() }
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth(0.82f)
                .padding(24.dp),
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when (s) {
                    is VoiceState.Listening -> {
                        Icon(
                            Icons.Filled.Mic,
                            contentDescription = null,
                            modifier = Modifier.size(40.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text("Listening…", style = MaterialTheme.typography.titleMedium)
                        if (s.partial.isNotBlank()) {
                            Text(
                                "“${s.partial}”",
                                style = MaterialTheme.typography.bodyMedium,
                                fontStyle = FontStyle.Italic,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                "Say something like “play Christmas music” or “make me a road trip mix”.",
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    is VoiceState.Curating -> {
                        CircularProgressIndicator(modifier = Modifier.size(40.dp), strokeWidth = 3.dp)
                        Text(if (s.onPhone) "Building your mix on this phone…" else "Building your mix…", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "“${s.query}”",
                            style = MaterialTheme.typography.bodyMedium,
                            fontStyle = FontStyle.Italic,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is VoiceState.Picked -> {
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = null,
                            modifier = Modifier.size(40.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(s.name, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                        Text(
                            "Picked ${s.count} tracks${if (s.onPhone) " on this phone" else ""}, starting playback",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is VoiceState.Failed -> {
                        Icon(
                            Icons.Filled.ErrorOutline,
                            contentDescription = null,
                            modifier = Modifier.size(40.dp),
                            tint = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            s.message,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            androidx.compose.material3.OutlinedButton(onClick = { viewModel.dismiss() }) { Text("Dismiss") }
                            Button(onClick = { viewModel.retry() }) { Text("Try again") }
                        }
                    }
                    is VoiceState.Missing -> {
                        Icon(
                            Icons.Filled.AutoAwesome,
                            contentDescription = null,
                            modifier = Modifier.size(36.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            if (s.playing > 0) "Playing ${s.playing} tracks from your library"
                            else "Nothing in your library fits “${s.name}”",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            "${if (s.playing > 0) "These also fit" else "These do"}, but you don't have them yet:",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                            s.missing.take(6).forEach { t ->
                                Text(
                                    "${t.title} — ${t.artist}",
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                )
                            }
                            if (s.missing.size > 6) {
                                Text("and ${s.missing.size - 6} more", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            androidx.compose.material3.OutlinedButton(onClick = { viewModel.dismiss() }) { Text("Not now") }
                            Button(onClick = { viewModel.getMissing() }) {
                                Text(if (s.missing.size == 1) "Get it" else "Get all ${s.missing.size}")
                            }
                        }
                    }
                    is VoiceState.Getting -> {
                        Icon(
                            if (s.failed == 0) Icons.Filled.Check else Icons.Filled.ErrorOutline,
                            contentDescription = null,
                            modifier = Modifier.size(36.dp),
                            tint = if (s.failed == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                        Text(
                            when {
                                s.started > 0 && s.failed == 0 -> "Getting ${s.started} track${if (s.started == 1) "" else "s"}"
                                s.started > 0 -> "Getting ${s.started}; ${s.failed} couldn't start"
                                else -> "Couldn't start the downloads"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            "Follow them in the Find tab — they'll play once they're in your library.",
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
