package dev.tsdroid.service

import android.content.Context
import java.util.Locale

/**
 * Remembers the whisper (密聊) target list per server address.
 *
 * The list is small and synchronous to read/write (the manager edits it from
 * Compose callbacks and attaches it before the UI binds), so plain
 * SharedPreferences is enough; the JSON format lives in [WhisperTargetsCodec].
 */
class WhisperTargetsStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(address: String): WhisperTargets =
        WhisperTargetsCodec.decode(prefs.getString(key(address), null))

    fun save(address: String, targets: WhisperTargets) {
        val k = key(address)
        val encoded = WhisperTargetsCodec.encode(targets)
        val empty = WhisperTargetsCodec.decode(encoded).isEmpty
        prefs.edit().apply {
            if (empty) remove(k) else putString(k, encoded)
        }.apply()
    }

    private fun key(address: String): String = "targets|" + normalizeAddress(address)

    companion object {
        private const val PREFS_NAME = "whisper_targets"

        fun normalizeAddress(address: String): String =
            address.trim().lowercase(Locale.ROOT)
    }
}
