package dev.tsdroid.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamProtocolTest {

    @Test
    fun `notifystreaminfo parses the fields sent by the server`() {
        val stream = LiveStream.fromInfoArgs(
            mapOf(
                "clid" to "270",
                "id" to "811937dc-20ec-48e1-9b1b-715dea1c0750",
                "name" to "✳ Claude Code",
                "type" to "3",
                "accessibility" to "1",
                "mode" to "1",
                "viewer" to "2",
                "bitrate" to "9632",
                "viewer_limit" to "0",
                "audio" to "0",
            )
        )
        assertNotNull(stream)
        stream!!
        assertEquals(270, stream.streamerClientId)
        assertEquals("811937dc-20ec-48e1-9b1b-715dea1c0750", stream.sessionId)
        assertEquals("✳ Claude Code", stream.name)
        assertEquals(LiveStream.TYPE_WINDOW, stream.type)
        assertEquals(1, stream.accessibility)
        assertEquals(2, stream.viewers)
        assertEquals(9632, stream.bitrate)
        assertFalse(stream.hasAudio)
        assertTrue(stream.isP2p)
    }

    @Test
    fun `empty notifystreaminfo means no stream`() {
        assertNull(LiveStream.fromInfoArgs(emptyMap()))
        assertNull(LiveStream.fromInfoArgs(mapOf("clid" to "57")))
    }

    @Test
    fun `started and updated events use access and keep missing fields`() {
        val started = LiveStream.fromStartedArgs(
            mapOf(
                "clid" to "42",
                "id" to "abc",
                "name" to "PowerShell",
                "type" to "2",
                "access" to "1",
                "mode" to "1",
                "bitrate" to "1500",
                "viewer_limit" to "5",
                "audio" to "1",
            )
        )
        assertNotNull(started)
        started!!
        assertEquals("PowerShell", started.name)
        assertEquals(LiveStream.TYPE_SCREEN, started.type)
        assertTrue(started.hasAudio)

        val updated = LiveStream.fromStartedArgs(mapOf("clid" to "42", "id" to "abc", "name" to "New"), started)
        assertNotNull(updated)
        updated!!
        assertEquals("New", updated.name)
        assertEquals(started.sessionId, updated.sessionId)
        assertEquals(started.type, updated.type)
        assertEquals(started.accessibility, updated.accessibility)
        assertTrue(updated.hasAudio)
    }

    @Test
    fun `server command helpers read booleans and integers`() {
        val command = ServerCommand(
            "notifyrespondjoinstreamrequest",
            mapOf("clid" to "270", "id" to "sid", "decision" to "1", "offer" to "v=0"),
        )
        assertEquals(270, command.intArg("clid"))
        assertEquals(true, command.boolArg("decision"))
        assertEquals("v=0", command.arg("offer"))
    }

    @Test
    fun `signalling json round trips for ice candidates offers and answers`() {
        val ice = StreamSignaling.iceCandidate(StreamIceCandidate(0, "0", "candidate:1 1 udp 1 127.0.0.1 9 typ host"))
        val parsedIce = StreamSignal.parse(ice)
        assertNotNull(parsedIce)
        assertEquals("iceCandidate", parsedIce!!.cmd)
        assertEquals(0, parsedIce.iceCandidate!!.mLine)
        assertEquals("0", parsedIce.iceCandidate!!.mid)
        assertEquals("candidate:1 1 udp 1 127.0.0.1 9 typ host", parsedIce.iceCandidate!!.sdp)

        val answer = StreamSignal.parse(StreamSignaling.answer("v=0 answer\r\n"))
        assertEquals("answer", answer!!.cmd)
        assertEquals("v=0 answer\r\n", answer.answer)
        assertNull(answer.offer)

        val offer = StreamSignal.parse(StreamSignaling.offer("v=0 offer\r\n"))
        assertEquals("offer", offer!!.cmd)
        assertEquals("v=0 offer\r\n", offer.offer)

        val reconnect = StreamSignal.parse(StreamSignaling.reconnect())
        assertEquals("reconnect", reconnect!!.cmd)
        assertNull(reconnect.offer)

        assertNull(StreamSignal.parse("not json"))
        assertNull(StreamSignal.parse(null))
        assertNull(StreamSignal.parse("{\"args\":{}}"))
    }
}
