package dev.tsdroid.bridge

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.tslib.User
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

// TeamSpeak uses an MD5 content identifier, not a credential.
internal fun avatarDigest(bytes: ByteArray): String =
    MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

private val LEGACY_AVATAR_HASH = Regex("[0-9a-f]{32}")

/**
 * Where a member's avatar comes from.
 *
 * TS3-style servers publish a 32-hex MD5 in `client_flag_avatar` and store the
 * image at `/avatar_<encoded uid>`. TS6 / myTeamSpeak members usually have an
 * empty legacy field instead and advertise
 * `client_myteamspeak_avatar=2,https://storage.googleapis.com/...`; that URL
 * is the only way to display their avatar. The legacy field wins when both
 * exist, matching the custom avatar the user uploaded to this server.
 */
internal sealed class AvatarSource {
    abstract val version: String
    abstract val cacheFile: String

    data class Legacy(val digest: String) : AvatarSource() {
        override val version: String get() = "h:$digest"
        override val cacheFile: String get() = digest
    }

    data class MyTeamSpeak(val url: String, val key: String) : AvatarSource() {
        override val version: String get() = "u:$key"
        override val cacheFile: String get() = key
    }
}

/** Extract the URL from a `client_myteamspeak_avatar` value such as `2,https://...`. */
internal fun parseMyTeamSpeakAvatarUrl(raw: String?): String? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val url = value.substringAfter(',', value).trim()
    if (url.isEmpty()) return null
    val lower = url.lowercase()
    if (!lower.startsWith("https://") && !lower.startsWith("http://")) return null
    return url
}

internal fun avatarSource(avatarId: String?, myTeamSpeakAvatar: String?): AvatarSource? {
    val hash = avatarId?.trim()?.lowercase()?.takeIf { LEGACY_AVATAR_HASH.matches(it) }
    if (hash != null) return AvatarSource.Legacy(hash)
    val url = parseMyTeamSpeakAvatarUrl(myTeamSpeakAvatar) ?: return null
    return AvatarSource.MyTeamSpeak(url, avatarDigest(url.toByteArray(Charsets.UTF_8)))
}

/** Session-owned cache. Reconcile versions on Main and do all decoding and transfers on IO. */
class AvatarCache(cacheDir: File) {
    private val directory = File(cacheDir, "avatar-content")
    private val images = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    val avatars = images.asStateFlow()
    private val versions = mutableMapOf<String, String>()
    private val sources = mutableMapOf<String, AvatarSource>()
    private val pending = mutableSetOf<String>()
    private val transfers = Semaphore(3)

    fun sync(users: List<User>, client: TsClient, scope: CoroutineScope) {
        val active = mutableSetOf<String>()
        for (user in users) {
            val uid = user.uid?.takeIf { it.isNotBlank() && !user.isQuery } ?: continue
            val source = avatarSource(user.avatarId, user.myTeamSpeakAvatar) ?: continue
            val version = source.version
            active.add(uid)
            if (versions.put(uid, version) == version) continue
            sources[uid] = source
            if (!pending.add(uid)) continue
            scope.launch {
                try {
                    // Serialize requests for the same remote path, including rapid avatar changes.
                    while (true) {
                        val expected = versions[uid] ?: break
                        val expectedSource = sources[uid] ?: break
                        var image: ImageBitmap? = null
                        for (wait in listOf(0L, 700L, 2500L, 10000L)) {
                            delay(wait)
                            if (versions[uid] != expected) break
                            image = transfers.withPermit {
                                if (versions[uid] == expected) load(uid, expectedSource, client) else null
                            }
                            if (image != null) break
                        }
                        if (versions[uid] != expected) continue
                        if (image != null) images.value = images.value + (uid to image)
                        else images.value = images.value - uid
                        break
                    }
                } finally {
                    pending.remove(uid)
                }
            }
        }
        val removed = versions.keys - active
        if (removed.isNotEmpty()) {
            versions.keys.removeAll(removed)
            sources.keys.removeAll(removed)
            images.value = images.value - removed
        }
    }

    private suspend fun load(uid: String, source: AvatarSource, client: TsClient): ImageBitmap? =
        withContext(Dispatchers.IO) {
            val disk = File(directory, source.cacheFile)
            val cached = runCatching { disk.takeIf { it.length() in 1..MAX_BYTES }?.readBytes() }.getOrNull()
            if (cached != null && (source !is AvatarSource.Legacy || avatarDigest(cached) == source.digest)) {
                decode(cached)?.let { return@withContext it }
            }
            val bytes = when (source) {
                is AvatarSource.Legacy -> {
                    val path = runCatching { uidToAvatarPath(uid) }.getOrNull()
                        ?: return@withContext null
                    client.downloadFile(0L, path)
                }
                is AvatarSource.MyTeamSpeak -> downloadAvatarUrl(source.url)
            } ?: return@withContext null
            val validDigest = source !is AvatarSource.Legacy || avatarDigest(bytes) == source.digest
            if (bytes.size.toLong() !in 1..MAX_BYTES || !validDigest) return@withContext null
            val image = decode(bytes) ?: return@withContext null
            runCatching {
                directory.mkdirs()
                disk.writeBytes(bytes)
            }
            image
        }

    /** Fetch a myTeamSpeak avatar image over HTTPS (storage.googleapis.com). */
    private fun downloadAvatarUrl(url: String): ByteArray? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as? HttpURLConnection) ?: return null
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "TS6Droid")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val length = connection.contentLengthLong
            if (length > MAX_BYTES) return null
            connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_BYTES) return null
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /** Seed the exact version we just uploaded, before publishing its digest. */
    suspend fun seed(bytes: ByteArray, digest: String) = withContext(Dispatchers.IO) {
        runCatching { directory.mkdirs(); File(directory, digest).writeBytes(bytes) }
        Unit
    }

    private fun decode(bytes: ByteArray): ImageBitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize.coerceAtLeast(1) > 512) {
            opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
        }
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }

    private companion object { const val MAX_BYTES = 4L * 1024 * 1024 }

    /**
     * Convert a TS3 base64 UID to the avatar file path used by the server.
     *
     * The server stores avatars at `/avatar_{encoded}` where each byte of the
     * decoded UID is encoded as two characters in [a-p] (nibble + 'a').
     */
    fun uidToAvatarPath(base64Uid: String): String {
        val bytes = Base64.decode(base64Uid, Base64.DEFAULT)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val unsigned = b.toInt() and 0xFF
            sb.append(('a' + (unsigned shr 4)))
            sb.append(('a' + (unsigned and 0x0F)))
        }
        return "/avatar_$sb"
    }
}
