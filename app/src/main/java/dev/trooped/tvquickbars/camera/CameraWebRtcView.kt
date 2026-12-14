package dev.trooped.tvquickbars.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.Log
import android.view.TextureView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import dev.trooped.tvquickbars.ha.HomeAssistantClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Composable
internal fun CameraWebRtcView(client: HomeAssistantClient, entityId: String, events: CameraPlaybackEvents) {
    var view by remember { mutableStateOf<CameraTextureView?>(null) }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context -> CameraTextureView(context, events).also { view = it } }
    )

    val renderer = view ?: return
    LaunchedEffect(renderer, client, entityId) {
        try {
            playWebRtc(client, entityId, renderer)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LinkageError) {
            Log.d("CameraPiP", "Native WebRTC is unavailable on this device")
            events.failed.complete(Unit)
        } catch (_: Exception) {
            Log.d("CameraPiP", "WebRTC session failed")
            events.failed.complete(Unit)
        }
    }
}

private suspend fun playWebRtc(
    client: HomeAssistantClient,
    entityId: String,
    renderer: CameraTextureView
) {
    val config = client.requestCameraCommand(cameraCommand("camera/webrtc/get_client_config", entityId))
    ensureWebRtcInitialized(renderer.context)
    val egl = EglBase.create()
    val observer = CameraPeerObserver(renderer)
    var factory: PeerConnectionFactory? = null
    var peer: PeerConnection? = null
    var dataChannel: DataChannel? = null
    try {
        renderer.start(egl.eglBaseContext)
        factory = PeerConnectionFactory.builder()
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        val connection = checkNotNull(factory.createPeerConnection(config.getJSONObject("configuration").toRtcConfig(), observer))
        peer = connection
        // Nest requires audio before video in the offer, even for muted playback.
        connection.setAudioPlayout(false)
        val receiveOnly = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        checkNotNull(connection.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, receiveOnly))
        checkNotNull(connection.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, receiveOnly))
        val channelLabel = config.optString("dataChannel")
        if (channelLabel.isNotEmpty() && !config.isNull("dataChannel")) {
            dataChannel = checkNotNull(connection.createDataChannel(channelLabel, DataChannel.Init()))
        }
        val offer = connection.createCameraOffer()
        connection.applyDescription(offer, local = true)
        exchangeCameraSignals(client, entityId, offer.description, connection, observer)
    } finally {
        observer.detach()
        dataChannel?.dispose()
        peer?.dispose()
        factory?.dispose()
        renderer.release()
        egl.release()
    }
}

// Render inside the Compose/window layer instead of punching a SurfaceView hole through the overlay.
private class CameraTextureView(context: Context, private val events: CameraPlaybackEvents) :
    TextureView(context), TextureView.SurfaceTextureListener, VideoSink {
    private val renderer = EglRenderer("CameraPiP")

    fun start(eglContext: EglBase.Context) {
        isOpaque = false
        renderer.init(eglContext, EglBase.CONFIG_RGBA, GlRectDrawer())
        renderer.addRenderListener { events.firstFrame.complete(Unit) }
        surfaceTextureListener = this
        surfaceTexture?.let { onSurfaceTextureAvailable(it, width, height) }
    }

    fun release() {
        surfaceTextureListener = null
        renderer.release()
    }

    override fun onFrame(frame: VideoFrame) {
        renderer.onFrame(frame)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        onSurfaceTextureSizeChanged(surface, width, height)
        renderer.createEglSurface(surface)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        // Fill the PiP with a centered crop so the video keeps its proportions.
        if (width > 0 && height > 0) renderer.setLayoutAspectRatio(width.toFloat() / height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        renderer.releaseEglSurface { surface.release() }
        return false // The EGL thread releases the texture after detaching it.
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
}

private var webRtcInitialized = false // Accessed from the main thread.

private fun ensureWebRtcInitialized(context: Context) {
    if (webRtcInitialized) return
    PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
    webRtcInitialized = true
}

private suspend fun exchangeCameraSignals(
    client: HomeAssistantClient,
    entityId: String,
    offer: String,
    peer: PeerConnection,
    observer: CameraPeerObserver
): Unit = coroutineScope {
    val sessionId = CompletableDeferred<String>()
    val waitingCandidates = mutableListOf<JSONObject>()
    var remoteMediaIds: List<String?>? = null
    launch {
        observer.connectionState.collectLatest { state ->
            when (state) {
                PeerConnection.PeerConnectionState.FAILED,
                PeerConnection.PeerConnectionState.CLOSED -> error("WebRTC connection ended")
                PeerConnection.PeerConnectionState.DISCONNECTED -> {
                    delay(5_000)
                    error("WebRTC connection lost")
                }
                else -> Unit
            }
        }
    }
    launch {
        val session = sessionId.await()
        for (candidate in observer.localCandidates) {
            try {
                val payload = JSONObject()
                    .put("candidate", candidate.sdp)
                    .put("sdpMid", candidate.sdpMid ?: JSONObject.NULL)
                    .put("sdpMLineIndex", candidate.sdpMLineIndex)
                client.requestCameraCommand(cameraCommand("camera/webrtc/candidate", entityId)
                    .put("session_id", session).put("candidate", payload))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Other candidates can still establish the connection.
                Log.d("CameraPiP", "Home Assistant did not accept a WebRTC candidate")
            }
        }
    }

    client.subscribeToCameraOffer(entityId, offer).collect { event ->
        when (event.getString("type")) {
            "session" -> sessionId.complete(event.getString("session_id"))
            "answer" -> {
                val answer = SessionDescription(SessionDescription.Type.ANSWER, event.getString("answer"))
                peer.applyDescription(answer, local = false)
                val mediaIds = sdpMediaSection.split(answer.description).drop(1).map { section ->
                    sdpMediaId.find(section)?.groupValues?.get(1)
                }
                remoteMediaIds = mediaIds
                waitingCandidates.forEach { peer.addRemoteCameraCandidate(it, mediaIds) }
                waitingCandidates.clear()
            }
            "candidate" -> {
                val candidate = event.getJSONObject("candidate")
                val mediaIds = remoteMediaIds
                if (mediaIds == null) waitingCandidates.add(candidate)
                else peer.addRemoteCameraCandidate(candidate, mediaIds)
            }
            "error" -> error("Home Assistant reported a WebRTC error")
        }
    }
    error("Home Assistant closed WebRTC signaling")
}

private val sdpMediaSection = Regex("^m=", RegexOption.MULTILINE)
private val sdpMediaId = Regex("^a=mid:(\\S+)", RegexOption.MULTILINE)

private fun PeerConnection.addRemoteCameraCandidate(candidate: JSONObject, mediaIds: List<String?>) {
    val sdp = candidate.optString("candidate")
    if (candidate.isNull("candidate") || sdp.isBlank()) return

    // HA can supply just a media-line index. The native Android SDK requires a non-null MID.
    val mid = candidate.optString("sdpMid").takeUnless { candidate.isNull("sdpMid") || it.isBlank() }
    val index = when {
        mid != null -> mediaIds.indexOf(mid)
        candidate.isNull("sdpMLineIndex") -> 0
        else -> candidate.optInt("sdpMLineIndex", -1)
    }
    val resolvedMid = mediaIds.getOrNull(index) ?: return
    addIceCandidate(IceCandidate(resolvedMid, index, sdp))
}

private fun JSONObject.toRtcConfig(): PeerConnection.RTCConfiguration {
    val iceServers = optJSONArray("iceServers") ?: JSONArray()
    val servers = (0 until iceServers.length()).map { index ->
        val server = iceServers.getJSONObject(index)
        val urls = when (val value = server.get("urls")) {
            is JSONArray -> List(value.length()) { value.getString(it) }
            is String -> listOf(value)
            else -> error("Invalid ICE server address")
        }
        PeerConnection.IceServer.builder(urls)
            .setUsername(server.optString("username", ""))
            .setPassword(server.optString("credential", ""))
            .createIceServer()
    }
    return PeerConnection.RTCConfiguration(servers).apply {
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        if (optString("iceTransportPolicy") == "relay") {
            iceTransportsType = PeerConnection.IceTransportsType.RELAY
        }
    }
}

private class CameraPeerObserver(private val renderer: VideoSink) : PeerConnection.Observer {
    val localCandidates = Channel<IceCandidate>(Channel.UNLIMITED)
    val connectionState = MutableStateFlow(PeerConnection.PeerConnectionState.NEW)
    private var track: VideoTrack? = null
    private var detached = false

    @Synchronized
    override fun onTrack(transceiver: RtpTransceiver) {
        if (detached) return
        val video = transceiver.receiver.track() as? VideoTrack ?: return
        track?.removeSink(renderer)
        track = video
        video.addSink(renderer)
    }

    @Synchronized
    fun detach() {
        detached = true
        track?.removeSink(renderer)
        track = null
        localCandidates.close()
    }

    override fun onIceCandidate(candidate: IceCandidate) {
        localCandidates.trySend(candidate)
    }

    override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
        connectionState.value = state
    }

    override fun onAddStream(stream: MediaStream) = Unit
    override fun onRemoveStream(stream: MediaStream) = Unit
    override fun onDataChannel(channel: DataChannel) { channel.dispose() }
    override fun onRenegotiationNeeded() = Unit
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
}

private open class CameraSdpObserver : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) = Unit
    override fun onSetSuccess() = Unit
    override fun onCreateFailure(error: String) = Unit
    override fun onSetFailure(error: String) = Unit
}

private suspend fun PeerConnection.createCameraOffer(): SessionDescription = suspendCancellableCoroutine { continuation ->
    createOffer(object : CameraSdpObserver() {
        override fun onCreateSuccess(description: SessionDescription) = continuation.resume(description)
        override fun onCreateFailure(error: String) = continuation.resumeWithException(IllegalStateException("WebRTC offer creation failed"))
    }, MediaConstraints())
}

private suspend fun PeerConnection.applyDescription(description: SessionDescription, local: Boolean) =
    suspendCancellableCoroutine<Unit> { continuation ->
        val observer = object : CameraSdpObserver() {
            override fun onSetSuccess() = continuation.resume(Unit)
            override fun onSetFailure(error: String) = continuation.resumeWithException(IllegalStateException("WebRTC description rejected"))
        }
        if (local) setLocalDescription(observer, description) else setRemoteDescription(observer, description)
    }
