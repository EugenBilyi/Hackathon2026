package dev.wearable.watch

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingBudgetTest {
    @Test
    fun acceptsExactQuotaWithFreeDiskHeadroom() {
        assertTrue(RecordingBudget.allows(
            RecordingBudget.MAX_BYTES - 100, 80, 20,
            RecordingBudget.FREE_RESERVE_BYTES + 21,
        ))
    }

    @Test
    fun rejectsQuotaOverflowIncludingPartialFile() {
        assertFalse(RecordingBudget.allows(
            RecordingBudget.MAX_BYTES - 100, 80, 21,
            RecordingBudget.FREE_RESERVE_BYTES + 100,
        ))
        assertFalse(RecordingBudget.fitsQuota(RecordingBudget.MAX_BYTES - 100, 80, 21))
    }

    @Test
    fun rejectsDiskAtOrBelowReserve() {
        assertFalse(RecordingBudget.allows(0, 0, 20, RecordingBudget.FREE_RESERVE_BYTES + 20))
        assertFalse(RecordingBudget.allows(0, 0, 1, 0))
    }

    @Test
    fun rejectsInvalidAccountingWithoutOverflow() {
        assertFalse(RecordingBudget.allows(-1, 0, 0, Long.MAX_VALUE))
        assertFalse(RecordingBudget.allows(Long.MAX_VALUE, 0, 1, Long.MAX_VALUE))
    }
}