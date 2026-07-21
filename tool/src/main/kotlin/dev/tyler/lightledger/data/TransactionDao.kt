package dev.tyler.lightledger.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
internal interface TransactionDao {
    @Insert
    fun insert(transaction: TransactionEntity): Long

    /**
     * Currency-aware projection for History: joins the account's real currency so a non-USD
     * account's transactions never render hard-coded USD (mirrors [listNeedsReviewWithAccount]'s
     * INNER JOIN and [listConfirmedAmountsInRange]'s currency projection).
     */
    @Query(
        "SELECT t.id AS id, t.accountId AS accountId, t.postedEpochDay AS postedEpochDay, " +
            "t.amountMinor AS amountMinor, t.payee AS payee, t.memo AS memo, t.categoryId AS categoryId, " +
            "a.currency AS currency, " +
            "CASE WHEN t.externalId IS NOT NULL THEN 1 ELSE 0 END AS synced " +
            "FROM transactions t INNER JOIN accounts a ON t.accountId = a.id " +
            "WHERE t.status = 'CONFIRMED' AND t.postedEpochDay BETWEEN :startEpochDay AND :endEpochDay " +
            "ORDER BY t.postedEpochDay DESC, t.id DESC",
    )
    fun listConfirmedInRange(startEpochDay: Long, endEpochDay: Long): List<Transaction>

    /** Currency-aware single-row projection backing [RoomLedgerRepository.getTransaction]. */
    @Query(
        "SELECT t.id AS id, t.accountId AS accountId, t.postedEpochDay AS postedEpochDay, " +
            "t.amountMinor AS amountMinor, t.payee AS payee, t.memo AS memo, t.categoryId AS categoryId, " +
            "a.currency AS currency, " +
            "CASE WHEN t.externalId IS NOT NULL THEN 1 ELSE 0 END AS synced " +
            "FROM transactions t INNER JOIN accounts a ON t.accountId = a.id " +
            "WHERE t.id = :id",
    )
    fun getById(id: Long): Transaction?

    @Query("UPDATE transactions SET categoryId = :categoryId WHERE id = :id")
    fun updateCategory(id: Long, categoryId: Long): Int

    @Query("UPDATE transactions SET memo = :memo WHERE id = :id")
    fun updateMemo(id: Long, memo: String): Int

    @Query("DELETE FROM transactions WHERE id = :id")
    fun delete(id: Long): Int

    /** User-facing delete gated to genuinely local rows: a row carrying a bank externalId (native
     *  SIMPLEFIN or a cross-source-linked local row) is left in place, so the user can't delete it
     *  only for the next sync to re-import it (I2). The sync engine uses [delete] unconditionally. */
    @Query("DELETE FROM transactions WHERE id = :id AND externalId IS NULL")
    fun deleteLocal(id: Long): Int

    @Query("SELECT COUNT(*) FROM transactions WHERE status = 'NEEDS_REVIEW'")
    fun countNeedsReview(): Int

    /** Account-agnostic: an externalId (the bank's globally-unique txn id) resolves to its row
     *  regardless of account. A cross-source link adopts the id onto a MANUAL row on a *different*
     *  account, so the next sync must still re-find it here — else the settled/revised txn, which
     *  no longer matches the ±1-day cross-source window, would insert as a duplicate. */
    @Query("SELECT * FROM transactions WHERE externalId = :externalId LIMIT 1")
    fun findByExternalId(externalId: String): TransactionEntity?

    @Query(
        "SELECT t.id AS id, t.postedEpochDay AS postedEpochDay, t.amountMinor AS amountMinor, " +
            "t.payee AS payee, a.name AS accountName, t.categoryId AS categoryId, a.currency AS currency " +
            "FROM transactions t INNER JOIN accounts a ON t.accountId = a.id " +
            "WHERE t.status = 'NEEDS_REVIEW' " +
            "ORDER BY t.postedEpochDay DESC, t.id DESC",
    )
    fun listNeedsReviewWithAccount(): List<ReviewItem>

    @Query("UPDATE transactions SET categoryId = :categoryId, status = 'CONFIRMED' WHERE id = :id")
    fun confirm(id: Long, categoryId: Long): Int

    @Query(
        "UPDATE transactions SET amountMinor = :amountMinor, payee = :payee, " +
            "postedEpochDay = :postedEpochDay, pendingExternal = :pendingExternal WHERE id = :id",
    )
    fun updateExternalFields(
        id: Long,
        amountMinor: Long,
        payee: String,
        postedEpochDay: Long,
        pendingExternal: Boolean,
    ): Int

    @Query("UPDATE transactions SET externalId = :externalId WHERE id = :id")
    fun setExternalId(id: Long, externalId: String): Int

    @Query("SELECT payee, categoryId FROM transactions WHERE status = 'CONFIRMED' AND categoryId IS NOT NULL")
    fun listConfirmedPayeeCategory(): List<PayeeCategoryRow>

    @Query("DELETE FROM transactions WHERE accountId IN (SELECT id FROM accounts WHERE kind = 'SIMPLEFIN')")
    fun deleteBySimpleFinAccounts(): Int

    @Query(
        "SELECT t.categoryId AS categoryId, t.amountMinor AS amountMinor, a.currency AS currency " +
            "FROM transactions t JOIN accounts a ON t.accountId = a.id " +
            "WHERE t.status = 'CONFIRMED' AND t.postedEpochDay BETWEEN :startEpochDay AND :endEpochDay",
    )
    fun listConfirmedAmountsInRange(startEpochDay: Long, endEpochDay: Long): List<CategoryAmountRow>

    /** Pending-external rows stuck since before [olderThanEpochDay] — pending-settle candidates. */
    @Query(
        "SELECT * FROM transactions WHERE accountId = :accountId AND pendingExternal = 1 " +
            "AND postedEpochDay <= :olderThanEpochDay",
    )
    fun listStalePendingExternalRows(accountId: Long, olderThanEpochDay: Long): List<TransactionEntity>

    /** Earliest posted-day among aged pending-external rows (<= [olderThanEpochDay]) across ALL
     *  accounts, or null if none. Drives the reconciliation-fetch widening so a pending hold older
     *  than the incremental overlap is still covered by the fetch window and can be reconciled (I3).
     *  `pendingExternal = 1` already implies a SIMPLEFIN row, so no kind filter is needed. */
    @Query("SELECT MIN(postedEpochDay) FROM transactions WHERE pendingExternal = 1 AND postedEpochDay <= :olderThanEpochDay")
    fun oldestStalePendingEpochDay(olderThanEpochDay: Long): Long?

    /** Settled (non-pending) rows that could be a stale pending row's re-posted replacement. */
    @Query(
        "SELECT * FROM transactions WHERE accountId = :accountId AND pendingExternal = 0 " +
            "AND amountMinor = :amountMinor AND postedEpochDay BETWEEN :minEpochDay AND :maxEpochDay",
    )
    fun findSettledMatchRows(
        accountId: Long,
        amountMinor: Long,
        minEpochDay: Long,
        maxEpochDay: Long,
    ): List<TransactionEntity>

    /**
     * Account-agnostic cross-source dedup candidates: any UNLINKED non-SIMPLEFIN row (MANUAL/CSV)
     * matching amount + [currency] and within a posted-day window, regardless of which account it
     * lives on. `externalId IS NULL` excludes rows already cross-source-linked in a prior sync
     * (they've adopted a bank externalId), so a second incoming txn can never re-claim an
     * already-linked row. The accounts JOIN adds the currency match — minor units are only
     * comparable within a currency, so a EUR charge must not link onto a USD row (M5).
     */
    @Query(
        "SELECT t.* FROM transactions t JOIN accounts a ON t.accountId = a.id " +
            "WHERE t.source != 'SIMPLEFIN' AND t.externalId IS NULL " +
            "AND t.amountMinor = :amountMinor AND a.currency = :currency " +
            "AND t.postedEpochDay BETWEEN :minEpochDay AND :maxEpochDay",
    )
    fun findCrossSourceCandidateRows(
        amountMinor: Long,
        currency: String,
        minEpochDay: Long,
        maxEpochDay: Long,
    ): List<TransactionEntity>
}

/** Narrow projection for [TransactionDao.listConfirmedPayeeCategory]; not exposed outside the data layer. */
internal data class PayeeCategoryRow(val payee: String, val categoryId: Long)

/**
 * Narrow projection for [TransactionDao.listConfirmedAmountsInRange] — joins the account's real
 * currency so [RoomLedgerRepository.monthSummary] never hard-codes USD onto a non-USD account's
 * transactions. Not exposed outside the data layer.
 */
internal data class CategoryAmountRow(val categoryId: Long?, val amountMinor: Long, val currency: String)
