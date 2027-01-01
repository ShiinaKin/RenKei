package io.sakurasou.renkei.call

import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

interface CallPeerTransport {
    val transportName: String

    fun sendControl(text: String)

    fun trySendControl(text: String): Boolean {
        sendControl(text)
        return true
    }

    fun sendAudio(bytes: ByteArray)

    suspend fun sendControlAndClose(
        text: String,
        reason: String,
    )

    suspend fun closeQuietly(reason: String = "replaced")

    fun stop()
}

class WebSocketPeerTransport(
    val socket: WebSocketSession,
    scope: CoroutineScope,
) : CallPeerTransport {
    override val transportName: String = "ws"

    private val controlChannel = Channel<String>(capacity = CONTROL_QUEUE_CAPACITY)
    private val audioChannel =
        Channel<ByteArray>(
            capacity = AUDIO_QUEUE_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    private val writerJob: Job =
        scope.launch {
            launch {
                for (text in controlChannel) {
                    runCatching { socket.send(Frame.Text(text)) }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            return@launch
                        }
                }
            }
            launch {
                for (audio in audioChannel) {
                    runCatching { socket.send(Frame.Binary(fin = true, data = audio)) }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            return@launch
                        }
                }
            }
        }

    override fun sendControl(text: String) {
        trySendControl(text)
    }

    override fun trySendControl(text: String): Boolean = controlChannel.trySend(text).isSuccess

    override fun sendAudio(bytes: ByteArray) {
        audioChannel.trySend(bytes)
    }

    override suspend fun sendControlAndClose(
        text: String,
        reason: String,
    ) {
        stop()
        try {
            socket.send(Frame.Text(text))
            socket.close(CloseReason(CloseReason.Codes.NORMAL, reason.take(MAX_CLOSE_REASON_LENGTH)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Peer socket may already be closed.
        }
    }

    override suspend fun closeQuietly(reason: String) {
        stop()
        try {
            socket.close(CloseReason(CloseReason.Codes.NORMAL, reason.take(MAX_CLOSE_REASON_LENGTH)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Peer socket may already be closed.
        }
    }

    override fun stop() {
        controlChannel.close()
        audioChannel.close()
        writerJob.cancel()
    }

    private companion object {
        const val CONTROL_QUEUE_CAPACITY = 64
        const val AUDIO_QUEUE_CAPACITY = 8
        const val MAX_CLOSE_REASON_LENGTH = 64
    }
}
