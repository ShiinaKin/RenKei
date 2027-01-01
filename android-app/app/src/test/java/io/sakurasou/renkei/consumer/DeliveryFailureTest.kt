package io.sakurasou.renkei.consumer

import io.sakurasou.renkei.module.entity.BaseEvent
import io.sakurasou.renkei.network.ServerRequestException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Test

class DeliveryFailureTest {
    @Test
    fun drainsFullPagesUntilPartialPageOrBudget() = kotlinx.coroutines.runBlocking {
        var calls = 0
        assertEquals(false, drainBatches { ++calls < 3 })
        assertEquals(3, calls)
        calls = 0
        assertEquals(true, drainBatches { calls++; true })
        assertEquals(5, calls)
    }

    @Test
    fun backsOffAndRedactsErrorBodies() {
        assertEquals(30_001L, deliveryFailure(0, IOException(), 1).nextRetryAt)
        assertEquals(60_001L, deliveryFailure(1, IOException(), 1).nextRetryAt)
        assertEquals(3_600_001L, deliveryFailure(10, IOException(), 1).nextRetryAt)
        assertEquals(BaseEvent.Status.PERMANENT_FAILURE, deliveryFailure(11, IOException(), 1).status)
        val rejected = deliveryFailure(0, ServerRequestException(400, "sensitive"), 1)
        assertEquals(BaseEvent.Status.PERMANENT_FAILURE, rejected.status)
        assertEquals("HTTP 400", rejected.error)
        for (code in listOf(401, 408, 429, 503)) {
            assertEquals(BaseEvent.Status.FAILED, deliveryFailure(0, ServerRequestException(code, ""), 1).status)
        }
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNotDeliveryFailure() {
        deliveryFailure(0, CancellationException(), 1)
    }

    @Test(expected = RegistrationRequired::class)
    fun registrationRequiredIsNotDeliveryFailure() {
        deliveryFailure(0, RegistrationRequired(), 1)
    }
}
