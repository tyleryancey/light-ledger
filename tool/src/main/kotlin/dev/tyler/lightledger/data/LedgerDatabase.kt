package dev.tyler.lightledger.data

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        AccountEntity::class,
        TransactionEntity::class,
        CategoryEntity::class,
        RuleEntity::class,
        CsvProfileEntity::class,
    ],
    // v2: unique index on accounts.externalId (H1). Pre-release, so the builder opts into
    // destructiveMigration (see buildDatabase call sites) rather than shipping a 1->2 migration.
    version = 2,
    exportSchema = false,
)
abstract class LedgerDatabase : RoomDatabase() {
    internal abstract fun accountDao(): AccountDao
    internal abstract fun transactionDao(): TransactionDao
    internal abstract fun categoryDao(): CategoryDao
    internal abstract fun ruleDao(): RuleDao
}
