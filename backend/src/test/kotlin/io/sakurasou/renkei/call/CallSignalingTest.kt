package io.sakurasou.renkei.call

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import io.sakurasou.renkei.config.BarkConfig
import io.sakurasou.renkei.controller.request.MessageCategory
import io.sakurasou.renkei.db.DatabaseInit
import io.sakurasou.renkei.model.entity.message.Message
import io.sakurasou.renkei.model.dao.device.Devices
import io.sakurasou.renkei.model.dao.message.MessageDAOImpl
import io.sakurasou.renkei.model.dao.message.NotificationOutbox
import io.sakurasou.renkei.model.dao.relation.SubcribeRelation
import io.sakurasou.renkei.notification.MessageNotification
import io.sakurasou.renkei.model.dao.message.Outcome
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlinx.coroutines.runBlocking
import kotlin.io.path.createTempDirectory
import io.sakurasou.renkei.config.CallForwardingConfig
import io.sakurasou.renkei.config.CallQuicConfig
import io.sakurasou.renkei.controller.CallWebAssets
import io.sakurasou.renkei.controller.authenticatedCallRoutes
import io.sakurasou.renkei.controller.publicAssetRoutes
import io.sakurasou.renkei.controller.publicCallRoutes
import io.sakurasou.renkei.model.dao.notification.NotificationTargetDAO
import io.sakurasou.renkei.model.dao.relation.SubcribeRelationDAO
import io.sakurasou.renkei.model.entity.device.DevicePlatform
import io.sakurasou.renkei.model.entity.notification.NotificationProvider
import io.sakurasou.renkei.notification.bark.BarkNotification
import io.sakurasou.renkei.notification.bark.BarkNotifier
import io.sakurasou.renkei.notification.bark.BarkPushResult
import io.sakurasou.renkei.plugins.configureSockets
import java.net.URI
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class CallSignalingTest {
    @Test
    fun partialPushQueuesOnlyTheFailedRecipientWithoutReplayingTheCallLink() = runBlocking {
        val url = "jdbc:sqlite:" + createTempDirectory("renkei-call-delivery").resolve("test.db")
        val db = Database.connect(url, driver = "org.sqlite.JDBC")
        DatabaseInit.init(db)
        transaction(db) {
            for (device in listOf("phone", "a", "b")) {
                Devices.insert {
                    it[uniqueID] = device
                    it[name] = device
                    it[publicKey] = "test"
                    it[platform] = if (device == "phone") "ANDROID" else "IOS"
                }
                if (device != "phone") SubcribeRelation.insert {
                    it[providerDeviceID] = "phone"
                    it[subcriberDeviceID] = device
                }
            }
        }
        val dao = MessageDAOImpl(db)
        val relations = FakeSubscribeRelationDAO()
        val targets = object : NotificationTargetDAO by FakeNotificationTargetDAO() {
            override suspend fun getTarget(deviceUniqueID: String, provider: NotificationProvider) = deviceUniqueID
        }
        val sent = java.util.concurrent.ConcurrentHashMap<String, BarkNotification>()
        val bark = object : BarkNotifier {
            override suspend fun notifyNewMessage(
                deviceKey: String, messageID: Long, message: BarkNotification,
            ): BarkPushResult {
                sent[deviceKey] = message
                return if (deviceKey == "b" && message.call) BarkPushResult.Rejected(503, 503, "busy")
                else BarkPushResult.Accepted(1)
            }
        }
        val dispatcher = CallNotificationDispatcher(relations, targets, bark, messageStore = dao)
        assertEquals(CallDeliverySummary(1, 1), dispatcher.notifyIncomingCall("phone", "s", "caller", { "token" }, "evt"))
        assertEquals(setOf("a", "b"), sent.keys.toSet())
        val initialKey = assertNotNull(sent["b"]?.idempotencyKey)
        sent.clear()
        dispatcher.notifyIncomingCall("phone", "s2", "caller", { "token2" }, "evt")
        assertTrue(sent.isEmpty())
        val job = transaction(db) { assertNotNull(NotificationOutbox.claim(System.currentTimeMillis() + 10_000L)) }
        assertEquals("b", job.subscriber)
        val worker = MessageNotification(relations, targets, bark)
        val outcome = worker.deliver(job, dao)
        assertEquals(Outcome.SENT, outcome)
        dao.acknowledge(job, outcome)
        assertEquals(setOf("b"), sent.keys.toSet())
        assertEquals(initialKey, sent["b"]?.idempotencyKey)
        assertEquals(false, sent["b"]?.call)
        assertEquals(null, sent["b"]?.url)
        assertEquals(null, transaction(db) { NotificationOutbox.claim(Long.MAX_VALUE) })
        worker.close()

        var now = 0L
        CallSessionManager(clock = { now }).use { manager ->
            val session = manager.createSession("phone", "caller", "AUTO")
            val tokenFor: suspend (String) -> String? = { manager.issueWebToken(session.sessionId, it) }
            sent.clear()
            now = session.expiresAtEpochMillis
            val expired = dispatcher.notifyIncomingCall("phone", session.sessionId, "caller", tokenFor, "expired")
            assertEquals(CallDeliverySummary(0, 0), expired)
            manager.endSession(session.sessionId, "ended")
            val ended = dispatcher.notifyIncomingCall("phone", session.sessionId, "caller", tokenFor, "ended")
            assertEquals(CallDeliverySummary(0, 0), ended)
            assertTrue(sent.isEmpty())
            assertEquals(null, transaction(db) { NotificationOutbox.claim(Long.MAX_VALUE) })
        }

        // Android's fallback reached the server before the delayed voice session request.
        sent.clear()
        val fallback = Message(deviceUniqueID = "phone", title = "caller", previewContent = "来电", content = "来电", timestamp = 1)
        dao.saveMessage(fallback, "fallback-first", MessageCategory.CALL)
        dispatcher.notifyIncomingCall("phone", "s3", "caller", { "token3" }, "fallback-first")
        assertTrue(sent.isEmpty())
        transaction(db) {
            val recipients = List(2) { assertNotNull(NotificationOutbox.claim(0)).subscriber }
            assertEquals(setOf("a", "b"), recipients.toSet())
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val jwtSecret = "test-jwt-secret"

    @Test
    fun `creates call session, dispatches Bark call push, redeems web token, and relays text plus binary PCM`() =
        testApplication {
            val capturedPushes = java.util.concurrent.CopyOnWriteArrayList<BarkNotification>()
            val sessionManager = CallSessionManager()
            val dispatcher =
                CallNotificationDispatcher(
                    subscribeRelationDAO = FakeSubscribeRelationDAO(),
                    notificationTargetDAO = FakeNotificationTargetDAO(),
                    barkNotifier =
                        object : BarkNotifier {
                            override suspend fun notifyNewMessage(
                                deviceKey: String,
                                messageID: Long,
                                message: BarkNotification,
                            ): BarkPushResult {
                                capturedPushes += message
                                return BarkPushResult.Accepted(1000L)
                            }
                        },
                    barkConfig =
                        BarkConfig(
                            baseURL = URI.create("https://api.day.app"),
                            publicBaseURL = URI.create("https://renkei.example"),
                            title = "RenKei",
                            group = "renkei",
                            encryptionKey = "12345678901234567890123456789012",
                            requestTimeout = Duration.ofSeconds(10),
                            messageLinkTTL = Duration.ofMinutes(10),
                        ),
                )

            application {
                install(ContentNegotiation) { json() }
                install(Authentication) {
                    jwt("auth-jwt") {
                        verifier(JWT.require(Algorithm.HMAC256(jwtSecret)).build())
                        validate { credential -> JWTPrincipal(credential.payload) }
                    }
                }
                configureSockets()
                routing {
                    publicAssetRoutes()
                    publicCallRoutes(sessionManager)
                    authenticate("auth-jwt") {
                        authenticatedCallRoutes(sessionManager, dispatcher)
                    }
                }
            }

            val wsClient = createClient { install(ClientWebSockets) }
            val androidJwt =
                JWT.create()
                    .withClaim("device_id", "android-device-1")
                    .sign(Algorithm.HMAC256(jwtSecret))

            for (path in listOf("/assets/icon.png", "/assets/icon-sms.png", "/assets/icon-call.png")) {
                val iconResponse = client.get(path)
                assertEquals(HttpStatusCode.OK, iconResponse.status)
                assertEquals(ContentType.Image.PNG.toString(), iconResponse.headers[HttpHeaders.ContentType])
                val iconBytes = iconResponse.bodyAsBytes()
                assertTrue(iconBytes.size > 1000)
                assertEquals(0x89.toByte(), iconBytes[0])
                assertEquals('P'.code.toByte(), iconBytes[1])
                assertEquals('N'.code.toByte(), iconBytes[2])
                assertEquals('G'.code.toByte(), iconBytes[3])
            }

            val pageResponse = client.get("/call")
            assertEquals(HttpStatusCode.OK, pageResponse.status)
            val pageCsp = assertNotNull(pageResponse.headers["Content-Security-Policy"])
            assertTrue(pageCsp.contains("script-src 'self'"))
            assertTrue(pageCsp.contains("style-src 'self'"))
            assertTrue(pageCsp.contains("worker-src 'self'"))
            assertTrue(!pageCsp.contains("unsafe-inline"))
            val pageBody = pageResponse.bodyAsText()
            assertTrue(pageBody.contains("RenKei 语音通话"))
            assertTrue(pageBody.contains("""href="/call/call.css?v=${CallWebAssets.cssVersion}""""))
            assertTrue(pageBody.contains("""data-cfasync="false" defer src="/call/call.js?v=${CallWebAssets.jsVersion}""""))
            assertTrue(pageBody.contains("""data-worklet-url="/call/audio-worklet.js?v=${CallWebAssets.workletVersion}""""))

            val cssResponse = client.get("/call/call.css?v=${CallWebAssets.cssVersion}")
            assertEquals(HttpStatusCode.OK, cssResponse.status)
            assertTrue(cssResponse.headers[HttpHeaders.ContentType]?.startsWith("text/css") == true)
            assertEquals("public, max-age=31536000, immutable", cssResponse.headers[HttpHeaders.CacheControl])
            assertTrue(cssResponse.bodyAsText().contains(".controls"))

            val jsResponse = client.get("/call/call.js?v=${CallWebAssets.jsVersion}")
            assertEquals(HttpStatusCode.OK, jsResponse.status)
            assertTrue(jsResponse.headers[HttpHeaders.ContentType]?.contains("javascript") == true)
            assertEquals("public, max-age=31536000, immutable", jsResponse.headers[HttpHeaders.CacheControl])
            assertTrue(jsResponse.bodyAsText().contains("connectWebTransport"))

            val workletResponse = client.get("/call/audio-worklet.js?v=${CallWebAssets.workletVersion}")
            assertEquals(HttpStatusCode.OK, workletResponse.status)
            assertTrue(workletResponse.headers[HttpHeaders.ContentType]?.contains("javascript") == true)
            assertEquals("public, max-age=31536000, immutable", workletResponse.headers[HttpHeaders.CacheControl])
            assertTrue(workletResponse.bodyAsText().contains("renkei-capture-processor"))

            val unversionedJsResponse = client.get("/call/call.js")
            assertEquals(HttpStatusCode.OK, unversionedJsResponse.status)
            assertEquals("no-cache", unversionedJsResponse.headers[HttpHeaders.CacheControl])

            val createResponse =
                client.post("/call/sessions") {
                    header(HttpHeaders.Authorization, "Bearer $androidJwt")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateCallSessionRequest("+86 13800138000", "TELEPHONY_DIRECT", callerName = "张三"),
                        ),
                    )
                }
            assertEquals(HttpStatusCode.Created, createResponse.status)
            val created = json.decodeFromString<CreateCallSessionResponse>(createResponse.bodyAsText())
            assertEquals(16_000, created.sampleRate)
            assertEquals(2, created.notifiedSubscribers)

            assertEquals(2, capturedPushes.map { it.url }.distinct().size)
            val push = capturedPushes.first()
            assertTrue(push.call)
            assertEquals("来电：张三 (+86 13800138000)", push.title)
            assertEquals("timeSensitive", push.level)
            assertEquals("renkei 通话", push.group)
            assertEquals("https://renkei.example/assets/icon-call.png", push.icon)
            val callUrl = assertNotNull(push.url)
            val webToken = callUrl.substringAfter("#")
            assertTrue(webToken.isNotBlank())

            val redeemResponse =
                client.post("/call/redeem") {
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(RedeemCallSessionRequest(webToken)))
                }
            assertEquals(HttpStatusCode.OK, redeemResponse.status)
            val redeemed = json.decodeFromString<RedeemCallSessionResponse>(redeemResponse.bodyAsText())
            assertEquals(created.sessionId, redeemed.sessionId)
            assertEquals("+86 13800138000", redeemed.callerNumber)
            assertEquals("张三", redeemed.callerName)

            val androidWs =
                wsClient.webSocketSession("/call/ws/android/${created.sessionId}") {
                    header(HttpHeaders.Authorization, "Bearer $androidJwt")
                }
            val webWs = wsClient.webSocketSession("/call/ws/web/${created.sessionId}")
            webWs.send(Frame.Text(json.encodeToString(CallControlMessage(type = "auth", token = redeemed.wsToken))))

            val webFirst = json.decodeFromString<CallControlMessage>((webWs.incoming.receive() as Frame.Text).readText())
            val webSecond = json.decodeFromString<CallControlMessage>((webWs.incoming.receive() as Frame.Text).readText())
            val webTypes = setOf(webFirst.type, webSecond.type)
            assertEquals(setOf("ready", "peer"), webTypes)

            val androidPeerMsg =
                json.decodeFromString<CallControlMessage>((androidWs.incoming.receive() as Frame.Text).readText())
            assertEquals("peer", androidPeerMsg.type)
            assertEquals(true, androidPeerMsg.connected)

            val secondToken = assertNotNull(capturedPushes.last().url).substringAfter("#")
            val secondTicket = assertNotNull(sessionManager.redeemWebToken(secondToken))
            val secondWs = wsClient.webSocketSession("/call/ws/web/" + created.sessionId)
            secondWs.send(Frame.Text(json.encodeToString(CallControlMessage(type = "auth", token = secondTicket.wsToken))))
            repeat(2) { secondWs.incoming.receive() }

            // The first browser can still answer after the second browser connects.
            webWs.send(Frame.Text(json.encodeToString(CallControlMessage(type = "accept"))))
            val acceptMsg =
                json.decodeFromString<CallControlMessage>((androidWs.incoming.receive() as Frame.Text).readText())
            assertEquals("accept", acceptMsg.type)
            val dismissed = json.decodeFromString<CallControlMessage>((secondWs.incoming.receive() as Frame.Text).readText())
            assertEquals("answered_elsewhere", dismissed.reason)
            secondWs.close()

            androidWs.send(Frame.Text(json.encodeToString(CallControlMessage(type = "state", state = "OFFHOOK"))))
            val active = json.decodeFromString<CallControlMessage>((webWs.incoming.receive() as Frame.Text).readText())
            assertEquals("OFFHOOK", active.state)

            val key = CallControlMessage("dtmf", digit = "#", dtmfId = 7)
            webWs.send(Frame.Text(json.encodeToString(key)))
            val command = json.decodeFromString<CallControlMessage>((androidWs.incoming.receive() as Frame.Text).readText())
            assertEquals(key.copy(dtmfEpoch = 0), command)
            val result = CallControlMessage("dtmf_result", dtmfId = command.dtmfId, dtmfEpoch = command.dtmfEpoch, reason = "sent")
            androidWs.send(Frame.Text(json.encodeToString(result)))
            val ack = json.decodeFromString<CallControlMessage>((webWs.incoming.receive() as Frame.Text).readText())
            assertEquals(result, ack)

            // Bidirectional binary PCM frames
            val rxPcm = byteArrayOf(1, 2, 3, 4, 5, 6)
            androidWs.send(Frame.Binary(fin = true, data = rxPcm))
            val receivedByWeb = (webWs.incoming.receive() as Frame.Binary).readBytes()
            assertContentEquals(rxPcm, receivedByWeb)

            val txPcm = byteArrayOf(9, 8, 7, 6, 5, 4)
            webWs.send(Frame.Binary(fin = true, data = txPcm))
            val receivedByAndroid = (androidWs.incoming.receive() as Frame.Binary).readBytes()
            assertContentEquals(txPcm, receivedByAndroid)

            androidWs.close()
            webWs.close()
            sessionManager.close()
        }

    @Test
    fun `advertises QUIC and WebTransport endpoints and adds QUIC origin to call page CSP when enabled`() =
        testApplication {
            val quicConfig =
                CallQuicConfig(
                    host = "0.0.0.0",
                    port = 8443,
                    publicUrl = URI.create("https://wt.renkei.example:8443"),
                    certPath = "/etc/ssl/cert.pem",
                    keyPath = "/etc/ssl/key.pem",
                )
            val sessionManager = CallSessionManager(config = CallForwardingConfig(quic = quicConfig))
            val dispatcher =
                CallNotificationDispatcher(
                    subscribeRelationDAO = FakeSubscribeRelationDAO(),
                    notificationTargetDAO = FakeNotificationTargetDAO(),
                    barkNotifier =
                        object : BarkNotifier {
                            override suspend fun notifyNewMessage(
                                deviceKey: String,
                                messageID: Long,
                                message: BarkNotification,
                            ): BarkPushResult = BarkPushResult.Accepted(1000L)
                        },
                    barkConfig = null,
                )

            application {
                install(ContentNegotiation) { json() }
                install(Authentication) {
                    jwt("auth-jwt") {
                        verifier(JWT.require(Algorithm.HMAC256(jwtSecret)).build())
                        validate { credential -> JWTPrincipal(credential.payload) }
                    }
                }
                configureSockets()
                routing {
                    publicCallRoutes(sessionManager)
                    authenticate("auth-jwt") {
                        authenticatedCallRoutes(sessionManager, dispatcher)
                    }
                }
            }

            val pageResponse = client.get("/call")
            assertEquals(HttpStatusCode.OK, pageResponse.status)
            val csp = assertNotNull(pageResponse.headers["Content-Security-Policy"])
            assertTrue(csp.contains("https://wt.renkei.example:8443"))

            val androidJwt =
                JWT.create()
                    .withClaim("device_id", "android-device-quic")
                    .sign(Algorithm.HMAC256(jwtSecret))
            val createResponse =
                client.post("/call/sessions") {
                    header(HttpHeaders.Authorization, "Bearer $androidJwt")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(CreateCallSessionRequest("+86 13900139000", "SPEAKERPHONE")))
                }
            assertEquals(HttpStatusCode.Created, createResponse.status)
            val created = json.decodeFromString<CreateCallSessionResponse>(createResponse.bodyAsText())
            assertEquals("opus", created.codec)
            assertEquals("https://wt.renkei.example:8443", created.quicUrl)

            sessionManager.close()
        }
}

private class FakeSubscribeRelationDAO : SubcribeRelationDAO {
    override suspend fun subscribe(
        providerDeviceID: String,
        subcriberDeviceID: String,
    ): Boolean = true

    override suspend fun unsubscribe(
        providerDeviceID: String,
        subcriberDeviceID: String,
    ): Boolean = true

    override suspend fun isSubscribed(
        providerDeviceID: String,
        subcriberDeviceID: String,
    ): Boolean = true

    override suspend fun getSubcribers(providerDeviceID: String): List<Pair<String, DevicePlatform>> =
        listOf("ios-device-1" to DevicePlatform.IOS, "ios-device-2" to DevicePlatform.IOS)
}

private class FakeNotificationTargetDAO : NotificationTargetDAO {
    override suspend fun upsert(
        deviceUniqueID: String,
        provider: NotificationProvider,
        target: String,
    ) = Unit

    override suspend fun delete(
        deviceUniqueID: String,
        provider: NotificationProvider,
    ): Boolean = true

    override suspend fun getTarget(
        deviceUniqueID: String,
        provider: NotificationProvider,
    ): String = "bark-key-" + deviceUniqueID
}
