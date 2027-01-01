package io.sakurasou.renkei.call.bridge

import android.telecom.Call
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
    fun selectsActiveAndRingingCallsByStatePriority() {
        val registry = ActiveCallRegistry()
        val ringing = FakeTelecomCallHandle(Call.STATE_RINGING)
        val holding = FakeTelecomCallHandle(Call.STATE_HOLDING)
        val active = FakeTelecomCallHandle(Call.STATE_ACTIVE)

        registry.register("ring", ringing)
        registry.register("hold", holding)
        assertSame(ringing, registry.findRingingCall())
        assertSame(holding, registry.findActiveCall())
        assertSame(ringing, registry.findControllableCall())

        registry.register("active", active)
        assertSame(active, registry.findActiveCall())
        assertSame(active, registry.findControllableCall())

        registry.setServiceBound(false)
        assertNull(registry.findActiveCall())
        assertNull(registry.findRingingCall())
    }

    @Test
    fun sendDtmfPlaysAndStopsSequentiallyWithoutOverlapping() =
        runBlocking {
            val registry = ActiveCallRegistry()
            val call = FakeTelecomCallHandle(Call.STATE_ACTIVE)
            registry.register("call", call)

            val results =
                listOf(
                    async { registry.sendDtmf('1', toneDurationMillis = 15L, interDigitPauseMillis = 10L) },
                    async { registry.sendDtmf('#', toneDurationMillis = 15L, interDigitPauseMillis = 10L) },
                ).awaitAll()

            assertEquals(listOf(true, true), results)
            assertEquals(4, call.events.size)
            assertTrue(call.events[0].startsWith("play:"))
            assertEquals("stop", call.events[1])
            assertTrue(call.events[2].startsWith("play:"))
            assertEquals("stop", call.events[3])
            assertEquals(setOf("play:1", "play:#"), setOf(call.events[0], call.events[2]))
        }

    @Test
    fun sendDtmfReturnsFalseForInvalidDigitOrMissingActiveCall() =
        runBlocking {
            val registry = ActiveCallRegistry()
            assertFalse(registry.sendDtmf('1', toneDurationMillis = 5L, interDigitPauseMillis = 0L))

            val ringing = FakeTelecomCallHandle(Call.STATE_RINGING)
            registry.register("ring", ringing)
            assertFalse(registry.sendDtmf('1', toneDurationMillis = 5L, interDigitPauseMillis = 0L))

            val active = FakeTelecomCallHandle(Call.STATE_ACTIVE)
            registry.register("active", active)
            assertFalse(registry.sendDtmf('X', toneDurationMillis = 5L, interDigitPauseMillis = 0L))
            assertTrue(registry.sendDtmf('a', toneDurationMillis = 5L, interDigitPauseMillis = 0L))
            assertEquals(listOf("play:A", "stop"), active.events)
        }
}

private class FakeTelecomCallHandle(
    override var state: Int,
) : TelecomCallHandle {
    val events = mutableListOf<String>()

    override fun playDtmfTone(digit: Char) {
        events.add("play:$digit")
    }

    override fun stopDtmfTone() {
        events.add("stop")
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
