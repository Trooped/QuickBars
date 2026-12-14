package dev.trooped.tvquickbars.camera

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import dev.trooped.tvquickbars.ha.HomeAssistantClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal class CameraPlaybackEvents {
    val firstFrame = CompletableDeferred<Unit>()
    val failed = CompletableDeferred<Unit>()

    suspend fun awaitFirstFrame(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
        select {
            firstFrame.onAwait { true }
            failed.onAwait { false }
        }
    } ?: false
}

private sealed class CameraPlayback(val protocol: String, val startupTimeoutMs: Long) {
    val events = CameraPlaybackEvents()

    class WebRtc(val client: HomeAssistantClient, val entityId: String) : CameraPlayback("WebRTC", 8_000)
    class Hls(val url: String) : CameraPlayback("HLS", 12_000)
}

@Composable
internal fun CameraEntityView(
    spec: CameraPipSpec,
    connectToHomeAssistant: suspend (recovering: Boolean) -> HomeAssistantClient?,
    onClose: () -> Unit
) {
    var playback by remember(spec) { mutableStateOf<CameraPlayback?>(null) }
    var connecting by remember(spec) { mutableStateOf(true) }
    var useMjpeg by remember(spec) { mutableStateOf(false) }
    val startupFinished = remember(spec) { CompletableDeferred<Unit>() }

    LaunchedEffect(spec) {
        if (spec.autoHideTimeout <= 0) return@LaunchedEffect
        // Allow both players and the MJPEG fallback to start before counting viewing time.
        val started = withTimeoutOrNull(50_000) { startupFinished.await() } != null
        if (started) delay(spec.autoHideTimeout * 1000L)
        onClose()
    }

    LaunchedEffect(spec) {
        val client = connectToHomeAssistant(false)
        val formats = if (client == null) emptySet() else cameraFormats(client, spec.entityId)

        suspend fun play(attempt: CameraPlayback): Boolean {
            connecting = true
            playback = attempt
            try {
                val renderedFrame = attempt.events.awaitFirstFrame(attempt.startupTimeoutMs)
                if (renderedFrame) {
                    connecting = false
                    startupFinished.complete(Unit)
                    Log.d("CameraPiP", "First camera frame rendered via ${attempt.protocol}")
                    attempt.events.failed.await()
                }
                Log.d("CameraPiP", "${attempt.protocol} playback failed or timed out")
                return renderedFrame
            } finally {
                playback = null
            }
        }

        var streamClient = client
        if ("web_rtc" in formats) {
            while (streamClient != null) {
                val played = play(CameraPlayback.WebRtc(streamClient, spec.entityId))
                if (!played || streamClient.isConnected()) break
                connecting = true
                streamClient = connectToHomeAssistant(true)
            }
        }
        connecting = true
        if ("hls" in formats) {
            val hlsClient = streamClient?.let {
                if (it.isConnected()) it else connectToHomeAssistant(false)
            }
            val url = hlsClient?.let { cameraHlsUrl(it, spec.entityId) }
            if (url != null) play(CameraPlayback.Hls(url))
        }
        if (spec.url.isBlank()) startupFinished.complete(Unit)
        useMjpeg = true
        connecting = false
    }

    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        val current = playback
        key(current) {
            when (current) {
                is CameraPlayback.WebRtc -> CameraWebRtcView(current.client, current.entityId, current.events)
                is CameraPlayback.Hls -> CameraHlsView(current)
                null -> Unit
            }
        }
        when {
            useMjpeg && spec.url.isNotBlank() -> CameraMjpegView(
                spec.url,
                spec.authToken,
                onStartupFinished = { startupFinished.complete(Unit) }
            )
            useMjpeg -> Text("Camera stream unavailable", color = Color.White)
            connecting -> CircularProgressIndicator(Modifier.size(32.dp), color = Color.White)
        }
    }
}

private suspend fun cameraFormats(client: HomeAssistantClient, entityId: String): Set<String> {
    return try {
        val result = client.requestCameraCommand(cameraCommand("camera/capabilities", entityId))
        val formats = result.getJSONArray("frontend_stream_types")
        List(formats.length()) { formats.getString(it) }.toSet()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Older HA versions may not expose camera capabilities.
        emptySet()
    }
}

private suspend fun cameraHlsUrl(client: HomeAssistantClient, entityId: String): String? {
    return try {
        val result = client.requestCameraCommand(cameraCommand("camera/stream", entityId).put("format", "hls"))
        client.resolveCameraStreamUrl(result.getString("url")).toString()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        Log.d("CameraPiP", "Unable to obtain a Home Assistant HLS stream")
        null
    }
}

internal fun cameraCommand(type: String, entityId: String): JSONObject =
    JSONObject().put("type", type).put("entity_id", entityId)

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun CameraHlsView(playback: CameraPlayback.Hls) {
    val context = LocalContext.current
    var player by remember { mutableStateOf<ExoPlayer?>(null) }

    LaunchedEffect(playback) {
        var activePlayer: ExoPlayer? = null
        try {
            val exoPlayer = ExoPlayer.Builder(context).build()
            activePlayer = exoPlayer
            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            exoPlayer.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    playback.events.firstFrame.complete(Unit)
                }

                override fun onPlayerError(error: PlaybackException) {
                    playback.events.failed.complete(Unit)
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) playback.events.failed.complete(Unit)
                }
            })
            exoPlayer.setMediaItem(MediaItem.Builder()
                .setUri(playback.url)
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build())
            player = exoPlayer
            exoPlayer.prepare()
            exoPlayer.play()
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            playback.events.failed.complete(Unit)
        } finally {
            activePlayer?.release()
        }
    }

    PlayerSurface(player, Modifier.fillMaxSize(), SURFACE_TYPE_TEXTURE_VIEW)
}
