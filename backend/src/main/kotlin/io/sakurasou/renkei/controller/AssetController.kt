package io.sakurasou.renkei.controller

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route

fun Route.publicAssetRoutes() {
    route("assets") {
        get("icon.png") { call.respondPngAsset(RENKEI_ICON_BYTES) }
        get("icon-sms.png") { call.respondPngAsset(RENKEI_SMS_ICON_BYTES) }
        get("icon-call.png") { call.respondPngAsset(RENKEI_CALL_ICON_BYTES) }
    }
}

private suspend fun ApplicationCall.respondPngAsset(bytes: ByteArray?) {
    if (bytes == null) {
        respond(HttpStatusCode.NotFound)
        return
    }
    response.header(HttpHeaders.CacheControl, ICON_CACHE_CONTROL)
    respondBytes(bytes, ContentType.Image.PNG, HttpStatusCode.OK)
}

private fun loadStaticAsset(resourcePath: String): ByteArray? =
    object {}.javaClass.getResourceAsStream(resourcePath)?.use { it.readBytes() }

private const val ICON_CACHE_CONTROL = "public, max-age=604800"
private val RENKEI_ICON_BYTES: ByteArray? = loadStaticAsset("/static/icon.png")
private val RENKEI_SMS_ICON_BYTES: ByteArray? = loadStaticAsset("/static/icon-sms.png")
private val RENKEI_CALL_ICON_BYTES: ByteArray? = loadStaticAsset("/static/icon-call.png")
