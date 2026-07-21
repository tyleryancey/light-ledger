package dev.tyler.lightledger.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction

@Dao
internal interface AccountDao {
    @Insert
    fun insert(account: AccountEntity): Long

    /**
     * Atomic SIMPLEFIN account upsert: find-then-insert/update in ONE transaction so two concurrent
     * syncs can't both observe a missing account and both insert it — SQLite serializes write
     * transactions, so the second runs after the first commits and takes the update path. The unique
     * index on [AccountEntity.externalId] is the backstop if a race ever slips through.
     */
    @Transaction
    fun upsertSimpleFin(externalId: String, name: String, currency: String): Long {
        findByExternalId(externalId)?.let {
            updateAccount(it.id, name, currency)
            return it.id
        }
        return insert(
            AccountEntity(name = name, kind = AccountKind.SIMPLEFIN, currency = currency, externalId = externalId),
        )
    }

    @Query("SELECT COUNT(*) FROM accounts")
    fun count(): Int

    @Query("SELECT * FROM accounts WHERE kind = 'MANUAL' AND archived = 0 LIMIT 1")
    fun findManualAccount(): AccountEntity?

    @Query("SELECT * FROM accounts WHERE externalId = :externalId LIMIT 1")
    fun findByExternalId(externalId: String): AccountEntity?

    @Query("UPDATE accounts SET name = :name, currency = :currency WHERE id = :id")
    fun updateAccount(id: Long, name: String, currency: String): Int

    @Query("DELETE FROM accounts WHERE kind = 'SIMPLEFIN'")
    fun deleteSimpleFinAccounts(): Int

    @Query("SELECT name FROM accounts WHERE kind = 'SIMPLEFIN' AND archived = 0 ORDER BY name")
    fun listSimpleFinAccountNames(): List<String>
}
