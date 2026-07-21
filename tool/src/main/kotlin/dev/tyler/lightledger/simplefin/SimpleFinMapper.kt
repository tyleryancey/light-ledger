package dev.tyler.lightledger.simplefin

import dev.tyler.lightledger.domain.AmountParser
import dev.tyler.lightledger.domain.CurrencyExponent
import java.time.Instant
import java.time.ZoneId

/** A SimpleFIN transaction mapped into ledger-native shapes (pure Kotlin, no Android). */
data class MappedExternalTxn(
    val externalId: String,
    val postedEpochDay: Long,
    val amountMinor: Long,
    val payee: String,
    val memo: String,
    val pending: Boolean,
)

object SimpleFinMapper {
    fun toMappedTransactions(account: SimpleFinAccount): List<MappedExternalTxn> =
        account.transactions.mapNotNull { txn ->
            // posted is 0 for a pending txn (real time in transacted_at); a row with neither has no
            // placeable date, so skip it rather than dating it to 1970 (a phantom no month view shows
            // and the pending-settle pass can never reconcile).
            val postedSeconds = txn.posted.takeIf { it > 0 } ?: txn.transactedAt ?: return@mapNotNull null
            MappedExternalTxn(
                externalId = txn.id,
                postedEpochDay = Instant.ofEpochSecond(postedSeconds)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                    .toEpochDay(),
                amountMinor = AmountParser.parseToMinorUnits(txn.amount, CurrencyExponent.of(account.currency)),
                payee = txn.payee ?: txn.description,
                memo = txn.memo ?: "",
                pending = txn.pending,
            )
        }
}
