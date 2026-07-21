package dev.tyler.lightledger.data

import dev.tyler.lightledger.domain.CategoryRule
import dev.tyler.lightledger.domain.DedupHash
import dev.tyler.lightledger.domain.LedgerMath
import dev.tyler.lightledger.domain.PastConfirmation
import androidx.room.withTransaction
import dev.tyler.lightledger.domain.TransactionAmount
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class RoomLedgerRepository private constructor(
    database: LedgerDatabase,
) : LedgerRepository {
    private val db = database
    private val accountDao = database.accountDao()
    private val transactionDao = database.transactionDao()
    private val categoryDao = database.categoryDao()
    private val ruleDao = database.ruleDao()
    private val seedMutex = Mutex()

    // Seeding runs at most once per process, but ensureSeeded() is called on every screen show —
    // short-circuit on a volatile flag instead of re-issuing two COUNT queries each time.
    @Volatile
    private var seeded = false

    override suspend fun ensureSeeded() {
        if (seeded) return
        withContext(Dispatchers.IO) {
            seedMutex.withLock {
                if (seeded) return@withLock
                if (accountDao.count() == 0) {
                    accountDao.insert(AccountEntity(name = "Cash", kind = AccountKind.MANUAL, currency = DEFAULT_CURRENCY))
                }
                if (categoryDao.count() == 0) {
                    DEFAULT_CATEGORIES.forEachIndexed { index, name ->
                        categoryDao.insert(CategoryEntity(name = name, sortOrder = index))
                    }
                }
                seeded = true
            }
        }
    }

    override suspend fun listCategories(): List<Category> = withContext(Dispatchers.IO) {
        categoryDao.listActive().map { it.toDomain() }
    }

    override suspend fun addCategory(name: String): Category = withContext(Dispatchers.IO) {
        // Dedupe by name (case-insensitive): a double-fire (keyboard return + bottom-bar button)
        // must not create a duplicate row — return the existing active category if one already has
        // this name (N3). A truly concurrent double-insert would still need a unique index
        // (deferred: that's another schema bump).
        categoryDao.findActiveByName(name)?.let { return@withContext it.toDomain() }
        val nextOrder = categoryDao.count()
        val id = categoryDao.insert(CategoryEntity(name = name, sortOrder = nextOrder))
        Category(id = id, name = name, sortOrder = nextOrder)
    }

    override suspend fun renameCategory(id: Long, name: String): Unit = withContext(Dispatchers.IO) {
        categoryDao.rename(id, name)
        Unit
    }

    override suspend fun archiveCategory(id: Long): Unit = withContext(Dispatchers.IO) {
        categoryDao.archive(id)
        Unit
    }

    override suspend fun addManualTransaction(
        amountMinor: Long,
        payee: String,
        categoryId: Long,
        memo: String,
    ): Long = withContext(Dispatchers.IO) {
        val account = accountDao.findManualAccount()
            ?: error("Manual account missing — call ensureSeeded() first")
        val postedEpochDay = LocalDate.now().toEpochDay()
        transactionDao.insert(
            TransactionEntity(
                accountId = account.id,
                postedEpochDay = postedEpochDay,
                amountMinor = amountMinor,
                payee = payee,
                memo = memo,
                categoryId = categoryId,
                status = TransactionStatus.CONFIRMED,
                source = TransactionSource.MANUAL,
                dedupHash = DedupHash.compute(account.id, postedEpochDay, amountMinor, payee),
                createdAtEpochMs = System.currentTimeMillis(),
            ),
        )
    }

    override suspend fun monthSummary(month: YearMonth): List<CategoryMonthTotal> = withContext(Dispatchers.IO) {
        val range = LedgerMath.epochDayRange(month)
        val rows = transactionDao.listConfirmedAmountsInRange(range.first, range.last)
        val categoriesById = categoryDao.listAll().associateBy { it.id }
        LedgerMath.categoryTotals(
            rows.mapNotNull { row ->
                val categoryId = row.categoryId ?: return@mapNotNull null
                TransactionAmount(categoryId = categoryId, currency = row.currency, amountMinor = row.amountMinor)
            },
        ).mapNotNull { total ->
            val categoryId = total.categoryId ?: return@mapNotNull null
            val name = categoriesById[categoryId]?.name ?: return@mapNotNull null
            CategoryMonthTotal(
                categoryId = categoryId,
                categoryName = name,
                totalMinor = total.totalMinor,
                currency = total.currency,
            )
        }
    }

    override suspend fun listTransactions(month: YearMonth): List<Transaction> = withContext(Dispatchers.IO) {
        val range = LedgerMath.epochDayRange(month)
        transactionDao.listConfirmedInRange(range.first, range.last)
    }

    override suspend fun getTransaction(id: Long): Transaction? = withContext(Dispatchers.IO) {
        transactionDao.getById(id)
    }

    override suspend fun updateTransactionCategory(id: Long, categoryId: Long): Unit = withContext(Dispatchers.IO) {
        transactionDao.updateCategory(id, categoryId)
        Unit
    }

    override suspend fun updateTransactionMemo(id: Long, memo: String): Unit = withContext(Dispatchers.IO) {
        transactionDao.updateMemo(id, memo)
        Unit
    }

    override suspend fun deleteTransaction(id: Long): Unit = withContext(Dispatchers.IO) {
        transactionDao.delete(id)
        Unit
    }

    override suspend fun deleteLocalTransaction(id: Long): Unit = withContext(Dispatchers.IO) {
        transactionDao.deleteLocal(id)
        Unit
    }

    override suspend fun needsReviewCount(): Int = withContext(Dispatchers.IO) {
        transactionDao.countNeedsReview()
    }

    override suspend fun upsertSimpleFinAccount(
        externalId: String,
        name: String,
        currency: String,
    ): Long = withContext(Dispatchers.IO) {
        // Atomic find-then-insert/update (see AccountDao.upsertSimpleFin) — closes the concurrent-
        // sync check-then-insert race that could otherwise duplicate a bank account.
        accountDao.upsertSimpleFin(externalId, name, currency)
    }

    override suspend fun findTransactionByExternal(externalId: String): TxnRef? =
        withContext(Dispatchers.IO) {
            transactionDao.findByExternalId(externalId)?.toTxnRef()
        }

    override suspend fun insertExternalTransaction(
        accountId: Long,
        postedEpochDay: Long,
        amountMinor: Long,
        payee: String,
        memo: String,
        categoryId: Long?,
        status: String,
        externalId: String,
        pendingExternal: Boolean,
        dedupHash: String,
    ): Long = withContext(Dispatchers.IO) {
        transactionDao.insert(
            TransactionEntity(
                accountId = accountId,
                postedEpochDay = postedEpochDay,
                amountMinor = amountMinor,
                payee = payee,
                memo = memo,
                categoryId = categoryId,
                status = status,
                source = TransactionSource.SIMPLEFIN,
                externalId = externalId,
                pendingExternal = pendingExternal,
                dedupHash = dedupHash,
                createdAtEpochMs = System.currentTimeMillis(),
            ),
        )
    }

    override suspend fun updateExternalTransactionFields(
        id: Long,
        amountMinor: Long,
        payee: String,
        postedEpochDay: Long,
        pendingExternal: Boolean,
    ): Unit = withContext(Dispatchers.IO) {
        transactionDao.updateExternalFields(id, amountMinor, payee, postedEpochDay, pendingExternal)
        Unit
    }

    override suspend fun adoptExternalId(id: Long, externalId: String): Unit = withContext(Dispatchers.IO) {
        transactionDao.setExternalId(id, externalId)
        Unit
    }

    override suspend fun listReviewInbox(): List<ReviewItem> = withContext(Dispatchers.IO) {
        transactionDao.listNeedsReviewWithAccount()
    }

    override suspend fun confirmReview(id: Long, categoryId: Long): Unit = withContext(Dispatchers.IO) {
        transactionDao.confirm(id, categoryId)
        Unit
    }

    override suspend fun migratePendingSettlement(oldId: Long, newId: Long, categoryId: Long): Unit =
        withContext(Dispatchers.IO) {
            // Atomic: confirm the settled re-post with the user's category AND delete the stale
            // pending row as one transaction, so a crash between them can't leave both rows (N1).
            db.withTransaction {
                transactionDao.confirm(newId, categoryId)
                transactionDao.delete(oldId)
            }
        }

    override suspend fun pastConfirmations(): List<PastConfirmation> = withContext(Dispatchers.IO) {
        transactionDao.listConfirmedPayeeCategory().map {
            PastConfirmation(normalizedPayee = DedupHash.normalizePayee(it.payee), categoryId = it.categoryId)
        }
    }

    override suspend fun insertRule(payeeContains: String, categoryId: Long): Unit = withContext(Dispatchers.IO) {
        ruleDao.insert(RuleEntity(payeeContains = DedupHash.normalizePayee(payeeContains), categoryId = categoryId))
        Unit
    }

    override suspend fun listRules(): List<CategoryRule> = withContext(Dispatchers.IO) {
        ruleDao.listEnabled().map { it.toDomain() }
    }

    override suspend fun deleteSimpleFinData() {
        // Atomic clear: the two deletes must land as one transaction. Sync cancellation is
        // cooperative, so an in-flight sync pass can still write; without a transaction it could
        // insert a SIMPLEFIN row between these two deletes, leaving a row with a dangling accountId.
        // That orphan is counted by countNeedsReview but hidden by the inbox INNER JOIN — a
        // permanent "N to review" badge over an empty Review screen (I7).
        db.withTransaction {
            // Delete transactions first: the query targets accountId IN (SIMPLEFIN accounts),
            // so the accounts must still exist when it runs.
            transactionDao.deleteBySimpleFinAccounts()
            accountDao.deleteSimpleFinAccounts()
        }
    }

    override suspend fun listSimpleFinAccounts(): List<String> = withContext(Dispatchers.IO) {
        accountDao.listSimpleFinAccountNames()
    }

    override suspend fun listStalePendingExternal(accountId: Long, olderThanEpochDay: Long): List<TxnRef> =
        withContext(Dispatchers.IO) {
            transactionDao.listStalePendingExternalRows(accountId, olderThanEpochDay).map { it.toTxnRef() }
        }

    override suspend fun oldestStalePendingEpochDay(olderThanEpochDay: Long): Long? =
        withContext(Dispatchers.IO) {
            transactionDao.oldestStalePendingEpochDay(olderThanEpochDay)
        }

    override suspend fun findSettledMatches(
        accountId: Long,
        amountMinor: Long,
        minEpochDay: Long,
        maxEpochDay: Long,
    ): List<TxnRef> = withContext(Dispatchers.IO) {
        transactionDao.findSettledMatchRows(accountId, amountMinor, minEpochDay, maxEpochDay).map { it.toTxnRef() }
    }

    override suspend fun findCrossSourceDedupCandidates(
        amountMinor: Long,
        currency: String,
        minEpochDay: Long,
        maxEpochDay: Long,
    ): List<TxnRef> = withContext(Dispatchers.IO) {
        transactionDao.findCrossSourceCandidateRows(amountMinor, currency, minEpochDay, maxEpochDay).map { it.toTxnRef() }
    }

    companion object {
        const val DATABASE_NAME = "ledger.db"
        private const val DEFAULT_CURRENCY = "USD"
        private val DEFAULT_CATEGORIES = listOf(
            "Groceries", "Dining", "Transport", "Home", "Health", "Fun", "Income", "Other",
        )

        @Volatile
        private var instance: RoomLedgerRepository? = null

        fun getInstance(databaseProvider: () -> LedgerDatabase): RoomLedgerRepository {
            return instance ?: synchronized(this) {
                instance ?: RoomLedgerRepository(databaseProvider()).also { instance = it }
            }
        }
    }
}

private fun CategoryEntity.toDomain() = Category(id = id, name = name, sortOrder = sortOrder)

private fun TransactionEntity.toTxnRef() = TxnRef(
    id = id,
    accountId = accountId,
    source = source,
    status = status,
    categoryId = categoryId,
    externalId = externalId,
    postedEpochDay = postedEpochDay,
    amountMinor = amountMinor,
    payee = payee,
    pendingExternal = pendingExternal,
)

private fun RuleEntity.toDomain() = CategoryRule(
    id = id,
    payeeContains = payeeContains,
    categoryId = categoryId,
    enabled = enabled,
)
