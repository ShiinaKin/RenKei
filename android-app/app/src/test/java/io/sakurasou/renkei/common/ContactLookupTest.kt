package io.sakurasou.renkei.common

import io.sakurasou.renkei.call.IncomingCallReceiptStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactLookupTest {
    @Test
    fun lookupCandidateRequiresDigitAndKnownCaller() {
        assertTrue(isContactLookupCandidate("+86 13800138000"))
        assertTrue(isContactLookupCandidate("10086"))
        assertFalse(isContactLookupCandidate(""))
        assertFalse(isContactLookupCandidate("   "))
        assertFalse(isContactLookupCandidate(IncomingCallReceiptStore.UNKNOWN_CALLER))
        assertFalse(isContactLookupCandidate("RenKei 语音自测"))
    }

    @Test
    fun normalizeAndFormatAvoidDuplicateNumberAndTrim() {
        assertEquals("张三", normalizeContactDisplayName("  张三  ", "13800138000"))
        assertNull(normalizeContactDisplayName("13800138000", "13800138000"))
        assertNull(normalizeContactDisplayName("   ", "13800138000"))

        assertEquals("张三 (+86 13800138000)", formatContactDisplay("+86 13800138000", "张三"))
        assertEquals("+86 13800138000", formatContactDisplay("+86 13800138000", null))
        assertEquals("+86 13800138000", formatContactDisplay("+86 13800138000", "+86 13800138000"))
        assertEquals(IncomingCallReceiptStore.UNKNOWN_CALLER, formatContactDisplay("   ", null))
    }

    @Test
    fun normalizeCapsLongDisplayNames() {
        val longName = "A".repeat(100)
        val normalized = normalizeContactDisplayName(longName, "13800138000")
        assertEquals(MAX_CONTACT_DISPLAY_NAME_LENGTH, normalized?.length)
    }
}
