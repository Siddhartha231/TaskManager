package com.daymark.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncLimitsTest {
    @Test
    void rejectsNegativeRequestSizes() {
        assertThrows(IllegalArgumentException.class, () -> SyncLimits.maxReceiptBytes(-1));
        assertThrows(IllegalArgumentException.class, () -> SyncLimits.maxReceiptBytes(Integer.MIN_VALUE));
    }

    @Test
    void enforcesMinimumFloorForEmptyAndSmallRequests() {
        assertEquals(SyncLimits.MIN_RECEIPT_BYTES, SyncLimits.maxReceiptBytes(0));
        assertEquals(SyncLimits.MIN_RECEIPT_BYTES, SyncLimits.maxReceiptBytes(17));
        assertEquals(SyncLimits.MIN_RECEIPT_BYTES, SyncLimits.maxReceiptBytes(10_240));
        assertEquals(SyncLimits.MIN_RECEIPT_BYTES + 6, SyncLimits.maxReceiptBytes(10_241));
    }

    @Test
    void coversSixXEscapedExpansionPlusServerAllowance() {
        int requestBytes = 80_130;
        int expected = 6 * requestBytes + SyncLimits.RECEIPT_METADATA_ALLOWANCE_BYTES;
        assertEquals(484_876, expected);
        assertEquals(expected, SyncLimits.maxReceiptBytes(requestBytes));
        assertTrue(SyncLimits.maxReceiptBytes(requestBytes) >= 240_274);
    }

    @Test
    void clampsAtAbsoluteCeilingWithoutIntegerOverflow() {
        assertEquals(SyncLimits.MAX_RECEIPT_BYTES, SyncLimits.maxReceiptBytes(SyncLimits.MAX_REQUEST_BYTES));
        assertEquals(SyncLimits.MAX_RECEIPT_BYTES, SyncLimits.maxReceiptBytes(SyncLimits.MAX_REQUEST_BYTES + 1));
        assertEquals(SyncLimits.MAX_RECEIPT_BYTES, SyncLimits.maxReceiptBytes(Integer.MAX_VALUE));
        assertEquals(12_587_008, SyncLimits.MAX_RECEIPT_BYTES);
    }
}
