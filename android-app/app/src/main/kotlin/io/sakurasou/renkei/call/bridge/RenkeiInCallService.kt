package io.sakurasou.renkei.call.bridge

import android.content.Intent
import android.os.IBinder
import android.telecom.Call
import android.telecom.InCallService
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface TelecomCallHandle {
    val state: Int

    fun playDtmfTone(digit: Char)

    fun stopDtmfTone()

    fun answer(videoState: Int)

    fun reject(
        rejectWithMessage: Boolean,
        textMessage: String?,
    )

    fun disconnect()
}

private class AndroidTelecomCallHandle(
    private val call: Call,
) : TelecomCallHandle {
    override val state: Int
        get() = call.details.state

    override fun playDtmfTone(digit: Char) {
        call.playDtmfTone(digit)
    }

    override fun stopDtmfTone() {
        call.stopDtmfTone()
    }

    override fun answer(videoState: Int) {
        call.answer(videoState)
    }

    override fun reject(
        rejectWithMessage: Boolean,
        textMessage: String?,
    ) {
        call.reject(rejectWithMessage, textMessage)
    }

    override fun disconnect() {
        call.disconnect()
    }
}

@Singleton
class ActiveCallRegistry
@Inject
constructor() {
    private val lock = Any()
    private val handles = LinkedHashMap<Any, TelecomCallHandle>()
    private val bound = AtomicBoolean(false)
    private val dtmfMutex = Mutex()

    val isServiceBound: Boolean
        get() = bound.get()

    fun setServiceBound(isBound: Boolean) {
        bound.set(isBound)
        if (!isBound) {
            clear()
        }
    }

    fun register(
        key: Any,
        handle: TelecomCallHandle,
    ) {
        synchronized(lock) {
            handles[key] = handle
        }
    }

    fun unregister(key: Any) {
        synchronized(lock) {
            handles.remove(key)
        }
    }

    fun clear() {
        synchronized(lock) {
            handles.clear()
        }
    }

    fun findActiveCall(): TelecomCallHandle? =
        synchronized(lock) {
            val all = handles.values.toList()
            all.firstOrNull { it.state == Call.STATE_ACTIVE }
                ?: all.firstOrNull { it.state == Call.STATE_DIALING }
                ?: all.firstOrNull { it.state == Call.STATE_HOLDING }
        }

    fun findRingingCall(): TelecomCallHandle? =
        synchronized(lock) {
            handles.values.firstOrNull { it.state == Call.STATE_RINGING }
        }

    fun findControllableCall(): TelecomCallHandle? =
        synchronized(lock) {
            val all = handles.values.toList()
            all.firstOrNull { it.state == Call.STATE_ACTIVE }
                ?: all.firstOrNull { it.state == Call.STATE_RINGING }
                ?: all.firstOrNull { it.state == Call.STATE_DIALING || it.state == Call.STATE_CONNECTING }
                ?: all.firstOrNull { it.state == Call.STATE_HOLDING }
        }

    suspend fun sendDtmf(
        digit: Char,
        toneDurationMillis: Long = DTMF_TONE_DURATION_MILLIS,
        interDigitPauseMillis: Long = DTMF_INTER_DIGIT_PAUSE_MILLIS,
        onError: (Throwable) -> Unit = {},
    ): Boolean {
        val normalized = digit.uppercaseChar()
        if (normalized !in VALID_DTMF_DIGITS) return false
        return dtmfMutex.withLock {
            val call = findActiveCall() ?: return@withLock false
            val played = playToneSafely(call, normalized, toneDurationMillis, onError)
            if (played && interDigitPauseMillis > 0L) {
                delay(interDigitPauseMillis)
            }
            played
        }
    }

    private suspend fun playToneSafely(
        call: TelecomCallHandle,
        digit: Char,
        toneDurationMillis: Long,
        onError: (Throwable) -> Unit,
    ): Boolean =
        runCatching {
            call.playDtmfTone(digit)
            try {
                delay(toneDurationMillis)
            } finally {
                runCatching { call.stopDtmfTone() }.onFailure(onError)
            }
            true
        }.onFailure { error ->
            if (error is CancellationException) throw error
            onError(error)
        }.getOrDefault(false)

    companion object {
        const val DTMF_TONE_DURATION_MILLIS = 160L
        const val DTMF_INTER_DIGIT_PAUSE_MILLIS = 80L
        private val VALID_DTMF_DIGITS =
            setOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '*', '#', 'A', 'B', 'C', 'D')
    }
}

@AndroidEntryPoint
class RenkeiInCallService : InCallService() {
    @Inject
    lateinit var activeCallRegistry: ActiveCallRegistry

    private val callbacks: MutableMap<Call, Call.Callback> =
        Collections.synchronizedMap(IdentityHashMap())

    override fun onBind(intent: Intent?): IBinder? {
        val binder = super.onBind(intent)
        if (binder != null) {
            activeCallRegistry.setServiceBound(true)
            Log.i(TAG, "Bound to Telecom as non-UI InCallService")
        }
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearCallbacks()
        activeCallRegistry.setServiceBound(false)
        Log.i(TAG, "Unbound from Telecom InCallService")
        return super.onUnbind(intent)
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        activeCallRegistry.register(call, AndroidTelecomCallHandle(call))
        val callback =
            object : Call.Callback() {
                override fun onStateChanged(
                    changedCall: Call,
                    state: Int,
                ) {
                    if (state == Call.STATE_DISCONNECTED) {
                        removeCall(changedCall)
                    }
                }
            }
        callbacks[call] = callback
        call.registerCallback(callback)
        Log.d(TAG, "Tracked Telecom call added: state=${call.details.state}")
    }

    override fun onCallRemoved(call: Call) {
        removeCall(call)
        super.onCallRemoved(call)
    }

    private fun removeCall(call: Call) {
        callbacks.remove(call)?.let { callback ->
            runCatching { call.unregisterCallback(callback) }
                .onFailure { Log.d(TAG, "Unable to unregister call callback", it) }
        }
        activeCallRegistry.unregister(call)
    }

    private fun clearCallbacks() {
        val snapshot = synchronized(callbacks) { callbacks.entries.toList() }
        callbacks.clear()
        snapshot.forEach { (call, callback) ->
            runCatching { call.unregisterCallback(callback) }
                .onFailure { Log.d(TAG, "Unable to unregister call callback", it) }
        }
    }

    private companion object {
        const val TAG = "RenkeiInCallService"
    }
}
