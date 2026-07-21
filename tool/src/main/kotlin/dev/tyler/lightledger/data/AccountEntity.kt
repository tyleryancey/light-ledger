package dev.tyler.lightledger.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// Unique index on externalId: SIMPLEFIN accounts carry the bank's globally-unique account id, so a
// concurrent-sync check-then-insert race can't leave two rows for one bank account (the second
// insert fails). MANUAL rows have externalId = null and SQLite treats NULLs as distinct, so the
// single seeded "Cash" account (and any future manual account) is unaffected.
@Entity(
    tableName = "accounts",
    indices = [Index(value = ["externalId"], unique = true)],
)
data class AccountEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val kind: String,
    val currency: String,
    val externalId: String? = null,
    val csvProfileId: Long? = null,
    val archived: Boolean = false,
)
