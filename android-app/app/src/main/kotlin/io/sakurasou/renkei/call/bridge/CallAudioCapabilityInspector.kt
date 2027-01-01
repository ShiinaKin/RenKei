package io.sakurasou.renkei.call.bridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CallAudioCapabilityInspector
@Inject
constructor(
    @ApplicationContext private val context: Context,
) {
    private val audioManager: AudioManager
        get() = context.getSystemService(AudioManager::class.java)

    fun inspect(): CallAudioCapabilities =
        CallAudioCapabilities(
            hasRecordAudio = hasPermission(Manifest.permission.RECORD_AUDIO),
            hasAnswerPhoneCalls = hasPermission(Manifest.permission.ANSWER_PHONE_CALLS),
            hasCaptureAudioOutput = hasPermission(PERMISSION_CAPTURE_AUDIO_OUTPUT),
            hasModifyPhoneState = hasPermission(PERMISSION_MODIFY_PHONE_STATE),
            hasControlInCallExperience = hasPermission(PERMISSION_CONTROL_INCALL_EXPERIENCE),
            hasTelephonyTxDevice = findTelephonyOutputDevice() != null,
            hasVoiceCallInputDevice = findTelephonyInputDevice() != null,
        )

    fun findTelephonyOutputDevice(): AudioDeviceInfo? =
        audioManager
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }

    fun findTelephonyInputDevice(): AudioDeviceInfo? =
        audioManager
            .getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }

    fun findSpeakerOutputDevice(): AudioDeviceInfo? =
        audioManager.availableCommunicationDevices
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?: audioManager
                .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val PERMISSION_CAPTURE_AUDIO_OUTPUT = "android.permission.CAPTURE_AUDIO_OUTPUT"
        const val PERMISSION_MODIFY_PHONE_STATE = "android.permission.MODIFY_PHONE_STATE"
        const val PERMISSION_CONTROL_INCALL_EXPERIENCE = "android.permission.CONTROL_INCALL_EXPERIENCE"
    }
}
