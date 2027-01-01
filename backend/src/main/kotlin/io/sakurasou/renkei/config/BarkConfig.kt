package io.sakurasou.renkei.config

import io.ktor.server.application.Application
import io.ktor.server.config.ApplicationConfig
import java.net.URI
import java.time.Duration

data class BarkConfig(
    val baseURL: URI,
    val publicBaseURL: URI,
    val title: String,
    val group: String,
    val smsGroup: String = defaultCategoryGroup(group, SMS_GROUP_SUFFIX),
    val callGroup: String = defaultCategoryGroup(group, CALL_GROUP_SUFFIX),
    val icon: URI? = defaultIconURL(publicBaseURL),
    val smsIcon: URI? = defaultCategoryIconURL(publicBaseURL, icon, SMS_ICON_PATH),
    val callIcon: URI? = defaultCategoryIconURL(publicBaseURL, icon, CALL_ICON_PATH),
    val encryptionKey: String,
    val requestTimeout: Duration,
    val messageLinkTTL: Duration,
) {
    init {
        requireSecureHttpURL(baseURL, "Bark base URL")
        requireSecureHttpURL(publicBaseURL, "Bark public base URL")
        require(baseURL.userInfo == null) { "Bark base URL must not contain credentials" }
        require(baseURL.query == null && baseURL.fragment == null) {
            "Bark base URL must not contain a query or fragment"
        }
        require(publicBaseURL.userInfo == null) { "Bark public base URL must not contain credentials" }
        require(publicBaseURL.query == null && publicBaseURL.fragment == null) {
            "Bark public base URL must not contain a query or fragment"
        }
        require(title.isNotBlank()) { "Bark notification title is required" }
        require(title.toByteArray(Charsets.UTF_8).size <= MAX_TITLE_BYTES) {
            "Bark notification title must not exceed $MAX_TITLE_BYTES UTF-8 bytes"
        }
        requireValidGroup(group, "Bark notification group")
        requireValidGroup(smsGroup, "Bark SMS notification group")
        requireValidGroup(callGroup, "Bark call notification group")
        icon?.let { requireValidIconURL(it, "Bark icon URL") }
        smsIcon?.let { requireValidIconURL(it, "Bark SMS icon URL") }
        callIcon?.let { requireValidIconURL(it, "Bark call icon URL") }
        require(encryptionKey.length == ENCRYPTION_KEY_LENGTH && encryptionKey.all { it.code in 0x20..0x7E }) {
            "Bark encryption key must contain exactly $ENCRYPTION_KEY_LENGTH printable ASCII characters"
        }
        require(!requestTimeout.isZero && !requestTimeout.isNegative) { "Bark request timeout must be positive" }
        require(!messageLinkTTL.isZero && !messageLinkTTL.isNegative) { "Bark message link TTL must be positive" }
    }

    val pushEndpoint: URI = URI.create("${baseURL.toString().trimEnd('/')}/push")

    fun messageURL(token: String): URI = URI.create("${publicBaseURL.toString().trimEnd('/')}/notification-message#$token")

    fun callURL(token: String): URI = URI.create("${publicBaseURL.toString().trimEnd('/')}/call#$token")

    private fun requireValidGroup(
        value: String,
        label: String,
    ) {
        require(value.isNotBlank()) { "$label is required" }
        require(value.toByteArray(Charsets.UTF_8).size <= MAX_GROUP_BYTES) {
            "$label must not exceed $MAX_GROUP_BYTES UTF-8 bytes"
        }
    }

    private fun requireValidIconURL(
        uri: URI,
        label: String,
    ) {
        requireSecureHttpURL(uri, label)
        require(uri.userInfo == null) { "$label must not contain credentials" }
        require(uri.fragment == null) { "$label must not contain a fragment" }
        require(uri.toString().toByteArray(Charsets.UTF_8).size <= MAX_ICON_URL_BYTES) {
            "$label must not exceed $MAX_ICON_URL_BYTES UTF-8 bytes"
        }
    }

    private fun requireSecureHttpURL(
        uri: URI,
        label: String,
    ) {
        require(uri.isAbsolute && uri.host != null) { "$label must be an absolute URL" }
        val isHTTPS = uri.scheme.equals("https", ignoreCase = true)
        val isLoopbackHTTP =
            uri.scheme.equals("http", ignoreCase = true) &&
                uri.host.lowercase() in setOf("localhost", "127.0.0.1", "::1")
        require(isHTTPS || isLoopbackHTTP) {
            "$label must use HTTPS (HTTP is allowed only for loopback development URLs)"
        }
    }

    companion object {
        private const val ENCRYPTION_KEY_LENGTH = 32
        private const val MAX_TITLE_BYTES = 128
        private const val MAX_GROUP_BYTES = 64
        private const val MAX_ICON_URL_BYTES = 512
        private const val DEFAULT_ICON_PATH = "/assets/icon.png"
        private const val SMS_ICON_PATH = "/assets/icon-sms.png"
        private const val CALL_ICON_PATH = "/assets/icon-call.png"
        private const val SMS_GROUP_SUFFIX = "短信"
        private const val CALL_GROUP_SUFFIX = "通话"

        fun defaultIconURL(publicBaseURL: URI): URI = assetURL(publicBaseURL, DEFAULT_ICON_PATH)

        fun defaultSmsIconURL(publicBaseURL: URI): URI = assetURL(publicBaseURL, SMS_ICON_PATH)

        fun defaultCallIconURL(publicBaseURL: URI): URI = assetURL(publicBaseURL, CALL_ICON_PATH)

        fun defaultCategoryGroup(
            group: String,
            suffix: String,
        ): String {
            val candidate = "$group $suffix"
            return if (candidate.toByteArray(Charsets.UTF_8).size <= MAX_GROUP_BYTES) candidate else group
        }

        private fun defaultCategoryIconURL(
            publicBaseURL: URI,
            baseIcon: URI?,
            assetPath: String,
        ): URI? =
            when {
                baseIcon == null -> null
                baseIcon == defaultIconURL(publicBaseURL) -> assetURL(publicBaseURL, assetPath)
                else -> baseIcon
            }

        private fun assetURL(
            publicBaseURL: URI,
            assetPath: String,
        ): URI = URI.create("${publicBaseURL.toString().trimEnd('/')}$assetPath")
    }
}

fun Application.loadBarkConfig(): BarkConfig? {
    val config = environment.config.config("bark")
    if (!config.optionalBoolean("enabled", default = false)) return null

    val timeoutMillis = config.requiredString("timeoutMillis").toLongOrNull()
    require(timeoutMillis != null && timeoutMillis > 0) { "Bark timeoutMillis must be a positive integer" }
    val messageLinkTTLSeconds = config.requiredString("messageLinkTtlSeconds").toLongOrNull()
    require(messageLinkTTLSeconds != null && messageLinkTTLSeconds > 0) {
        "Bark messageLinkTtlSeconds must be a positive integer"
    }

    val publicBaseURL = URI.create(config.requiredString("publicBaseUrl"))
    val group = config.requiredString("group")
    val smsGroup = config.optionalString("smsGroup") ?: BarkConfig.defaultCategoryGroup(group, "短信")
    val callGroup = config.optionalString("callGroup") ?: BarkConfig.defaultCategoryGroup(group, "通话")
    val defaultBaseIcon = BarkConfig.defaultIconURL(publicBaseURL)
    val icon = config.optionalIconURL("icon", defaultValue = defaultBaseIcon)
    val smsIconDefault =
        when {
            icon == null -> null
            icon == defaultBaseIcon -> BarkConfig.defaultSmsIconURL(publicBaseURL)
            else -> icon
        }
    val callIconDefault =
        when {
            icon == null -> null
            icon == defaultBaseIcon -> BarkConfig.defaultCallIconURL(publicBaseURL)
            else -> icon
        }
    val smsIcon = config.optionalIconURL("smsIcon", defaultValue = smsIconDefault)
    val callIcon = config.optionalIconURL("callIcon", defaultValue = callIconDefault)

    return BarkConfig(
        baseURL = URI.create(config.requiredString("baseUrl")),
        publicBaseURL = publicBaseURL,
        title = config.requiredString("title"),
        group = group,
        smsGroup = smsGroup,
        callGroup = callGroup,
        icon = icon,
        smsIcon = smsIcon,
        callIcon = callIcon,
        encryptionKey = config.requiredString("encryptionKey"),
        requestTimeout = Duration.ofMillis(timeoutMillis),
        messageLinkTTL = Duration.ofSeconds(messageLinkTTLSeconds),
    )
}

private fun ApplicationConfig.requiredString(path: String): String =
    property(path).getString().trim().also {
        require(it.isNotEmpty()) { "Bark configuration '$path' is required" }
    }

private fun ApplicationConfig.optionalString(path: String): String? =
    propertyOrNull(path)?.getString()?.trim()?.takeIf(String::isNotEmpty)

private fun ApplicationConfig.optionalIconURL(
    path: String,
    defaultValue: URI?,
): URI? {
    val raw = optionalString(path) ?: return defaultValue
    if (raw.lowercase() in DISABLED_ICON_VALUES) return null
    return URI.create(raw)
}

private fun ApplicationConfig.optionalBoolean(
    path: String,
    default: Boolean,
): Boolean = propertyOrNull(path)?.getString()?.toBooleanStrictOrNull() ?: default

private val DISABLED_ICON_VALUES = setOf("none", "off", "disabled")
