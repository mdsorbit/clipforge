package com.clipforge.android.ui.editor

import android.net.Uri
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.io.File

/**
 * Video player using Media3 ExoPlayer.
 * Reports playback position to the ViewModel for caption sync.
 */
@Composable
fun VideoPlayer(
    videoPath: String,
    playheadMs: Long,
    onPlayheadUpdate: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    val exoPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            val mediaItem = MediaItem.fromUri(Uri.fromFile(File(videoPath)))
            setMediaItem(mediaItem)
            prepare()
            playWhenReady = false // Start paused; user can play
        }
    }

    // Update playhead as video plays via listener callbacks (no polling loop).
    LaunchedEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                onPlayheadUpdate(exoPlayer.currentPosition)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) onPlayheadUpdate(exoPlayer.currentPosition)
            }
        }
        exoPlayer.addListener(listener)
        try {
            // Periodic updates while playing for smooth caption sync (250ms is
            // plenty for word-level captions; 100ms was wasteful).
            while (true) {
                kotlinx.coroutines.delay(250)
                if (exoPlayer.isPlaying) {
                    onPlayheadUpdate(exoPlayer.currentPosition)
                }
            }
        } finally {
            exoPlayer.removeListener(listener)
        }
    }

    // Seek when playhead changes externally (e.g., clip selection)
    // We track this via a side effect to avoid fighting with user scrubbing
    LaunchedEffect(playheadMs) {
        val diff = kotlin.math.abs(exoPlayer.currentPosition - playheadMs)
        // Only seek if difference is significant (clip selection jumps)
        if (diff > 1000 && !exoPlayer.isPlaying) {
            exoPlayer.seekTo(playheadMs)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            exoPlayer.release()
        }
    }

    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                player = exoPlayer
                useController = true
                controllerShowTimeoutMs = 3000
            }
        },
        modifier = modifier
            .fillMaxSize()
            
    )
}
