package dev.tyler.lightledger.simplefin

import dev.tyler.lightledger.data.TransactionStatus
import dev.tyler.lightledger.data.TxnRef
import kotlin.math.abs

/** One reconciliation decision produced by [PendingSettle.plan] for a single stale pending row. */
sealed interface SettleOp {
    /**
     * The bank re-posted [oldId]'s transaction under a new external id, persisted as [newId].
     * Carry the user's category forward onto the settled row, then delete the stale pending row.
     */
    data class MigrateThenDelete(val oldId: Long, val newId: Long, val categoryId: Long) : SettleOp

    /** [oldId] vanished from the feed with no reconcilable settled row (or the match was
     * uncategorized / not user-confirmed, or the only same-amount ±windowDays candidate was
     * already categorized and so is never a valid migrate target — see [PendingSettle.plan]'s
     * I-1 KDoc) — just delete the stale pending row. */
    data class DeleteStale(val oldId: Long) : SettleOp
}

/**
 * Pure, Android-free pending-settle reconciliation engine (CLAUDE-light-ledger.md §6.2.6).
 *
 * Banks commonly re-post a *pending* transaction under a brand-new external id once it settles.
 * Without reconciliation, the ledger keeps both the stale pending row and the new settled row —
 * a visible duplicate that also orphans whatever category the user had already applied to the
 * pending row. This function decides, per already-persisted pending row, whether to migrate its
 * category onto the matching settled row and delete the pending row (`MigrateThenDelete`), or to
 * simply delete the pending row because it can no longer be reconciled (`DeleteStale`).
 *
 * This is a SEPARATE pass over already-persisted rows — see [SyncEngine]'s KDoc, which forbids
 * doing this reconciliation inside the per-fetch decision. The caller (Task 6's sync runner) is
 * responsible for pre-filtering `pending` and `settledCandidates` to a single account and for
 * actually applying the returned ops.
 *
 * I-1 (final-review): a migrate target must be uncategorized. A genuine bank re-post always lands
 * uncategorized (freshly synced, `NEEDS_REVIEW`), so restricting migration to uncategorized
 * candidates costs nothing for the real case — but it protects a user's existing category on a
 * *coincidentally* same-amount, same-window settled row from being silently overwritten by
 * `confirmReview(newId, categoryId)` in the runner.
 */
object PendingSettle {
    /** A pending row is eligible for settle reconciliation once it's this many days old relative to
     *  the sync's epoch day. Single owner of the window: [SimpleFinSyncRunner] reads it to build the
     *  stale-row query so the fetch and this filter agree (CLAUDE-light-ledger.md §6.2.6). */
    const val AGE_DAYS = 5L

    /** A stale pending row's settled replacement is searched for within this many days of the
     *  pending row's posted day (query and in-memory filter share this single value). */
    const val WINDOW_DAYS = 4L

    fun plan(
        pending: List<TxnRef>,
        settledCandidates: List<TxnRef>,
        fetchedExternalIds: Set<String>,
        fetchStartEpochDay: Long,
        syncEpochDay: Long,
        ageDays: Long = AGE_DAYS,
        windowDays: Long = WINDOW_DAYS,
    ): List<SettleOp> {
        // Eligible pending rows (in id order): aged past [ageDays], covered by the fetch window,
        // and vanished from the feed. Only these can reconcile; the three guards mirror §6.2.6.
        val eligible = pending.sortedBy { it.id }.filter { p ->
            val aged = p.postedEpochDay <= syncEpochDay - ageDays
            val fetchCovered = p.postedEpochDay >= fetchStartEpochDay
            val vanished = p.externalId != null && p.externalId !in fetchedExternalIds
            aged && fetchCovered && vanished
        }

        // Distance-first assignment (M4): a settled re-post belongs to the pending row it is
        // DATE-CLOSEST to, not whichever pending happens to have the lowest id. Build every valid
        // migrate pair and assign them closest-first so a lower-id pending can't steal another
        // pending's re-post and migrate the wrong category onto it. A pair is valid only for a
        // user-confirmed + categorized pending against an *uncategorized* same-amount, in-window
        // settled row (a genuine re-post is always freshly uncategorized -- I-1 -- so an already-
        // categorized candidate is a coincidentally distinct transaction we must not clobber).
        val migratePairs = eligible.flatMap { p ->
            val categoryId = p.categoryId
            if (p.status != TransactionStatus.CONFIRMED || categoryId == null) return@flatMap emptyList()
            settledCandidates.filter { s ->
                s.amountMinor == p.amountMinor &&
                    abs(s.postedEpochDay - p.postedEpochDay) <= windowDays &&
                    s.id != p.id &&
                    s.categoryId == null
            }.map { s -> Triple(p, s, abs(s.postedEpochDay - p.postedEpochDay)) }
        }.sortedWith(compareBy({ it.third }, { it.first.id }, { it.second.id }))

        val settledByPending = mutableMapOf<Long, Long>() // pending id -> claimed settled id
        val consumedPending = mutableSetOf<Long>()
        val consumedSettled = mutableSetOf<Long>()
        for ((p, s, _) in migratePairs) {
            if (p.id in consumedPending || s.id in consumedSettled) continue
            consumedPending += p.id
            consumedSettled += s.id
            settledByPending[p.id] = s.id
        }

        // Emit one op per eligible pending, in id order: a matched pending migrates its category
        // onto its claimed settled row; every other eligible pending is deleted as stale.
        return eligible.map { p ->
            val settledId = settledByPending[p.id]
            if (settledId != null) {
                SettleOp.MigrateThenDelete(oldId = p.id, newId = settledId, categoryId = p.categoryId!!)
            } else {
                SettleOp.DeleteStale(oldId = p.id)
            }
        }
    }
}
