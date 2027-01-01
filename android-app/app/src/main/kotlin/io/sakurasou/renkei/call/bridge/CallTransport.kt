package io.sakurasou.renkei.call.bridge

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

interface CallTransport {
    val transportName: String

    fun sendControl(message: CallControlMessage): Boolean

    fun sendAudio(packet: ByteArray): Boolean

    fun close(reason: String)
}

interface CallTransportListener {
    fun onOpen(transport: CallTransport)

    fun onControlMessage(message: CallControlMessage)

    fun onAudioPacket(packet: ByteArray)

    fun onClosing(reason: String)

    fun onFailure(error: Throwable)
}

internal class CallWebSocketTransport(
    private val webSocket: WebSocket,
    private val encodeControl: (CallControlMessage) -> String,
) : CallTransport {
    override val transportName: String = "ws"

    override fun sendControl(message: CallControlMessage): Boolean = webSocket.send(encodeControl(message))

    override fun sendAudio(packet: ByteArray): Boolean {
        if (webSocket.queueSize() >= MAX_WS_QUEUE_BYTES) return false
        return webSocket.send(packet.toByteString())
    }

    override fun close(reason: String) {
        webSocket.close(WS_NORMAL_CLOSURE, reason.take(MAX_CLOSE_REASON_LENGTH))
    }

    companion object {
        private const val WS_NORMAL_CLOSURE = 1000
        private const val MAX_WS_QUEUE_BYTES = 16_384L
        private const val MAX_CLOSE_REASON_LENGTH = 64

        fun createListener(
            encodeControl: (CallControlMessage) -> String,
            decodeControl: (String) -> CallControlMessage?,
            listener: CallTransportListener,
        ): WebSocketListener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    listener.onOpen(CallWebSocketTransport(webSocket, encodeControl))
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    decodeControl(text)?.let(listener::onControlMessage)
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    bytes: ByteString,
                ) {
                    listener.onAudioPacket(bytes.toByteArray())
                }

                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    listener.onClosing(reason.ifBlank { "ws_closed" })
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    listener.onFailure(t)
                }
            }
    }
}
