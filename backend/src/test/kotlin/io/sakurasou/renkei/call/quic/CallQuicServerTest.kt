package io.sakurasou.renkei.call.quic

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.netty.bootstrap.Bootstrap
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioDatagramChannel
import io.netty.handler.codec.http3.DefaultHttp3Headers
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame
import io.netty.handler.codec.http3.DefaultHttp3SettingsFrame
import io.netty.handler.codec.http3.Http3
import io.netty.handler.codec.http3.Http3ClientConnectionHandler
import io.netty.handler.codec.http3.Http3DataFrame
import io.netty.handler.codec.http3.Http3HeadersFrame
import io.netty.handler.codec.http3.Http3RequestStreamInboundHandler
import io.netty.handler.codec.http3.Http3Settings
import io.netty.handler.codec.http3.Http3SettingsFrame
import io.netty.handler.codec.quic.QuicChannel
import io.netty.handler.codec.quic.QuicClientCodecBuilder
import io.netty.handler.codec.quic.QuicSslContextBuilder
import io.netty.handler.codec.quic.QuicStreamType
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import io.netty.pkitesting.CertificateBuilder
import io.netty.util.ReferenceCountUtil
import io.sakurasou.renkei.call.CallControlMessage
import io.sakurasou.renkei.call.CallSessionManager
import io.sakurasou.renkei.config.CallForwardingConfig
import io.sakurasou.renkei.config.CallQuicConfig
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class CallQuicServerTest {
    @Test
    fun invalidValidityWindowKeepsActiveContext() {
        val dir = createTempDirectory("renkei-validity").toFile()
        try {
            val cert = File(dir, "cert.pem")
            val key = File(dir, "key.pem")
            val now = java.time.Instant.now()
            fun install(start: Long, end: Long) {
                val pair = CertificateBuilder().ecp256().subject("CN=localhost").setIsCertificateAuthority(true)
                    .notBefore(now.plusSeconds(start)).notAfter(now.plusSeconds(end)).buildSelfSigned()
                cert.writeText(encodePem("CERTIFICATE", pair.certificate.encoded))
                key.writeText(encodePem("PRIVATE KEY", pair.keyPair.private.encoded))
            }
            install(-3600, 3600)
            val loader = ReloadableQuicSslContext(cert, key, listOf("h3"))
            val original = loader.current()
            for ((start, end) in listOf(-7200L to -3600L, 3600L to 7200L)) {
                install(start, end)
                assertFalse(loader.reloadIfChanged())
                kotlin.test.assertSame(original, loader.current())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val jwtSecret = "test-quic-jwt-secret"

    @Test
    fun `QuicVarInt encodes and decodes 1, 2, 4, and 8 byte values and preserves readerIndex on partial buffer`() {
        val values = listOf(0L, 1L, 63L, 64L, 0x41L, 16_383L, 16_384L, 1_073_741_823L, 1_073_741_824L, 4_611_686_018_427_387_903L)
        for (value in values) {
            val buf = Unpooled.buffer()
            try {
                QuicVarInt.writeVarInt(buf, value)
                assertEquals(QuicVarInt.encodedLength(value), buf.readableBytes())
                assertEquals(value, QuicVarInt.readVarInt(buf))
                assertEquals(0, buf.readableBytes())
            } finally {
                buf.release()
            }
        }

        // Partial 2-byte varint (first byte has 01 prefix, needs 2 bytes, only 1 available)
        val partial = Unpooled.wrappedBuffer(byteArrayOf(0x40))
        try {
            assertEquals(-1L, QuicVarInt.readVarInt(partial))
            assertEquals(0, partial.readerIndex())
        } finally {
            partial.release()
        }
    }

    @Test
    fun `relays control streams and RFC 9221 + RFC 9297 Opus datagrams between Android QUIC and WebTransport`(): Unit =
        runBlocking {
            val bundle =
                CertificateBuilder()
                    .ecp256()
                    .subject("CN=localhost")
                    .setIsCertificateAuthority(true)
                    .addSanDnsName("localhost")
                    .addSanIpAddress("127.0.0.1")
                    .buildSelfSigned()
            val verifier = JWT.require(Algorithm.HMAC256(jwtSecret)).build()
            val sessionManager =
                CallSessionManager(
                    config =
                        CallForwardingConfig(
                            quic =
                                CallQuicConfig(
                                    host = "127.0.0.1",
                                    port = 8443,
                                    publicUrl = URI.create("https://wt.example.com:8443"),
                                    certPath = "/tmp/cert.pem",
                                    keyPath = "/tmp/key.pem",
                                ),
                        ),
                )
            val server =
                CallQuicServer
                    .forTesting(
                        host = "127.0.0.1",
                        port = 0,
                        privateKey = bundle.keyPair.private,
                        certificate = bundle.certificate,
                        sessionManager = sessionManager,
                        jwtVerifier = verifier,
                    ).start()

            val androidGroup = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
            val webGroup = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
            try {
                val created = sessionManager.createSession("android-1", "+86 13800138000", "TELEPHONY_DIRECT")
                assertEquals("https://wt.example.com:8443", created.quicUrl)
                val invite = assertNotNull(sessionManager.issueWebToken(created.sessionId, "ios"))
                val redeemed = assertNotNull(sessionManager.redeemWebToken(invite))
                assertEquals("https://wt.example.com:8443/call/wt/web/${created.sessionId}", redeemed.wtUrl)

                val androidJwt =
                    JWT.create()
                        .withClaim("device_id", "android-1")
                        .sign(Algorithm.HMAC256(jwtSecret))

                // 1. Connect Android raw QUIC client (ALPN: renkei-quic)
                val androidControls = LinkedBlockingQueue<String>()
                val androidDatagrams = LinkedBlockingQueue<ByteArray>()
                val androidSsl =
                    QuicSslContextBuilder
                        .forClient()
                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                        .applicationProtocols(CallQuicServer.ANDROID_QUIC_ALPN)
                        .build()
                val androidUdp =
                    Bootstrap()
                        .group(androidGroup)
                        .channel(NioDatagramChannel::class.java)
                        .handler(
                            QuicClientCodecBuilder()
                                .sslContext(androidSsl)
                                .maxIdleTimeout(10, TimeUnit.SECONDS)
                                .initialMaxData(1_000_000)
                                .initialMaxStreamDataBidirectionalLocal(256_000)
                                .initialMaxStreamsBidirectional(16)
                                .datagram(32, 32)
                                .build(),
                        ).bind(0)
                        .sync()
                        .channel()
                val androidQuic =
                    QuicChannel
                        .newBootstrap(androidUdp)
                        .handler(
                            object : ChannelInboundHandlerAdapter() {
                                override fun channelRead(
                                    ctx: ChannelHandlerContext,
                                    msg: Any,
                                ) {
                                    if (msg is ByteBuf) {
                                        val bytes = ByteArray(msg.readableBytes())
                                        msg.readBytes(bytes)
                                        androidDatagrams.offer(bytes)
                                        ReferenceCountUtil.release(msg)
                                    } else {
                                        ctx.fireChannelRead(msg)
                                    }
                                }
                            },
                        ).remoteAddress(InetSocketAddress("127.0.0.1", server.boundPort))
                        .connect()
                        .get(5, TimeUnit.SECONDS)

                val androidStream =
                    androidQuic
                        .createStream(QuicStreamType.BIDIRECTIONAL, LineCollectorHandler(androidControls))
                        .get(5, TimeUnit.SECONDS)
                androidStream.writeAndFlush(
                    Unpooled.copiedBuffer(
                        json.encodeToString(
                            CallControlMessage(type = "auth", sessionId = created.sessionId, token = androidJwt),
                        ) + "\n",
                        Charsets.UTF_8,
                    ),
                ).sync()
                val androidReady =
                    json.decodeFromString<CallControlMessage>(
                        assertNotNull(androidControls.poll(5, TimeUnit.SECONDS)),
                    )
                assertEquals("ready", androidReady.type)
                assertEquals("quic", androidReady.transport)

                // 2. Connect Safari-like HTTP/3 WebTransport client (ALPN: h3)
                val webControls = LinkedBlockingQueue<String>()
                val webDatagrams = LinkedBlockingQueue<ByteArray>()
                val webSsl =
                    QuicSslContextBuilder
                        .forClient()
                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                        .applicationProtocols(CallQuicServer.H3_ALPN)
                        .build()
                val webUdp =
                    Bootstrap()
                        .group(webGroup)
                        .channel(NioDatagramChannel::class.java)
                        .handler(
                            QuicClientCodecBuilder()
                                .sslContext(webSsl)
                                .maxIdleTimeout(10, TimeUnit.SECONDS)
                                .initialMaxData(1_000_000)
                                .initialMaxStreamDataBidirectionalLocal(256_000)
                                .initialMaxStreamDataUnidirectional(128_000)
                                .initialMaxStreamsBidirectional(16)
                                .initialMaxStreamsUnidirectional(16)
                                .datagram(32, 32)
                                .build(),
                        ).bind(0)
                        .sync()
                        .channel()

                val settingsValidator =
                    Http3Settings.NonStandardHttp3SettingsValidator { _, value -> value != null && value >= 0L }
                val clientH3Settings =
                    Http3Settings(settingsValidator)
                        .enableConnectProtocol(true)
                        .enableH3Datagram(true)
                        .apply {
                            put(0x2b603742L, 1L)
                            put(0xc671706aL, 4L)
                        }
                val webQuic =
                    QuicChannel
                        .newBootstrap(webUdp)
                        .handler(
                            object : ChannelInboundHandlerAdapter() {
                                override fun channelRead(
                                    ctx: ChannelHandlerContext,
                                    msg: Any,
                                ) {
                                    if (msg is ByteBuf) {
                                        val bytes = ByteArray(msg.readableBytes())
                                        msg.readBytes(bytes)
                                        webDatagrams.offer(bytes)
                                        ReferenceCountUtil.release(msg)
                                    } else {
                                        ctx.fireChannelRead(msg)
                                    }
                                }
                            },
                        ).remoteAddress(InetSocketAddress("127.0.0.1", server.boundPort))
                        .connect()
                        .get(5, TimeUnit.SECONDS)
                webQuic.pipeline().addLast(
                    Http3ClientConnectionHandler(
                        null,
                        null,
                        null,
                        DefaultHttp3SettingsFrame(clientH3Settings),
                        true,
                        settingsValidator,
                    ),
                )

                // Send Extended CONNECT (:protocol = webtransport)
                val connectStatusFuture = CompletableFuture<String>()
                val connectInputClosed = CompletableFuture<Unit>()
                val connectStream =
                    Http3
                        .newRequestStream(
                            webQuic,
                            object : Http3RequestStreamInboundHandler() {
                                override fun channelRead(
                                    ctx: ChannelHandlerContext,
                                    frame: Http3HeadersFrame,
                                ) {
                                    connectStatusFuture.complete(frame.headers().status()?.toString().orEmpty())
                                }

                                override fun channelRead(
                                    ctx: ChannelHandlerContext,
                                    frame: Http3DataFrame,
                                ) {
                                    ReferenceCountUtil.release(frame)
                                }

                                override fun channelInputClosed(ctx: ChannelHandlerContext) {
                                    connectInputClosed.complete(Unit)
                                }
                            },
                        ).get(5, TimeUnit.SECONDS)
                val connectHeaders =
                    DefaultHttp3Headers()
                        .method("CONNECT")
                        .scheme("https")
                        .authority("localhost:${server.boundPort}")
                        .path("/call/wt/web/${created.sessionId}")
                        .protocol("webtransport")
                connectStream.writeAndFlush(DefaultHttp3HeadersFrame(connectHeaders)).sync()
                assertEquals("200", connectStatusFuture.get(5, TimeUnit.SECONDS))

                val connectStreamId = connectStream.streamId()
                val quarterStreamId = connectStreamId ushr 2

                // Open WebTransport Bidir Stream (0x41 + connectStreamId + auth JSON)
                val wtControlStream =
                    webQuic
                        .createStream(QuicStreamType.BIDIRECTIONAL, LineCollectorHandler(webControls))
                        .get(5, TimeUnit.SECONDS)
                val openBuf = Unpooled.buffer()
                QuicVarInt.writeVarInt(openBuf, 0x41L)
                QuicVarInt.writeVarInt(openBuf, connectStreamId)
                openBuf.writeBytes(
                    (json.encodeToString(CallControlMessage(type = "auth", token = redeemed.wsToken)) + "\n")
                        .toByteArray(Charsets.UTF_8),
                )
                wtControlStream.writeAndFlush(openBuf).sync()

                val webMsg1 = json.decodeFromString<CallControlMessage>(assertNotNull(webControls.poll(5, TimeUnit.SECONDS)))
                val webMsg2 = json.decodeFromString<CallControlMessage>(assertNotNull(webControls.poll(5, TimeUnit.SECONDS)))
                assertEquals(setOf("peer", "ready"), setOf(webMsg1.type, webMsg2.type))

                val androidPeerMsg =
                    json.decodeFromString<CallControlMessage>(
                        assertNotNull(androidControls.poll(5, TimeUnit.SECONDS)),
                    )
                assertEquals("peer", androidPeerMsg.type)
                assertEquals(true, androidPeerMsg.connected)
                assertEquals("wt", androidPeerMsg.transport)

                // Web sends accept with codec=opus -> Android receives it
                wtControlStream.writeAndFlush(
                    Unpooled.copiedBuffer(
                        json.encodeToString(CallControlMessage(type = "accept", codec = "opus")) + "\n",
                        Charsets.UTF_8,
                    ),
                ).sync()
                val acceptOnAndroid =
                    json.decodeFromString<CallControlMessage>(
                        assertNotNull(androidControls.poll(5, TimeUnit.SECONDS)),
                    )
                assertEquals("accept", acceptOnAndroid.type)
                assertEquals("opus", acceptOnAndroid.codec)

                androidStream.writeAndFlush(
                    Unpooled.copiedBuffer(
                        json.encodeToString(CallControlMessage(type = "state", state = "OFFHOOK")) + "\n",
                        Charsets.UTF_8,
                    ),
                ).sync()
                val active = json.decodeFromString<CallControlMessage>(assertNotNull(webControls.poll(5, TimeUnit.SECONDS)))
                assertEquals("OFFHOOK", active.state)

                val key = CallControlMessage("dtmf", digit = "*", dtmfId = 8)
                wtControlStream.writeAndFlush(
                    Unpooled.copiedBuffer(json.encodeToString(key) + "\n", Charsets.UTF_8),
                ).sync()
                val command = json.decodeFromString<CallControlMessage>(assertNotNull(androidControls.poll(5, TimeUnit.SECONDS)))
                assertEquals(key.copy(dtmfEpoch = 0), command)
                val result = CallControlMessage("dtmf_result", dtmfId = command.dtmfId, dtmfEpoch = command.dtmfEpoch, reason = "busy")
                androidStream.writeAndFlush(
                    Unpooled.copiedBuffer(json.encodeToString(result) + "\n", Charsets.UTF_8),
                ).sync()
                val ack = json.decodeFromString<CallControlMessage>(assertNotNull(webControls.poll(5, TimeUnit.SECONDS)))
                assertEquals(result, ack)

                // Bidirectional Opus datagrams: Android -> WebTransport
                val rxOpusPacket = byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x01, 0x78, 0x11, 0x22, 0x33)
                androidQuic.writeAndFlush(Unpooled.wrappedBuffer(rxOpusPacket)).sync()
                val rawWebDgram = assertNotNull(webDatagrams.poll(5, TimeUnit.SECONDS))
                val parsedWebBuf = Unpooled.wrappedBuffer(rawWebDgram)
                try {
                    assertEquals(quarterStreamId, QuicVarInt.readVarInt(parsedWebBuf))
                    val receivedOpus = ByteArray(parsedWebBuf.readableBytes())
                    parsedWebBuf.readBytes(receivedOpus)
                    assertContentEquals(rxOpusPacket, receivedOpus)
                } finally {
                    parsedWebBuf.release()
                }

                // Bidirectional Opus datagrams: WebTransport -> Android
                val txOpusPacket = byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x02, 0x78, 0x44, 0x55, 0x66)
                val outWebBuf = Unpooled.buffer()
                QuicVarInt.writeVarInt(outWebBuf, quarterStreamId)
                outWebBuf.writeBytes(txOpusPacket)
                webQuic.writeAndFlush(outWebBuf).sync()
                val receivedOnAndroid = assertNotNull(androidDatagrams.poll(5, TimeUnit.SECONDS))
                assertContentEquals(txOpusPacket, receivedOnAndroid)

                // Keep CONNECT alive until the browser has consumed the final control line.
                sessionManager.endSession(created.sessionId, "transferred")
                val ended = json.decodeFromString<CallControlMessage>(assertNotNull(webControls.poll(5, TimeUnit.SECONDS)))
                assertEquals("ended", ended.type)
                assertEquals("transferred", ended.reason)
                assertFalse(connectInputClosed.isDone)
                connectStream.close().sync()

                // 3. Verify Safari 26.4 / draft-14..15 compatibility: server SETTINGS + :protocol = webtransport-h3
                val serverSettingsFuture = CompletableFuture<Http3Settings>()
                val h3ConnectHeadersFuture = CompletableFuture<io.netty.handler.codec.http3.Http3Headers>()
                val webUdpH3 =
                    Bootstrap()
                        .group(webGroup)
                        .channel(NioDatagramChannel::class.java)
                        .handler(
                            QuicClientCodecBuilder()
                                .sslContext(webSsl)
                                .maxIdleTimeout(10, TimeUnit.SECONDS)
                                .initialMaxData(1_000_000)
                                .initialMaxStreamDataBidirectionalLocal(256_000)
                                .initialMaxStreamDataUnidirectional(128_000)
                                .initialMaxStreamsBidirectional(16)
                                .initialMaxStreamsUnidirectional(16)
                                .datagram(32, 32)
                                .build(),
                        ).bind(0)
                        .sync()
                        .channel()
                val webQuicH3 =
                    QuicChannel
                        .newBootstrap(webUdpH3)
                        .handler(
                            Http3ClientConnectionHandler(
                                object : ChannelInboundHandlerAdapter() {
                                    override fun channelRead(
                                        ctx: ChannelHandlerContext,
                                        msg: Any,
                                    ) {
                                        if (msg is Http3SettingsFrame) {
                                            serverSettingsFuture.complete(msg.settings())
                                        }
                                        ctx.fireChannelRead(msg)
                                    }
                                },
                                null,
                                null,
                                DefaultHttp3SettingsFrame(clientH3Settings),
                                true,
                                settingsValidator,
                            ),
                        ).remoteAddress(InetSocketAddress("127.0.0.1", server.boundPort))
                        .connect()
                        .get(5, TimeUnit.SECONDS)
                val advertised = serverSettingsFuture.get(5, TimeUnit.SECONDS)
                assertEquals(1L, advertised.get(0x2b603742L))
                assertEquals(4L, advertised.get(0xc671706aL))
                assertEquals(4L, advertised.get(0x14e9cd29L))
                assertEquals(1L, advertised.get(0x2c7cf000L))
                // Do not advertise 0x2b61/0x2b64/0x2b65 flow-control settings: WebKit rejects them
                // without full WebTransport capsule flow-control support.
                assertEquals(null, advertised.get(0x2b61L))
                assertEquals(null, advertised.get(0x2b64L))
                assertEquals(null, advertised.get(0x2b65L))

                val h3ConnectStream =
                    Http3
                        .newRequestStream(
                            webQuicH3,
                            object : Http3RequestStreamInboundHandler() {
                                override fun channelRead(
                                    ctx: ChannelHandlerContext,
                                    frame: Http3HeadersFrame,
                                ) {
                                    h3ConnectHeadersFuture.complete(frame.headers())
                                }

                                override fun channelRead(
                                    ctx: ChannelHandlerContext,
                                    frame: Http3DataFrame,
                                ) {
                                    ReferenceCountUtil.release(frame)
                                }

                                override fun channelInputClosed(ctx: ChannelHandlerContext) = Unit
                            },
                        ).get(5, TimeUnit.SECONDS)
                val h3ConnectHeaders =
                    DefaultHttp3Headers()
                        .method("CONNECT")
                        .scheme("https")
                        .authority("localhost:${server.boundPort}")
                        .path("/call/wt/web/${created.sessionId}")
                        .protocol("webtransport-h3")
                h3ConnectStream.writeAndFlush(DefaultHttp3HeadersFrame(h3ConnectHeaders)).sync()
                val h3Resp = h3ConnectHeadersFuture.get(5, TimeUnit.SECONDS)
                assertEquals("200", h3Resp.status()?.toString())
                assertEquals(null, h3Resp.get("sec-webtransport-http3-draft"))
                h3ConnectStream.close().sync()
                webQuicH3.close().sync()
                webUdpH3.close().sync()

                androidQuic.close().sync()
                webQuic.close().sync()
                androidUdp.close().sync()
                webUdp.close().sync()
            } finally {
                androidGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS)
                webGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS)
                server.close()
                sessionManager.close()
            }
        }

    @Test
    fun `hot-reloads rotated PEM certificates for new QUIC handshakes without dropping existing connections`(): Unit =
        runBlocking {
            val certDir = createTempDirectory("renkei-quic-reload").toFile()
            val certFile = File(certDir, "fullchain.pem")
            val keyFile = File(certDir, "privkey.pem")

            val bundleV1 =
                CertificateBuilder()
                    .ecp256()
                    .subject("CN=renkei-cert-v1")
                    .setIsCertificateAuthority(true)
                    .addSanDnsName("localhost")
                    .addSanIpAddress("127.0.0.1")
                    .buildSelfSigned()
            val bundleV2 =
                CertificateBuilder()
                    .ecp256()
                    .subject("CN=renkei-cert-v2")
                    .setIsCertificateAuthority(true)
                    .addSanDnsName("localhost")
                    .addSanIpAddress("127.0.0.1")
                    .buildSelfSigned()

            certFile.writeText(encodePem("CERTIFICATE", bundleV1.certificate.encoded))
            keyFile.writeText(encodePem("PRIVATE KEY", bundleV1.keyPair.private.encoded))

            val verifier = JWT.require(Algorithm.HMAC256(jwtSecret)).build()
            val sessionManager = CallSessionManager()
            val server =
                CallQuicServer
                    .fromFilesForTesting(
                        certFile = certFile,
                        keyFile = keyFile,
                        certReloadInterval = Duration.ofMillis(100),
                        sessionManager = sessionManager,
                        jwtVerifier = verifier,
                    ).start()

            val clientGroup = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
            try {
                val created = sessionManager.createSession("android-1", "+86 13800138000", "AUTO")
                val androidJwt =
                    JWT.create()
                        .withClaim("device_id", "android-1")
                        .sign(Algorithm.HMAC256(jwtSecret))

                fun connectRawClient(): Pair<io.netty.channel.Channel, QuicChannel> {
                    val ssl =
                        QuicSslContextBuilder
                            .forClient()
                            .trustManager(InsecureTrustManagerFactory.INSTANCE)
                            .applicationProtocols(CallQuicServer.ANDROID_QUIC_ALPN)
                            .build()
                    val udp =
                        Bootstrap()
                            .group(clientGroup)
                            .channel(NioDatagramChannel::class.java)
                            .handler(
                                QuicClientCodecBuilder()
                                    .sslContext(ssl)
                                    .maxIdleTimeout(10, TimeUnit.SECONDS)
                                    .initialMaxData(1_000_000)
                                    .initialMaxStreamDataBidirectionalLocal(256_000)
                                    .initialMaxStreamsBidirectional(16)
                                    .datagram(16, 16)
                                    .build(),
                            ).bind("127.0.0.1", 0)
                            .sync()
                            .channel()
                    val quic =
                        QuicChannel
                            .newBootstrap(udp)
                            .handler(ChannelInboundHandlerAdapter())
                            .remoteAddress(InetSocketAddress("127.0.0.1", server.boundPort))
                            .connect()
                            .get(5, TimeUnit.SECONDS)
                    return udp to quic
                }

                // 1. First client sees v1 certificate and stays connected across rotation.
                val (udp1, quic1) = connectRawClient()
                val peerCert1 = quic1.sslEngine()?.session?.peerCertificates?.firstOrNull() as? X509Certificate
                assertEquals("CN=renkei-cert-v1", peerCert1?.subjectX500Principal?.name)

                val controls1 = LinkedBlockingQueue<String>()
                val stream1 =
                    quic1
                        .createStream(QuicStreamType.BIDIRECTIONAL, LineCollectorHandler(controls1))
                        .get(5, TimeUnit.SECONDS)
                stream1.writeAndFlush(
                    Unpooled.copiedBuffer(
                        json.encodeToString(
                            CallControlMessage(type = "auth", sessionId = created.sessionId, token = androidJwt),
                        ) + "\n",
                        Charsets.UTF_8,
                    ),
                ).sync()
                val ready1 = json.decodeFromString<CallControlMessage>(assertNotNull(controls1.poll(5, TimeUnit.SECONDS)))
                assertEquals("ready", ready1.type)

                // 2. Simulate half-finished ACME write (new cert + old key): reload must fail safely and keep v1.
                certFile.writeText(encodePem("CERTIFICATE", bundleV2.certificate.encoded))
                assertFalse(server.reloadCertificateNow())

                // 3. Complete ACME rotation (matching new key): background reloader picks up v2 automatically.
                keyFile.writeText(encodePem("PRIVATE KEY", bundleV2.keyPair.private.encoded))
                var observedSubject: String? = null
                for (attempt in 1..20) {
                    delay(100)
                    val (udpProbe, quicProbe) = connectRawClient()
                    observedSubject =
                        (quicProbe.sslEngine()?.session?.peerCertificates?.firstOrNull() as? X509Certificate)
                            ?.subjectX500Principal
                            ?.name
                    quicProbe.close().sync()
                    udpProbe.close().sync()
                    if (observedSubject == "CN=renkei-cert-v2") break
                }
                assertEquals("CN=renkei-cert-v2", observedSubject)

                // 4. Existing connection from before rotation remains open and usable.
                assertEquals(true, quic1.isActive)
                assertEquals(true, stream1.isActive)

                quic1.close().sync()
                udp1.close().sync()
            } finally {
                clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS)
                server.close()
                sessionManager.close()
                certDir.deleteRecursively()
            }
        }

    @Test
    fun `loads SEC1 EC PRIVATE KEY and PKCS1 RSA PRIVATE KEY PEM formats used by ACME clients`() {
        val certDir = createTempDirectory("renkei-quic-key-formats").toFile()
        try {
            val certFile = File(certDir, "fullchain.pem")
            val keyFile = File(certDir, "privkey.pem")

            // 1. SEC1 "BEGIN EC PRIVATE KEY" (P-256, as generated by acme.sh --ecc)
            val ecBundle =
                CertificateBuilder()
                    .ecp256()
                    .subject("CN=sec1-ec-test")
                    .setIsCertificateAuthority(true)
                    .buildSelfSigned()
            val sec1Pem = convertPkcs8EcToSec1Pem(ecBundle.keyPair.private.encoded)
            certFile.writeText(encodePem("CERTIFICATE", ecBundle.certificate.encoded))
            keyFile.writeText(sec1Pem)
            val reloadable =
                ReloadableQuicSslContext(
                    certFile = certFile,
                    keyFile = keyFile,
                    applicationProtocols = listOf(CallQuicServer.H3_ALPN, CallQuicServer.ANDROID_QUIC_ALPN),
                )
            assertNotNull(reloadable.current())

            // 2. SEC1 with leading "BEGIN EC PARAMETERS" block (as generated by openssl ecparam -genkey)
            val ecParamsAndSec1 = convertPkcs8EcToParamsPlusSec1Pem(ecBundle.keyPair.private.encoded)
            keyFile.writeText(ecParamsAndSec1)
            assertEquals(true, reloadable.reloadIfChanged())

            // 3. PKCS#1 "BEGIN RSA PRIVATE KEY"
            val rsaBundle =
                CertificateBuilder()
                    .rsa2048()
                    .subject("CN=pkcs1-rsa-test")
                    .setIsCertificateAuthority(true)
                    .buildSelfSigned()
            val pkcs1RsaPem = convertPkcs8RsaToPkcs1Pem(rsaBundle.keyPair.private.encoded)
            certFile.writeText(encodePem("CERTIFICATE", rsaBundle.certificate.encoded))
            keyFile.writeText(pkcs1RsaPem)
            assertEquals(true, reloadable.reloadIfChanged())
        } finally {
            certDir.deleteRecursively()
        }
    }
}

private fun convertPkcs8RsaToPkcs1Pem(pkcs8Der: ByteArray): String {
    val privateKeyOctet = extractPkcs8InnerKey(pkcs8Der).second
    return encodePem("RSA PRIVATE KEY", privateKeyOctet)
}

private fun convertPkcs8EcToSec1Pem(pkcs8Der: ByteArray): String {
    val (curveOidTlv, innerEcKey) = extractPkcs8InnerKey(pkcs8Der)
    // Inject [0] EXPLICIT curveOidTlv into SEC1 ECPrivateKey right after version + privateKey.
    val seqStart = skipDerHeader(innerEcKey, 0)
    val verEnd = nextDerElementEnd(innerEcKey, seqStart)
    val privEnd = nextDerElementEnd(innerEcKey, verEnd)
    val taggedCurve = wrapDer(0xA0, curveOidTlv)
    val rebuiltBody =
        innerEcKey.copyOfRange(seqStart, privEnd) +
            taggedCurve +
            innerEcKey.copyOfRange(privEnd, innerEcKey.size)
    return encodePem("EC PRIVATE KEY", wrapDer(0x30, rebuiltBody))
}

private fun convertPkcs8EcToParamsPlusSec1Pem(pkcs8Der: ByteArray): String {
    val (curveOidTlv, innerEcKey) = extractPkcs8InnerKey(pkcs8Der)
    return encodePem("EC PARAMETERS", curveOidTlv) + encodePem("EC PRIVATE KEY", innerEcKey)
}

private fun extractPkcs8InnerKey(pkcs8Der: ByteArray): Pair<ByteArray, ByteArray> {
    val seqStart = skipDerHeader(pkcs8Der, 0)
    val verEnd = nextDerElementEnd(pkcs8Der, seqStart)
    val algStart = verEnd
    val algEnd = nextDerElementEnd(pkcs8Der, algStart)
    val algBodyStart = skipDerHeader(pkcs8Der, algStart)
    val algOidEnd = nextDerElementEnd(pkcs8Der, algBodyStart)
    val paramTlv = pkcs8Der.copyOfRange(algOidEnd, algEnd)
    val octetValStart = skipDerHeader(pkcs8Der, algEnd)
    val octetEnd = nextDerElementEnd(pkcs8Der, algEnd)
    return paramTlv to pkcs8Der.copyOfRange(octetValStart, octetEnd)
}

private fun skipDerHeader(
    bytes: ByteArray,
    offset: Int,
): Int {
    val lenByte = bytes[offset + 1].toInt() and 0xFF
    return if ((lenByte and 0x80) == 0) offset + 2 else offset + 2 + (lenByte and 0x7F)
}

private fun nextDerElementEnd(
    bytes: ByteArray,
    offset: Int,
): Int {
    val lenByte = bytes[offset + 1].toInt() and 0xFF
    return if ((lenByte and 0x80) == 0) {
        offset + 2 + lenByte
    } else {
        val n = lenByte and 0x7F
        var len = 0
        for (i in 0 until n) len = (len shl 8) or (bytes[offset + 2 + i].toInt() and 0xFF)
        offset + 2 + n + len
    }
}

private fun wrapDer(
    tag: Int,
    content: ByteArray,
): ByteArray {
    val header =
        when {
            content.size < 0x80 -> byteArrayOf(tag.toByte(), content.size.toByte())
            content.size <= 0xFF -> byteArrayOf(tag.toByte(), 0x81.toByte(), content.size.toByte())
            else -> byteArrayOf(tag.toByte(), 0x82.toByte(), (content.size ushr 8).toByte(), (content.size and 0xFF).toByte())
        }
    return header + content
}

private fun encodePem(
    type: String,
    derBytes: ByteArray,
): String {
    val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(derBytes)
    return "-----BEGIN $type-----\n$body\n-----END $type-----\n"
}

private class LineCollectorHandler(
    private val lines: LinkedBlockingQueue<String>,
) : ChannelInboundHandlerAdapter() {
    private val buffer = StringBuilder()

    override fun channelRead(
        ctx: ChannelHandlerContext,
        msg: Any,
    ) {
        if (msg is ByteBuf) {
            try {
                buffer.append(msg.toString(Charsets.UTF_8))
                while (true) {
                    val idx = buffer.indexOf("\n")
                    if (idx < 0) break
                    val line = buffer.substring(0, idx).trim()
                    buffer.delete(0, idx + 1)
                    if (line.isNotEmpty()) lines.offer(line)
                }
            } finally {
                ReferenceCountUtil.release(msg)
            }
        } else {
            ctx.fireChannelRead(msg)
        }
    }
}
