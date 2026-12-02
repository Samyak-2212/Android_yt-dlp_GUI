package com.ytdlp.android.ui.setup

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ytdlp.android.data.preferences.PreferencesManager
import com.ytdlp.android.updater.BinaryUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class SetupUiState {
    object Idle : SetupUiState()
    data class Downloading(val progress: Float) : SetupUiState()
    object Ready : SetupUiState()
    data class Error(val message: String) : SetupUiState()
}

class SetupViewModel(application: Application) : AndroidViewModel(application) {

    private val binaryUpdater = BinaryUpdater.getInstance(application)
    private val preferencesManager = PreferencesManager(application)

    private val _uiState = MutableStateFlow<SetupUiState>(SetupUiState.Idle)
    val uiState: StateFlow<SetupUiState> = _uiState.asStateFlow()

    private var downloadJob: Job? = null

    init {
        checkStatus()
    }

    fun checkStatus() {
        if (_uiState.value is SetupUiState.Downloading) return
        viewModelScope.launch {
            val ready = withContext(Dispatchers.IO) {
                binaryUpdater.isFfmpegReady()
            }
            if (_uiState.value is SetupUiState.Downloading) return@launch
            if (ready) {
                _uiState.value = SetupUiState.Ready
            } else if (_uiState.value !is SetupUiState.Ready) {
                _uiState.value = SetupUiState.Idle
            }
        }
    }

    fun startDownload() {
        if (_uiState.value is SetupUiState.Downloading || _uiState.value is SetupUiState.Ready) return
        _uiState.value = SetupUiState.Downloading(0f)
        downloadJob = viewModelScope.launch {
            try {
                val result = binaryUpdater.downloadFfmpeg { progress ->
                    if (_uiState.value is SetupUiState.Downloading) {
                        _uiState.value = SetupUiState.Downloading(progress.coerceIn(0f, 1f))
                    }
                }
                if (_uiState.value !is SetupUiState.Downloading) return@launch
                result.onSuccess {
                    preferencesManager.setSetupComplete(true)
                    _uiState.value = SetupUiState.Ready
                }.onFailure { err ->
                    _uiState.value = SetupUiState.Error(err.message ?: "Failed to download FFmpeg")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_uiState.value is SetupUiState.Downloading) {
                    _uiState.value = SetupUiState.Error(e.message ?: "Failed to download FFmpeg")
                }
            } finally {
                downloadJob = null
            }
        }
    }

    fun skipSetup() {
        downloadJob?.cancel()
        downloadJob = null
        _uiState.value = SetupUiState.Ready
        viewModelScope.launch {
            preferencesManager.setSetupComplete(true)
        }
    }
}
