package dev.tyler.lightledger.simplefin

import androidx.datastore.preferences.core.edit
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.buildDatabase
import dev.tyler.lightledger.data.AndroidAccessUrlCipher
import dev.tyler.lightledger.data.LedgerDatabase
import dev.tyler.lightledger.data.LedgerPreferences
import dev.tyler.lightledger.data.RoomLedgerRepository
import dev.tyler.lightledger.data.SIMPLEFIN_SYNC_JOB_KEY
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** First-ever sync looks back this far (CLAUDE-light-ledger.md §6.2 step 2). */
private const val FIRST_SYNC_LOOKBACK_S = 60L * 24 * 3600

/** Every subsequent sync re-fetches this much before the last watermark, to absorb late
 * settlements/edits the bank made to already-synced days. */
private const val WATERMARK_OVERLAP_S = 7L * 24 * 3600

/**
 * Whether a successful sync should advance the data watermark (SYNC_START_EPOCH_S). It must NOT
 * advance while the bridge reported per-account errors: on a 200-with-errors response the affected
 * connection's transactions are withheld from the payload, so advancing the single global watermark
 * would permanently skip an outage longer than [WATERMARK_OVERLAP_S] once the connection is fixed.
 * Extracted from the @LightJob closure so this decision is unit-testable (the closure isn't).
 */
internal fun shouldAdvanceWatermark(outcome: SyncOutcome): Boolean = outcome.errors.isEmpty()

/**
 * The fetch start (epoch seconds) for a sync: the first-ever sync (no stored watermark) looks back
 * [FIRST_SYNC_LOOKBACK_S]; every subsequent sync re-fetches [WATERMARK_OVERLAP_S] before the stored
 * watermark to absorb late settlements/edits the bank made to already-synced days. Extracted from
 * the @LightJob closure so the arithmetic is unit-testable (the closure isn't).
 */
internal fun computeSyncStartEpochS(storedWatermarkS: Long?, nowS: Long): Long =
    storedWatermarkS?.let { it - WATERMARK_OVERLAP_S } ?: (nowS - FIRST_SYNC_LOOKBACK_S)

/** How the @LightJob should react to a sync failure (extracted so the classification is testable). */
internal sealed interface SyncFailureAction {
    /** Cancellation — rethrow to preserve structured concurrency. */
    data object Rethrow : SyncFailureAction

    /** Permanent, user-facing failure: persist [lastError] and finish with Error([reason]). */
    data class Fail(val reason: String, val lastError: String) : SyncFailureAction

    /** Transient failure (IO / 5xx): no durable state, let WorkManager back off and retry. */
    data object Retry : SyncFailureAction
}

/**
 * Classifies a sync failure. A 4xx is a permanent client error (403 = revoked token; other 4xx = a
 * surfaced client error) — don't retry, prompt the user to reconnect. Cancellation must propagate.
 * Everything else (IOException, 5xx surfaced as [SimpleFinHttpException]) is transient and retried
 * without a durable error, since a retry isn't a durable, user-facing state.
 */
internal fun classifySyncFailure(error: Throwable): SyncFailureAction = when {
    error is CancellationException -> SyncFailureAction.Rethrow
    error is SimpleFinHttpException && error.statusCode in 400..499 -> SyncFailureAction.Fail(
        reason = error.statusCode.toString(),
        lastError = if (error.statusCode == 403) {
            "Connection expired — reconnect."
        } else {
            "Sync error (${error.statusCode}) — reconnect."
        },
    )
    else -> SyncFailureAction.Retry
}

/**
 * SimpleFIN sync job (CLAUDE-light-ledger.md §6.2, steps 1-7). Self-contained per the
 * `@LightJob` contract: builds its own repo from the [com.thelightphone.sdk.SealedLightContext]
 * it receives rather than closing over any app-level singleton.
 *
 * The Access URL is a bearer-equivalent credential (§6.1 step 2) — it is decrypted into a
 * local `val` for the duration of this handler and never logged.
 */
@LightJob(SIMPLEFIN_SYNC_JOB_KEY)
val simpleFinSyncJob: LightJobHandler = { ctx, _ ->
    val repo = RoomLedgerRepository.getInstance {
        ctx.buildDatabase(LedgerDatabase::class.java, RoomLedgerRepository.DATABASE_NAME, destructiveMigration = true)
    }
    val prefs = ctx.dataStore.data.first()
    val blob = prefs[LedgerPreferences.ACCESS_BLOB]

    if (blob == null) {
        // Not configured yet is not an error.
        LightJobResult.Success()
    } else {
        // A rotated/invalidated Keystore key (e.g. after a lock-screen change) makes decrypt
        // throw. That's permanent, not transient — surface it as Error so Settings prompts
        // the user to reconnect, rather than crashing this handler uncaught.
        val accessUrl = try {
            AndroidAccessUrlCipher().decryptFromBase64(blob)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            null
        }

        if (accessUrl == null) {
            // A rotated Keystore key can't be recovered from; persist a calm, credential-free
            // reconnect prompt for Settings to surface durably.
            ctx.dataStore.edit { mutablePrefs ->
                mutablePrefs[LedgerPreferences.LAST_ERROR] = "Couldn't read your saved connection — reconnect."
            }
            LightJobResult.Error(mapOf("reason" to "decrypt"))
        } else {
            val nowMs = System.currentTimeMillis()
            val nowS = nowMs / 1000
            val startEpochS = computeSyncStartEpochS(prefs[LedgerPreferences.SYNC_START_EPOCH_S], nowS)
            val syncEpochDay = java.time.Instant.ofEpochMilli(nowMs)
                .atZone(java.time.ZoneId.systemDefault())
                .toLocalDate()
                .toEpochDay()

            val result = SimpleFinSyncRunner(repo, SimpleFinClient()).sync(accessUrl, startEpochS, syncEpochDay)

            result.fold(
                onSuccess = { outcome ->
                    ctx.dataStore.edit { mutablePrefs ->
                        // A sync ran, so the opportunistic-staleness clock advances...
                        mutablePrefs[LedgerPreferences.LAST_SYNC_EPOCH_MS] = nowMs
                        if (shouldAdvanceWatermark(outcome)) {
                            // ...but the DATA watermark only advances on a clean sync; clear any stale error.
                            mutablePrefs[LedgerPreferences.SYNC_START_EPOCH_S] = nowS
                            mutablePrefs.remove(LedgerPreferences.LAST_ERROR)
                        } else {
                            // Bridge reported per-account errors (reauthenticate / subscription lapse) and
                            // withheld that account's data — leave the watermark so the next sync re-fetches
                            // the outage window instead of permanently skipping it. Surface the error durably.
                            mutablePrefs[LedgerPreferences.LAST_ERROR] =
                                "Bridge says: " + outcome.errors.joinToString("; ")
                        }
                    }
                    LightJobResult.Success(mapOf("new" to outcome.newCount.toString()))
                },
                onFailure = { error ->
                    when (val action = classifySyncFailure(error)) {
                        SyncFailureAction.Rethrow -> throw error
                        is SyncFailureAction.Fail -> {
                            ctx.dataStore.edit { mutablePrefs ->
                                mutablePrefs[LedgerPreferences.LAST_ERROR] = action.lastError
                            }
                            LightJobResult.Error(mapOf("reason" to action.reason))
                        }
                        SyncFailureAction.Retry -> LightJobResult.Retry
                    }
                },
            )
        }
    }
}
