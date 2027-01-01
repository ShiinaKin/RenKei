package io.sakurasou.renkei.call.bridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat

internal class CallStateMonitor(
    private val context: Context,
) {
    private var callback: TelephonyCallback? = null

    fun start(onStateChanged: (Int) -> Unit): Boolean {
        stop()
        val granted =
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        val telephony = context.getSystemService(TelephonyManager::class.java)
        val listener =
            object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    onStateChanged(state)
                }
            }
        val registered =
            runCatching {
                telephony.registerTelephonyCallback(context.mainExecutor, listener)
                true
            }.onFailure {
                Log.w(TAG, "Unable to register TelephonyCallback", it)
            }.getOrDefault(false)
        if (registered) {
            callback = listener
        }
        return registered
    }

    fun stop() {
        val registered = callback ?: return
        callback = null
        val telephony = context.getSystemService(TelephonyManager::class.java)
        runCatching { telephony.unregisterTelephonyCallback(registered) }
            .onFailure { Log.w(TAG, "Unable to unregister TelephonyCallback", it) }
    }

    private companion object {
        const val TAG = "CallStateMonitor"
    }
}
