package dev.tyler.lightledger.simplefin

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * SimpleFIN "Account Set" response shape, per CLAUDE-light-ledger.md §6.1.4.
 * Only the fields the ledger actually consumes are modeled; everything else
 * (balance, available-balance, balance-date, org, ...) is tolerated via
 * [SimpleFinDecoder]'s `ignoreUnknownKeys = true`.
 */
@Serializable
data class AccountSet(
    val errors: List<String> = emptyList(),
    val accounts: List<SimpleFinAccount> = emptyList(),
)

@Serializable
data class SimpleFinAccount(
    val id: String,
    val name: String,
    val currency: String,
    val transactions: List<SimpleFinTransaction> = emptyList(),
)

@Serializable
data class SimpleFinTransaction(
    val id: String,
    // posted is 0 for a pending txn (its real time is in transacted_at), and may be absent entirely
    // for a malformed row — default 0 so one bad row never fails decode of the whole AccountSet.
    val posted: Long = 0,
    @SerialName("transacted_at") val transactedAt: Long? = null,
    val amount: String,
    val description: String = "",
    val payee: String? = null,
    val memo: String? = null,
    val pending: Boolean = false,
)
