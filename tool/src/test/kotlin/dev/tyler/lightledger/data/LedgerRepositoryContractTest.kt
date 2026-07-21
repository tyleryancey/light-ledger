package dev.tyler.lightledger.data

import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class LedgerRepositoryContractTest {
    @Test fun ensureSeededCreatesEightDefaultCategories() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        assertEquals(8, repo.listCategories().size)
        assertEquals("Groceries", repo.listCategories().first().name)
    }

    @Test fun ensureSeededIsIdempotent() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        repo.ensureSeeded()
        assertEquals(8, repo.listCategories().size)
    }

    @Test fun addManualTransactionIsRetrievable() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        val id = repo.addManualTransaction(amountMinor = -450L, payee = "Coffee Shop", categoryId = category.id)
        val stored = repo.getTransaction(id)
        assertNotNull(stored)
        assertEquals(-450L, stored.amountMinor)
        assertEquals("Coffee Shop", stored.payee)
    }

    @Test fun monthSummarySumsByCategory() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val groceries = repo.listCategories().first { it.name == "Groceries" }
        repo.addManualTransaction(amountMinor = -1000L, payee = "Store A", categoryId = groceries.id)
        repo.addManualTransaction(amountMinor = -500L, payee = "Store B", categoryId = groceries.id)
        val summary = repo.monthSummary(YearMonth.now())
        assertEquals(-1500L, summary.first { it.categoryId == groceries.id }.totalMinor)
    }

    @Test fun deleteTransactionRemovesIt() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        val id = repo.addManualTransaction(amountMinor = -200L, payee = "Test", categoryId = category.id)
        repo.deleteTransaction(id)
        assertNull(repo.getTransaction(id))
    }

    // I2: a user delete must not resurrect. The resurrecting set is "rows with a non-null
    // externalId" — native bank rows AND cross-source-linked local rows (source=MANUAL that
    // adopted a bank externalId in a prior sync). Both re-import next sync when findByExternalId
    // returns null, so deleteLocalTransaction must leave both in place and only remove genuinely
    // local (externalId == null) rows.
    @Test fun deleteLocalTransactionRemovesLocalRowsButNotSyncedOrLinkedOnes() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        val today = LocalDate.now().toEpochDay()

        // A purely-local manual row (no externalId) — the user may delete it.
        val localId = repo.addManualTransaction(amountMinor = -200L, payee = "Cash lunch", categoryId = category.id)

        // A native bank row (externalId set) — deleting it just re-imports it next sync.
        val accountId = repo.upsertSimpleFinAccount("acc-1", "Checking", "USD")
        val syncedId = repo.insertExternalTransaction(
            accountId = accountId, postedEpochDay = today, amountMinor = -500L, payee = "Bank Coffee",
            memo = "", categoryId = category.id, status = TransactionStatus.CONFIRMED,
            externalId = "SFX-1", pendingExternal = false, dedupHash = "h1",
        )

        // A cross-source-LINKED manual row: source=MANUAL but it adopted a bank externalId in a
        // prior sync. It resurrects exactly like a native bank row, so it must be protected too.
        val linkedId = repo.addManualTransaction(amountMinor = -750L, payee = "Linked Store", categoryId = category.id)
        repo.adoptExternalId(linkedId, "SFX-2")

        repo.deleteLocalTransaction(localId)
        repo.deleteLocalTransaction(syncedId)
        repo.deleteLocalTransaction(linkedId)

        assertNull(repo.getTransaction(localId)) // local row removed
        assertNotNull(repo.getTransaction(syncedId)) // native bank row survives
        assertNotNull(repo.getTransaction(linkedId)) // cross-source-linked row survives
    }

    // I2: the UI hides its delete affordance when Transaction.synced is true, so the flag must use
    // the SAME predicate as the delete gate (externalId != null) or the two diverge into either a
    // silent no-op or a visible resurrection.
    @Test fun transactionSyncedFlagReflectsExternalIdPresence() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        val today = LocalDate.now().toEpochDay()

        val localId = repo.addManualTransaction(amountMinor = -200L, payee = "Cash", categoryId = category.id)
        val accountId = repo.upsertSimpleFinAccount("acc-1", "Checking", "USD")
        val syncedId = repo.insertExternalTransaction(
            accountId = accountId, postedEpochDay = today, amountMinor = -500L, payee = "Bank",
            memo = "", categoryId = category.id, status = TransactionStatus.CONFIRMED,
            externalId = "SFX-1", pendingExternal = false, dedupHash = "h1",
        )
        // A linked manual row is "synced" for UI purposes too — it can resurrect.
        val linkedId = repo.addManualTransaction(amountMinor = -750L, payee = "Linked", categoryId = category.id)
        repo.adoptExternalId(linkedId, "SFX-2")

        assertEquals(false, repo.getTransaction(localId)?.synced)
        assertEquals(true, repo.getTransaction(syncedId)?.synced)
        assertEquals(true, repo.getTransaction(linkedId)?.synced)
    }

    @Test fun updateTransactionCategoryPersists() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val categories = repo.listCategories()
        val id = repo.addManualTransaction(amountMinor = -200L, payee = "Test", categoryId = categories[0].id)
        repo.updateTransactionCategory(id, categories[1].id)
        assertEquals(categories[1].id, repo.getTransaction(id)?.categoryId)
    }

    // N3: a category add can double-fire (keyboard return + bottom-bar button). addCategory must
    // dedupe by name (case-insensitive) against ACTIVE categories so the second fire returns the
    // existing category instead of creating a duplicate row.
    @Test fun addCategoryDeduplicatesByNameCaseInsensitively() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val before = repo.listCategories().size

        val first = repo.addCategory("Travel")
        val second = repo.addCategory("travel") // same name, different case — a double-fire

        assertEquals(first.id, second.id)
        assertEquals(before + 1, repo.listCategories().size)
    }

    @Test fun archiveCategoryRemovesFromActiveList() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        repo.archiveCategory(category.id)
        assertTrue(repo.listCategories().none { it.id == category.id })
    }

    @Test fun archivingCategoryRetainsItsSpendInMonthSummary() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        repo.addManualTransaction(amountMinor = -450L, payee = "Coffee", categoryId = category.id)
        repo.archiveCategory(category.id)

        val summary = repo.monthSummary(YearMonth.now())
        assertEquals(-450L, summary.sumOf { it.totalMinor })
        assertTrue(repo.listCategories().none { it.id == category.id })
    }

    @Test fun needsReviewCountIsZeroForManualOnlyData() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        assertEquals(0, repo.needsReviewCount())
    }

    @Test fun upsertSimpleFinAccountInsertsThenUpdatesSameRow() = runTest {
        val repo = FakeLedgerRepository()
        val id1 = repo.upsertSimpleFinAccount(externalId = "acc-1", name = "Checking", currency = "USD")
        repo.insertExternalTransaction(
            accountId = id1,
            postedEpochDay = 100L,
            amountMinor = -100L,
            payee = "Test",
            memo = "",
            categoryId = null,
            status = TransactionStatus.NEEDS_REVIEW,
            externalId = "txn-1",
            pendingExternal = false,
            dedupHash = "hash-1",
        )

        val id2 = repo.upsertSimpleFinAccount(externalId = "acc-1", name = "Checking Renamed", currency = "USD")

        assertEquals(id1, id2)
        assertEquals("Checking Renamed", repo.listReviewInbox().first().accountName)
    }

    @Test fun insertExternalTransactionIsFindableByExternalId() = runTest {
        val repo = FakeLedgerRepository()
        val accountId = repo.upsertSimpleFinAccount("acc-1", "Checking", "USD")

        val id = repo.insertExternalTransaction(
            accountId = accountId,
            postedEpochDay = 100L,
            amountMinor = -500L,
            payee = "Coffee Shop",
            memo = "",
            categoryId = null,
            status = TransactionStatus.NEEDS_REVIEW,
            externalId = "txn-1",
            pendingExternal = false,
            dedupHash = "hash-1",
        )

        val found = repo.findTransactionByExternal("txn-1")
        assertNotNull(found)
        assertEquals(id, found.id)
        assertEquals(-500L, found.amountMinor)
        assertEquals(TransactionStatus.NEEDS_REVIEW, found.status)

        assertNull(repo.findTransactionByExternal("no-such-txn"))
    }

    @Test fun confirmReviewSetsConfirmedAndCategoryAndDropsFromInbox() = runTest {
        val repo = FakeLedgerRepository()
        val accountId = repo.upsertSimpleFinAccount("acc-1", "Checking", "USD")
        val category = repo.addCategory("Groceries")
        val id = repo.insertExternalTransaction(
            accountId = accountId,
            postedEpochDay = 100L,
            amountMinor = -500L,
            payee = "Store",
            memo = "",
            categoryId = null,
            status = TransactionStatus.NEEDS_REVIEW,
            externalId = "txn-1",
            pendingExternal = false,
            dedupHash = "hash-1",
        )
        assertEquals(1, repo.listReviewInbox().size)

        repo.confirmReview(id, category.id)

        assertTrue(repo.listReviewInbox().isEmpty())
        val ref = repo.findTransactionByExternal("txn-1")
        assertEquals(TransactionStatus.CONFIRMED, ref?.status)
        assertEquals(category.id, ref?.categoryId)
    }

    @Test fun listReviewInboxReturnsOnlyNeedsReviewNewestFirstWithAccountName() = runTest {
        val repo = FakeLedgerRepository()
        val accountId = repo.upsertSimpleFinAccount("acc-1", "Checking", "USD")
        val category = repo.addCategory("Groceries")
        repo.insertExternalTransaction(
            accountId = accountId,
            postedEpochDay = 100L,
            amountMinor = -100L,
            payee = "Old",
            memo = "",
            categoryId = null,
            status = TransactionStatus.NEEDS_REVIEW,
            externalId = "txn-old",
            pendingExternal = false,
            dedupHash = "hash-old",
        )
        val confirmedId = repo.insertExternalTransaction(
            accountId = accountId,
            postedEpochDay = 150L,
            amountMinor = -200L,
            payee = "AlreadyConfirmed",
            memo = "",
            categoryId = category.id,
            status = TransactionStatus.CONFIRMED,
            externalId = "txn-confirmed",
            pendingExternal = false,
            dedupHash = "hash-confirmed",
        )
        repo.insertExternalTransaction(
            accountId = accountId,
            postedEpochDay = 200L,
            amountMinor = -300L,
            payee = "New",
            memo = "",
            categoryId = null,
            status = TransactionStatus.NEEDS_REVIEW,
            externalId = "txn-new",
            pendingExternal = false,
            dedupHash = "hash-new",
        )

        val inbox = repo.listReviewInbox()

        assertEquals(2, inbox.size)
        assertEquals("New", inbox[0].payee)
        assertEquals("Old", inbox[1].payee)
        assertTrue(inbox.all { it.accountName == "Checking" })
        assertTrue(inbox.none { it.id == confirmedId })
    }

    // I-2: Transaction/ReviewItem must carry the *account's* real currency, never a hard-coded
    // USD — this is what lets LedgerFormat render History/Review correctly for non-USD accounts.
    @Test fun transactionsAndReviewItemsCarryTheirAccountsRealCurrency() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        // addManualTransaction always posts "today" (no postedEpochDay param), so the SIMPLEFIN
        // rows below use the same day to land in this month's listTransactions range.
        val today = LocalDate.now().toEpochDay()

        // Seeded MANUAL "Cash" account is USD.
        val usdTxnId = repo.addManualTransaction(amountMinor = -500L, payee = "USD Store", categoryId = category.id)

        // SIMPLEFIN account with a non-USD currency.
        val jpyAccountId = repo.upsertSimpleFinAccount("acc-jpy", "Japan Bank", "JPY")
        val jpyConfirmedId = repo.insertExternalTransaction(
            accountId = jpyAccountId,
            postedEpochDay = today,
            amountMinor = -50000L,
            payee = "JPY Store",
            memo = "",
            categoryId = category.id,
            status = TransactionStatus.CONFIRMED,
            externalId = "jpy-confirmed",
            pendingExternal = false,
            dedupHash = "jpy-confirmed-hash",
        )
        val jpyReviewId = repo.insertExternalTransaction(
            accountId = jpyAccountId,
            postedEpochDay = today,
            amountMinor = -30000L,
            payee = "JPY Needs Review",
            memo = "",
            categoryId = null,
            status = TransactionStatus.NEEDS_REVIEW,
            externalId = "jpy-review",
            pendingExternal = false,
            dedupHash = "jpy-review-hash",
        )

        val transactions = repo.listTransactions(YearMonth.now())
        assertEquals("USD", transactions.first { it.id == usdTxnId }.currency)
        assertEquals("JPY", transactions.first { it.id == jpyConfirmedId }.currency)

        assertEquals("USD", repo.getTransaction(usdTxnId)?.currency)
        assertEquals("JPY", repo.getTransaction(jpyConfirmedId)?.currency)

        val inbox = repo.listReviewInbox()
        assertEquals(1, inbox.size)
        assertEquals(jpyReviewId, inbox.first().id)
        assertEquals("JPY", inbox.first().currency)
    }

    @Test fun insertRuleAndListRulesRoundTrip() = runTest {
        val repo = FakeLedgerRepository()
        val category = repo.addCategory("Dining")

        repo.insertRule("STARBUCKS", category.id)
        val rules = repo.listRules()

        assertEquals(1, rules.size)
        assertEquals("starbucks", rules.first().payeeContains)
        assertEquals(category.id, rules.first().categoryId)
        assertTrue(rules.first().enabled)
    }

    @Test fun pastConfirmationsNormalizesPayeeAndOnlyIncludesConfirmedWithCategory() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        repo.addManualTransaction(amountMinor = -500L, payee = "Starbucks 12345", categoryId = category.id)
        val accountId = repo.upsertSimpleFinAccount("acc-1", "Checking", "USD")
        repo.insertExternalTransaction(
            accountId = accountId,
            postedEpochDay = 100L,
            amountMinor = -600L,
            payee = "Uncategorized",
            memo = "",
            categoryId = null,
            status = TransactionStatus.NEEDS_REVIEW,
            externalId = "txn-1",
            pendingExternal = false,
            dedupHash = "hash-1",
        )

        val past = repo.pastConfirmations()

        assertEquals(1, past.size)
        assertEquals("starbucks", past.first().normalizedPayee)
        assertEquals(category.id, past.first().categoryId)
    }

    @Test fun deleteSimpleFinDataRemovesOnlySimpleFinAccountsAndTransactions() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        val manualId = repo.addManualTransaction(amountMinor = -100L, payee = "Manual", categoryId = category.id)

        val accountId = repo.upsertSimpleFinAccount("acc-1", "Checking", "USD")
        repo.insertExternalTransaction(
            accountId = accountId,
            postedEpochDay = 100L,
            amountMinor = -600L,
            payee = "External",
            memo = "",
            categoryId = null,
            status = TransactionStatus.NEEDS_REVIEW,
            externalId = "txn-1",
            pendingExternal = false,
            dedupHash = "hash-1",
        )

        repo.deleteSimpleFinData()

        assertNotNull(repo.getTransaction(manualId))
        assertNull(repo.findTransactionByExternal("txn-1"))
        assertEquals(0, repo.needsReviewCount())
    }

    @Test fun listStalePendingExternalReturnsOnlyAgedPendingRowsForTheAccount() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        val accountId = repo.upsertSimpleFinAccount("acc-1", "Checking", "USD")
        val day = 1_000L
        val amount = -500L

        val pendingId = repo.insertExternalTransaction(
            accountId = accountId,
            postedEpochDay = day - 10,
            amountMinor = amount,
            payee = "Pending Store",
            memo = "",
            categoryId = 7L,
            status = TransactionStatus.CONFIRMED,
            externalId = "OLD",
            pendingExternal = true,
            dedupHash = "hash-old",
        )
        val settledId = repo.insertExternalTransaction(
            accountId = accountId,
            postedEpochDay = day - 9,
            amountMinor = amount,
            payee = "Settled Store",
            memo = "",
            categoryId = null,
            status = TransactionStatus.NEEDS_REVIEW,
            externalId = "NEW",
            pendingExternal = false,
            dedupHash = "hash-new",
        )
        // Unrelated MANUAL row: different account (the seeded manual account) and today's date,
        // far outside the day window below — must never surface in either query.
        val manualId = repo.addManualTransaction(amountMinor = amount, payee = "Manual", categoryId = category.id)

        val stale = repo.listStalePendingExternal(accountId, day - 5)
        assertEquals(1, stale.size)
        assertEquals(pendingId, stale.first().id)
        assertEquals("OLD", stale.first().externalId)
        assertEquals(7L, stale.first().categoryId)
        assertTrue(stale.none { it.id == settledId || it.id == manualId })

        val matches = repo.findSettledMatches(accountId, amount, day - 13, day - 5)
        assertEquals(1, matches.size)
        assertEquals(settledId, matches.first().id)
        assertEquals("NEW", matches.first().externalId)
        assertTrue(matches.none { it.id == pendingId || it.id == manualId })

        repo.deleteTransaction(pendingId)
        assertNull(repo.getTransaction(pendingId))
        assertTrue(repo.listStalePendingExternal(accountId, day - 5).isEmpty())
        assertNotNull(repo.getTransaction(settledId))
    }

    @Test fun findCrossSourceDedupCandidatesReturnsNonSimpleFinRowsAccountAgnostic() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded()
        val category = repo.listCategories().first()
        // addManualTransaction always posts "today" (no postedEpochDay param), so the window
        // below is built around that same day rather than an arbitrary constant.
        val day = LocalDate.now().toEpochDay()
        val amount = -450L

        val manualId = repo.addManualTransaction(amountMinor = amount, payee = "Coffee Shop", categoryId = category.id)

        val accountId = repo.upsertSimpleFinAccount("acc-1", "Checking", "USD")
        val simplefinId = repo.insertExternalTransaction(
            accountId = accountId,
            postedEpochDay = day,
            amountMinor = amount,
            payee = "Coffee Shop",
            memo = "",
            categoryId = null,
            status = TransactionStatus.NEEDS_REVIEW,
            externalId = "txn-1",
            pendingExternal = false,
            dedupHash = "hash-1",
        )

        val candidates = repo.findCrossSourceDedupCandidates(amount, "USD", day - 1, day + 1)

        assertEquals(1, candidates.size)
        assertEquals(manualId, candidates.first().id)
        assertTrue(candidates.none { it.id == simplefinId })
    }

    // M5: minor units are only comparable within a currency (EUR -450 is EUR4.50; JPY -450 is
    // JPY450). A cross-source candidate must share the incoming bank txn's currency, or a EUR
    // charge could link onto a coincidentally same-minor-units USD manual row.
    @Test fun findCrossSourceDedupCandidatesExcludeRowsOfADifferentCurrency() = runTest {
        val repo = FakeLedgerRepository()
        repo.ensureSeeded() // seeds a USD "Cash" manual account
        val category = repo.listCategories().first()
        val day = LocalDate.now().toEpochDay()
        val amount = -450L

        val usdManualId = repo.addManualTransaction(amountMinor = amount, payee = "Coffee", categoryId = category.id)

        // A EUR bank txn of the same minor units and window must NOT see the USD manual row.
        val eurCandidates = repo.findCrossSourceDedupCandidates(amount, "EUR", day - 1, day + 1)
        assertTrue(eurCandidates.none { it.id == usdManualId })

        // Same currency still matches.
        val usdCandidates = repo.findCrossSourceDedupCandidates(amount, "USD", day - 1, day + 1)
        assertEquals(usdManualId, usdCandidates.single().id)
    }
}
