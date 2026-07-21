package dev.tyler.lightledger.simplefin

import dev.tyler.lightledger.data.LedgerRepository
import dev.tyler.lightledger.data.TxnRef
import kotlinx.coroutines.CancellationException

/**
 * Outcome of one [SimpleFinSyncRunner.sync] pass: the number of brand-new transactions
 * inserted, plus any non-fatal `errors` SimpleFIN reported alongside a 200 (subscription
 * lapses / "reauthenticate", §6.1.4). Persisting/surfacing those errors to the user is T7 —
 * this type just carries them out of the runner so the caller can decide.
 */
data class SyncOutcome(val newCount: Int, val errors: List<String>)

/**
 * Orchestrates one SimpleFIN sync pass (CLAUDE-light-ledger.md §6.2 steps 3-6) against an
 * already-fetched [SimpleFinApi] and an injected [LedgerRepository] — pure orchestration,
 * no Android/SealedLightContext, so it's directly unit-testable with fakes. The `@LightJob`
 * handler in LedgerJobs.kt owns everything this class doesn't: decrypting the Access URL,
 * computing the watermark, and persisting `simplefin_last_sync_epoch_ms` /
 * `simplefin_sync_start_epoch_s` after a successful run.
 *
 * Implements both the per-fetch decision pass (§6.2 steps 4-5, via [SyncEngine]) and the
 * §6.2.6 pending-settle churn pass (via [PendingSettle]) as two separate passes per account,
 * the latter running only after the former's rows are persisted.
 */
class SimpleFinSyncRunner(
    private val repo: LedgerRepository,
    private val api: SimpleFinApi,
) {
    /**
     * Fetches [accessUrl] starting from [startEpochS], applies the resulting [SyncPlan] and
     * pending-settle reconciliation for every account, and returns a [SyncOutcome]. [syncEpochDay]
     * is the caller's notion of "today" (injected, not read from the system clock here, to keep
     * this class pure/testable) and drives pending-row staleness. A fetch failure is returned
     * unchanged (preserving [SimpleFinHttpException]/IO/Cancellation) so the caller can classify
     * it (Retry vs. Error); a persist failure is likewise returned as a failed [Result] rather
     * than thrown, so a transient DB error becomes Retry, not a permanent Error.
     */
    suspend fun sync(accessUrl: String, startEpochS: Long, syncEpochDay: Long): Result<SyncOutcome> {
        // Widen the fetch back to cover the oldest aged stale pending row, if any. The
        // pending-settle pass can only reconcile a row the fetch window actually covers — outside
        // it, an absent externalId can't be told apart from "still pending but out of range", so
        // PendingSettle gates on `fetchCovered`. A hold that stays pending past the 7-day
        // incremental overlap would otherwise never be reconciled, leaving a permanent phantom
        // pending row alongside its double-counted settled re-post (I3). Widening re-runs the
        // per-fetch pass over the older window too, but that's idempotent (UpdateExternalFields on
        // already-linked rows, never touching categoryId/status).
        val ageThresholdDay = syncEpochDay - PendingSettle.AGE_DAYS
        val effectiveStartEpochS = repo.oldestStalePendingEpochDay(ageThresholdDay)
            ?.let { oldestDay -> minOf(startEpochS, startOfDayEpochSeconds(oldestDay)) }
            ?: startEpochS

        val accountSet = api.fetch(accessUrl, effectiveStartEpochS).getOrElse { return Result.failure(it) }
        val fetchStartEpochDay = java.time.Instant.ofEpochSecond(effectiveStartEpochS)
            .atZone(java.time.ZoneId.systemDefault())
            .toLocalDate()
            .toEpochDay()

        // The persist phase can throw on a transient DB error (SQLite locked / disk full).
        // Return it as a failed Result so the @LightJob classifies it as Retry rather than a
        // permanent Error; CancellationException must still propagate for structured concurrency.
        return try {
            val insertedCount = applyAccounts(accountSet, fetchStartEpochDay, syncEpochDay)
            Result.success(SyncOutcome(insertedCount, accountSet.errors))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /** Applies the per-account [SyncPlan] and pending-settle pass; returns the count of
     * brand-new inserts across all accounts. */
    private suspend fun applyAccounts(accountSet: AccountSet, fetchStartEpochDay: Long, syncEpochDay: Long): Int {
        var insertedCount = 0
        // Rules are global (not account-scoped), so fetch them once for the whole pass.
        val rules = repo.listRules()
        for (account in accountSet.accounts) {
            // Same dbId feeds the mapper's dedup-hash inputs AND the lookups below — the
            // hash must be computed against the account's *local* row id, not its external
            // one, or dedup candidates found here would never match rows inserted earlier.
            val dbId = repo.upsertSimpleFinAccount(account.id, account.name, account.currency)
            val mapped = SimpleFinMapper.toMappedTransactions(account)

            val externalById: Map<String, TxnRef> = mapped.mapNotNull { txn ->
                repo.findTransactionByExternal(txn.externalId)?.let { txn.externalId to it }
            }.toMap()

            // SyncEngine.plan's dedupLookup is a plain (non-suspend) function type, so the
            // suspend repo call must happen out here, before plan() runs, and be handed to the
            // lambda as a synchronous map lookup. Keyed by externalId (unique within one
            // account's fetch) rather than the old exact dedup hash — this is the
            // account-agnostic cross-source query: a MANUAL/CSV row for the same purchase,
            // entered under a different account, is still a valid candidate. SyncEngine itself
            // further filters by non-SIMPLEFIN source, day proximity, and normalized payee.
            val crossSourceCandidatesByExternalId: Map<String, List<TxnRef>> = mapped.associate { txn ->
                txn.externalId to repo.findCrossSourceDedupCandidates(
                    txn.amountMinor,
                    account.currency,
                    txn.postedEpochDay - SyncEngine.CROSS_SOURCE_WINDOW_DAYS,
                    txn.postedEpochDay + SyncEngine.CROSS_SOURCE_WINDOW_DAYS,
                )
            }

            val plan = SyncEngine.plan(
                accountId = dbId,
                incoming = mapped,
                externalLookup = { externalById[it] },
                dedupLookup = { txn -> crossSourceCandidatesByExternalId[txn.externalId] ?: emptyList() },
                rules = rules,
            )

            for (op in plan.ops) {
                when (op) {
                    is SyncEngine.SyncOp.Insert -> {
                        repo.insertExternalTransaction(
                            accountId = dbId,
                            postedEpochDay = op.postedEpochDay,
                            amountMinor = op.amountMinor,
                            payee = op.payee,
                            memo = op.memo,
                            categoryId = op.categoryId,
                            status = op.status,
                            externalId = op.externalId,
                            pendingExternal = op.pendingExternal,
                            dedupHash = op.dedupHash,
                        )
                        insertedCount++
                    }

                    is SyncEngine.SyncOp.UpdateExternalFields -> repo.updateExternalTransactionFields(
                        id = op.id,
                        amountMinor = op.amountMinor,
                        payee = op.payee,
                        postedEpochDay = op.postedEpochDay,
                        pendingExternal = op.pendingExternal,
                    )

                    is SyncEngine.SyncOp.LinkCrossSource -> repo.adoptExternalId(op.existingId, op.externalId)
                }
            }

            // Pending-settle pass (§6.2.6) — a SEPARATE pass over already-persisted rows, run
            // only after this account's fetch-decision ops above are applied. Banks commonly
            // re-post a pending transaction under a brand-new external id once it settles; this
            // reconciles the stale pending row against the new settled one so the ledger doesn't
            // keep a visible duplicate or orphan the user's category on the pending row.
            val fetchedExternalIds = mapped.map { it.externalId }.toSet()
            val stale = repo.listStalePendingExternal(dbId, syncEpochDay - PendingSettle.AGE_DAYS)
            val candidates = stale.flatMap { p ->
                repo.findSettledMatches(
                    dbId,
                    p.amountMinor,
                    p.postedEpochDay - PendingSettle.WINDOW_DAYS,
                    p.postedEpochDay + PendingSettle.WINDOW_DAYS,
                )
            }.distinctBy { it.id }
            val settleOps = PendingSettle.plan(
                stale, candidates, fetchedExternalIds, fetchStartEpochDay, syncEpochDay,
                PendingSettle.AGE_DAYS, PendingSettle.WINDOW_DAYS,
            )

            for (op in settleOps) {
                when (op) {
                    is SettleOp.MigrateThenDelete -> {
                        repo.confirmReview(op.newId, op.categoryId)
                        repo.deleteTransaction(op.oldId)
                    }

                    is SettleOp.DeleteStale -> repo.deleteTransaction(op.oldId)
                }
            }
        }

        return insertedCount
    }
}

/** Start-of-day epoch seconds for [epochDay] in the system zone — the widened fetch-start derived
 *  from the oldest aged stale pending row. Midnight (rather than noon) guarantees the fetch covers
 *  the whole of that day, so `fetchStartEpochDay` round-trips back to exactly [epochDay]. */
private fun startOfDayEpochSeconds(epochDay: Long): Long =
    java.time.LocalDate.ofEpochDay(epochDay)
        .atStartOfDay(java.time.ZoneId.systemDefault())
        .toEpochSecond()
