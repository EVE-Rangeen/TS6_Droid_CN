package dev.tsdroid.service

import dev.tsdroid.data.PrivateConversations
import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON form of [WhisperTargets] for per-server persistence.
 *
 * Client keys are the permanent uid form used by [PrivateConversations.keyFor].
 * Legacy session-scoped `clid:<n>` keys are dropped: client ids change on the
 * next connection, so restoring such a key could whisper to a random member.
 * Android-free so the round trip and limit rules stay unit-testable.
 */
object WhisperTargetsCodec {

    fun encode(targets: WhisperTargets): String {
        val obj = JSONObject()
        obj.put("clients", JSONArray(targets.clients.filterNot {
            it.isBlank() || it.startsWith(PrivateConversations.CLID_PREFIX)
        }.distinct()))
        obj.put("channels", JSONArray(targets.channels.distinct()))
        obj.put("groups", JSONArray(targets.groups.distinct()))
        obj.put("allClientsFamily", targets.allClientsFamily)
        return obj.toString()
    }

    fun decode(raw: String?): WhisperTargets {
        if (raw.isNullOrBlank()) return WhisperTargets()
        return try {
            val obj = JSONObject(raw)
            val clients = strings(obj.optJSONArray("clients"))
                .filterNot { it.startsWith(PrivateConversations.CLID_PREFIX) }
            val channels = longs(obj.optJSONArray("channels"))
            val groups = longs(obj.optJSONArray("groups"))
            var result = WhisperTargets()
            for (key in clients) if (result.canAdd()) result = result.toggleClient(key)
            for (id in channels) if (result.canAdd()) result = result.toggleChannel(id)
            for (id in groups) if (result.canAdd()) result = result.toggleGroup(id)
            if (obj.optBoolean("allClientsFamily", false) && result.canAdd()) {
                result = result.toggleAllClientsFamily()
            }
            result
        } catch (_: Exception) {
            WhisperTargets()
        }
    }

    private fun strings(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val value = array.optString(i, "").trim()
            if (value.isNotEmpty() && value !in out) out.add(value)
        }
        return out
    }

    private fun longs(array: JSONArray?): List<Long> {
        if (array == null) return emptyList()
        val out = ArrayList<Long>(array.length())
        for (i in 0 until array.length()) {
            val value = array.optLong(i, -1L)
            if (value > 0L && value !in out) out.add(value)
        }
        return out
    }
}
