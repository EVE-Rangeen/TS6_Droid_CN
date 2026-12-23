package dev.tsdroid.stream

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Receive-only WebRTC peer for one TeamSpeak 6 P2P stream.
 *
 * The streamer sends the offer (video + optional audio, sendonly). We answer
 * with recvonly sections, trickle ICE candidates both ways through the
 * server's stream signalling relay, and render the remote video track.
 * Audio arrives as a normal remote track and is played by WebRTC's Java audio
 * device module (media usage, independent of the app's game/voice playback).
 *
 * All [Callback] methods are delivered on the main thread.
 */
internal class StreamPeer(context: Context, private val callback: Callback) {

    interface Callback {
        fun onLocalIceCandidate(candidate: StreamIceCandidate)
        fun onRemoteVideoTrack(track: VideoTrack?)
        fun onConnectionState(state: PeerConnection.PeerConnectionState)
        fun onOfferReady(sdp: String)
        fun onAnswerReady(sdp: String)
        fun onFailure(message: String)
    }

    companion object {
        private const val STUN_PRIMARY = "stun:turn.teamspeak.com:3478"
        private const val STUN_SECONDARY = "stun:turn2.teamspeak.com:3478"

        @Volatile private var factory: PeerConnectionFactory? = null
        @Volatile private var eglBase: EglBase? = null
        @Volatile private var audioModule: JavaAudioDeviceModule? = null

        /** Load WebRTC once per process and create the shared factory/EGL context. */
        @Synchronized
        fun ensureInitialized(context: Context): PeerConnectionFactory {
            factory?.let { return it }
            val app = context.applicationContext
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(app)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            val egl = EglBase.create()
            val adm = JavaAudioDeviceModule.builder(app)
                .setUseStereoOutput(true)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .createAudioDeviceModule()
            val created = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .createPeerConnectionFactory()
            eglBase = egl
            audioModule = adm
            factory = created
            return created
        }

        /** EGL context for SurfaceViewRenderer; call after [ensureInitialized]. */
        fun eglContext(): EglBase.Context? = eglBase?.eglBaseContext
    }

    private val main = Handler(Looper.getMainLooper())
    private val candidateLock = Any()
    private val pendingRemoteCandidates = ArrayList<IceCandidate>()
    private var hasRemoteDescription = false

    @Volatile
    private var closed = false
    private var remoteVideoTrack: VideoTrack? = null
    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}

        override fun onIceCandidate(candidate: IceCandidate?) {
            if (candidate == null) return
            val mapped = StreamIceCandidate(
                mLine = candidate.sdpMLineIndex,
                mid = candidate.sdpMid ?: "0",
                sdp = candidate.sdp,
            )
            main.post { if (!closed) callback.onLocalIceCandidate(mapped) }
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}

        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(channel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}

        override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
            handleTrack(receiver?.track())
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            handleTrack(transceiver?.receiver?.track())
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            if (newState == null) return
            main.post { if (!closed) callback.onConnectionState(newState) }
        }
    }

    private val pc: PeerConnection? = try {
        val f = ensureInitialized(context)
        val iceServers = listOf(
            PeerConnection.IceServer.builder(STUN_PRIMARY).createIceServer(),
            PeerConnection.IceServer.builder(STUN_SECONDARY).createIceServer(),
        )
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
        }
        f.createPeerConnection(config, observer)
    } catch (e: Throwable) {
        null
    }

    init {
        if (pc == null) {
            main.post { callback.onFailure("WebRTC peer creation failed") }
        }
    }

    private fun handleTrack(track: MediaStreamTrack?) {
        val video = track as? VideoTrack ?: return
        main.post {
            if (closed) return@post
            if (remoteVideoTrack === video) return@post
            remoteVideoTrack = video
            video.setEnabled(true)
            callback.onRemoteVideoTrack(video)
        }
    }

    /** Handle the streamer's SDP offer: answer with a recvonly description. */
    fun handleRemoteOffer(sdp: String) {
        val peer = pc ?: return
        if (closed) return
        val description = SessionDescription(SessionDescription.Type.OFFER, sdp)
        peer.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                if (closed) return
                drainPendingCandidates()
                createAnswer(peer)
            }

            override fun onSetFailure(error: String?) {
                main.post { if (!closed) callback.onFailure("setRemoteDescription: ${error.orEmpty()}") }
            }
        }, description)
    }

    private fun createAnswer(peer: PeerConnection) {
        peer.createAnswer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null || closed) return
                peer.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        main.post { if (!closed) callback.onAnswerReady(sdp.description) }
                    }

                    override fun onSetFailure(error: String?) {
                        main.post { if (!closed) callback.onFailure("setLocalDescription: ${error.orEmpty()}") }
                    }
                }, sdp)
            }

            override fun onCreateFailure(error: String?) {
                main.post { if (!closed) callback.onFailure("createAnswer: ${error.orEmpty()}") }
            }
        }, MediaConstraints())
    }

    /** Apply an answer to an offer we created (renegotiation / ICE restart). */
    fun handleRemoteAnswer(sdp: String) {
        val peer = pc ?: return
        if (closed) return
        peer.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                if (closed) return
                drainPendingCandidates()
            }

            override fun onSetFailure(error: String?) {
                main.post { if (!closed) callback.onFailure("setRemoteDescription(answer): ${error.orEmpty()}") }
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    fun addRemoteIceCandidate(candidate: StreamIceCandidate) {
        val peer = pc ?: return
        if (closed) return
        val ice = IceCandidate(candidate.mid, candidate.mLine, candidate.sdp)
        val ready: Boolean
        synchronized(candidateLock) {
            ready = hasRemoteDescription
            if (!ready) pendingRemoteCandidates.add(ice)
        }
        if (ready) peer.addIceCandidate(ice)
    }

    private fun drainPendingCandidates() {
        val peer = pc ?: return
        val queued: List<IceCandidate>
        synchronized(candidateLock) {
            hasRemoteDescription = true
            queued = ArrayList(pendingRemoteCandidates)
            pendingRemoteCandidates.clear()
        }
        for (candidate in queued) peer.addIceCandidate(candidate)
    }

    /**
     * Start a new negotiation with a fresh ICE generation (ICE restart). Used
     * when the streamer asks us to reconnect or when the connection failed.
     */
    fun renegotiate() {
        val peer = pc ?: return
        if (closed) return
        try {
            if (peer.getTransceivers().isEmpty()) {
                peer.addTransceiver(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
                )
                peer.addTransceiver(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
                )
            }
            peer.restartIce()
        } catch (e: Throwable) {
            main.post { if (!closed) callback.onFailure(e.message ?: "ICE restart failed") }
            return
        }
        peer.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null || closed) return
                peer.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        main.post { if (!closed) callback.onOfferReady(sdp.description) }
                    }

                    override fun onSetFailure(error: String?) {
                        main.post { if (!closed) callback.onFailure("setLocalDescription(offer): ${error.orEmpty()}") }
                    }
                }, sdp)
            }

            override fun onCreateFailure(error: String?) {
                main.post { if (!closed) callback.onFailure("createOffer: ${error.orEmpty()}") }
            }
        }, MediaConstraints())
    }

    fun close() {
        if (closed) return
        closed = true
        val peer = pc
        synchronized(candidateLock) {
            pendingRemoteCandidates.clear()
            hasRemoteDescription = false
        }
        remoteVideoTrack = null
        runCatching { peer?.close() }
        runCatching { peer?.dispose() }
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
