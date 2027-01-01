package io.sakurasou.renkei.call.bridge

import android.util.Log
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import tech.kwik.core.ConnectionListener
import tech.kwik.core.ConnectionTerminatedEvent
import tech.kwik.core.QuicClientConnection
import tech.kwik.core.QuicStream

/**
 * Native QUIC transport (ALPN `renkei-quic`) backed by Kwik:
 * - Bidirectional QUIC stream carries newline-delimited JSON control frames (first line = JWT auth).
 * - RFC 9221 unreliable QUIC datagrams carry framed Opus/PCM audio packets without TCP head-of-line blocking.
 */
class CallQuicTransport private constructor(
    private val connection: QuicClientConnection,
    private val controlStream: QuicStream,
    private val encodeControl: (CallControlMessage) -> String,
    private val decodeControl: (String) -> CallControlMessage?,
    private val listener: CallTransportListener,
) : CallTransport {
    override val transportName: String = "quic"

    private val closed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val readyConfirmed = AtomicBoolean(false)
    private val readyLatch = CountDownLatch(1)
    private val writeLock = Any()
    private val controlOut: OutputStream = controlStream.outputStream
    private var readerThread: Thread? = null

    private fun startControlReader() {
        readerThread =
            thread(start = true, name = "RenKei-QuicControl") {
                try {
                    val failure = runCatching { readControlFrames() }.exceptionOrNull()
                    readyLatch.countDown()
                    if (failure is Error) throw failure
                    if (closed.compareAndSet(false, true) && readyConfirmed.get()) {
                        if (failure == null) listener.onClosing("quic_stream_closed") else listener.onFailure(failure)
                    }
                } finally {
                    close("reader_finished")
                }
            }
    }

    private fun readControlFrames() {
        controlStream.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { rawLine ->
                val trimmed = rawLine.trim()
                if (trimmed.isNotEmpty() && !closed.get()) {
                    decodeControl(trimmed)?.let(::handleDecodedControl)
                }
            }
        }
    }

    private fun handleDecodedControl(message: CallControlMessage) {
        if (message.type == "ready" && readyConfirmed.compareAndSet(false, true)) {
            readyLatch.countDown()
        } else {
            listener.onControlMessage(message)
        }
    }

    private fun awaitReadyHandshake() {
        val signaled = readyLatch.await(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!signaled || !readyConfirmed.get() || closed.get()) {
            close("auth_handshake_failed")
            throw IOException("QUIC auth handshake failed or timed out")
        }
    }

    override fun sendControl(message: CallControlMessage): Boolean {
        if (closed.get() || !connection.isConnected) return false
        return runCatching {
            val payload = (encodeControl(message) + "\n").toByteArray(Charsets.UTF_8)
            synchronized(writeLock) {
                controlOut.write(payload)
                controlOut.flush()
            }
            true
        }.onFailure { error ->
            Log.w(TAG, "Failed to write QUIC control frame", error)
        }.getOrDefault(false)
    }

    override fun sendAudio(packet: ByteArray): Boolean {
        val ready =
            !closed.get() &&
                connection.isConnected &&
                connection.canSendDatagram() &&
                packet.isNotEmpty() &&
                packet.size <= connection.maxDatagramDataSize()
        if (!ready) return false
        return runCatching {
            connection.sendDatagram(packet)
            true
        }.getOrDefault(false)
    }

    override fun close(reason: String) {
        closed.set(true)
        readyLatch.countDown()
        if (!released.compareAndSet(false, true)) return
        readerThread?.takeUnless { it === Thread.currentThread() }?.interrupt()
        readerThread = null
        runCatching { controlOut.close() }
            .onFailure { Log.d(TAG, "Ignoring error closing QUIC control stream", it) }
        runCatching { connection.close() }
            .onFailure { Log.d(TAG, "Ignoring error closing QUIC connection", it) }
    }

    companion object {
        const val ANDROID_QUIC_ALPN = "renkei-quic"
        private const val TAG = "CallQuicTransport"
        private const val CONNECT_TIMEOUT_SECONDS = 3L
        private const val IDLE_TIMEOUT_SECONDS = 45L
        private const val KEEP_ALIVE_SECONDS = 15

        fun connect(
            quicUrl: String,
            sessionId: String,
            jwtToken: String,
            encodeControl: (CallControlMessage) -> String,
            decodeControl: (String) -> CallControlMessage?,
            listener: CallTransportListener,
            customTrustManager: X509TrustManager? = null,
        ): CallQuicTransport {
            val builder =
                QuicClientConnection
                    .newBuilder()
                    .uri(URI.create(quicUrl))
                    .applicationProtocol(ANDROID_QUIC_ALPN)
                    .enableDatagramExtension()
                    .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                    .maxIdleTimeout(Duration.ofSeconds(IDLE_TIMEOUT_SECONDS))
            if (customTrustManager != null) {
                builder.customTrustManager(customTrustManager)
            }
            val connection = builder.build()
            var allocated: CallQuicTransport? = null
            return initializeQuic(
                cleanup = {
                    val owner = allocated
                    if (owner == null) connection.close() else owner.close("initialization_failed")
                },
            ) {
                connection.connect()
                check(connection.isDatagramExtensionEnabled) { "Server did not negotiate QUIC Datagram extension" }
                connection.keepAlive(KEEP_ALIVE_SECONDS)

                val controlStream = connection.createStream(true)
                val transport =
                    CallQuicTransport(
                        connection = connection,
                        controlStream = controlStream,
                        encodeControl = encodeControl,
                        decodeControl = decodeControl,
                        listener = listener,
                    )

                allocated = transport
                connection.setDatagramHandler { bytes ->
                    if (!transport.closed.get() && bytes.isNotEmpty()) {
                        listener.onAudioPacket(bytes)
                    }
                }
                connection.setConnectionListener(
                    object : ConnectionListener {
                        override fun disconnected(event: ConnectionTerminatedEvent) {
                            transport.readyLatch.countDown()
                            if (transport.closed.compareAndSet(false, true) && transport.readyConfirmed.get()) {
                                listener.onClosing(event.errorDescription() ?: "quic_closed")
                            }
                        }
                    },
                )

                transport.startControlReader()
                val authSent =
                    transport.sendControl(
                        CallControlMessage(
                            type = "auth",
                            sessionId = sessionId,
                            token = jwtToken,
                        ),
                    )
                if (!authSent) {
                    transport.close("auth_send_failed")
                    throw IOException("Unable to send QUIC auth handshake")
                }
                transport.awaitReadyHandshake()
                listener.onOpen(transport)
                transport
            }
        }
    }
}

internal inline fun <T> initializeQuic(cleanup: () -> Unit, connect: () -> T): T =
    runCatching { connect() }.onFailure { error ->
        runCatching { cleanup() }.onFailure { error.addSuppressed(it) }
        if (error is InterruptedException) Thread.currentThread().interrupt()
    }.getOrThrow()
