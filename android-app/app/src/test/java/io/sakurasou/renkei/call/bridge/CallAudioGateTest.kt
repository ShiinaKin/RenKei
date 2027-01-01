package io.sakurasou.renkei.call.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioGateTest {
    @Test
    fun failedAcceptAndLocalAnswerNeverAuthorizeAudio() {
        val gate = CallAudioGate()
        assertTrue(gate.begin())
        gate.connected = true
        gate.offHook = true
        assertFalse(gate.canStart(false))
        assertTrue(gate.requestAccept())
        assertFalse(gate.canStart(false))
        gate.close()
        gate.accepted = true
        assertFalse(gate.canStart(false))
    }

    @Test
    fun cellularRequiresConfirmedOffHookAndConnectedPeer() {
        val gate = CallAudioGate()
        assertTrue(gate.begin())
        assertFalse(gate.begin())
        assertTrue(gate.requestAccept())
        assertFalse(gate.requestAccept())
        gate.accepted = true
        gate.connected = true
        assertTrue(gate.canStart(true))
        assertFalse(gate.canStart(false))
        gate.offHook = true
        assertTrue(gate.canStart(false))
        gate.connected = false
        assertFalse(gate.canStart(false))
        gate.close()
        assertFalse(gate.begin())
    }
}
