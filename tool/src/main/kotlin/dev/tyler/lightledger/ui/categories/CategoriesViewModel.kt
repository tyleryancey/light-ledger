package dev.tyler.lightledger.ui.categories

import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SimpleLightScreen
import dev.tyler.lightledger.data.Category
import dev.tyler.lightledger.data.LedgerRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CategoriesViewModel(private val repository: LedgerRepository) : LightViewModel<Unit>() {
    private val _categories = MutableStateFlow<List<Category>>(emptyList())
    val categories: StateFlow<List<Category>> = _categories.asStateFlow()

    init {
        reload()
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        reload()
    }

    private fun reload() {
        viewModelScope.launch {
            _categories.value = repository.listCategories()
        }
    }

    fun addCategory(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            // Shield the insert: a screen-pop mid-flight must not drop the new category (the
            // trailing reload() is a re-fetch and safe to lose — the next reload picks it up).
            withContext(NonCancellable) { repository.addCategory(trimmed) }
            reload()
        }
    }

    fun archiveCategory(id: Long) {
        viewModelScope.launch {
            withContext(NonCancellable) { repository.archiveCategory(id) }
            reload()
        }
    }
}
