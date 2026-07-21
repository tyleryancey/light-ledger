package dev.tyler.lightledger.simplefin

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException

private const val SECONDS_PER_DAY = 24L * 3600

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

    @Test fun firstEverSyncLooksBackSixtyDays() {
        // No stored watermark -> first sync: 60-day lookback from now.
        val nowS = 1_000_000_000L
        assertEquals(nowS - 60L * SECONDS_PER_DAY, computeSyncStartEpochS(storedWatermarkS = null, nowS = nowS))
    }

    @Test fun subsequentSyncReFetchesTheSevenDayOverlapBeforeTheWatermark() {
        // A stored watermark -> re-fetch 7 days before it (absorb late settlements), ignoring now.
        val watermarkS = 900_000_000L
        val nowS = 1_000_000_000L
        assertEquals(watermarkS - 7L * SECONDS_PER_DAY, computeSyncStartEpochS(storedWatermarkS = watermarkS, nowS = nowS))
    }

    @Test fun cancellationClassifiesAsRethrow() {
        assertEquals(SyncFailureAction.Rethrow, classifySyncFailure(CancellationException("cancelled")))
    }

    @Test fun revokedTokenClassifiesAsFailWithReconnectPrompt() {
        val action = classifySyncFailure(SimpleFinHttpException(403, "forbidden"))
        assertEquals(SyncFailureAction.Fail(reason = "403", lastError = "Connection expired — reconnect."), action)
    }

    @Test fun otherClientErrorClassifiesAsFailWithGenericPrompt() {
        val action = classifySyncFailure(SimpleFinHttpException(422, "unprocessable"))
        assertEquals(SyncFailureAction.Fail(reason = "422", lastError = "Sync error (422) — reconnect."), action)
    }

    @Test fun serverErrorAndIoClassifyAsTransientRetry() {
        // 5xx is surfaced as SimpleFinHttpException but is outside 4xx -> transient.
        assertEquals(SyncFailureAction.Retry, classifySyncFailure(SimpleFinHttpException(503, "unavailable")))
        assertEquals(SyncFailureAction.Retry, classifySyncFailure(IOException("network dropped")))
    }
}
