package io.sakurasou.renkei.settings

import io.sakurasou.renkei.call.bridge.CallAudioMode
import kotlinx.serialization.Serializable

@Serializable
data class AppSettings(
    val serverAddress: String = "",
    val serverPort: Int = DEFAULT_SERVER_PORT,
    val identifier: String = "",
    val token: String = "",
    val rootKeepAliveEnabled: Boolean = false,
    val callForwardingEnabled: Boolean = false,
    val callAudioMode: CallAudioMode = CallAudioMode.AUTO,
) {
    companion object {
        const val DEFAULT_SERVER_PORT = 443
    }
}
