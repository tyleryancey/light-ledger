package dev.tyler.lightledger.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Robolectric-backed tests that hit the REAL Room/SQLite semantics of the DAO queries changed this
 * session (T2). [FakeLedgerRepository] mirrors these queries by hand, so a green fake-backed test
 * can't catch a semantic SQL mistake — these do (the unique-index rejection, the currency JOIN,
 * NOCASE folding, the `synced` projection). Scoped to the new/changed queries, not an exhaustive
 * DAO suite.
 */
// Use the stock Application, not the manifest's LightSdkApplication: its onCreate() does
// UnifiedPush push-registration that needs the Android KeyStore (unsupported under Robolectric).
// These DAO tests only need a Context to build the in-memory Room DB.
//
// sdk must be >= rootProject.ext["minSdk"] (34 as of the 2026-07-26 upstream sync, was 33):
// Robolectric's PackageParser reads the merged manifest's minSdkVersion and refuses to parse an
// APK that "requires newer sdk version" than the SDK level it is simulating. It can't simply
// follow targetSdk (36) either — that is beyond Robolectric 4.14.1's supported range — so this
// stays pinned, tracking minSdk.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LedgerDaoRoomTest {
    private lateinit var db: LedgerDatabase
    private lateinit var accountDao: AccountDao
    private lateinit var txnDao: TransactionDao
    private lateinit var categoryDao: CategoryDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            LedgerDatabase::class.java,
        ).allowMainThreadQueries().build()
        accountDao = db.accountDao()
        txnDao = db.transactionDao()
        categoryDao = db.categoryDao()
    }

    @After
    fun tearDown() = db.close()

    private fun account(externalId: String?, currency: String = "USD", name: String = "Acct"): Long =
        accountDao.insert(
            AccountEntity(
                name = name,
                kind = if (externalId == null) AccountKind.MANUAL else AccountKind.SIMPLEFIN,
                currency = currency,
                externalId = externalId,
            ),
        )

    private fun txn(
        accountId: Long,
        externalId: String? = null,
        amountMinor: Long = -500,
        postedEpochDay: Long = 100,
        pendingExternal: Boolean = false,
        status: String = TransactionStatus.CONFIRMED,
        categoryId: Long? = null,
        payee: String = "Merchant",
    ): Long = txnDao.insert(
        TransactionEntity(
            accountId = accountId,
            postedEpochDay = postedEpochDay,
            amountMinor = amountMinor,
            payee = payee,
            categoryId = categoryId,
            status = status,
            source = if (externalId == null) TransactionSource.MANUAL else TransactionSource.SIMPLEFIN,
            externalId = externalId,
            pendingExternal = pendingExternal,
            dedupHash = "h",
            createdAtEpochMs = 0,
        ),
    )

    // H1: the unique index on accounts.externalId rejects a second row for the same bank id, but
    // MANUAL rows (externalId NULL) never collide — SQLite treats NULLs as distinct.
    @Test
    fun uniqueIndexRejectsADuplicateExternalIdInsertButAllowsNullExternalIds() {
        account(externalId = "BANK-1")
        assertFailsWith<android.database.sqlite.SQLiteConstraintException> {
            account(externalId = "BANK-1", name = "Dup")
        }
        account(externalId = null)
        account(externalId = null)
        assertEquals(3, accountDao.count()) // BANK-1 + two distinct-NULL manual rows
    }

    // H1: the transactional upsert is idempotent for a repeated bank id (find-then-update).
    @Test
    fun upsertSimpleFinReturnsTheSameRowForARepeatedExternalId() {
        val first = accountDao.upsertSimpleFin("BANK-1", "Checking", "USD")
        val second = accountDao.upsertSimpleFin("BANK-1", "Checking Renamed", "USD")
        assertEquals(first, second)
        assertEquals(1, accountDao.count())
        assertEquals("Checking Renamed", accountDao.findByExternalId("BANK-1")?.name)
    }

    // C1: findByExternalId resolves regardless of which account the row lives on.
    @Test
    fun findByExternalIdIsAccountAgnostic() {
        val manual = account(externalId = null)
        val linkedId = txn(manual, externalId = "SFX-1")
        assertEquals(linkedId, txnDao.findByExternalId("SFX-1")?.id)
    }

    // I2: deleteLocal removes a local row but leaves any externalId-bearing (synced/linked) row.
    @Test
    fun deleteLocalGatesOnExternalIdIsNull() {
        val acct = account(externalId = "BANK-1")
        val localId = txn(acct, externalId = null)
        val syncedId = txn(acct, externalId = "SFX-1")
        txnDao.deleteLocal(localId)
        txnDao.deleteLocal(syncedId)
        assertNull(txnDao.getById(localId))
        assertNotNull(txnDao.getById(syncedId))
    }

    // I2: the synced projection (CASE WHEN externalId IS NOT NULL) reflects externalId presence.
    @Test
    fun syncedProjectionReflectsExternalIdPresence() {
        val acct = account(externalId = "BANK-1")
        val localId = txn(acct, externalId = null)
        val syncedId = txn(acct, externalId = "SFX-1")
        assertFalse(txnDao.getById(localId)!!.synced)
        assertTrue(txnDao.getById(syncedId)!!.synced)
    }

    // C1-b + M5: cross-source candidates exclude already-linked rows AND rows of another currency.
    @Test
    fun crossSourceCandidatesExcludeLinkedRowsAndForeignCurrencies() {
        val usd = account(externalId = null, currency = "USD")
        val unlinked = txn(usd, externalId = null, amountMinor = -450, postedEpochDay = 100)
        txn(usd, externalId = "SFX-9", amountMinor = -450, postedEpochDay = 100) // linked -> excluded
        val eur = account(externalId = null, currency = "EUR", name = "EurCash")
        txn(eur, externalId = null, amountMinor = -450, postedEpochDay = 100) // wrong currency -> excluded

        assertEquals(listOf(unlinked), txnDao.findCrossSourceCandidateRows(-450, "USD", 99, 101).map { it.id })
        assertTrue(txnDao.findCrossSourceCandidateRows(-450, "EUR", 99, 101).none { it.accountId == usd })
    }

    // I3: MIN(postedEpochDay) over aged pending rows across all accounts, null when none.
    @Test
    fun oldestStalePendingEpochDayReturnsMinAcrossAccountsOrNull() {
        assertNull(txnDao.oldestStalePendingEpochDay(1000))
        val a1 = account(externalId = "BANK-1")
        val a2 = account(externalId = "BANK-2", name = "Acct2")
        txn(a1, externalId = "P1", pendingExternal = true, postedEpochDay = 990)
        txn(a2, externalId = "P2", pendingExternal = true, postedEpochDay = 980)
        txn(a1, externalId = "P3", pendingExternal = true, postedEpochDay = 2000) // not aged (> threshold)
        assertEquals(980, txnDao.oldestStalePendingEpochDay(1000))
    }

    // N3: findActiveByName folds case via COLLATE NOCASE — but SQLite NOCASE folds ASCII only. So a
    // case difference in an ASCII letter matches ("Café"/"café" differ only in C/c and DO dedupe),
    // while a case difference in a NON-ASCII letter does NOT ("École"/"école" differ in É/é, which
    // NOCASE leaves distinct). This pins the real SQLite semantics that FakeLedgerRepository's
    // Kotlin `equals(ignoreCase = true)` (Unicode) only approximates — the fake WOULD fold É/é, so
    // it dedupes "École"/"école" while the real DB inserts a duplicate.
    @Test
    fun findActiveByNameFoldsAsciiCaseIncludingAcrossAsciiLettersButNotAccentedOnes() {
        categoryDao.insert(CategoryEntity(name = "Travel", sortOrder = 0))
        assertEquals("Travel", categoryDao.findActiveByName("travel")?.name)
        assertEquals("Travel", categoryDao.findActiveByName("TRAVEL")?.name)

        // ASCII case difference (C/c) folds -> match.
        categoryDao.insert(CategoryEntity(name = "Café", sortOrder = 1))
        assertEquals("Café", categoryDao.findActiveByName("café")?.name)

        // Non-ASCII case difference (É/é) does NOT fold under NOCASE -> no match.
        categoryDao.insert(CategoryEntity(name = "École", sortOrder = 2))
        assertNull(categoryDao.findActiveByName("école"))
    }
}
