package io.sakurasou.renkei.consumer

import android.util.Log
import io.sakurasou.renkei.module.IoDispatcher
import io.sakurasou.renkei.module.dao.IncomingCallEventDAO
import io.sakurasou.renkei.module.dao.SMSEventDAO
import io.sakurasou.renkei.module.dao.BATCH_SIZE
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
import kotlinx.coroutines.delay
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
            poll("queue") {
                if (drainBatches { pollDatabases() }) {
                    // Yield between bursts without making a full queue wait 30 seconds.
                    delay(BURST_PAUSE_MILLIS)
                    notifyNewEvent()
                }
            }
        }
    }

    private suspend fun pollDatabases(): Boolean {
        var more = false
        // Unregistered devices have no destination. Do not spend the delivery retry budget.
        if (!eventConsumer.isRegistered()) return false
        poll("call") {
            incomingCallEventDAO.recoverExpiredBridges()
            val batch = incomingCallEventDAO.findPending()
            for (event in batch) {
                incomingCallEventDAO.updateStatus(event.id, BaseEvent.Status.SENDING)
                when (val outcome = attempt(event) { eventConsumer.onIncomingCallEvent(event) }) {
                    AttemptOutcome.Succeeded ->
                        incomingCallEventDAO.updateStatus(event.id, BaseEvent.Status.SENT)
                    AttemptOutcome.Unregistered -> {
                        incomingCallEventDAO.updateStatus(event.id, BaseEvent.Status.WAITING)
                        return@poll
                    }
                    is AttemptOutcome.Failed ->
                        incomingCallEventDAO.recordFailure(
                            event.id,
                            outcome.failure.status,
                            outcome.failure.nextRetryAt,
                            outcome.failure.error,
                        )
                }
            }
            if (batch.size == BATCH_SIZE) more = true
        }
        poll("sms") {
            val batch = smsEventDAO.findPending()
            for (event in batch) {
                smsEventDAO.updateSMSEventStatus(event.id, BaseEvent.Status.SENDING)
                when (val outcome = attempt(event) { eventConsumer.onSMSEvent(event) }) {
                    AttemptOutcome.Succeeded ->
                        smsEventDAO.updateSMSEventStatus(event.id, BaseEvent.Status.SENT)
                    AttemptOutcome.Unregistered -> {
                        smsEventDAO.updateSMSEventStatus(event.id, BaseEvent.Status.WAITING)
                        return@poll
                    }
                    is AttemptOutcome.Failed ->
                        smsEventDAO.recordFailure(
                            event.id,
                            outcome.failure.status,
                            outcome.failure.nextRetryAt,
                            outcome.failure.error,
                        )
                }
            }
            if (batch.size == BATCH_SIZE) more = true
        }
        return more
    }

    private suspend fun poll(
        kind: String,
        block: suspend () -> Unit,
    ) {
        runCatching {
            block()
        }.onFailure { error ->
            if (error is CancellationException || error is Error) throw error
            Log.e(TAG, "Failed to poll $kind events", error)
        }
    }

    private suspend fun attempt(
        event: BaseEvent,
        send: suspend () -> Unit,
    ): AttemptOutcome =
        when (val error = runCatching { send() }.exceptionOrNull()) {
            null -> AttemptOutcome.Succeeded
            is RegistrationRequired -> AttemptOutcome.Unregistered
            else -> AttemptOutcome.Failed(deliveryFailure(event.retryCount, error, System.currentTimeMillis()))
        }

    private companion object {
        const val TAG = "EventDatabaseListener"
        const val POLL_INTERVAL_MILLIS = 30_000L
        const val BURST_PAUSE_MILLIS = 1_000L
    }
}

private const val BATCH_BUDGET = 5

internal suspend fun drainBatches(pollNext: suspend () -> Boolean): Boolean {
    repeat(BATCH_BUDGET) {
        if (!pollNext()) return false
    }
    return true
}

private sealed interface AttemptOutcome {
    data object Succeeded : AttemptOutcome

    data object Unregistered : AttemptOutcome

    data class Failed(
        val failure: DeliveryFailure,
    ) : AttemptOutcome
}

internal data class DeliveryFailure(
    val status: BaseEvent.Status,
    val nextRetryAt: Long,
    val error: String,
)

internal fun deliveryFailure(
    attempts: Int,
    error: Throwable,
    now: Long,
): DeliveryFailure {
    if (error is CancellationException || error is RegistrationRequired || error is Error) throw error
    val code = (error as? ServerRequestException)?.statusCode
    val permanent =
        attempts >= MAX_RETRY_ATTEMPTS ||
            (code != null && code in HTTP_CLIENT_ERROR_RANGE && code !in RETRYABLE_CLIENT_STATUSES)
    val delay =
        (BASE_RETRY_DELAY_MILLIS shl attempts.coerceIn(0, MAX_BACKOFF_SHIFT))
            .coerceAtMost(MAX_RETRY_DELAY_MILLIS)
    return DeliveryFailure(
        if (permanent) BaseEvent.Status.PERMANENT_FAILURE else BaseEvent.Status.FAILED,
        if (permanent) 0 else now + delay,
        code?.let { "HTTP $it" } ?: error.javaClass.simpleName,
    )
}

private const val MAX_RETRY_ATTEMPTS = 11
private const val BASE_RETRY_DELAY_MILLIS = 30_000L
private const val MAX_RETRY_DELAY_MILLIS = 3_600_000L
private const val MAX_BACKOFF_SHIFT = 7
private val HTTP_CLIENT_ERROR_RANGE = 400..499
private val RETRYABLE_CLIENT_STATUSES = setOf(401, 403, 408, 425, 429)
