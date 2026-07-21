package dev.tyler.lightledger.simplefin

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LedgerJobsTest {

    @Test fun watermarkAdvancesOnlyOnACleanSync() {
        // A clean sync advances the data watermark.
        assertTrue(shouldAdvanceWatermark(SyncOutcome(newCount = 3, errors = emptyList())))

        // A 200-with-errors response (reauth needed / subscription lapse) withholds the affected
        // account's transactions — the watermark must NOT advance, or an outage longer than the
        // 7-day overlap would permanently skip those days once the connection is fixed.
        assertFalse(shouldAdvanceWatermark(SyncOutcome(newCount = 0, errors = listOf("reauthenticate account X"))))
        assertFalse(shouldAdvanceWatermark(SyncOutcome(newCount = 5, errors = listOf("subscription lapsed"))))
    }
}
