package io.sakurasou.renkei.call.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One bounded worker per web owner. Switching owners cancels both playback and pending keys. */
internal class DtmfQueue(
    private val scope: CoroutineScope,
    private val play: suspend (Char) -> Boolean,
    private val reply: (CallControlMessage) -> Unit,
    private val clearAudio: () -> Unit = {},
) {
    private val playback = Mutex()
    private var epoch = 0L
    private var queue = Channel<CallControlMessage>(CAPACITY)
    private var worker = consume(queue)
    private var closed = false

    @Synchronized
    fun submit(message: CallControlMessage) {
        // Each command also carries the epoch so a missed reset cannot stall new keys.
        message.dtmfEpoch?.let(::reset)
        val digit = message.digit?.singleOrNull()
        when {
            closed || (message.dtmfEpoch ?: 0L) != epoch -> respond(message, "stale")
            digit == null || digit !in "0123456789*#" -> respond(message, "invalid")
            queue.trySend(message).isFailure -> respond(message, "busy")
        }
    }

    @Synchronized
    fun reset(next: Long) {
        if (closed || next <= epoch) return
        worker.cancel()
        queue.cancel()
        clearAudio()
        epoch = next
        queue = Channel(CAPACITY)
        worker = consume(queue)
    }

    @Synchronized
    fun close() {
        closed = true
        worker.cancel()
        queue.cancel()
    }

    private fun consume(input: Channel<CallControlMessage>): Job =
        scope.launch {
            for (message in input) {
                val sent = playback.withLock {
                    runCatching { play(checkNotNull(message.digit).single()) }
                        .onFailure { if (it is CancellationException || it is Error) throw it }
                        .getOrDefault(false)
                }
                respond(message, if (sent) "sent" else "failed")
            }
        }

    private fun respond(message: CallControlMessage, reason: String) {
        reply(
            CallControlMessage(
                type = "dtmf_result",
                dtmfId = message.dtmfId,
                dtmfEpoch = message.dtmfEpoch,
                reason = reason,
            ),
        )
    }

    private companion object {
        const val CAPACITY = 8
    }
}
