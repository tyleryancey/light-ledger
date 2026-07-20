package dev.tyler.lightledger.simplefin

import dev.tyler.lightledger.data.TransactionSource
import dev.tyler.lightledger.data.TransactionStatus
import dev.tyler.lightledger.data.TxnRef
import dev.tyler.lightledger.domain.CategoryRule
import dev.tyler.lightledger.domain.DedupHash
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private const val ACCOUNT_ID = 1L

class SyncEngineTest {
    private val noExternal: (String) -> TxnRef? = { null }
    private val noDedup: (MappedExternalTxn) -> List<TxnRef> = { emptyList() }
    private val noRules = emptyList<CategoryRule>()

    private fun mapped(
        externalId: String = "TRN-1",
        postedEpochDay: Long = 19000L,
        amountMinor: Long = -450L,
        payee: String = "Coffee Shop",
        memo: String = "",
        pending: Boolean = false,
    ) = MappedExternalTxn(externalId, postedEpochDay, amountMinor, payee, memo, pending)

    @Test fun newTransactionWithNoRuleMatchInsertsNeedsReview() {
        val txn = mapped()
        val plan = SyncEngine.plan(ACCOUNT_ID, listOf(txn), noExternal, noDedup, noRules)

        assertEquals(1, plan.ops.size)
        val op = assertIs<SyncEngine.SyncOp.Insert>(plan.ops.single())
        assertEquals(txn.externalId, op.externalId)
        assertEquals(txn.postedEpochDay, op.postedEpochDay)
        assertEquals(txn.amountMinor, op.amountMinor)
        assertEquals(txn.payee, op.payee)
        assertEquals(txn.memo, op.memo)
        assertEquals(null, op.categoryId)
        assertEquals(TransactionStatus.NEEDS_REVIEW, op.status)
        assertEquals(txn.pending, op.pendingExternal)
        assertEquals(
            DedupHash.compute(ACCOUNT_ID, txn.postedEpochDay, txn.amountMinor, txn.payee),
            op.dedupHash,
        )
    }

    @Test fun newTransactionWithRuleMatchInsertsConfirmedWithCategory() {
        val txn = mapped(payee = "Starbucks Coffee")
        val rules = listOf(
            CategoryRule(id = 1L, payeeContains = "starbucks", categoryId = 42L, enabled = true),
        )
        val plan = SyncEngine.plan(ACCOUNT_ID, listOf(txn), noExternal, noDedup, rules)

        val op = assertIs<SyncEngine.SyncOp.Insert>(plan.ops.single())
        assertEquals(42L, op.categoryId)
        assertEquals(TransactionStatus.CONFIRMED, op.status)
    }

    @Test fun existingExternalMatchUpdatesExternalFieldsOnly() {
        val txn = mapped(externalId = "TRN-9", amountMinor = -999L, pending = true)
        val existing = TxnRef(
            id = 77L,
            accountId = ACCOUNT_ID,
            source = TransactionSource.SIMPLEFIN,
            status = TransactionStatus.CONFIRMED,
            categoryId = 5L,
            externalId = "TRN-9",
            postedEpochDay = 18000L,
            amountMinor = -100L,
            payee = "Old Payee",
            pendingExternal = false,
        )
        val externalLookup: (String) -> TxnRef? = { id -> if (id == "TRN-9") existing else null }
        // A row distinct from `existing` that WOULD independently qualify as a cross-source
        // LinkCrossSource candidate: different id, non-SimpleFIN source, and within the 1-day
        // window. This proves rule 1 (external match) is checked before rule 2 (cross-source
        // dedup) actually runs — not merely that rule 2's own source/window guards happen to
        // reject this particular fake. If the engine's branch order were swapped, this test
        // would now fail with a LinkCrossSource op instead of UpdateExternalFields.
        val crossSourceCandidate = TxnRef(
            id = 88L,
            accountId = ACCOUNT_ID,
            source = TransactionSource.MANUAL,
            status = TransactionStatus.CONFIRMED,
            categoryId = null,
            externalId = null,
            postedEpochDay = txn.postedEpochDay,
            amountMinor = txn.amountMinor,
            payee = txn.payee,
            pendingExternal = false,
        )
        val dedupLookup: (MappedExternalTxn) -> List<TxnRef> = { listOf(crossSourceCandidate) }
        val rules = listOf(
            CategoryRule(id = 1L, payeeContains = "coffee", categoryId = 42L, enabled = true),
        )

        val plan = SyncEngine.plan(ACCOUNT_ID, listOf(txn), externalLookup, dedupLookup, rules)

        val op = assertIs<SyncEngine.SyncOp.UpdateExternalFields>(plan.ops.single())
        assertEquals(77L, op.id)
        assertEquals(txn.amountMinor, op.amountMinor)
        assertEquals(txn.payee, op.payee)
        assertEquals(txn.postedEpochDay, op.postedEpochDay)
        assertEquals(txn.pending, op.pendingExternal)
        // UpdateExternalFields structurally has no categoryId/status parameter (compile-time
        // guarantee, not a runtime check): its constructor is (id, amountMinor, payee,
        // postedEpochDay, pendingExternal) only, so category/status can never be touched here.
    }

    // Covers SyncEngine's LinkCrossSource *decision* logic. dedupLookup is now account-agnostic
    // (keyed on the incoming MappedExternalTxn, not a pre-computed hash) — this is the M3b shape
    // that makes the real repo query (LedgerRepository.findCrossSourceDedupCandidates) reachable
    // in production, unlike the M3a exact-hash form this test previously exercised.
    @Test fun crossSourceDedupWithinOneDayLinksToExistingManualRow() {
        val txn = mapped(externalId = "TRN-5", postedEpochDay = 19000L, amountMinor = -450L, payee = "Coffee Shop")
        val manualRow = TxnRef(
            id = 30L,
            accountId = ACCOUNT_ID,
            source = TransactionSource.MANUAL,
            status = TransactionStatus.CONFIRMED,
            categoryId = 7L,
            externalId = null,
            postedEpochDay = 19001L, // 1 day apart, within window
            amountMinor = -450L,
            payee = "Coffee Shop",
            pendingExternal = false,
        )
        val dedupLookup: (MappedExternalTxn) -> List<TxnRef> = { listOf(manualRow) }

        val plan = SyncEngine.plan(ACCOUNT_ID, listOf(txn), noExternal, dedupLookup, noRules)

        val op = assertIs<SyncEngine.SyncOp.LinkCrossSource>(plan.ops.single())
        assertEquals(30L, op.existingId)
        assertEquals("TRN-5", op.externalId)
    }

    @Test fun sameAmountAndDayButDifferentNormalizedPayeeInsertsInsteadOfLinking() {
        val txn = mapped(externalId = "TRN-10", postedEpochDay = 19000L, amountMinor = -450L, payee = "Shell Gas")
        // Same amount + same day as the incoming txn, but a genuinely different normalized payee
        // (not merely a case/whitespace/trailing-digit variant) — the payee-equality check added
        // in M3b/T5 must reject this candidate even though amount+day alone would have matched.
        val differentPayeeRow = TxnRef(
            id = 40L,
            accountId = ACCOUNT_ID,
            source = TransactionSource.MANUAL,
            status = TransactionStatus.CONFIRMED,
            categoryId = 7L,
            externalId = null,
            postedEpochDay = 19000L,
            amountMinor = -450L,
            payee = "Whole Foods",
            pendingExternal = false,
        )
        val dedupLookup: (MappedExternalTxn) -> List<TxnRef> = { listOf(differentPayeeRow) }

        val plan = SyncEngine.plan(ACCOUNT_ID, listOf(txn), noExternal, dedupLookup, noRules)

        assertIs<SyncEngine.SyncOp.Insert>(plan.ops.single())
    }

    @Test fun sameDedupHashButMoreThanOneDayApartInsertsInsteadOfLinking() {
        val txn = mapped(externalId = "TRN-6", postedEpochDay = 19000L, amountMinor = -450L, payee = "Coffee Shop")
        val manualRow = TxnRef(
            id = 31L,
            accountId = ACCOUNT_ID,
            source = TransactionSource.MANUAL,
            status = TransactionStatus.CONFIRMED,
            categoryId = 7L,
            externalId = null,
            postedEpochDay = 19002L, // 2 days apart, outside window
            amountMinor = -450L,
            payee = "Coffee Shop",
            pendingExternal = false,
        )
        val dedupLookup: (MappedExternalTxn) -> List<TxnRef> = { listOf(manualRow) }

        val plan = SyncEngine.plan(ACCOUNT_ID, listOf(txn), noExternal, dedupLookup, noRules)

        assertIs<SyncEngine.SyncOp.Insert>(plan.ops.single())
    }

    @Test fun dedupCandidateFromSimpleFinSourceIsNotCrossSourceLinked() {
        val txn = mapped(externalId = "TRN-7", postedEpochDay = 19000L, amountMinor = -450L, payee = "Coffee Shop")
        val simplefinRow = TxnRef(
            id = 32L,
            accountId = ACCOUNT_ID,
            source = TransactionSource.SIMPLEFIN,
            status = TransactionStatus.CONFIRMED,
            categoryId = 7L,
            externalId = "TRN-OTHER",
            postedEpochDay = 19000L,
            amountMinor = -450L,
            payee = "Coffee Shop",
            pendingExternal = false,
        )
        val dedupLookup: (MappedExternalTxn) -> List<TxnRef> = { listOf(simplefinRow) }

        val plan = SyncEngine.plan(ACCOUNT_ID, listOf(txn), noExternal, dedupLookup, noRules)

        // Same-source dedup candidates never trigger a cross-source link; falls through to Insert.
        assertIs<SyncEngine.SyncOp.Insert>(plan.ops.single())
    }

    @Test fun multipleCrossSourceCandidatesPicksClosestByDateThenLowestId() {
        val txn = mapped(externalId = "TRN-8", postedEpochDay = 19000L, amountMinor = -450L, payee = "Coffee Shop")
        // Both candidates are equally close (1 day away) but on opposite sides of the incoming
        // date, so the date-distance comparator alone ties them; only the id tie-break decides.
        val higherId = TxnRef(
            id = 50L,
            accountId = ACCOUNT_ID,
            source = TransactionSource.MANUAL,
            status = TransactionStatus.CONFIRMED,
            categoryId = null,
            externalId = null,
            postedEpochDay = 18999L, // 1 day before
            amountMinor = -450L,
            payee = "Coffee Shop",
            pendingExternal = false,
        )
        val lowerId = TxnRef(
            id = 20L,
            accountId = ACCOUNT_ID,
            source = TransactionSource.CSV,
            status = TransactionStatus.CONFIRMED,
            categoryId = null,
            externalId = null,
            postedEpochDay = 19001L, // 1 day after
            amountMinor = -450L,
            payee = "Coffee Shop",
            pendingExternal = false,
        )
        // Listed with the higher id first so a naive "first match wins" implementation would fail.
        val dedupLookup: (MappedExternalTxn) -> List<TxnRef> = { listOf(higherId, lowerId) }

        val plan = SyncEngine.plan(ACCOUNT_ID, listOf(txn), noExternal, dedupLookup, noRules)

        val op = assertIs<SyncEngine.SyncOp.LinkCrossSource>(plan.ops.single())
        assertEquals(20L, op.existingId)
    }

    @Test fun twoIncomingTxnsShareOneCandidateOnlyOneLinksTheOtherInserts() {
        // Two same-amount/day/payee bank charges (e.g. two identical coffees), but only ONE matching
        // manual row exists. Without an in-batch consumed-candidate pool, both LinkCrossSource onto
        // the same row (adoptExternalId twice, last-write-wins) and the second real charge is lost.
        // Exactly one must link; the other must Insert as a new transaction.
        val txn1 = mapped(externalId = "TRN-A", postedEpochDay = 19000L, amountMinor = -450L, payee = "Coffee Shop")
        val txn2 = mapped(externalId = "TRN-B", postedEpochDay = 19000L, amountMinor = -450L, payee = "Coffee Shop")
        val manualRow = TxnRef(
            id = 30L, accountId = ACCOUNT_ID, source = TransactionSource.MANUAL,
            status = TransactionStatus.CONFIRMED, categoryId = 7L, externalId = null,
            postedEpochDay = 19000L, amountMinor = -450L, payee = "Coffee Shop", pendingExternal = false,
        )
        // The DB query returns the same single candidate for both incoming txns.
        val dedupLookup: (MappedExternalTxn) -> List<TxnRef> = { listOf(manualRow) }

        val plan = SyncEngine.plan(ACCOUNT_ID, listOf(txn1, txn2), noExternal, dedupLookup, noRules)

        assertEquals(2, plan.ops.size)
        val links = plan.ops.filterIsInstance<SyncEngine.SyncOp.LinkCrossSource>()
        val inserts = plan.ops.filterIsInstance<SyncEngine.SyncOp.Insert>()
        assertEquals(1, links.size, "exactly one txn links the single manual candidate")
        assertEquals(30L, links.single().existingId)
        assertEquals("TRN-A", links.single().externalId, "the first-listed txn claims the candidate")
        assertEquals(1, inserts.size, "the second same-amount charge must be inserted, not lost")
        assertEquals("TRN-B", inserts.single().externalId)
    }
}
