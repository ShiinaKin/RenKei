package io.sakurasou.renkei.call.bridge

import java.util.concurrent.atomic.AtomicBoolean

internal class CallAudioGate {
    private val claimed = AtomicBoolean()
    private val requested = AtomicBoolean()
    private val closed = AtomicBoolean()

    val started get() = claimed.get()
    val acceptRequested get() = requested.get()

    @Volatile var accepted = false
    @Volatile var connected = false
    @Volatile var offHook = false

    fun begin() = !closed.get() && claimed.compareAndSet(false, true)

    fun requestAccept() = started && !closed.get() && requested.compareAndSet(false, true)

    fun canStart(test: Boolean) =
        !closed.get() && acceptRequested && accepted && connected && (test || offHook)

    fun close() = closed.set(true)
}
