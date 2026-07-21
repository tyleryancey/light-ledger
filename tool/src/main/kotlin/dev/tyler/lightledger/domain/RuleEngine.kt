package dev.tyler.lightledger.domain

data class CategoryRule(
    val id: Long,
    val payeeContains: String,
    val categoryId: Long,
    val enabled: Boolean,
)

data class PastConfirmation(val normalizedPayee: String, val categoryId: Long)

object RuleEngine {
    fun matchCategory(rules: List<CategoryRule>, payee: String): Long? {
        // Normalize the incoming payee the SAME way rules are stored (DedupHash.normalizePayee:
        // lowercase + trim + collapse whitespace + strip trailing digits), so a learned rule for
        // e.g. "uber eats" still matches a fixed-width feed payee like "UBER   EATS 8422".
        val normalized = DedupHash.normalizePayee(payee)
        return rules.firstOrNull { it.enabled && normalized.contains(it.payeeContains) }?.categoryId
    }

    fun shouldCreateRule(
        pastConfirmations: List<PastConfirmation>,
        normalizedPayee: String,
        categoryId: Long,
        threshold: Int = 3,
    ): Boolean {
        val matches = pastConfirmations.count {
            it.normalizedPayee == normalizedPayee && it.categoryId == categoryId
        }
        return matches >= threshold
    }
}
