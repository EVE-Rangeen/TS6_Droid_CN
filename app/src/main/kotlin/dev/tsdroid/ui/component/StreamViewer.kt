package dev.tsdroid.ui.component

import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tsdroid.han.R
import dev.tsdroid.stream.LiveStream
import dev.tsdroid.stream.StreamFailure
import dev.tsdroid.stream.StreamManager
import dev.tsdroid.stream.StreamViewerPhase
import dev.tsdroid.stream.StreamViewerState
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/**
 * Full-screen stream viewer opened by the green live button next to a member.
 *
 * The first view is only a preview: nothing is sent to the streamer until the
 * user presses "Enter". After that the state follows the join handshake and
 * the WebRTC connection, and once connected the remote video fills the screen
 * (with the stream's audio playing through WebRTC).
 */
@Composable
fun StreamViewerOverlay() {
    val state by StreamManager.viewerState.collectAsStateWithLifecycle()
    if (!state.isOpen) return
    BackHandler { StreamManager.close() }
    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0B0F14)) {
        Box(Modifier.fillMaxSize()) {
            when (state.phase) {
                StreamViewerPhase.CONNECTED -> ConnectedView(state)
                StreamViewerPhase.CONNECTING -> BusyView(
                    state = state,
                    message = stringResource(R.string.stream_connecting),
                    showVideo = true,
                )
                StreamViewerPhase.WAITING -> BusyView(
                    state = state,
                    message = stringResource(R.string.stream_waiting),
                    showVideo = false,
                )
                StreamViewerPhase.PREVIEW -> PreviewView(state)
                StreamViewerPhase.FAILED -> FailedView(state)
                StreamViewerPhase.ENDED -> EndedView(state)
                StreamViewerPhase.IDLE -> {}
            }
            if (state.phase != StreamViewerPhase.CONNECTED) {
                TopBar(state, onClose = { StreamManager.close() })
            }
        }
    }
}

@Composable
private fun TopBar(state: StreamViewerState, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .systemBarsPadding()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.stream_close), tint = Color.White)
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = state.streamerName ?: stringResource(R.string.stream_name_fallback),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            state.stream?.name?.takeIf { it.isNotBlank() }?.let { name ->
                Text(
                    text = name,
                    color = Color.White.copy(alpha = 0.72f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PreviewView(state: StreamViewerState) {
    val stream = state.stream
    Column(
        modifier = Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Spacer(Modifier.height(56.dp))
        Box(
            modifier = Modifier.size(88.dp).background(Color(0xFF2E7D32), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.LiveTv, contentDescription = null, tint = Color.White, modifier = Modifier.size(44.dp))
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = state.streamerName ?: stringResource(R.string.stream_name_fallback),
            color = Color.White,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (stream != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = stream.name.ifBlank { stringResource(R.string.stream_name_fallback) },
                color = Color.White.copy(alpha = 0.86f),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(10.dp))
            StreamDetails(stream)
        }
        Spacer(Modifier.height(28.dp))
        Button(
            onClick = StreamManager::enterStream,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            Icon(Icons.Default.PlayArrow, contentDescription = null)
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.stream_enter), style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.stream_enter_hint),
            color = Color.White.copy(alpha = 0.6f),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun StreamDetails(stream: LiveStream) {
    val parts = buildList {
        add(streamTypeLabel(stream.type))
        if (stream.viewers > 0) add(stringResource(R.string.stream_viewers, stream.viewers))
        if (stream.hasAudio) add(stringResource(R.string.stream_with_audio))
    }
    Text(
        text = parts.joinToString(" · "),
        color = Color.White.copy(alpha = 0.64f),
        style = MaterialTheme.typography.bodySmall,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun BusyView(state: StreamViewerState, message: String, showVideo: Boolean) {
    Box(Modifier.fillMaxSize()) {
        if (showVideo && state.phase == StreamViewerPhase.CONNECTING) {
            // The renderer can already be attached while ICE is still connecting;
            // the first decoded frame shows as soon as it arrives.
            StreamVideoSurface(Modifier.fillMaxSize())
        }
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator(color = Color.White)
            Spacer(Modifier.height(14.dp))
            Text(message, color = Color.White, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ConnectedView(state: StreamViewerState) {
    Box(Modifier.fillMaxSize()) {
        StreamVideoSurface(Modifier.fillMaxSize())
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.42f))
                .systemBarsPadding()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = state.streamerName ?: stringResource(R.string.stream_name_fallback),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                state.stream?.name?.takeIf { it.isNotBlank() }?.let { name ->
                    Text(
                        text = name,
                        color = Color.White.copy(alpha = 0.75f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            TextButton(onClick = { StreamManager.close() }) {
                Text(stringResource(R.string.stream_exit), color = Color.White)
            }
        }
    }
}

@Composable
private fun FailedView(state: StreamViewerState) {
    Column(
        modifier = Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = failureText(state.failure),
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        FilledTonalButton(onClick = StreamManager::enterStream) {
            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.stream_retry))
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = { StreamManager.close() }) {
            Text(stringResource(R.string.stream_close), color = Color.White)
        }
    }
}

@Composable
private fun EndedView(state: StreamViewerState) {
    Column(
        modifier = Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.stream_ended),
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(16.dp))
        FilledTonalButton(onClick = { StreamManager.close() }) {
            Text(stringResource(R.string.stream_close))
        }
    }
}

@Composable
private fun StreamVideoSurface(modifier: Modifier = Modifier) {
    // Match the surface to the decoded frame's aspect ratio so landscape screen
    // shares are letterboxed instead of cropped on a portrait screen.
    var aspect by remember { mutableFloatStateOf(0f) }
    val main = remember { Handler(Looper.getMainLooper()) }
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        AndroidView(
            modifier = if (aspect > 0f) {
                Modifier.fillMaxWidth().aspectRatio(aspect)
            } else {
                Modifier.fillMaxSize()
            },
            factory = { ctx ->
                SurfaceViewRenderer(ctx).apply {
                    val egl = StreamManager.eglContext()
                    if (egl != null) {
                        init(egl, object : RendererCommon.RendererEvents {
                            override fun onFirstFrameRendered() {}

                            override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                                val rotated = rotation % 180 != 0
                                val w = if (rotated) height else width
                                val h = if (rotated) width else height
                                if (w > 0 && h > 0) {
                                    val a = w.toFloat() / h.toFloat()
                                    main.post { aspect = a }
                                }
                            }
                        })
                        setEnableHardwareScaler(true)
                        setMirror(false)
                        setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                        StreamManager.bindRenderer(this)
                    }
                }
            },
            onRelease = { view ->
                StreamManager.unbindRenderer(view)
                runCatching { view.release() }
            },
        )
    }
}

@Composable
private fun streamTypeLabel(type: Int): String = when (type) {
    LiveStream.TYPE_SCREEN -> stringResource(R.string.stream_type_screen)
    LiveStream.TYPE_WINDOW -> stringResource(R.string.stream_type_window)
    LiveStream.TYPE_CAMERA -> stringResource(R.string.stream_type_camera)
    else -> stringResource(R.string.stream_type_live)
}

@Composable
private fun failureText(failure: StreamFailure?): String = when (failure) {
    StreamFailure.TIMEOUT -> stringResource(R.string.stream_failure_timeout)
    StreamFailure.DENIED -> stringResource(R.string.stream_failure_denied)
    StreamFailure.CONNECTION_FAILED -> stringResource(R.string.stream_failure_connection)
    StreamFailure.DISCONNECTED -> stringResource(R.string.stream_failure_disconnected)
    StreamFailure.ENDED -> stringResource(R.string.stream_failure_ended)
    null -> stringResource(R.string.stream_failure_connection)
}
