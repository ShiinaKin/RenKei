package io.sakurasou.renkei.call.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DtmfQueueTest {
    @Test
    fun onlySuccessfulAudioInjectionWaitsAndClearsOnCancellation() = runBlocking {
        var cleared = 0
        fun inject(success: Boolean) = async(start = CoroutineStart.UNDISPATCHED) {
            finishDtmf(ToneResult.USE_AUDIO, { success }, { cleared++ })
        }
        val failed = inject(false)
        assertTrue(failed.isCompleted)
        assertFalse(failed.await())
        assertEquals(0, cleared)
        val active = inject(true)
        assertFalse(active.isCompleted)
        active.cancelAndJoin()
        assertEquals(1, cleared)
    }

    @Test
    fun epochOnKeyRecoversMissedResetAndDelayedResetIsIgnored() = runBlocking {
        var cleared = 0
        val confirmed = CompletableDeferred<CallControlMessage>()
        val queue = DtmfQueue(this, { true }, { confirmed.complete(it) }, { cleared++ })
        try {
            queue.submit(CallControlMessage("dtmf", dtmfId = 1, digit = "3", dtmfEpoch = 2))
            queue.reset(1)
            queue.reset(2)
            assertEquals("sent", withTimeout(2000) { confirmed.await() }.reason)
            assertEquals(1, cleared)
        } finally {
            queue.close()
        }
    }

    @Test
    fun handoffCancelsOldPlaybackDropsBacklogAndRejectsStaleOrExcessKeys() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val confirmed = CompletableDeferred<Unit>()
        val played = mutableListOf<Char>()
        val replies = mutableListOf<CallControlMessage>()
        val queue = DtmfQueue(
            this,
            play = { digit ->
                played.add(digit)
                if (digit == '1') {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                }
                true
            },
            reply = {
                replies.add(it)
                if (it.reason == "sent") confirmed.complete(Unit)
            },
        )
        fun key(id: Long, digit: String, epoch: Long = 0) =
            CallControlMessage("dtmf", dtmfId = id, digit = digit, dtmfEpoch = epoch)
        try {
            queue.submit(key(1, "1"))
            withTimeout(2000) { started.await() }
            repeat(9) { queue.submit(key(2L + it, "2")) }
            assertEquals("busy", replies.single().reason)
            queue.reset(1)
            queue.submit(key(11, "3"))
            assertEquals("stale", replies.last().reason)
            queue.submit(key(12, "#", 1))
            withTimeout(2000) { confirmed.await() }
            assertTrue(stopped.isCompleted)
            assertEquals(listOf('1', '#'), played)
            assertEquals(12L, replies.last().dtmfId)
        } finally {
            queue.close()
        }
    }
}
