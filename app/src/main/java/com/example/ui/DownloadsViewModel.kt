package com.example.ui

import android.app.Application
import android.os.StatFs
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.SnapFetchApp
import com.example.data.AppSettings
import com.example.data.DownloadJob
import com.example.data.FormatOption
import com.example.data.HistoryItem
import com.example.data.MediaStoreSaver
import com.example.data.UrlExtractor
import com.example.data.VideoMetadata
import com.example.engine.DownloadQueueManager
import com.example.engine.EngineInitState
import com.example.engine.EngineUpdateResult
import com.example.engine.FormatExtractor
import com.example.engine.YtDlpInitializer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class HistoryFilter {
    ALL,
    VIDEO,
    AUDIO
}

data class DeviceStorageInfo(
    val freeBytes: Long = 0L,
    val totalBytes: Long = 0L
)

class DownloadsViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as SnapFetchApp

    val activeJobs: StateFlow<List<DownloadJob>> = DownloadQueueManager.jobs

    val historyItems: StateFlow<List<HistoryItem>> = app.historyStore.items

    val settings: StateFlow<AppSettings> = app.settingsStore.settingsFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = AppSettings()
        )

    val engineState: StateFlow<EngineInitState> = YtDlpInitializer.state

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _historyFilter = MutableStateFlow(HistoryFilter.ALL)
    val historyFilter: StateFlow<HistoryFilter> = _historyFilter.asStateFlow()

    private val _formatPickerState = MutableStateFlow<FormatFetchState?>(null)
    val formatPickerState: StateFlow<FormatFetchState?> = _formatPickerState.asStateFlow()

    private val _isUpdatingEngine = MutableStateFlow(false)
    val isUpdatingEngine: StateFlow<Boolean> = _isUpdatingEngine.asStateFlow()

    private val _tempCacheSizeBytes = MutableStateFlow(0L)
    val tempCacheSizeBytes: StateFlow<Long> = _tempCacheSizeBytes.asStateFlow()

    private val _deviceStorage = MutableStateFlow(DeviceStorageInfo())
    val deviceStorage: StateFlow<DeviceStorageInfo> = _deviceStorage.asStateFlow()

    init {
        refreshStorageMetrics()
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setHistoryFilter(filter: HistoryFilter) {
        _historyFilter.value = filter
    }

    private var fetchJob: Job? = null

    fun openFormatPickerForUrl(rawUrl: String): Boolean {
        val cleanUrl = UrlExtractor.extractFirstUrl(rawUrl) ?: return false
        fetchJob?.cancel()
        _formatPickerState.value = FormatFetchState.Loading(
            url = cleanUrl,
            fallbackThumbnail = UrlExtractor.fallbackThumbnail(cleanUrl)
        )
        fetchJob = viewModelScope.launch {
            val result = FormatExtractor.fetchMetadata(app, cleanUrl)
            if (!isActive) return@launch
            _formatPickerState.value = result.fold(
                onSuccess = { FormatFetchState.Loaded(it) },
                onFailure = {
                    FormatFetchState.Error(
                        url = cleanUrl,
                        message = it.localizedMessage ?: "Failed to fetch video formats"
                    )
                }
            )
        }
        return true
    }

    fun dismissFormatPicker() {
        fetchJob?.cancel()
        fetchJob = null
        _formatPickerState.value = null
    }

    fun enqueueDownload(metadata: VideoMetadata, format: FormatOption) {
        DownloadQueueManager.enqueue(app, metadata, format)
        _formatPickerState.value = null
        refreshStorageMetrics()
    }

    fun pauseJob(jobId: String) = DownloadQueueManager.pause(app, jobId)
    fun resumeJob(jobId: String) = DownloadQueueManager.resume(app, jobId)
    fun cancelJob(jobId: String) = DownloadQueueManager.cancel(app, jobId)
    fun pauseAll() = DownloadQueueManager.pauseAll(app)
    fun resumeAll() = DownloadQueueManager.resumeAll(app)

    fun deleteHistoryItem(item: HistoryItem, onComplete: () -> Unit) {
        viewModelScope.launch {
            MediaStoreSaver.deleteFromDevice(app, item.mediaStoreUri)
            app.historyStore.removeItem(item.id)
            refreshStorageMetrics()
            onComplete()
        }
    }

    fun setUseAria2c(enabled: Boolean) {
        viewModelScope.launch { app.settingsStore.setUseAria2c(enabled) }
    }

    fun setMaxConnections(count: Int) {
        viewModelScope.launch { app.settingsStore.setMaxConnectionsPerDownload(count) }
    }

    fun setMaxConcurrency(count: Int) {
        viewModelScope.launch { app.settingsStore.setMaxConcurrentDownloads(count) }
    }

    fun updateYtDlp(onResult: (EngineUpdateResult, String) -> Unit) {
        if (_isUpdatingEngine.value) return
        _isUpdatingEngine.value = true
        viewModelScope.launch {
            val (result, versionOrError) = YtDlpInitializer.updateNightly(app)
            if (result != EngineUpdateResult.FAILED && versionOrError.isNotBlank()) {
                app.settingsStore.setYtDlpVersion(versionOrError)
            }
            _isUpdatingEngine.value = false
            onResult(result, versionOrError)
        }
    }

    fun clearTempCache(onComplete: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            DownloadQueueManager.clearTempCache(app)
            val cacheBytes = calculateCacheSize()
            val storage = readDeviceStorage()
            withContext(Dispatchers.Main) {
                _tempCacheSizeBytes.value = cacheBytes
                _deviceStorage.value = storage
                onComplete()
            }
        }
    }

    fun refreshStorageMetrics() {
        viewModelScope.launch(Dispatchers.IO) {
            val cacheBytes = calculateCacheSize()
            val storage = readDeviceStorage()
            _tempCacheSizeBytes.value = cacheBytes
            _deviceStorage.value = storage
        }
    }

    private fun calculateCacheSize(): Long {
        val root = File(app.cacheDir, "downloads")
        if (!root.exists()) return 0L
        return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun readDeviceStorage(): DeviceStorageInfo {
        return runCatching {
            val stat = StatFs(app.filesDir.absolutePath)
            DeviceStorageInfo(
                freeBytes = stat.availableBytes,
                totalBytes = stat.totalBytes
            )
        }.getOrDefault(DeviceStorageInfo())
    }
}
