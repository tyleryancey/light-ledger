package dev.tyler.lightledger.ui.shared

import dev.tyler.lightledger.domain.CurrencyExponent
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.LocalDate
import java.time.YearMonth
import java.util.Currency
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared currency-aware amount/date formatting for Home/History/Review. Android-free (only
 * java.text/java.math/java.time/java.util + domain) so it's plain-JVM unit-testable.
 */
object LedgerFormat {

    /**
     * Formats minor units (cents) as a localized currency string, scaling by the currency's own
     * exponent (JPY=0, USD=2, BHD=3) rather than a fixed /100. NumberFormat.setCurrency does NOT
     * adjust the format's fraction-digit count on its own (JDK behavior) — without explicitly
     * setting min/max fraction digits here, non-USD currencies would render with USD's 2 decimal
     * places. Exact via BigDecimal to avoid float rounding.
     */
    // Configured currency formatters cached per code: NumberFormat.getCurrencyInstance +
    // Currency.getInstance are comparatively heavy, and amount() runs per row during composition.
    // DecimalFormat.format is not thread-safe, so guard the shared instance.
    private val formatters = ConcurrentHashMap<String, NumberFormat>()

    private fun formatterFor(currencyCode: String): NumberFormat =
        formatters.computeIfAbsent(currencyCode) { code ->
            NumberFormat.getCurrencyInstance(Locale.US).apply {
                try {
                    currency = Currency.getInstance(code)
                } catch (e: IllegalArgumentException) {
                    // Unknown/invalid ISO 4217 code — keep the default USD-formatted instance.
                }
                val exponent = CurrencyExponent.of(code)
                minimumFractionDigits = exponent
                maximumFractionDigits = exponent
            }
        }

    fun amount(amountMinor: Long, currencyCode: String): String {
        val format = formatterFor(currencyCode)
        val major = BigDecimal.valueOf(amountMinor).movePointLeft(CurrencyExponent.of(currencyCode))
        return synchronized(format) { format.format(major) }
    }

    fun date(epochDay: Long): String {
        val date = LocalDate.ofEpochDay(epochDay)
        return date.month.name.take(3) + " " + date.dayOfMonth + ", " + date.year
    }

    /** Three-letter month + year, e.g. "JUL 2026" — the shared Home/History month header. */
    fun monthTitle(month: YearMonth): String = month.month.name.take(3) + " " + month.year
}
