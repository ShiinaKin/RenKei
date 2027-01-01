package io.sakurasou.renkei.call.bridge

import kotlinx.serialization.Serializable

@Serializable
enum class CallAudioMode {
    AUTO,
    TELEPHONY_DIRECT,
    SPEAKERPHONE,
}

data class CallAudioCapabilities(
    val hasRecordAudio: Boolean = false,
    val hasAnswerPhoneCalls: Boolean = false,
    val hasCaptureAudioOutput: Boolean = false,
    val hasModifyPhoneState: Boolean = false,
    val hasControlInCallExperience: Boolean = false,
    val hasTelephonyTxDevice: Boolean = false,
    val hasVoiceCallInputDevice: Boolean = false,
) {
    val canDirectTelephonyTx: Boolean
        get() = hasTelephonyTxDevice && (hasModifyPhoneState || hasCaptureAudioOutput)

    fun resolveEffectiveMode(preferred: CallAudioMode): CallAudioMode =
        when (preferred) {
            CallAudioMode.SPEAKERPHONE -> CallAudioMode.SPEAKERPHONE
            CallAudioMode.TELEPHONY_DIRECT ->
                if (hasTelephonyTxDevice) CallAudioMode.TELEPHONY_DIRECT else CallAudioMode.SPEAKERPHONE
            CallAudioMode.AUTO ->
                if (hasCaptureAudioOutput && hasTelephonyTxDevice) {
                    CallAudioMode.TELEPHONY_DIRECT
                } else {
                    CallAudioMode.SPEAKERPHONE
                }
        }
}

enum class CallBridgePhase {
    IDLE,
    STARTING,
    RINGING,
    ACTIVE,
    ERROR,
}

data class CallBridgeSnapshot(
    val phase: CallBridgePhase = CallBridgePhase.IDLE,
    val callerNumber: String = "",
    val callerName: String? = null,
    val sessionId: String? = null,
    val activeAudioMode: CallAudioMode? = null,
    val transportName: String? = null,
    val activeCodec: String? = null,
    val webPeerConnected: Boolean = false,
    val rxFrames: Long = 0,
    val txFrames: Long = 0,
    val statusMessage: String? = null,
    val isTestSession: Boolean = false,
) {
    val isRunning: Boolean
        get() = phase == CallBridgePhase.STARTING || phase == CallBridgePhase.RINGING || phase == CallBridgePhase.ACTIVE
}
