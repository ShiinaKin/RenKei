package io.sakurasou.renkei.call.bridge

import android.telecom.Call
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveCallRegistryTest {
    @Test
    fun rejectsOnlyTheMatchingIncomingCallAndNeverRetargets() {
        val registry = ActiveCallRegistry()
        val active = FakeTelecomCallHandle(Call.STATE_ACTIVE, 1)
        val ringing = FakeTelecomCallHandle(Call.STATE_RINGING, 2)
        registry.register("active", active)
        registry.register("ring", ringing)
        val target = BridgeCall(2)
        val selected = checkNotNull(registry.resolve(target))
        assertSame(ringing, selected)
        assertTrue(selected.endSelectedCall(reject = true))
        assertEquals(listOf("reject"), ringing.events)
        assertTrue(active.events.isEmpty())
        ringing.state = Call.STATE_ACTIVE
        assertFalse(selected.endSelectedCall(reject = true))
        assertTrue(selected.endSelectedCall(reject = false))
        assertEquals(listOf("reject", "disconnect"), ringing.events)
        registry.unregister("ring")
        val replacement = FakeTelecomCallHandle(Call.STATE_RINGING, 2)
        registry.register("replacement", replacement)
        assertNull(registry.resolve(target))
        assertEquals(true, registry.endSelectedCall(target, reject = false))
        assertTrue(replacement.events.isEmpty())
        registry.setServiceBound(false)
        assertFalse(registry.allowsLegacyControl())
    }

    @Test
    fun ambiguousOrMissingCallDoesNotUseGlobalControls() {
        val registry = ActiveCallRegistry()
        val target = BridgeCall(1)
        assertTrue(registry.allowsLegacyControl())
        registry.setServiceBound(true)
        assertNull(registry.resolve(target))
        assertFalse(registry.allowsLegacyControl())
        registry.register("a", FakeTelecomCallHandle(Call.STATE_RINGING))
        registry.register("b", FakeTelecomCallHandle(Call.STATE_RINGING))
        assertNull(registry.resolve(target))
        registry.unregister("a")
        assertNull(registry.resolve(target))
        assertFalse(registry.allowsLegacyControl())
    }

    @Test
    fun unbindingDoesNotConfirmHangupOrReenableGlobalControl() = runBlocking {
        val registry = ActiveCallRegistry()
        val target = BridgeCall(1)
        assertTrue(registry.allowsLegacyControl())
        assertEquals(ToneResult.USE_AUDIO, registry.sendDtmf(target, '1'))
        registry.setServiceBound(true)
        registry.register("call", FakeTelecomCallHandle(Call.STATE_ACTIVE))
        checkNotNull(registry.resolve(target))
        registry.setServiceBound(false)
        assertNull(registry.resolve(target))
        assertNull(registry.endSelectedCall(target, reject = false))
        assertFalse(registry.allowsLegacyControl())
        assertEquals(ToneResult.FAILED, registry.sendDtmf(BridgeCall(2), '2'))
    }

    @Test
    fun missingTimestampRequiresSingleRingingIncomingCallWithMatchingNumber() {
        val registry = ActiveCallRegistry()
        val call = FakeTelecomCallHandle(Call.STATE_RINGING, 0, "123")
        registry.register("call", call)
        assertNull(registry.resolve(BridgeCall(1, "456")))
        assertNull(registry.resolve(BridgeCall(0)))
        val target = BridgeCall(1, "123")
        assertSame(call, registry.resolve(target))
        call.state = Call.STATE_ACTIVE
        assertSame(call, registry.resolve(target))
        assertNull(registry.resolve(BridgeCall(0, "123")))
        registry.register("call", FakeTelecomCallHandle(Call.STATE_RINGING, null, "123"))
        assertNull(registry.resolve(BridgeCall(0, "123")))
        val incoming = FakeTelecomCallHandle(Call.STATE_RINGING, 2, "123")
        registry.register("call", incoming)
        assertSame(incoming, registry.resolve(BridgeCall(0, "123")))
        assertNull(registry.resolve(BridgeCall(1, "123")))
        registry.register("other", call)
        val ambiguous = BridgeCall(0, "123")
        assertNull(registry.resolve(ambiguous))
        registry.unregister("other")
        assertNull(registry.resolve(ambiguous))
    }

    @Test
    fun endingDuringConnectOrDisconnectIsIdempotent() {
        val call = FakeTelecomCallHandle(Call.STATE_CONNECTING)
        assertFalse(call.endSelectedCall(reject = true))
        assertTrue(call.endSelectedCall(reject = false))
        for (state in listOf(Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED)) {
            call.state = state
            assertTrue(call.endSelectedCall(reject = true))
            assertTrue(call.endSelectedCall(reject = false))
        }
        assertEquals(listOf("disconnect"), call.events)
    }

    @Test
    fun drainingSingleCallbackRetainsKeyAndValue() {
        val callbacks = Collections.synchronizedMap(IdentityHashMap<Any, Any>())
        val call = Any()
        val callback = Any()
        callbacks[call] = callback
        val snapshot = callbacks.drainCallbacks()
        assertTrue(callbacks.isEmpty())
        assertSame(call, snapshot.single().first)
        assertSame(callback, snapshot.single().second)
    }

    @Test
    fun sendDtmfPlaysAndStopsSequentiallyWithoutOverlapping() =
        runBlocking {
            val registry = ActiveCallRegistry()
            val call = FakeTelecomCallHandle(Call.STATE_ACTIVE)
            registry.register("call", call)

            val target = BridgeCall(1)
            val results =
                listOf(
                    async { registry.sendDtmf(target, '1', toneDurationMillis = 15L, interDigitPauseMillis = 10L) },
                    async { registry.sendDtmf(target, '#', toneDurationMillis = 15L, interDigitPauseMillis = 10L) },
                ).awaitAll()

            assertEquals(listOf(ToneResult.SENT, ToneResult.SENT), results)
            assertEquals(4, call.events.size)
            assertTrue(call.events[0].startsWith("play:"))
            assertEquals("stop", call.events[1])
            assertTrue(call.events[2].startsWith("play:"))
            assertEquals("stop", call.events[3])
            assertEquals(setOf("play:1", "play:#"), setOf(call.events[0], call.events[2]))
        }

    @Test
    fun dtmfIsRestrictedToActiveTargetAndStopFailureIsNotReplayed() =
        runBlocking {
            val registry = ActiveCallRegistry()
            val target = BridgeCall(1)
            suspend fun play(digit: Char) = registry.sendDtmf(target, digit, 0, 0)
            assertEquals(ToneResult.USE_AUDIO, play('1'))
            val call = FakeTelecomCallHandle(Call.STATE_HOLDING)
            registry.register("target", call)
            registry.register("other", FakeTelecomCallHandle(Call.STATE_ACTIVE, 2))
            assertEquals(ToneResult.FAILED, play('1'))
            call.state = Call.STATE_DIALING
            assertEquals(ToneResult.FAILED, play('2'))
            call.state = Call.STATE_ACTIVE
            assertEquals(ToneResult.FAILED, play('X'))
            call.failStop = true
            assertEquals(ToneResult.FAILED, play('3'))
            assertEquals(listOf("play:3", "stop"), call.events)
            registry.unregister("target")
            assertEquals(ToneResult.FAILED, play('4'))
        }
}

private class FakeTelecomCallHandle(
    override var state: Int,
    override val incomingCreatedAt: Long? = 1,
    override val incomingNumber: String? = null,
) : TelecomCallHandle {
    val events = mutableListOf<String>()
    var failStop = false

    override fun playDtmfTone(digit: Char) {
        events.add("play:$digit")
    }

    override fun stopDtmfTone() {
        events.add("stop")
        check(!failStop)
    }

    override fun answer(videoState: Int) {
        events.add("answer:$videoState")
    }

    override fun reject(
        rejectWithMessage: Boolean,
        textMessage: String?,
    ) {
        events.add("reject")
    }

    override fun disconnect() {
        events.add("disconnect")
    }
}
