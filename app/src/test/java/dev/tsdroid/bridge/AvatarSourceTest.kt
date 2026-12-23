package dev.tsdroid.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AvatarSourceTest {

    @Test
    fun `myTeamSpeak avatar value is a type prefix followed by an https url`() {
        val url = "https://storage.googleapis.com/ts-sys-myts-avatars/450824b2/2029424593"
        assertEquals(url, parseMyTeamSpeakAvatarUrl("2,$url"))
        assertEquals(url, parseMyTeamSpeakAvatarUrl(" 2,$url "))
        assertEquals(url, parseMyTeamSpeakAvatarUrl(url))
        assertEquals(url, parseMyTeamSpeakAvatarUrl("1,$url"))
    }

    @Test
    fun `invalid myTeamSpeak avatar values are ignored`() {
        assertNull(parseMyTeamSpeakAvatarUrl(null))
        assertNull(parseMyTeamSpeakAvatarUrl(""))
        assertNull(parseMyTeamSpeakAvatarUrl("2,"))
        assertNull(parseMyTeamSpeakAvatarUrl("2,not-a-url"))
        assertNull(parseMyTeamSpeakAvatarUrl("2,ftp://example.com/a.png"))
    }

    @Test
    fun `legacy avatar hash wins over the myTeamSpeak url when both exist`() {
        val hash = "b96e6a48f6fba9c027d12a1b61987d0a"
        val source = avatarSource(hash.uppercase(), "2,https://example.com/a") as AvatarSource.Legacy
        assertEquals(hash, source.digest)
        assertEquals("h:$hash", source.version)
        assertEquals(hash, source.cacheFile)
    }

    @Test
    fun `myTeamSpeak url is used when there is no legacy hash`() {
        val url = "https://storage.googleapis.com/ts-sys-myts-avatars/450824b2/2029424593"
        val source = avatarSource(null, "2,$url") as AvatarSource.MyTeamSpeak
        assertEquals(url, source.url)
        assertEquals(32, source.key.length)
        assertTrue(source.key.matches(Regex("[0-9a-f]{32}")))
        assertEquals("u:${avatarDigest(url.toByteArray())}", source.version)
        assertEquals(source.key, source.cacheFile)
        assertNull(avatarSource("0", "2,$url").let { it as? AvatarSource.Legacy })
    }

    @Test
    fun `users without any avatar produce no source`() {
        assertNull(avatarSource(null, null))
        assertNull(avatarSource("", ""))
        assertNull(avatarSource("0", null))
        assertNull(avatarSource("not-a-md5", "2,invalid"))
    }
}
