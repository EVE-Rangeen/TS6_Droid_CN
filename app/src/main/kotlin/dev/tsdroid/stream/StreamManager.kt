package dev.tsdroid.stream

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.tsdroid.bridge.TsClient
import dev.tslib.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

enum class StreamViewerPhase { IDLE, PREVIEW, WAITING, CONNECTING, CONNECTED, FAILED, ENDED }

enum class StreamFailure { TIMEOUT, DENIED, CONNECTION_FAILED, ENDED, DISCONNECTED }

data class StreamViewerState(
    val phase: StreamViewerPhase = StreamViewerPhase.IDLE,
    val stream: LiveStream? = null,
    val streamerName: String? = null,
    val failure: StreamFailure? = null,
    /** True after the remote video stops producing frames (stream paused / window minimized). */
    val paused: Boolean = false,
) {
    val isOpen: Boolean get() = phase != StreamViewerPhase.IDLE
}

/**
 * Stream discovery and the viewer side of TeamSpeak 6 P2P screen sharing.
 *
 * Discovery: servers advertise live streams through `requeststreaminfo` /
 * `notifystreaminfo` (and push `notifystreamstarted/updated/stopped`). We poll
 * the visible clients every few seconds and keep [TsClient.streams] current,
 * which drives the green live button next to a streaming member.
 *
 * Viewing (receive only): tapping the green button only opens the preview
 * (`PREVIEW`). Pressing Enter sends `joinstreamrequest`, the streamer answers
 * `notifyrespondjoinstreamrequest` with a decision and an SDP offer, and we
 * create a recv-only WebRTC peer whose answer and ICE candidates travel back
 * through `streamsignaling`. Audio from the stream plays through WebRTC's own
 * media audio track.
 */
object StreamManager {
    private const val TAG = "StreamManager"

    private const val POLL_INTERVAL_MS = 4_000L
    private const val POLL_SETTLE_MS = 3_000L
    private const val JOIN_TIMEOUT_MS = 15_000L
    private const val CONNECT_TIMEOUT_MS = 20_000L
    private const val RECONNECT_TIMEOUT_MS = 8_000L
    private const val FRAME_WATCH_INTERVAL_MS = 500L
    private const val FRAME_STALL_MS = 2_500L

    private enum class Support { UNKNOWN, SUPPORTED, UNSUPPORTED }

    private class ActiveSession(
        val stream: LiveStream,
        val streamerName: String?,
    ) {
        var restartAttempted = false
        var reconnecting = false
        var connectTimeoutJob: Job? = null
        var reconnectJob: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile private var client: TsClient? = null
    @Volatile private var appContext: Context? = null
    private var collectionJob: Job? = null
    private var pollLoopJob: Job? = null
    private var pollSettleJob: Job? = null
    private var joinTimeoutJob: Job? = null
    private var frameWatchJob: Job? = null

    private var support = Support.UNKNOWN
    private var pollGeneration = 0
    private var pollRequested: Set<Int> = emptySet()
    private val pollSeen = HashSet<Int>()
    /** Consecutive polls with no answer; one lost reply must not end the viewer. */
    private val pollMisses = HashMap<Int, Int>()

    private var session: ActiveSession? = null
    private var peer: StreamPeer? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var renderer: SurfaceViewRenderer? = null
    @Volatile private var lastVideoFrameAtMs = 0L

    private val _viewerState = MutableStateFlow(StreamViewerState())
    val viewerState: StateFlow<StreamViewerState> = _viewerState.asStateFlow()

    private val _fullscreen = MutableStateFlow(false)
    val fullscreen: StateFlow<Boolean> = _fullscreen.asStateFlow()

    /** Toggle the immersive landscape stream view. */
    fun setFullscreen(enabled: Boolean) {
        _fullscreen.value = enabled && _viewerState.value.isOpen
    }

    /** Called after a successful connect, like WhisperManager.attach. */
    fun attach(client: TsClient, context: Context) {
        val app = context.applicationContext
        if (this.client !== client) {
            stopPeer()
            session = null
            _viewerState.value = StreamViewerState()
            _fullscreen.value = false
        }
        this.client = client
        appContext = app
        support = Support.UNKNOWN
        Log.d(TAG, "attached to client (connected=${client.isConnected})")
        pollSeen.clear()
        pollMisses.clear()
        collectionJob?.cancel()
        collectionJob = scope.launch {
            launch { client.serverCommands.collect { onServerCommand(it) } }
            launch { client.streamErrors.collect { onStreamError(it) } }
            launch {
                client.state.collect { state ->
                    when (state) {
                        ConnectionState.DISCONNECTED -> {
                            val phase = _viewerState.value.phase
                            if (phase == StreamViewerPhase.WAITING ||
                                phase == StreamViewerPhase.CONNECTING ||
                                phase == StreamViewerPhase.CONNECTED
                            ) {
                                stopViewer(StreamFailure.DISCONNECTED)
                            } else if (phase == StreamViewerPhase.PREVIEW) {
                                stopViewer(null)
                            }
                            support = Support.UNKNOWN
                        }
                        ConnectionState.CONNECTED -> schedulePoll(600)
                        else -> {}
                    }
                }
            }
        }
        pollLoopJob?.cancel()
        pollLoopJob = scope.launch {
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                pollNow()
            }
        }
    }

    fun detach() {
        collectionJob?.cancel()
        collectionJob = null
        pollLoopJob?.cancel()
        pollLoopJob = null
        pollSettleJob?.cancel()
        pollSettleJob = null
        joinTimeoutJob?.cancel()
        joinTimeoutJob = null
        stopPeer()
        session = null
        _viewerState.value = StreamViewerState()
        _fullscreen.value = false
        client = null
        appContext = null
        support = Support.UNKNOWN
        pollSeen.clear()
        pollMisses.clear()
    }

    // ── Discovery ───────────────────────────────────────────

    private fun schedulePoll(delayMs: Long) {
        scope.launch {
            delay(delayMs)
            pollNow()
        }
    }

    private fun pollNow() {
        val c = client ?: return
        if (!c.isConnected || support == Support.UNSUPPORTED) return
        if (pollSettleJob?.isActive == true) return
        val selfId = c.clientId
        val ids = c.users.value.map { it.id }.filter { it != selfId }
        if (ids.isEmpty()) return
        val generation = ++pollGeneration
        pollRequested = ids.toSet()
        synchronized(pollSeen) { pollSeen.clear() }
        c.requestStreamInfo(ids)
        pollSettleJob = scope.launch {
            delay(POLL_SETTLE_MS)
            if (generation != pollGeneration) return@launch
            val seen = synchronized(pollSeen) { pollSeen.toSet() }
            // The server only answers for clients that actually have a stream,
            // so a client missing from the answers stopped streaming. Require
            // two missed polls in a row: one delayed/dropped reply under load
            // must not tear down a live viewer (the server also pushes
            // notifystreamstopped when a stream really ends).
            val requested = pollRequested
            for (id in seen) pollMisses.remove(id)
            val gone = HashSet<Int>()
            for (id in requested - seen) {
                val misses = (pollMisses[id] ?: 0) + 1
                pollMisses[id] = misses
                if (misses >= 2) gone.add(id)
            }
            pollMisses.keys.retainAll(requested)
            if (gone.isNotEmpty()) {
                pollMisses.keys.removeAll(gone)
                c.pruneStreams(gone)
            }
            checkDisplayedStreamStillLive()
        }
    }

    private fun onStreamError(errorId: Int) {
        when (errorId) {
            256 -> {
                // Older TS3 server: requeststreaminfo does not exist.
                Log.i(TAG, "Server does not support stream commands")
                support = Support.UNSUPPORTED
                val phase = _viewerState.value.phase
                if (session != null && (phase == StreamViewerPhase.WAITING || phase == StreamViewerPhase.CONNECTING)) {
                    stopViewer(StreamFailure.CONNECTION_FAILED)
                }
            }
            5635 -> {
                // "Stream does not exist": the stream ended (or is gone).
                val phase = _viewerState.value.phase
                if (phase == StreamViewerPhase.WAITING ||
                    phase == StreamViewerPhase.CONNECTING ||
                    phase == StreamViewerPhase.CONNECTED
                ) {
                    stopViewer(StreamFailure.ENDED)
                }
            }
        }
    }

    private fun onServerCommand(command: ServerCommand) {
        when (command.name) {
            "notifystreaminfo" -> {
                // Even an empty answer proves the server understands the command.
                support = Support.SUPPORTED
                val clid = command.args["clid"]?.toIntOrNull()
                val id = command.args["id"]
                if (clid != null && !id.isNullOrEmpty()) {
                    pollMisses.remove(clid)
                    synchronized(pollSeen) { if (clid in pollRequested) pollSeen.add(clid) }
                }
                updateDisplayedStream()
            }
            "notifystreamstarted", "notifystreamupdated" -> updateDisplayedStream()
            "notifystreamstopped" -> {
                val clid = command.args["clid"]?.toIntOrNull()
                val id = command.args["id"]
                fun matches(stream: LiveStream?): Boolean =
                    stream != null &&
                        (clid == null || clid == stream.streamerClientId) &&
                        (id.isNullOrEmpty() || id == stream.sessionId)
                val current = _viewerState.value
                if (matches(current.stream) && current.phase != StreamViewerPhase.IDLE) {
                    stopViewer(StreamFailure.ENDED)
                }
            }
            "notifyrespondjoinstreamrequest" -> handleJoinResponse(command)
            "notifystreamsignaling" -> handleSignaling(command)
        }
    }

    private fun updateDisplayedStream() {
        val current = _viewerState.value
        val shown = current.stream ?: return
        val live = client?.streams?.value?.get(shown.streamerClientId) ?: return
        if (live.sessionId != shown.sessionId) return
        val name = current.streamerName ?: streamerName(shown.streamerClientId)
        if (live != shown || name != current.streamerName) {
            _viewerState.value = current.copy(stream = live, streamerName = name)
        }
    }

    private fun checkDisplayedStreamStillLive() {
        val current = _viewerState.value
        val shown = current.stream ?: return
        val live = client?.streams?.value?.get(shown.streamerClientId)
        val alive = live != null && live.sessionId == shown.sessionId
        if (alive) {
            updateDisplayedStream()
            return
        }
        if (current.phase != StreamViewerPhase.IDLE &&
            current.phase != StreamViewerPhase.ENDED &&
            current.phase != StreamViewerPhase.FAILED
        ) {
            stopViewer(StreamFailure.ENDED)
        }
    }

    // ── Viewer UI entry points ──────────────────────────────

    /** Green button tapped: open the stream view in preview, without connecting. */
    fun openPreview(streamerId: Int) {
        val c = client ?: return
        if (_viewerState.value.isOpen) return
        val stream = c.streams.value[streamerId] ?: return
        stopPeer()
        session = null
        _fullscreen.value = false
        _viewerState.value = StreamViewerState(
            phase = StreamViewerPhase.PREVIEW,
            stream = stream,
            streamerName = streamerName(streamerId),
            failure = null,
        )
        // Refresh the metadata in the background.
        schedulePoll(0)
    }

    /** The second tap (Enter): ask the streamer to let us watch. */
    fun enterStream() {
        val c = client ?: return
        val current = _viewerState.value
        val shown = current.stream ?: return
        when (current.phase) {
            StreamViewerPhase.PREVIEW, StreamViewerPhase.FAILED, StreamViewerPhase.ENDED -> {}
            else -> return
        }
        if (!c.isConnected) {
            _viewerState.value = current.copy(phase = StreamViewerPhase.FAILED, failure = StreamFailure.DISCONNECTED)
            return
        }
        val live = c.streams.value[shown.streamerClientId]
        if (live == null || live.sessionId != shown.sessionId) {
            _viewerState.value = current.copy(phase = StreamViewerPhase.ENDED, failure = StreamFailure.ENDED)
            return
        }
        stopPeer()
        val active = ActiveSession(live, current.streamerName ?: streamerName(live.streamerClientId))
        session = active
        _viewerState.value = StreamViewerState(
            phase = StreamViewerPhase.WAITING,
            stream = live,
            streamerName = active.streamerName,
            failure = null,
            paused = false,
        )
        c.sendRawCommand(
            "joinstreamrequest",
            listOf(
                "id" to live.sessionId,
                "clid" to live.streamerClientId.toString(),
                "msg" to "",
                "is_remove" to "0",
            ),
        )
        joinTimeoutJob?.cancel()
        joinTimeoutJob = scope.launch {
            delay(JOIN_TIMEOUT_MS)
            if (session === active && _viewerState.value.phase == StreamViewerPhase.WAITING) {
                stopViewer(StreamFailure.TIMEOUT)
            }
        }
    }

    /** Close the viewer: leave the stream if we joined, then return to idle. */
    fun close() {
        stopViewer(null)
    }

    fun eglContext(): EglBase.Context? {
        val ctx = appContext ?: return null
        return try {
            StreamPeer.ensureInitialized(ctx)
            StreamPeer.eglContext()
        } catch (e: Throwable) {
            Log.w(TAG, "WebRTC init failed", e)
            null
        }
    }

    fun bindRenderer(view: SurfaceViewRenderer?) {
        val old = renderer
        if (old === view) return
        val track = remoteVideoTrack
        if (old != null && track != null) runCatching { track.removeSink(old) }
        renderer = view
        if (view != null) lastVideoFrameAtMs = SystemClock.elapsedRealtime()
        if (view != null && track != null) runCatching { track.addSink(view) }
    }

    /**
     * Called from the renderer for every frame it receives. TS6 has no separate
     * "paused" signal on the P2P stream: pausing a stream or minimizing the
     * shared window stops frames from arriving, so this clock is what tells the
     * viewer to show the paused overlay and when playback has resumed.
     */
    fun onVideoFrame() {
        lastVideoFrameAtMs = SystemClock.elapsedRealtime()
    }

    /** Unbind only if [view] is still the current renderer (avoids old-view races). */
    fun unbindRenderer(view: SurfaceViewRenderer) {
        if (renderer === view) bindRenderer(null)
    }

    // ── Signalling ──────────────────────────────────────────

    private fun handleJoinResponse(command: ServerCommand) {
        val active = session ?: return
        val id = command.args["id"]
        val clid = command.args["clid"]?.toIntOrNull()
        if (id != active.stream.sessionId) return
        if (clid != null && clid != active.stream.streamerClientId) return
        val phase = _viewerState.value.phase
        if (phase != StreamViewerPhase.WAITING && phase != StreamViewerPhase.CONNECTING) return
        if (command.boolArg("decision") != true) {
            joinTimeoutJob?.cancel()
            stopViewer(StreamFailure.DENIED)
            return
        }
        val offer = command.args["offer"]?.takeIf { it.isNotEmpty() }
        if (offer == null) {
            joinTimeoutJob?.cancel()
            stopViewer(StreamFailure.CONNECTION_FAILED)
            return
        }
        joinTimeoutJob?.cancel()
        _viewerState.value = _viewerState.value.copy(
            phase = StreamViewerPhase.CONNECTING,
            failure = null,
            paused = false,
        )
        val created = ensurePeer(active)
        if (created == null) {
            stopViewer(StreamFailure.CONNECTION_FAILED)
            return
        }
        startConnectTimeout(active)
        created.handleRemoteOffer(offer)
    }

    private fun handleSignaling(command: ServerCommand) {
        val active = session ?: return
        val id = command.args["id"]
        val clid = command.args["clid"]?.toIntOrNull()
        if (id != active.stream.sessionId) return
        if (clid != null && clid != active.stream.streamerClientId) return
        val signal = StreamSignal.parse(command.args["json"]) ?: return
        val peer = peer ?: return
        when (signal.cmd) {
            "iceCandidate" -> signal.iceCandidate?.let { peer.addRemoteIceCandidate(it) }
            "offer", "reconnectOffer" -> signal.offer?.let { offer ->
                if (_viewerState.value.phase != StreamViewerPhase.CONNECTED) {
                    _viewerState.value = _viewerState.value.copy(
                        phase = StreamViewerPhase.CONNECTING,
                        failure = null,
                        paused = false,
                    )
                    startConnectTimeout(active)
                }
                peer.handleRemoteOffer(offer)
            }
            "answer" -> signal.answer?.let { peer.handleRemoteAnswer(it) }
            "reconnect" -> {
                // The streamer asks us to start a fresh negotiation.
                active.restartAttempted = true
                peer.renegotiate()
            }
        }
    }

    private fun ensurePeer(active: ActiveSession): StreamPeer? {
        peer?.let { return it }
        val ctx = appContext ?: return null
        val created = StreamPeer(ctx, object : StreamPeer.Callback {
            override fun onLocalIceCandidate(candidate: StreamIceCandidate) {
                if (session !== active) return
                sendSignaling(active, StreamSignaling.iceCandidate(candidate))
            }

            override fun onRemoteVideoTrack(track: VideoTrack?) {
                setRemoteVideoTrack(track)
            }

            override fun onConnectionState(state: PeerConnection.PeerConnectionState) {
                if (session !== active) return
                onPeerState(active, state)
            }

            override fun onOfferReady(sdp: String) {
                if (session !== active) return
                sendSignaling(active, StreamSignaling.offer(sdp))
            }

            override fun onAnswerReady(sdp: String) {
                if (session !== active) return
                sendSignaling(active, StreamSignaling.answer(sdp))
            }

            override fun onFailure(message: String) {
                Log.w(TAG, "Peer failure: $message")
                if (session === active) stopViewer(StreamFailure.CONNECTION_FAILED)
            }
        })
        peer = created
        return created
    }

    private fun setRemoteVideoTrack(track: VideoTrack?) {
        val old = remoteVideoTrack
        if (old === track) return
        if (old != null) renderer?.let { runCatching { old.removeSink(it) } }
        remoteVideoTrack = track
        if (track != null) renderer?.let { runCatching { track.addSink(it) } }
    }

    private fun onPeerState(active: ActiveSession, state: PeerConnection.PeerConnectionState) {
        when (state) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                active.restartAttempted = false
                active.reconnecting = false
                active.connectTimeoutJob?.cancel()
                active.connectTimeoutJob = null
                active.reconnectJob?.cancel()
                active.reconnectJob = null
                if (_viewerState.value.phase != StreamViewerPhase.CONNECTED) {
                    _viewerState.value = _viewerState.value.copy(
                        phase = StreamViewerPhase.CONNECTED,
                        failure = null,
                        paused = false,
                    )
                }
                lastVideoFrameAtMs = SystemClock.elapsedRealtime()
                startFrameWatch(active)
            }
            PeerConnection.PeerConnectionState.DISCONNECTED -> {
                if (_viewerState.value.phase == StreamViewerPhase.CONNECTED && !active.reconnecting) {
                    active.reconnecting = true
                    active.reconnectJob?.cancel()
                    active.reconnectJob = scope.launch {
                        delay(RECONNECT_TIMEOUT_MS)
                        if (session === active && active.reconnecting) {
                            active.reconnecting = false
                            tryRestart(active)
                        }
                    }
                }
            }
            PeerConnection.PeerConnectionState.FAILED -> tryRestart(active)
            PeerConnection.PeerConnectionState.CLOSED -> {
                if (session === active) stopViewer(StreamFailure.CONNECTION_FAILED)
            }
            else -> {}
        }
    }

    private fun tryRestart(active: ActiveSession) {
        if (session !== active) return
        if (active.restartAttempted) {
            stopViewer(StreamFailure.CONNECTION_FAILED)
            return
        }
        active.restartAttempted = true
        val peer = peer
        if (peer == null) {
            stopViewer(StreamFailure.CONNECTION_FAILED)
            return
        }
        peer.renegotiate()
        active.reconnectJob?.cancel()
        active.reconnectJob = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (session === active && _viewerState.value.phase != StreamViewerPhase.CONNECTED) {
                stopViewer(StreamFailure.CONNECTION_FAILED)
            }
        }
    }

    /**
     * Watch for the remote video freezing. TS6 sends no separate pause signal
     * over the P2P channel: pausing a stream or minimizing a shared window stops
     * the streamer from producing frames, so the UI shows the paused state once
     * no frame has arrived for [FRAME_STALL_MS] and clears it automatically as
     * soon as a frame comes back.
     */
    private fun startFrameWatch(active: ActiveSession) {
        frameWatchJob?.cancel()
        frameWatchJob = scope.launch {
            while (isActive) {
                delay(FRAME_WATCH_INTERVAL_MS)
                if (session !== active || _viewerState.value.phase != StreamViewerPhase.CONNECTED) break
                if (peer == null) break
                val stalled = remoteVideoTrack != null &&
                    SystemClock.elapsedRealtime() - lastVideoFrameAtMs > FRAME_STALL_MS
                val current = _viewerState.value
                if (current.paused != stalled) {
                    _viewerState.value = current.copy(paused = stalled)
                }
            }
        }
    }

    private fun startConnectTimeout(active: ActiveSession) {
        if (active.connectTimeoutJob?.isActive == true) return
        active.connectTimeoutJob = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (session === active && _viewerState.value.phase != StreamViewerPhase.CONNECTED) {
                stopViewer(StreamFailure.CONNECTION_FAILED)
            }
        }
    }

    private fun sendSignaling(active: ActiveSession, json: String) {
        client?.sendRawCommand(
            "streamsignaling",
            listOf(
                "id" to active.stream.sessionId,
                "clid" to active.stream.streamerClientId.toString(),
                "json" to json,
            ),
        )
    }

    private fun sendLeaveCommand(active: ActiveSession) {
        client?.sendRawCommand(
            "joinstreamrequest",
            listOf(
                "id" to active.stream.sessionId,
                "clid" to active.stream.streamerClientId.toString(),
                "msg" to "",
                "is_remove" to "1",
            ),
        )
    }

    private fun stopViewer(failure: StreamFailure?) {
        joinTimeoutJob?.cancel()
        joinTimeoutJob = null
        val active = session
        if (active != null) {
            active.connectTimeoutJob?.cancel()
            active.connectTimeoutJob = null
            active.reconnectJob?.cancel()
            active.reconnectJob = null
            // Tell the streamer/server we left unless the stream itself ended or
            // the server connection is already gone.
            if (failure != StreamFailure.ENDED && failure != StreamFailure.DISCONNECTED) {
                sendLeaveCommand(active)
            }
        }
        stopPeer()
        session = null
        _fullscreen.value = false
        val current = _viewerState.value
        _viewerState.value = if (failure == null) {
            StreamViewerState()
        } else {
            current.copy(
                phase = if (failure == StreamFailure.ENDED) StreamViewerPhase.ENDED else StreamViewerPhase.FAILED,
                failure = failure,
                paused = false,
            )
        }
    }

    private fun stopPeer() {
        frameWatchJob?.cancel()
        frameWatchJob = null
        lastVideoFrameAtMs = SystemClock.elapsedRealtime()
        setRemoteVideoTrack(null)
        peer?.close()
        peer = null
    }

    private fun streamerName(clid: Int): String? =
        client?.users?.value?.firstOrNull { it.id == clid }?.nickname
}
