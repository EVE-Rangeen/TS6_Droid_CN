package dev.tsdroid.ui.component

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SwapHoriz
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tsdroid.han.R
import dev.tsdroid.stream.LiveStream
import dev.tsdroid.stream.StreamFailure
import dev.tsdroid.stream.StreamManager
import dev.tsdroid.stream.StreamViewerPhase
import dev.tsdroid.stream.StreamViewerState
import dev.tsdroid.stream.coveredStreamSize
import dev.tsdroid.stream.fittedStreamSize
import dev.tsdroid.ui.icon.AppIcons
import kotlinx.coroutines.delay
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame

/**
 * Microphone controls docked at the bottom of the stream viewer.
 *
 * They mirror the main screen's dock: push-to-talk / mute depending on the
 * voice mode, hold-to-whisper using the targets chosen before entering the
 * viewer (no target editor while watching), and a compact mode switch.
 */
data class StreamTalkState(
    val ptt: Boolean = false,
    val micMuted: Boolean = true,
    val dnd: Boolean = false,
    val whisperCount: Int = 0,
    val whispering: Boolean = false,
)

/** How long the connected-view controls stay visible without interaction. */
private const val CONTROLS_HIDE_DELAY_MS = 3_000L
private const val CONTROLS_FADE_MS = 150

/** How the remote frame is mapped into the viewer. */
private enum class StreamScaleMode { FIT, FILL }

/**
 * Full-screen stream viewer opened by the green live button next to a member.
 *
 * The first view is only a preview: nothing is sent to the streamer until the
 * user presses "Enter". After that the state follows the join handshake and
 * the WebRTC connection, and once connected the remote video fills the screen
 * (with the stream's audio playing through WebRTC).
 *
 * The viewer can go immersive landscape fullscreen; the top bar offers the
 * toggle and system back leaves fullscreen first, then closes the viewer.
 */
@Composable
fun StreamViewerOverlay(
    talk: StreamTalkState = StreamTalkState(),
    onTalk: (Boolean) -> Unit = {},
    onMicToggle: () -> Unit = {},
    onToggleMicMode: () -> Unit = {},
    onWhisper: (Boolean) -> Unit = {},
    onWhisperUnavailable: () -> Unit = {},
) {
    val state by StreamManager.viewerState.collectAsStateWithLifecycle()
    val fullscreen by StreamManager.fullscreen.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }

    // Keep this effect mounted even when the viewer is closed (the composable
    // remains in ServerScreen's tree), so closing the stream can restore the
    // activity orientation and system bars from whichever activity is current.
    LaunchedEffect(state.isOpen, fullscreen) {
        val act = activity ?: return@LaunchedEffect
        val window = act.window
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (state.isOpen) {
            act.requestedOrientation = if (fullscreen) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            if (fullscreen) {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    if (!state.isOpen) return

    BackHandler {
        if (fullscreen) StreamManager.setFullscreen(false) else StreamManager.close()
    }
    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0B0F14)) {
        Box(Modifier.fillMaxSize()) {
            when (state.phase) {
                StreamViewerPhase.CONNECTED -> ConnectedView(
                    state = state,
                    fullscreen = fullscreen,
                    talk = talk,
                    onTalk = onTalk,
                    onMicToggle = onMicToggle,
                    onToggleMicMode = onToggleMicMode,
                    onWhisper = onWhisper,
                    onWhisperUnavailable = onWhisperUnavailable,
                )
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

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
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
private fun ConnectedView(
    state: StreamViewerState,
    fullscreen: Boolean,
    talk: StreamTalkState,
    onTalk: (Boolean) -> Unit,
    onMicToggle: () -> Unit,
    onToggleMicMode: () -> Unit,
    onWhisper: (Boolean) -> Unit,
    onWhisperUnavailable: () -> Unit,
) {
    var controlsVisible by remember { mutableStateOf(true) }
    var holdingTalk by remember { mutableStateOf(false) }
    var interaction by remember { mutableIntStateOf(0) }
    var fillScreen by rememberSaveable { mutableStateOf(false) }
    val scaleMode = if (fillScreen) StreamScaleMode.FILL else StreamScaleMode.FIT

    fun keepControlsVisible() {
        controlsVisible = true
        interaction++
    }

    // Player-style controls: fade out after a short idle period, come back on
    // a screen tap, and stay up while a push-to-talk / whisper key is held.
    LaunchedEffect(controlsVisible, holdingTalk, interaction) {
        if (!controlsVisible || holdingTalk) return@LaunchedEffect
        delay(CONTROLS_HIDE_DELAY_MS)
        if (!holdingTalk) controlsVisible = false
    }

    val controlsVisibleState = rememberUpdatedState(controlsVisible)
    val holdingTalkState = rememberUpdatedState(holdingTalk)

    Box(Modifier.fillMaxSize()) {
        StreamVideoSurface(Modifier.fillMaxSize(), scaleMode)
        if (state.paused) {
            PausedOverlay(Modifier.fillMaxSize())
        }
        // Tap layer above the picture and the pause card, below the buttons:
        // tapping the video toggles the controls, while any button consumes its
        // own tap.
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures {
                        if (controlsVisibleState.value) {
                            if (!holdingTalkState.value) controlsVisible = false
                        } else {
                            controlsVisible = true
                            interaction++
                        }
                    }
                },
        )
        AnimatedVisibility(
            visible = controlsVisible,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn(tween(CONTROLS_FADE_MS)),
            exit = fadeOut(tween(CONTROLS_FADE_MS)),
        ) {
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
                TextButton(onClick = {
                    keepControlsVisible()
                    fillScreen = !fillScreen
                }) {
                    Text(
                        text = stringResource(if (fillScreen) R.string.stream_scale_fit else R.string.stream_scale_fill),
                        color = Color.White,
                    )
                }
                IconButton(onClick = {
                    keepControlsVisible()
                    StreamManager.setFullscreen(!fullscreen)
                }) {
                    Icon(
                        imageVector = if (fullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                        contentDescription = stringResource(
                            if (fullscreen) R.string.stream_exit_fullscreen else R.string.stream_fullscreen,
                        ),
                        tint = Color.White,
                    )
                }
                TextButton(onClick = { StreamManager.close() }) {
                    Text(stringResource(R.string.stream_exit), color = Color.White)
                }
            }
        }
        AnimatedVisibility(
            visible = controlsVisible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(tween(CONTROLS_FADE_MS)),
            exit = fadeOut(tween(CONTROLS_FADE_MS)),
        ) {
            StreamTalkBar(
                talk = talk,
                onTalk = { down ->
                    keepControlsVisible()
                    onTalk(down)
                },
                onMicToggle = {
                    keepControlsVisible()
                    onMicToggle()
                },
                onToggleMicMode = {
                    keepControlsVisible()
                    onToggleMicMode()
                },
                onWhisper = { down ->
                    keepControlsVisible()
                    onWhisper(down)
                },
                onWhisperUnavailable = {
                    keepControlsVisible()
                    onWhisperUnavailable()
                },
                onHoldChanged = { holding ->
                    holdingTalk = holding
                    if (holding) keepControlsVisible() else interaction++
                },
            )
        }
    }
}

/**
 * Cover shown while the remote video has stalled.
 *
 * Pausing a stream and minimizing the shared window both stop the streamer's
 * capture without a dedicated P2P signalling message, so the viewer detects
 * the frame stall and overlays this card; it disappears on the next frame.
 */
@Composable
private fun PausedOverlay(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.56f))
            .systemBarsPadding()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xE60B0F14))
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier.size(64.dp).background(Color.White.copy(alpha = 0.12f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.Pause, contentDescription = null, tint = Color.White, modifier = Modifier.size(34.dp))
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.stream_paused_title),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.stream_paused_hint),
                color = Color.White.copy(alpha = 0.72f),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun StreamTalkBar(
    talk: StreamTalkState,
    onTalk: (Boolean) -> Unit,
    onMicToggle: () -> Unit,
    onToggleMicMode: () -> Unit,
    onWhisper: (Boolean) -> Unit,
    onWhisperUnavailable: () -> Unit,
    onHoldChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var held by remember { mutableStateOf<Int?>(null) }
    val heldState = rememberUpdatedState(held)
    val latestTalk = rememberUpdatedState(onTalk)
    val latestWhisper = rememberUpdatedState(onWhisper)
    val latestHoldChanged = rememberUpdatedState(onHoldChanged)
    DisposableEffect(Unit) {
        onDispose {
            when (heldState.value) {
                0 -> latestTalk.value(false)
                1 -> latestWhisper.value(false)
                else -> return@onDispose
            }
            latestHoldChanged.value(false)
        }
    }

    val shape = RoundedCornerShape(18.dp)
    val disabled = Color.White.copy(alpha = 0.14f)
    val gold = Color(0xFFFFEED6)
    val ink = Color(0xFF844308)
    val liveGreen = Color(0xFF007961)
    val talkGreen = Color(0xFF2E7D32)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xE60B0F14))
            .navigationBarsPadding()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val live = held == 0
        val holdToTalk = talk.ptt && (talk.micMuted || live)
        val talkEnabled = !talk.dnd && (held == null || live)
        Column(
            modifier = Modifier
                .weight(1f)
                .height(58.dp)
                .clip(shape)
                .background(
                    when {
                        talk.dnd -> disabled
                        live -> liveGreen
                        holdToTalk -> talkGreen
                        !talk.micMuted -> liveGreen
                        else -> Color.White.copy(alpha = 0.18f)
                    },
                )
                .then(
                    when {
                        talk.dnd -> Modifier
                        holdToTalk -> Modifier.holdVoice(talkEnabled) { down ->
                            held = if (down) 0 else null
                            onHoldChanged(down)
                            onTalk(down)
                        }
                        else -> Modifier.clickable(enabled = held == null) { onMicToggle() }
                    },
                ),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val tint = if (talk.dnd) Color.White.copy(alpha = 0.5f) else Color.White
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (talk.dnd) AppIcons.MicOff else if (!talk.micMuted) AppIcons.MicOff else AppIcons.MicOn,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(19.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = stringResource(
                        when {
                            talk.dnd -> R.string.away_status_dnd
                            live -> R.string.on_air
                            holdToTalk -> R.string.hold_channel
                            talk.micMuted -> R.string.unmute_mic
                            else -> R.string.mute
                        },
                    ),
                    color = tint,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        val whisperEnabled = talk.whisperCount > 0
        val blocked = talk.dnd && whisperEnabled
        val whispering = held == 1 || (talk.whispering && held != 0)
        Column(
            modifier = Modifier
                .width(92.dp)
                .height(58.dp)
                .clip(shape)
                .background(
                    when {
                        !whisperEnabled || blocked -> disabled
                        whispering -> ink
                        else -> gold
                    },
                )
                .then(
                    when {
                        !whisperEnabled -> Modifier.clickable(enabled = held == null, onClick = onWhisperUnavailable)
                        blocked -> Modifier
                        else -> Modifier.holdVoice(held == null || held == 1) { down ->
                            held = if (down) 1 else null
                            onHoldChanged(down)
                            onWhisper(down)
                        }
                    },
                ),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val tint = when {
                !whisperEnabled || blocked -> Color.White.copy(alpha = 0.5f)
                whispering -> gold
                else -> ink
            }
            Icon(
                imageVector = AppIcons.Whisper,
                contentDescription = stringResource(R.string.whisper_hold_mic),
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = stringResource(R.string.whisper_key) +
                    if (whisperEnabled) " ${talk.whisperCount}" else "",
                color = tint,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Column(
            modifier = Modifier
                .width(56.dp)
                .height(58.dp)
                .clip(shape)
                .background(Color.White.copy(alpha = 0.14f))
                .clickable(enabled = held == null, onClick = onToggleMicMode),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Default.SwapHoriz,
                contentDescription = stringResource(R.string.stream_mode_toggle),
                tint = Color.White,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = stringResource(if (talk.ptt) R.string.stream_mode_ptt else R.string.stream_mode_open),
                color = Color.White.copy(alpha = 0.86f),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
private fun StreamVideoSurface(modifier: Modifier = Modifier, scaleMode: StreamScaleMode = StreamScaleMode.FIT) {
    // WebRTC's SurfaceViewRenderer scales a frame to fit the surface, so the
    // surface itself must carry the desired size:
    //  * FIT  (contain): largest bounds with the frame aspect inside the viewer
    //    (pillarbox on wide phones in landscape, letterbox in portrait).
    //  * FILL (cover): smallest bounds with the frame aspect covering the viewer;
    //    the centred overflow is clipped at the screen edges (center crop).
    // Sizing the view from min(width, height) rather than always filling the
    // width is what keeps a 16:9 share from having its top and bottom cut off
    // on a 20:9 landscape phone.
    var aspect by remember { mutableFloatStateOf(0f) }
    val main = remember { Handler(Looper.getMainLooper()) }
    BoxWithConstraints(modifier = modifier, contentAlignment = Alignment.Center) {
        val viewModifier = if (aspect > 0f && maxWidth > 0.dp && maxHeight > 0.dp) {
            val size = if (scaleMode == StreamScaleMode.FILL) {
                coveredStreamSize(maxWidth.value, maxHeight.value, aspect)
            } else {
                fittedStreamSize(maxWidth.value, maxHeight.value, aspect)
            }
            if (scaleMode == StreamScaleMode.FILL) {
                // Cover bounds are deliberately larger than the viewer in one
                // dimension; requiredSize lets the centred surface overflow and
                // be clipped at the screen edges instead of being clamped back
                // to the viewer (which would letterbox again).
                Modifier.requiredSize(size.width.dp, size.height.dp)
            } else {
                Modifier.size(
                    minOf(size.width.dp, maxWidth),
                    minOf(size.height.dp, maxHeight),
                )
            }
        } else {
            Modifier.fillMaxSize()
        }
        val rendererScaling = if (scaleMode == StreamScaleMode.FILL) {
            RendererCommon.ScalingType.SCALE_ASPECT_FILL
        } else {
            RendererCommon.ScalingType.SCALE_ASPECT_FIT
        }
        AndroidView(
            modifier = viewModifier,
            factory = { ctx ->
                TrackingSurfaceViewRenderer(ctx).apply {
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
                        setScalingType(rendererScaling)
                        StreamManager.bindRenderer(this)
                    }
                }
            },
            update = { view -> view.setScalingType(rendererScaling) },
            onRelease = { view ->
                StreamManager.unbindRenderer(view)
                runCatching { view.release() }
            },
        )
    }
}

/**
 * The renderer is the only video sink of the remote track. Counting frames in
 * its onFrame override lets the manager detect a stalled/paused stream without
 * adding a second VideoSink (which made libwebrtc abort in its video thread).
 */
private class TrackingSurfaceViewRenderer(context: Context) : SurfaceViewRenderer(context) {
    override fun onFrame(frame: VideoFrame?) {
        StreamManager.onVideoFrame()
        super.onFrame(frame)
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
