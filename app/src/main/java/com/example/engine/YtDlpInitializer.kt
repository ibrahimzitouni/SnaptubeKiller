package com.example.engine

import android.content.Context
import android.util.Log
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface EngineInitState {
    data object Idle : EngineInitState
    data object Initializing : EngineInitState
    data class Ready(
        val version: String,
        val ffmpegReady: Boolean,
        val aria2cReady: Boolean
    ) : EngineInitState
    data class Failed(val message: String) : EngineInitState
}

enum class EngineUpdateResult {
    UPDATED,
    ALREADY_LATEST,
    FAILED
}

object YtDlpInitializer {
    private const val TAG = "YtDlpInitializer"
    private val initMutex = Mutex()

    private val _state = MutableStateFlow<EngineInitState>(EngineInitState.Idle)
    val state: StateFlow<EngineInitState> = _state.asStateFlow()

    val isReady: Boolean
        get() = _state.value is EngineInitState.Ready

    val isAria2cAvailable: Boolean
        get() = (_state.value as? EngineInitState.Ready)?.aria2cReady == true

    suspend fun ensureInitialized(context: Context): EngineInitState {
        val current = _state.value
        if (current is EngineInitState.Ready) return current

        return initMutex.withLock {
            val recheck = _state.value
            if (recheck is EngineInitState.Ready) return@withLock recheck

            _state.value = EngineInitState.Initializing
            withContext(Dispatchers.IO) {
                try {
                    val appContext = context.applicationContext
                    YoutubeDL.getInstance().init(appContext)

                    val ffmpegOk = runCatching {
                        FFmpeg.getInstance().init(appContext)
                        true
                    }.onFailure {
                        Log.w(TAG, "FFmpeg init failed", it)
                    }.getOrDefault(false)

                    val aria2cOk = runCatching {
                        Aria2c.getInstance().init(appContext)
                        true
                    }.onFailure {
                        Log.w(TAG, "Aria2c init failed", it)
                    }.getOrDefault(false)

                    val version = runCatching {
                        YoutubeDL.getInstance().version(appContext)
                    }.getOrNull().orEmpty().ifBlank { "Bundled" }

                    val ready = EngineInitState.Ready(
                        version = version,
                        ffmpegReady = ffmpegOk,
                        aria2cReady = aria2cOk
                    )
                    _state.value = ready
                    ready
                } catch (e: Throwable) {
                    Log.e(TAG, "yt-dlp engine init failed", e)
                    val failed = EngineInitState.Failed(
                        e.localizedMessage ?: "Failed to initialize download engine"
                    )
                    _state.value = failed
                    failed
                }
            }
        }
    }

    suspend fun readVersion(context: Context): String = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        runCatching {
            YoutubeDL.getInstance().version(context.applicationContext)
        }.getOrNull().orEmpty().ifBlank { "Unknown" }
    }

    suspend fun updateNightly(context: Context): Pair<EngineUpdateResult, String> =
        withContext(Dispatchers.IO) {
            val initState = ensureInitialized(context)
            if (initState !is EngineInitState.Ready) {
                return@withContext EngineUpdateResult.FAILED to "Engine unavailable"
            }
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(
                    context.applicationContext,
                    YoutubeDL.UpdateChannel.NIGHTLY
                )
                val newVersion = runCatching {
                    YoutubeDL.getInstance().version(context.applicationContext)
                }.getOrNull().orEmpty().ifBlank { initState.version }

                _state.value = initState.copy(version = newVersion)

                when (status) {
                    YoutubeDL.UpdateStatus.DONE -> EngineUpdateResult.UPDATED to newVersion
                    YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> EngineUpdateResult.ALREADY_LATEST to newVersion
                    else -> EngineUpdateResult.ALREADY_LATEST to newVersion
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Failed updating yt-dlp", e)
                EngineUpdateResult.FAILED to (e.localizedMessage ?: "Update failed")
            }
        }
}
