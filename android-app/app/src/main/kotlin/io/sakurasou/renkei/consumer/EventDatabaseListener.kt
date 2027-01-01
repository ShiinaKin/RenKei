package io.sakurasou.renkei.consumer

import android.util.Log
import io.sakurasou.renkei.module.IoDispatcher
import io.sakurasou.renkei.module.dao.IncomingCallEventDAO
import io.sakurasou.renkei.module.dao.SMSEventDAO
import io.sakurasou.renkei.module.entity.BaseEvent
import io.sakurasou.renkei.network.ServerRequestException
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Singleton
class EventDatabaseListener
@Inject
constructor(
    private val smsEventDAO: SMSEventDAO,
    private val incomingCallEventDAO: IncomingCallEventDAO,
    private val eventConsumer: EventConsumer,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val trigger = Channel<Unit>(Channel.CONFLATED)
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        trigger.trySend(Unit)
        scope.launch { listen() }
    }

    fun notifyNewEvent() {
        trigger.trySend(Unit)
    }

    private suspend fun listen() {
        while (currentCoroutineContext().isActive) {
            withTimeoutOrNull(POLL_INTERVAL_MILLIS) { trigger.receive() }
            poll("queue") { pollDatabases() }
        }
    }

    private suspend fun pollDatabases() {
        // Unregistered devices have no destination. Do not spend the delivery retry budget.
        if (!eventConsumer.isRegistered()) return
        poll("call") {
            incomingCallEventDAO.recoverExpiredBridges()
            incomingCallEventDAO.findPending().forEach { event ->
                incomingCallEventDAO.updateStatus(event.id, BaseEvent.Status.SENDING)
                val failure = attempt(event) { eventConsumer.onIncomingCallEvent(event) }
                if (failure == null) {
                    incomingCallEventDAO.updateStatus(event.id, BaseEvent.Status.SENT)
                } else {
                    incomingCallEventDAO.recordFailure(event.id, failure.status, failure.nextRetryAt, failure.error)
                }
            }
        }
        poll("sms") {
            smsEventDAO.findPending().forEach { event ->
                smsEventDAO.updateSMSEventStatus(event.id, BaseEvent.Status.SENDING)
                val failure = attempt(event) { eventConsumer.onSMSEvent(event) }
                if (failure == null) {
                    smsEventDAO.updateSMSEventStatus(event.id, BaseEvent.Status.SENT)
                } else {
                    smsEventDAO.recordFailure(event.id, failure.status, failure.nextRetryAt, failure.error)
                }
            }
        }
    }

    private suspend fun poll(kind: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "Failed to poll $kind events", error)
        }
    }

    private suspend fun attempt(event: BaseEvent, send: suspend () -> Unit): DeliveryFailure? =
        try {
            send()
            null
        } catch (error: Exception) {
            deliveryFailure(event.retryCount, error, System.currentTimeMillis())
        }

    private companion object {
        const val TAG = "EventDatabaseListener"
        const val POLL_INTERVAL_MILLIS = 30_000L
    }
}

internal data class DeliveryFailure(val status: BaseEvent.Status, val nextRetryAt: Long, val error: String)

internal fun deliveryFailure(attempts: Int, error: Exception, now: Long): DeliveryFailure {
    if (error is CancellationException) throw error
    val code = (error as? ServerRequestException)?.statusCode
    val permanent = attempts >= 11 ||
        (code != null && code in 400..499 && code !in setOf(401, 403, 408, 425, 429))
    val delay = (30_000L shl attempts.coerceIn(0, 7)).coerceAtMost(3_600_000L)
    return DeliveryFailure(
        if (permanent) BaseEvent.Status.PERMANENT_FAILURE else BaseEvent.Status.FAILED,
        if (permanent) 0 else now + delay,
        code?.let { "HTTP $it" } ?: error.javaClass.simpleName,
    )
}
