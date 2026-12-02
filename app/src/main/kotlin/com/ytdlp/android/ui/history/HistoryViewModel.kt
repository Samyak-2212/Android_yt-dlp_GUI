package com.ytdlp.android.ui.history

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ytdlp.android.data.model.DownloadTask
import com.ytdlp.android.data.repository.DownloadRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class HistoryViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = DownloadRepository.getInstance(application)

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    val hasAnyHistory: StateFlow<Boolean> = repository.historyTasks
        .map { it.isNotEmpty() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = repository.historyTasks.value.isNotEmpty()
        )

    val historyTasks: StateFlow<List<DownloadTask>> = combine(
        repository.historyTasks,
        _searchQuery
    ) { tasks, query ->
        val trimmed = query.trim()
        if (trimmed.isBlank()) {
            tasks
        } else {
            tasks.filter {
                it.title.contains(trimmed, ignoreCase = true) ||
                    it.url.contains(trimmed, ignoreCase = true)
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = repository.historyTasks.value
    )

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
    }

    fun deleteTask(taskId: String) {
        repository.deleteHistoryTask(taskId)
    }

    fun clearAllHistory() {
        _searchQuery.value = ""
        repository.clearHistory()
    }
}
