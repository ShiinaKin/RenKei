package io.sakurasou.renkei.call.bridge

import android.content.Intent
import android.os.IBinder
import android.telecom.Call
import android.telecom.InCallService
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
import java.util.Collections
import java.util.IdentityHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface TelecomCallHandle {
    val state: Int
    val incomingCreatedAt: Long?
    val incomingNumber: String?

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
    override val incomingCreatedAt =
        call.details.takeIf { it.callDirection == Call.Details.DIRECTION_INCOMING }?.creationTimeMillis

    override val incomingNumber = call.details.handle?.schemeSpecificPart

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

internal enum class ToneResult { SENT, USE_AUDIO, FAILED }

internal class RegisteredCall(val handle: TelecomCallHandle) {
    @Volatile
    var removed = false
}

// Owned by one bridge only. Once selected, never switch to a different Telecom call.
internal class BridgeCall(val createdAt: Long, private val number: String? = null) {
    internal var selected: RegisteredCall? = null
    internal var ambiguous = false

    internal fun matches(call: TelecomCallHandle): Boolean {
        val incoming = call.incomingCreatedAt ?: return false
        return if (createdAt > 0L && incoming > 0L) {
            createdAt == incoming
        } else {
            call.state == Call.STATE_RINGING && !number.isNullOrBlank() && number == call.incomingNumber
        }
    }
}

@Singleton
class ActiveCallRegistry
@Inject
constructor() {
    private val lock = Any()
    private val handles = LinkedHashMap<Any, RegisteredCall>()
    private val dtmfMutex = Mutex()
    private var telecomObserved = false

    fun setServiceBound(isBound: Boolean) {
        synchronized(lock) {
            // Losing the binding does not imply that the phone call ended.
            if (isBound) telecomObserved = true else handles.clear()
        }
    }

    fun register(
        key: Any,
        handle: TelecomCallHandle,
    ) {
        synchronized(lock) {
            telecomObserved = true
            handles[key] = RegisteredCall(handle)
        }
    }

    fun unregister(key: Any) {
        synchronized(lock) {
            handles.remove(key)?.removed = true
        }
    }

    internal fun resolve(target: BridgeCall): TelecomCallHandle? =
        synchronized(lock) {
            val pinned = target.selected
            when {
                pinned != null -> pinned.handle.takeIf { pinned in handles.values }
                target.ambiguous -> null
                else -> select(target)
            }
        }

    private fun select(target: BridgeCall): TelecomCallHandle? {
        val matches = handles.values.filter { target.matches(it.handle) }
        val candidate = matches.singleOrNull()
        val missingTime = target.createdAt <= 0L || matches.any { (it.handle.incomingCreatedAt ?: 0L) <= 0L }
        target.ambiguous = matches.size > 1 || (missingTime && handles.size > 1)
        return candidate?.takeUnless { target.ambiguous }?.also { target.selected = it }?.handle
    }

    // A permission grant alone does not mean this ROM actually binds the service.
    internal fun allowsLegacyControl(): Boolean = synchronized(lock) { !telecomObserved }

    internal suspend fun sendDtmf(
        target: BridgeCall,
        digit: Char,
        toneDurationMillis: Long = DTMF_TONE_DURATION_MILLIS,
        interDigitPauseMillis: Long = DTMF_INTER_DIGIT_PAUSE_MILLIS,
        onError: (Throwable) -> Unit = {},
    ): ToneResult {
        val normalized = digit.uppercaseChar()
        if (normalized !in VALID_DTMF_DIGITS) return ToneResult.FAILED
        return dtmfMutex.withLock {
            val call = resolve(target)
            when {
                call == null && allowsLegacyControl() -> ToneResult.USE_AUDIO
                call == null || call.state != Call.STATE_ACTIVE -> ToneResult.FAILED
                else -> {
                    val result = playToneSafely(call, normalized, toneDurationMillis, onError)
                    if (result != ToneResult.USE_AUDIO && interDigitPauseMillis > 0L) {
                        delay(interDigitPauseMillis)
                    }
                    result
                }
            }
        }
    }

    private suspend fun playToneSafely(
        call: TelecomCallHandle,
        digit: Char,
        toneDurationMillis: Long,
        onError: (Throwable) -> Unit,
    ): ToneResult {
        val startFailure = runCatching { call.playDtmfTone(digit) }.exceptionOrNull()
        if (startFailure != null) {
            if (startFailure is CancellationException || startFailure is Error) throw startFailure
            onError(startFailure)
            return ToneResult.USE_AUDIO
        }
        val stopped: Boolean
        try {
            delay(toneDurationMillis)
        } finally {
            stopped = runCatching { call.stopDtmfTone() }.onFailure(onError).isSuccess
        }
        // A failed stop must not replay a digit that has already sounded.
        return if (stopped) ToneResult.SENT else ToneResult.FAILED
    }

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
        val hasCreationTime = call.details.creationTimeMillis > 0L
        Log.d(
            TAG,
            "Tracked Telecom call added: state=${call.details.state}, hasCreationTime=$hasCreationTime",
        )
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
        val snapshot = callbacks.drainCallbacks()
        snapshot.forEach { (call, callback) ->
            runCatching { call.unregisterCallback(callback) }
                .onFailure { Log.d(TAG, "Unable to unregister call callback", it) }
        }
    }

    private companion object {
        const val TAG = "RenkeiInCallService"
    }
}

internal fun <K, V> MutableMap<K, V>.drainCallbacks(): List<Pair<K, V>> =
    synchronized(this) {
        map { it.key to it.value }.also { clear() }
    }
