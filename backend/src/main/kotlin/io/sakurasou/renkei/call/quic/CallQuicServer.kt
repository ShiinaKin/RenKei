package io.sakurasou.renkei.call.quic

import com.auth0.jwt.interfaces.JWTVerifier
import io.netty.bootstrap.Bootstrap
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioDatagramChannel
import io.netty.handler.codec.http3.DefaultHttp3SettingsFrame
import io.netty.handler.codec.http3.Http3ServerConnectionHandler
import io.netty.handler.codec.http3.Http3Settings
import io.netty.handler.codec.quic.InsecureQuicTokenHandler
import io.netty.handler.codec.quic.QuicChannel
import io.netty.handler.codec.quic.QuicServerCodecBuilder
import io.netty.handler.codec.quic.QuicSslContext
import io.netty.handler.codec.quic.QuicSslContextBuilder
import io.sakurasou.renkei.call.CallSessionManager
import io.sakurasou.renkei.config.CallQuicConfig
import java.io.File
import java.net.InetSocketAddress
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

class CallQuicServer private constructor(
    private val host: String,
    private val port: Int,
    private val sslContextProvider: () -> QuicSslContext,
    private val sslReloader: ReloadableQuicSslContext?,
    private val certReloadInterval: Duration,
    private val sessionManager: CallSessionManager,
    private val jwtVerifier: JWTVerifier,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(CallQuicServer::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val eventLoopGroup = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
    private var serverChannel: Channel? = null

    val boundPort: Int
        get() = (serverChannel?.localAddress() as? InetSocketAddress)?.port ?: port

    fun start(): CallQuicServer {
        val codec =
            QuicServerCodecBuilder()
                .sslEngineProvider { channel -> sslContextProvider().newEngine(channel.alloc()) }
                .maxIdleTimeout(IDLE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .initialMaxData(INITIAL_MAX_DATA)
                .initialMaxStreamDataBidirectionalLocal(INITIAL_MAX_STREAM_DATA)
                .initialMaxStreamDataBidirectionalRemote(INITIAL_MAX_STREAM_DATA)
                .initialMaxStreamDataUnidirectional(INITIAL_MAX_UNI_STREAM_DATA)
                .initialMaxStreamsBidirectional(INITIAL_MAX_BIDI_STREAMS)
                .initialMaxStreamsUnidirectional(INITIAL_MAX_UNI_STREAMS)
                .maxRecvUdpPayloadSize(MAX_UDP_PAYLOAD_SIZE)
                .maxSendUdpPayloadSize(MAX_UDP_PAYLOAD_SIZE)
                .activeMigration(true)
                .datagram(DATAGRAM_QUEUE_LENGTH, DATAGRAM_QUEUE_LENGTH)
                .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                .handler(
                    object : ChannelInitializer<QuicChannel>() {
                        override fun initChannel(ch: QuicChannel) {
                            ch.pipeline().addLast(
                                QuicAlpnDispatcherHandler(
                                    sessionManager = sessionManager,
                                    jwtVerifier = jwtVerifier,
                                    scope = scope,
                                ),
                            )
                        }
                    },
                ).build()

        val channel =
            Bootstrap()
                .group(eventLoopGroup)
                .channel(NioDatagramChannel::class.java)
                .handler(codec)
                .bind(host, port)
                .sync()
                .channel()

        serverChannel = channel
        startCertificateReloaderIfConfigured()
        logger.info(
            "Netty 4.2 QUIC/WebTransport server listening on udp://{}:{} (ALPN: {}, {}, certHotReload={}s)",
            host,
            boundPort,
            H3_ALPN,
            ANDROID_QUIC_ALPN,
            if (sslReloader != null && !certReloadInterval.isZero) certReloadInterval.seconds else 0L,
        )
        return this
    }

    internal fun reloadCertificateNow(): Boolean = sslReloader?.reloadIfChanged() ?: false

    private fun startCertificateReloaderIfConfigured() {
        val reloader = sslReloader ?: return
        val intervalMillis = certReloadInterval.toMillis()
        if (intervalMillis <= 0L) return
        scope.launch {
            while (isActive) {
                delay(intervalMillis)
                runCatching { reloader.reloadIfChanged() }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        logger.warn("Unexpected error while checking QUIC certificate updates", error)
                    }
            }
        }
    }

    override fun close() {
        runCatching { serverChannel?.close()?.syncUninterruptibly() }.onFailure { err ->
            logger.debug("Ignoring error while closing QUIC server channel", err)
        }
        serverChannel = null
        eventLoopGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS)
        scope.cancel()
        logger.info("Netty QUIC/WebTransport server stopped")
    }

    companion object {
        const val H3_ALPN = "h3"
        const val ANDROID_QUIC_ALPN = "renkei-quic"

        internal const val IDLE_TIMEOUT_SECONDS = 45L
        internal const val INITIAL_MAX_DATA = 4_000_000L
        private const val INITIAL_MAX_STREAM_DATA = 512_000L
        private const val INITIAL_MAX_UNI_STREAM_DATA = 256_000L
        internal const val INITIAL_MAX_BIDI_STREAMS = 64L
        internal const val INITIAL_MAX_UNI_STREAMS = 32L
        private const val MAX_UDP_PAYLOAD_SIZE = 1_350L
        private const val DATAGRAM_QUEUE_LENGTH = 128

        fun fromConfig(
            config: CallQuicConfig,
            sessionManager: CallSessionManager,
            jwtVerifier: JWTVerifier,
        ): CallQuicServer {
            val reloadableSsl =
                ReloadableQuicSslContext(
                    certFile = File(config.certPath),
                    keyFile = File(config.keyPath),
                    applicationProtocols = listOf(H3_ALPN, ANDROID_QUIC_ALPN),
                )
            return CallQuicServer(
                host = config.host,
                port = config.port,
                sslContextProvider = reloadableSsl::current,
                sslReloader = reloadableSsl,
                certReloadInterval = config.certReloadInterval,
                sessionManager = sessionManager,
                jwtVerifier = jwtVerifier,
            )
        }

        internal fun fromFilesForTesting(
            host: String = "127.0.0.1",
            port: Int = 0,
            certFile: File,
            keyFile: File,
            certReloadInterval: Duration,
            sessionManager: CallSessionManager,
            jwtVerifier: JWTVerifier,
        ): CallQuicServer {
            val reloadableSsl =
                ReloadableQuicSslContext(
                    certFile = certFile,
                    keyFile = keyFile,
                    applicationProtocols = listOf(H3_ALPN, ANDROID_QUIC_ALPN),
                )
            return CallQuicServer(
                host = host,
                port = port,
                sslContextProvider = reloadableSsl::current,
                sslReloader = reloadableSsl,
                certReloadInterval = certReloadInterval,
                sessionManager = sessionManager,
                jwtVerifier = jwtVerifier,
            )
        }

        fun forTesting(
            host: String = "127.0.0.1",
            port: Int = 0,
            privateKey: PrivateKey,
            certificate: X509Certificate,
            sessionManager: CallSessionManager,
            jwtVerifier: JWTVerifier,
        ): CallQuicServer {
            val sslContext =
                QuicSslContextBuilder
                    .forServer(privateKey, null, certificate)
                    .applicationProtocols(H3_ALPN, ANDROID_QUIC_ALPN)
                    .build()
            return CallQuicServer(
                host = host,
                port = port,
                sslContextProvider = { sslContext },
                sslReloader = null,
                certReloadInterval = Duration.ZERO,
                sessionManager = sessionManager,
                jwtVerifier = jwtVerifier,
            )
        }
    }
}

/**
 * Inspects the negotiated TLS ALPN once the QUIC handshake completes (`channelActive`),
 * installing either:
 * - HTTP/3 + WebTransport pipeline (`h3`) for Safari/Chrome browser clients
 * - Lightweight native QUIC pipeline (`renkei-quic`) for Android Kwik clients
 */
private class QuicAlpnDispatcherHandler(
    private val sessionManager: CallSessionManager,
    private val jwtVerifier: JWTVerifier,
    private val scope: CoroutineScope,
) : ChannelInboundHandlerAdapter() {
    override fun channelActive(ctx: ChannelHandlerContext) {
        val quicChannel = ctx.channel() as QuicChannel
        val alpn = quicChannel.sslEngine()?.applicationProtocol.orEmpty()
        val pipeline = ctx.pipeline()

        when (alpn) {
            CallQuicServer.ANDROID_QUIC_ALPN -> {
                pipeline.addLast(
                    AndroidQuicConnectionHandler(
                        sessionManager = sessionManager,
                        jwtVerifier = jwtVerifier,
                        scope = scope,
                    ),
                )
            }

            else -> {
                val registry = WebTransportSessionRegistry()
                val settingsValidator =
                    Http3Settings.NonStandardHttp3SettingsValidator { _, value ->
                        value != null && value >= 0L
                    }
                val h3Settings =
                    Http3Settings(settingsValidator)
                        .enableConnectProtocol(true)
                        .enableH3Datagram(true)
                        .apply {
                            put(SETTINGS_ENABLE_WEBTRANSPORT, 1L)
                            put(SETTINGS_WEBTRANSPORT_MAX_SESSIONS, MAX_WEBTRANSPORT_SESSIONS)
                            put(SETTINGS_WT_MAX_SESSIONS, MAX_WEBTRANSPORT_SESSIONS)
                            put(SETTINGS_WT_ENABLED, 1L)
                            put(SETTINGS_WT_INITIAL_MAX_DATA, CallQuicServer.INITIAL_MAX_DATA)
                            put(SETTINGS_WT_INITIAL_MAX_STREAMS_UNI, CallQuicServer.INITIAL_MAX_UNI_STREAMS)
                            put(SETTINGS_WT_INITIAL_MAX_STREAMS_BIDI, CallQuicServer.INITIAL_MAX_BIDI_STREAMS)
                        }

                pipeline.addLast(WebTransportDatagramHandler(registry, sessionManager, scope))
                pipeline.addLast(
                    Http3ServerConnectionHandler(
                        object : ChannelInitializer<io.netty.handler.codec.quic.QuicStreamChannel>() {
                            override fun initChannel(ch: io.netty.handler.codec.quic.QuicStreamChannel) {
                                ch.pipeline().addLast(
                                    WebTransportConnectHandler(
                                        registry = registry,
                                        sessionManager = sessionManager,
                                        scope = scope,
                                    ),
                                )
                            }
                        },
                        null,
                        null,
                        DefaultHttp3SettingsFrame(h3Settings),
                        true,
                        settingsValidator,
                    ),
                )
                pipeline.addLast(WebTransportBidiSnifferInstaller(registry, sessionManager, scope))
            }
        }

        pipeline.remove(this)
        ctx.fireChannelActive()
    }

    private companion object {
        const val SETTINGS_ENABLE_WEBTRANSPORT = 0x2b603742L
        const val SETTINGS_WEBTRANSPORT_MAX_SESSIONS = 0xc671706aL
        const val SETTINGS_WT_MAX_SESSIONS = 0x14e9cd29L
        const val SETTINGS_WT_ENABLED = 0x2c7cf000L
        const val SETTINGS_WT_INITIAL_MAX_DATA = 0x2b61L
        const val SETTINGS_WT_INITIAL_MAX_STREAMS_UNI = 0x2b64L
        const val SETTINGS_WT_INITIAL_MAX_STREAMS_BIDI = 0x2b65L
        const val MAX_WEBTRANSPORT_SESSIONS = 4L
    }
}
