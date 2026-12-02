package com.ytdlp.android.data.repository

import android.content.Context
import android.util.Log
import com.ytdlp.android.data.model.DownloadStatus
import com.ytdlp.android.data.model.DownloadTask
import com.ytdlp.android.data.preferences.PreferencesManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

class DownloadRepository internal constructor(
    private val preferencesManager: PreferencesManager,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(context: Context) : this(
        preferencesManager = PreferencesManager(context.applicationContext),
        ioDispatcher = Dispatchers.IO
    )

    private val scope = CoroutineScope(ioDispatcher + SupervisorJob())
    private val stateLock = Any()
    private val persistMutex = Mutex()
    private val pendingPersistJobs = ConcurrentHashMap.newKeySet<Job>()

    @Volatile
    private var initialLoadCompleted = false
    private val pendingDeletes = mutableSetOf<String>()
    private var pendingClearBeforeLoad = false

    private val _activeTasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val activeTasks: StateFlow<List<DownloadTask>> = _activeTasks.asStateFlow()

    private val _historyTasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val historyTasks: StateFlow<List<DownloadTask>> = _historyTasks.asStateFlow()

    private val initJob: Job = scope.launch {
        val saved = try {
            preferencesManager.downloadHistory.first().distinctBy { it.id }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            runCatching { Log.w(TAG, "Failed to load initial download history", e) }
            emptyList()
        }

        var needsPersistAfterInit = false
        synchronized(stateLock) {
            val currentHistory = _historyTasks.value
            val merged = if (pendingClearBeforeLoad) {
                currentHistory.distinctBy { it.id }.take(MAX_HISTORY_ENTRIES)
            } else {
                val currentIds = currentHistory.map { it.id }.toSet()
                val filteredSaved = saved.filter { it.id !in currentIds && it.id !in pendingDeletes }
                (currentHistory + filteredSaved).distinctBy { it.id }.take(MAX_HISTORY_ENTRIES)
            }
            _historyTasks.value = merged
            needsPersistAfterInit = pendingClearBeforeLoad || currentHistory.isNotEmpty() || pendingDeletes.isNotEmpty()
            pendingDeletes.clear()
            pendingClearBeforeLoad = false
            initialLoadCompleted = true
        }

        if (needsPersistAfterInit) {
            persistMutex.withLock {
                val snapshot = synchronized(stateLock) { _historyTasks.value }
                preferencesManager.saveDownloadHistory(snapshot)
            }
        }
    }

    private fun schedulePersistLocked() {
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                initJob.join()
                persistMutex.withLock {
                    val snapshot = synchronized(stateLock) { _historyTasks.value }
                    preferencesManager.saveDownloadHistory(snapshot)
                }
            } finally {
                pendingPersistJobs.remove(job)
            }
        }
        pendingPersistJobs.add(job)
        job.start()
    }

    suspend fun awaitIdle() {
        initJob.join()
        while (true) {
            val jobs = pendingPersistJobs.toList()
            if (jobs.isEmpty()) break
            jobs.joinAll()
        }
    }

    fun addTask(task: DownloadTask) {
        synchronized(stateLock) {
            val current = _activeTasks.value.toMutableList()
            val index = current.indexOfFirst { it.id == task.id }
            if (index >= 0) {
                current[index] = task
            } else {
                current.add(0, task)
            }
            _activeTasks.value = current.distinctBy { it.id }
        }
    }

    fun updateTask(task: DownloadTask) {
        val isIncomingTerminal = task.status.isTerminal()
        synchronized(stateLock) {
            val current = _activeTasks.value.toMutableList()
            val index = current.indexOfFirst { it.id == task.id }
            val existingActive = if (index >= 0) current[index] else null
            val existingHistory = _historyTasks.value.find { it.id == task.id }
            val existingStatus = existingActive?.status ?: existingHistory?.status

            // Prevent CANCELLED tasks from being overwritten by COMPLETE, ERROR, or late progress
            if (existingStatus == DownloadStatus.CANCELLED && task.status != DownloadStatus.CANCELLED) {
                return
            }

            if (index >= 0) {
                val existing = current[index]
                if (!existing.status.isTerminal() || isIncomingTerminal) {
                    current[index] = task
                    _activeTasks.value = current.distinctBy { it.id }
                }
            }

            if (isIncomingTerminal) {
                val history = _historyTasks.value.toMutableList()
                val histIndex = history.indexOfFirst { it.id == task.id }
                if (histIndex >= 0) {
                    history[histIndex] = task
                } else {
                    history.add(0, task)
                }
                _historyTasks.value = history.distinctBy { it.id }.take(MAX_HISTORY_ENTRIES)
                if (!initialLoadCompleted) {
                    pendingDeletes.remove(task.id)
                }
                schedulePersistLocked()
            }
        }
    }

    fun removeActiveTask(taskId: String) {
        synchronized(stateLock) {
            _activeTasks.value = _activeTasks.value.filterNot { it.id == taskId }
        }
    }

    fun deleteHistoryTask(taskId: String) {
        synchronized(stateLock) {
            _historyTasks.value = _historyTasks.value.filterNot { it.id == taskId }
            if (!initialLoadCompleted) {
                pendingDeletes.add(taskId)
            }
            schedulePersistLocked()
        }
    }

    fun clearHistory() {
        synchronized(stateLock) {
            _historyTasks.value = emptyList()
            if (!initialLoadCompleted) {
                pendingClearBeforeLoad = true
                pendingDeletes.clear()
            }
            schedulePersistLocked()
        }
    }

    fun getTaskById(taskId: String): DownloadTask? {
        return synchronized(stateLock) {
            _activeTasks.value.find { it.id == taskId }
                ?: _historyTasks.value.find { it.id == taskId }
        }
    }

    private fun DownloadStatus.isTerminal(): Boolean {
        return this == DownloadStatus.COMPLETE ||
            this == DownloadStatus.ERROR ||
            this == DownloadStatus.CANCELLED
    }

    companion object {
        private const val TAG = "DownloadRepository"
        private const val MAX_HISTORY_ENTRIES = 500

        @Volatile
        private var instance: DownloadRepository? = null

        fun getInstance(context: Context): DownloadRepository {
            return instance ?: synchronized(this) {
                instance ?: DownloadRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
