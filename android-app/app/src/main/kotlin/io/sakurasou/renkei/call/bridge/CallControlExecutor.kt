package io.sakurasou.renkei.call.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.Call
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import io.sakurasou.renkei.root.RootShell
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CallControlExecutor
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val rootShell: RootShell,
    private val activeCallRegistry: ActiveCallRegistry,
) {
    internal suspend fun acceptCall(target: BridgeCall): Boolean {
        val call = activeCallRegistry.resolve(target)
        return when {
            call == null -> allowsLegacyControl(target) && acceptLegacyCall()
            call.state != Call.STATE_RINGING -> false
            else -> runCatching { call.answer(VideoProfile.STATE_AUDIO_ONLY) }
                .onFailure { Log.w(TAG, "Unable to answer the selected call", it) }.isSuccess
        }
    }

    private fun allowsLegacyControl(target: BridgeCall): Boolean {
        val allowed = activeCallRegistry.allowsLegacyControl()
        Log.w(TAG, "No matching Telecom call, legacyAllowed=$allowed, hasCreationTime=${target.createdAt > 0L}")
        return allowed
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private suspend fun acceptLegacyCall(): Boolean {
        val telecom = context.getSystemService(TelecomManager::class.java)
        val nativeAccepted =
            if (hasAnswerPermission()) {
                runCatching {
                    telecom.acceptRingingCall()
                    true
                }.onFailure { error ->
                    Log.w(TAG, "TelecomManager.acceptRingingCall failed, falling back to root", error)
                }.getOrDefault(false)
            } else {
                false
            }
        return if (nativeAccepted) {
            true
        } else {
            rootShell.execute("input keyevent KEYCODE_CALL").isSuccess
        }
    }

    internal suspend fun endCall(target: BridgeCall, reject: Boolean): Boolean {
        return runCatching { activeCallRegistry.endSelectedCall(target, reject) }
            .onFailure { Log.w(TAG, "Unable to end the selected call", it) }
            .getOrDefault(false) ?: (allowsLegacyControl(target) && endLegacyCall())
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private suspend fun endLegacyCall(): Boolean {
        val telecom = context.getSystemService(TelecomManager::class.java)
        val nativeEnded =
            if (hasAnswerPermission()) {
                runCatching { telecom.endCall() }
                    .onFailure { error ->
                        Log.w(TAG, "TelecomManager.endCall failed, falling back to root", error)
                    }.getOrDefault(false)
            } else {
                false
            }
        return if (nativeEnded) {
            true
        } else {
            rootShell.execute("input keyevent KEYCODE_ENDCALL").isSuccess
        }
    }

    internal suspend fun sendDtmf(target: BridgeCall, digit: Char): ToneResult =
        activeCallRegistry.sendDtmf(target, digit) { error ->
            Log.w(TAG, "Telecom DTMF error", error)
        }

    private fun hasAnswerPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) ==
            PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "CallControlExecutor"
    }
}

// null means there is no native result. Only then may the executor consider legacy control.
internal fun ActiveCallRegistry.endSelectedCall(target: BridgeCall, reject: Boolean): Boolean? {
    val call = resolve(target)
    return when {
        call != null -> call.endSelectedCall(reject)
        target.selected?.removed == true -> true
        else -> null
    }
}

internal fun TelecomCallHandle.endSelectedCall(reject: Boolean): Boolean {
    return when (state) {
        Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED -> true
        Call.STATE_RINGING -> {
            this.reject(false, null)
            true
        }
        Call.STATE_CONNECTING, Call.STATE_ACTIVE, Call.STATE_HOLDING -> {
            if (!reject) disconnect()
            !reject
        }
        else -> false
    }
}
