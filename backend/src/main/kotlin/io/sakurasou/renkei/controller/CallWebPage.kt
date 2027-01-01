package io.sakurasou.renkei.controller

import java.security.MessageDigest

internal object CallWebAssets {
    val cssBytes: ByteArray = loadResourceBytes("/static/call/call.css")
    val jsBytes: ByteArray = loadResourceBytes("/static/call/call.js")
    val workletBytes: ByteArray = loadResourceBytes("/static/call/audio-worklet.js")

    val cssVersion: String = shortSha256(cssBytes)
    val jsVersion: String = shortSha256(jsBytes)
    val workletVersion: String = shortSha256(workletBytes)

    val indexHtml: String =
        loadResourceBytes("/static/call/index.html")
            .toString(Charsets.UTF_8)
            .replace("__CSS_HASH__", cssVersion)
            .replace("__JS_HASH__", jsVersion)
            .replace("__WORKLET_HASH__", workletVersion)

    private fun loadResourceBytes(path: String): ByteArray =
        requireNotNull(CallWebAssets::class.java.getResourceAsStream(path)) {
            "Missing call web asset on classpath: $path"
        }.use { it.readBytes() }

    private fun shortSha256(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .take(6)
            .joinToString("") { "%02x".format(it) }
}
