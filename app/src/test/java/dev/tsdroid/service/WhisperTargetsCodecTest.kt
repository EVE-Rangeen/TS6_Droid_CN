package dev.tsdroid.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhisperTargetsCodecTest {

    @Test
    fun `round trips clients channels groups and all clients family`() {
        val targets = WhisperTargets(
            clients = listOf("uid-alice", "uid-bob"),
            channels = listOf(3L, 11L),
            groups = listOf(4L),
            allClientsFamily = true,
        )
        assertEquals(targets, WhisperTargetsCodec.decode(WhisperTargetsCodec.encode(targets)))
    }

    @Test
    fun `missing or malformed json decodes to an empty list`() {
        assertTrue(WhisperTargetsCodec.decode(null).isEmpty)
        assertTrue(WhisperTargetsCodec.decode("").isEmpty)
        assertTrue(WhisperTargetsCodec.decode("not json").isEmpty)
        assertTrue(WhisperTargetsCodec.decode("[]").isEmpty)
    }

    @Test
    fun `legacy session scoped client ids are not persisted or restored`() {
        val targets = WhisperTargets(
            clients = listOf("clid:42", "uid-alice"),
            channels = listOf(11L),
        )
        val encoded = WhisperTargetsCodec.encode(targets)
        assertFalse(encoded.contains("clid:42"))
        val decoded = WhisperTargetsCodec.decode(encoded)
        assertEquals(listOf("uid-alice"), decoded.clients)
        assertEquals(listOf(11L), decoded.channels)

        val legacyRaw = """{"clients":["clid:7","uid-bob"],"channels":[],"groups":[],"allClientsFamily":false}"""
        assertEquals(listOf("uid-bob"), WhisperTargetsCodec.decode(legacyRaw).clients)
    }

    @Test
    fun `restored list respects the server target cap and removes duplicates`() {
        val clients = (1..15).joinToString(",") { "\"uid-$it\"" }
        val raw = """{"clients":[$clients,"uid-1"],"channels":[1,1,2],"groups":[5],"allClientsFamily":true}"""
        val decoded = WhisperTargetsCodec.decode(raw)
        assertEquals(WhisperRouting.MAX_TARGETS, decoded.size)
        assertFalse(decoded.allClientsFamily)
    }
}
