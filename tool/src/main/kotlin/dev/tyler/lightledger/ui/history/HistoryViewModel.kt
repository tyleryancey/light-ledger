package dev.tyler.lightledger.ui.history

import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightViewModel
import dev.tyler.lightledger.data.Category
import dev.tyler.lightledger.data.LedgerRepository
import dev.tyler.lightledger.data.Transaction
import java.time.YearMonth
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class HistoryUiState(
    val month: YearMonth = YearMonth.now(),
    val transactions: List<Transaction> = emptyList(),
    val categories: List<Category> = emptyList(),
    val selectedTransactionId: Long? = null,
)

class HistoryViewModel(private val repository: LedgerRepository) : LightViewModel<Unit>() {
    private val _uiState = MutableStateFlow(HistoryUiState())
    val uiState: StateFlow<HistoryUiState> = _uiState.asStateFlow()

    init {
        reload()
    }

    private fun reload() {
        val targetMonth = _uiState.value.month
        viewModelScope.launch {
            val transactions = repository.listTransactions(targetMonth)
            val categories = repository.listCategories()
            _uiState.update { current ->
                // Apply against the CURRENT state (not a pre-suspend snapshot, which would clobber a
                // month change or a detail selection made while the query was in flight). Drop a
                // stale reload outright: if the month moved on, a newer reload now owns the state.
                if (current.month != targetMonth) current
                else current.copy(transactions = transactions, categories = categories)
            }
        }
    }

    fun showPreviousMonth() {
        _uiState.value = _uiState.value.copy(month = _uiState.value.month.minusMonths(1))
        reload()
    }

    fun showNextMonth() {
        _uiState.value = _uiState.value.copy(month = _uiState.value.month.plusMonths(1))
        reload()
    }

    fun openDetail(id: Long) {
        _uiState.value = _uiState.value.copy(selectedTransactionId = id)
    }

    fun closeDetail() {
        _uiState.value = _uiState.value.copy(selectedTransactionId = null)
    }

    fun updateCategory(categoryId: Long) {
        val id = _uiState.value.selectedTransactionId ?: return
        viewModelScope.launch {
            // Shield the write: a screen-pop mid-flight must not lose the recategorization (the
            // trailing reload() is a re-fetch and safe to lose).
            withContext(NonCancellable) { repository.updateTransactionCategory(id, categoryId) }
            reload()
        }
    }

    fun deleteSelected() {
        val id = _uiState.value.selectedTransactionId ?: return
        viewModelScope.launch {
            // Gated delete: a bank-synced (or cross-source-linked) row is left in place — deleting
            // it would only re-import it next sync (I2). The UI hides the affordance for such rows,
            // so this is normally reached only for local rows; the gate is belt-and-suspenders.
            withContext(NonCancellable) { repository.deleteLocalTransaction(id) }
            _uiState.value = _uiState.value.copy(selectedTransactionId = null)
            reload()
        }
    }

    override fun onBackPressed(): Boolean {
        if (_uiState.value.selectedTransactionId != null) {
            closeDetail()
            return true
        }
        return false
    }
}
