package dev.tsdroid.bridge

import org.junit.Assert.*
import org.junit.Test

class TransmitGateTest {
    private val gate = TransmitGate()

    @Test fun modeChangesAndUnrelatedPreferences() {
        assertTrue(gate.ticket.muted)
        gate.configure(MicMode.VAD, false)
        assertFalse(gate.ticket.muted)
        gate.mute(true)
        gate.configure(MicMode.VAD, false)
        assertTrue(gate.ticket.muted)
        gate.configure(MicMode.OPEN, false)
        assertFalse(gate.ticket.muted)
        gate.configure(MicMode.PTT, false)
        assertTrue(gate.ticket.muted)
    }

    @Test fun failuresBlockBothDirectionsUntilAcknowledged() {
        gate.configure(MicMode.OPEN, false)
        val channel = gate.ticket
        val start = gate.switch()
        assertFalse(gate.accepts(channel))
        assertTrue(gate.ticket.muted)
        gate.complete(start, true, false)
        gate.mute(false)
        assertTrue(gate.ticket.muted)
        gate.complete(gate.switch(), true, true)
        val whisper = gate.ticket
        assertTrue(gate.accepts(whisper))
        gate.complete(gate.switch(), false, false)
        assertFalse(gate.accepts(whisper))
        assertTrue(gate.ticket.muted)
        gate.complete(gate.switch(), false, true)
        assertFalse(gate.ticket.muted)
        assertFalse(gate.accepts(channel))
    }

    @Test fun latePressDoesNotReopenAfterReleaseOrReconnect() {
        val press = gate.switch()
        val release = gate.switch()
        assertFalse(gate.complete(press, true, true))
        assertTrue(gate.complete(release, false, true))
        assertTrue(gate.ticket.muted)
        val old = gate.switch()
        gate.newSession()
        assertFalse(gate.complete(old, true, true))
        assertTrue(gate.ticket.muted)
    }

    @Test fun forcedMuteAndZeroGainOverrideAllButtons() {
        gate.force(true)
        gate.mute(false)
        gate.complete(gate.switch(), true, true)
        assertTrue(gate.ticket.muted)
        gate.configure(MicMode.OPEN, true)
        gate.force(false)
        assertTrue(gate.ticket.muted)
        gate.complete(gate.switch(), false, true)
        assertTrue(gate.ticket.muted)
    }

    @Test fun zeroGainDoesNotLatchPushToTalk() {
        gate.mute(false)
        gate.configure(MicMode.PTT, true)
        gate.mute(false)
        gate.configure(MicMode.PTT, false)
        assertTrue(gate.ticket.muted)
    }

    @Test fun notificationMuteSilencesActiveWhisperAndChannel() {
        gate.configure(MicMode.OPEN, false)
        gate.complete(gate.switch(), true, true)
        gate.mute(true)
        assertTrue(gate.ticket.muted)
        gate.complete(gate.switch(), false, true)
        assertTrue(gate.ticket.muted)
    }

    @Test fun reconnectCannotTransmitIntoFallbackChannel() {
        gate.configure(MicMode.OPEN, false)
        gate.restoreChannel(true)
        gate.newSession()
        gate.mute(false)
        assertTrue(gate.ticket.muted)
        gate.restoreChannel(false, confirmed = false)
        assertTrue(gate.ticket.muted)
        gate.mute(false)
        assertFalse(gate.ticket.muted)
    }

    @Test fun confirmedChannelResumesOpenMode() {
        gate.configure(MicMode.OPEN, false)
        gate.restoreChannel(true)
        gate.newSession()
        assertTrue(gate.ticket.muted)
        gate.restoreChannel(false)
        assertFalse(gate.ticket.muted)
    }

    @Test fun manualMuteSurvivesWhisper() {
        gate.configure(MicMode.OPEN, false)
        gate.mute(true)
        gate.complete(gate.switch(), true, true)
        assertFalse(gate.ticket.muted)
        gate.complete(gate.switch(), false, true)
        assertTrue(gate.ticket.muted)
    }

    @Test fun pushToTalkNeverAdvertisesServerMute() {
        // The server drops audio while it believes we are muted, so PTT idle and
        // press/release must stay local gate state only.
        assertFalse(gate.serverMuted)
        gate.mute(false)
        assertFalse(gate.serverMuted)
        gate.mute(true)
        assertFalse(gate.serverMuted)
        val start = gate.switch()
        assertFalse(gate.serverMuted)
        assertTrue(gate.complete(start, true, true))
        assertFalse(gate.serverMuted)
        val back = gate.switch()
        assertFalse(gate.serverMuted)
        assertTrue(gate.complete(back, false, true))
        assertFalse(gate.serverMuted)
    }

    @Test fun persistentMutesAreAdvertisedToServer() {
        gate.configure(MicMode.OPEN, false)
        gate.mute(true)
        assertTrue(gate.serverMuted)
        gate.mute(false)
        assertFalse(gate.serverMuted)
        gate.force(true)
        assertTrue(gate.serverMuted)
        gate.force(false)
        assertFalse(gate.serverMuted)
        gate.configure(MicMode.PTT, false)
        gate.configure(MicMode.PTT, true)
        assertTrue(gate.serverMuted)
        gate.configure(MicMode.PTT, false)
        assertFalse(gate.serverMuted)
    }

    @Test fun openMuteFollowsWhisperRouteOverride() {
        gate.configure(MicMode.OPEN, false)
        gate.mute(true)
        assertTrue(gate.serverMuted)
        val start = gate.switch()
        assertTrue(gate.serverMuted)
        assertTrue(gate.complete(start, true, true))
        // Whisper opens the microphone for its targets even while the channel is muted.
        assertFalse(gate.serverMuted)
        val back = gate.switch()
        assertTrue(gate.serverMuted)
        assertTrue(gate.complete(back, false, true))
        assertTrue(gate.serverMuted)
    }
}
