package io.sakurasou.renkei.call.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.TelecomManager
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
) {
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    suspend fun acceptCall(): Boolean {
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

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    suspend fun endCall(): Boolean {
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

    private fun hasAnswerPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) ==
            PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "CallControlExecutor"
    }
}
