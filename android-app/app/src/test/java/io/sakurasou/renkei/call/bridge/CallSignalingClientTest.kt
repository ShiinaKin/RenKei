package io.sakurasou.renkei.call.bridge

import io.sakurasou.renkei.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class CallSignalingClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: CallSignalingClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = CallSignalingClient(OkHttpClient(), Dispatchers.IO)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun createSessionPostsCallerAndAudioModeWithBearerAuth() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setResponseCode(201)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """
                        {
                          "sessionId": "sess-123",
                          "sampleRate": 16000,
                          "expiresAtEpochMillis": 999999,
                          "notifiedSubscribers": 1
                        }
                        """.trimIndent(),
                    ),
            )

            val response = client.createSession(settings(), "+86 13800138000", CallAudioMode.TELEPHONY_DIRECT)
            val request = server.takeRequest()
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject

            assertEquals("sess-123", response.sessionId)
            assertEquals(16_000, response.sampleRate)
            assertEquals(1, response.notifiedSubscribers)
            assertEquals("/call/sessions", request.path)
            assertEquals("Bearer device-token", request.getHeader("Authorization"))
            assertEquals("+86 13800138000", body.getValue("callerNumber").jsonPrimitive.content)
            assertEquals("TELEPHONY_DIRECT", body.getValue("audioMode").jsonPrimitive.content)
        }

    @Test
    fun notifySessionEndedPostsReason() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(204))

            client.notifySessionEnded(settings(), "sess-123", "cellular_idle")
            val request = server.takeRequest()
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject

            assertEquals("/call/sessions/sess-123/ended", request.path)
            assertEquals("Bearer device-token", request.getHeader("Authorization"))
            assertEquals("cellular_idle", body.getValue("reason").jsonPrimitive.content)
        }

    private fun settings(): AppSettings {
        val url = server.url("/")
        return AppSettings(
            serverAddress = "${url.scheme}://${url.host}",
            serverPort = url.port,
            identifier = "device-1",
            token = "device-token",
        )
    }
}
