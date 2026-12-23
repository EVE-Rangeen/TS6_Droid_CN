package dev.tsdroid.stream

import org.json.JSONObject

/**
 * One raw server command delivered by the native layer (see the
 * `tsclientlib` unknown-command patch). Argument values are unescaped.
 */
data class ServerCommand(
    val name: String,
    val args: Map<String, String>,
) {
    fun arg(key: String): String? = args[key]

    fun intArg(key: String): Int? = args[key]?.toIntOrNull()

    fun boolArg(key: String): Boolean? = when (args[key]?.lowercase()) {
        "1", "true", "yes" -> true
        "0", "false", "no" -> false
        else -> null
    }
}

/**
 * A live stream advertised by a TeamSpeak 6 server.
 *
 * Wire values follow the server's TS commands (and the desktop client's UI
 * enums): type 2 = screen, 3 = window, mode 1 = P2P, 2 = SFU, accessibility
 * 1 = public.
 */
data class LiveStream(
    val streamerClientId: Int,
    val sessionId: String,
    val name: String,
    val type: Int,
    val accessibility: Int,
    val mode: Int,
    val viewers: Int,
    val bitrate: Int,
    val viewerLimit: Int,
    val hasAudio: Boolean,
) {
    val isP2p: Boolean get() = mode == MODE_P2P

    companion object {
        const val TYPE_CAMERA = 1
        const val TYPE_SCREEN = 2
        const val TYPE_WINDOW = 3

        const val MODE_P2P = 1
        const val MODE_SFU = 2

        /**
         * `notifystreaminfo clid=.. id=.. name=.. type=.. accessibility=..
         * mode=.. viewer=.. bitrate=.. viewer_limit=.. audio=..`
         *
         * Returns null for an empty answer (the requested client has no live
         * stream).
         */
        fun fromInfoArgs(args: Map<String, String>): LiveStream? {
            val clid = args["clid"]?.toIntOrNull() ?: return null
            val id = args["id"]?.takeIf { it.isNotEmpty() } ?: return null
            return LiveStream(
                streamerClientId = clid,
                sessionId = id,
                name = args["name"].orEmpty(),
                type = args["type"]?.toIntOrNull() ?: 0,
                accessibility = args["accessibility"]?.toIntOrNull() ?: 0,
                mode = args["mode"]?.toIntOrNull() ?: MODE_P2P,
                viewers = args["viewer"]?.toIntOrNull() ?: 0,
                bitrate = args["bitrate"]?.toIntOrNull() ?: 0,
                viewerLimit = args["viewer_limit"]?.toIntOrNull() ?: 0,
                hasAudio = args.flag("audio"),
            )
        }

        /**
         * `notifystreamstarted` / `notifystreamupdated`. The started event uses
         * `access` instead of `accessibility`; updated fields may be missing
         * and then keep the [previous] value.
         */
        fun fromStartedArgs(args: Map<String, String>, previous: LiveStream? = null): LiveStream? {
            val clid = args["clid"]?.toIntOrNull() ?: previous?.streamerClientId ?: return null
            val id = args["id"]?.takeIf { it.isNotEmpty() } ?: previous?.sessionId ?: return null
            return LiveStream(
                streamerClientId = clid,
                sessionId = id,
                name = args["name"] ?: previous?.name.orEmpty(),
                type = args["type"]?.toIntOrNull() ?: previous?.type ?: 0,
                accessibility = (args["accessibility"] ?: args["access"])?.toIntOrNull()
                    ?: previous?.accessibility ?: 0,
                mode = args["mode"]?.toIntOrNull() ?: previous?.mode ?: MODE_P2P,
                viewers = args["viewer"]?.toIntOrNull() ?: previous?.viewers ?: 0,
                bitrate = args["bitrate"]?.toIntOrNull() ?: previous?.bitrate ?: 0,
                viewerLimit = args["viewer_limit"]?.toIntOrNull() ?: previous?.viewerLimit ?: 0,
                hasAudio = if ("audio" in args) args.flag("audio") else previous?.hasAudio ?: false,
            )
        }

        private fun Map<String, String>.flag(key: String): Boolean = when (this[key]?.lowercase()) {
            "1", "true", "yes" -> true
            else -> false
        }
    }
}

/** An ICE candidate as carried inside a stream signaling JSON message. */
data class StreamIceCandidate(
    val mLine: Int,
    val mid: String,
    val sdp: String,
)

/** Decoded `json` argument of `notifystreamsignaling` / `streamsignaling`. */
data class StreamSignal(
    val cmd: String,
    val args: JSONObject,
) {
    val offer: String? get() = args.optString("offer").takeIf { it.isNotEmpty() }
    val answer: String? get() = args.optString("answer").takeIf { it.isNotEmpty() }

    val iceCandidate: StreamIceCandidate?
        get() {
            val sdp = args.optString("sdp").takeIf { it.isNotEmpty() } ?: return null
            return StreamIceCandidate(
                mLine = args.optInt("mLine", 0),
                mid = args.optString("mid", "0"),
                sdp = sdp,
            )
        }

    companion object {
        fun parse(json: String?): StreamSignal? {
            if (json.isNullOrEmpty()) return null
            return try {
                val obj = JSONObject(json)
                val cmd = obj.optString("cmd").takeIf { it.isNotEmpty() } ?: return null
                StreamSignal(cmd, obj.optJSONObject("args") ?: JSONObject())
            } catch (_: Exception) {
                null
            }
        }
    }
}

/** Builders for the outgoing `streamsignaling` JSON payloads. */
object StreamSignaling {
    fun iceCandidate(candidate: StreamIceCandidate): String = JSONObject()
        .put("cmd", "iceCandidate")
        .put(
            "args",
            JSONObject()
                .put("mLine", candidate.mLine)
                .put("mid", candidate.mid)
                .put("sdp", candidate.sdp),
        )
        .toString()

    fun answer(sdp: String): String = JSONObject()
        .put("cmd", "answer")
        .put("args", JSONObject().put("answer", sdp))
        .toString()

    fun offer(sdp: String): String = JSONObject()
        .put("cmd", "offer")
        .put("args", JSONObject().put("offer", sdp))
        .toString()

    fun reconnect(): String = JSONObject()
        .put("cmd", "reconnect")
        .put("args", JSONObject())
        .toString()
}
