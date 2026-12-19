package com.example.engine

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.example.data.DownloadJob
import com.example.data.DownloadStatus
import com.example.data.FormatOption
import com.example.data.VideoMetadata
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.UUID

object DownloadQueueManager {
    private val _jobs = MutableStateFlow<List<DownloadJob>>(emptyList())
    val jobs: StateFlow<List<DownloadJob>> = _jobs.asStateFlow()

    fun enqueue(
        context: Context,
        metadata: VideoMetadata,
        format: FormatOption
    ): DownloadJob {
        val job = DownloadJob(
            id = UUID.randomUUID().toString(),
            url = metadata.url,
            title = metadata.title,
            channel = metadata.channel,
            thumbnailUrl = metadata.thumbnailUrl,
            durationSeconds = metadata.durationSeconds,
            format = format,
            status = DownloadStatus.QUEUED,
            totalBytes = format.sizeBytes,
            stageText = "Starting…"
        )
        _jobs.update { current -> listOf(job) + current }
        startServiceAction(context, DownloadService.ACTION_PROCESS_QUEUE)
        return job
    }

    fun pause(context: Context, jobId: String) {
        val target = getJob(jobId) ?: return
        // Protect active merging/converting/saving from interruption
        if (target.status == DownloadStatus.PROCESSING) return

        val wasActive = target.status == DownloadStatus.QUEUED ||
            target.status == DownloadStatus.FETCHING ||
            target.status == DownloadStatus.DOWNLOADING
        if (!wasActive) return

        updateJob(jobId) { job ->
            if (job.status == DownloadStatus.QUEUED ||
                job.status == DownloadStatus.FETCHING ||
                job.status == DownloadStatus.DOWNLOADING
            ) {
                job.copy(
                    status = DownloadStatus.PAUSED,
                    speedText = "",
                    etaSeconds = null,
                    stageText = "Paused"
                )
            } else job
        }
        startServiceAction(context, DownloadService.ACTION_PAUSE, jobId)
    }

    fun resume(context: Context, jobId: String) {
        updateJob(jobId) { job ->
            if (job.status == DownloadStatus.PAUSED || job.status == DownloadStatus.FAILED) {
                job.copy(
                    status = DownloadStatus.QUEUED,
                    errorMessage = null,
                    stageText = "Resuming…"
                )
            } else job
        }
        startServiceAction(context, DownloadService.ACTION_RESUME, jobId)
    }

    fun cancel(context: Context, jobId: String) {
        val existing = getJob(jobId)
        val isActivelyRunning = existing != null && (
            existing.status == DownloadStatus.QUEUED ||
                existing.status == DownloadStatus.FETCHING ||
                existing.status == DownloadStatus.DOWNLOADING ||
                existing.status == DownloadStatus.PROCESSING
            )

        removeJob(jobId)

        if (!isActivelyRunning) {
            // Clean up locally without starting the foreground service (avoids FGS flash/crash)
            runCatching { getJobCacheDir(context, jobId).deleteRecursively() }
            return
        }

        startServiceAction(context, DownloadService.ACTION_CANCEL, jobId)
    }

    fun pauseAll(context: Context) {
        var anyPaused = false
        _jobs.update { current ->
            current.map { job ->
                // Never kill jobs currently merging/converting/saving
                if (job.status == DownloadStatus.QUEUED ||
                    job.status == DownloadStatus.FETCHING ||
                    job.status == DownloadStatus.DOWNLOADING
                ) {
                    anyPaused = true
                    job.copy(
                        status = DownloadStatus.PAUSED,
                        speedText = "",
                        etaSeconds = null,
                        stageText = "Paused"
                    )
                } else job
            }
        }
        if (anyPaused) {
            startServiceAction(context, DownloadService.ACTION_PAUSE_ALL)
        }
    }

    fun resumeAll(context: Context) {
        var anyResumed = false
        _jobs.update { current ->
            current.map { job ->
                if (job.status == DownloadStatus.PAUSED || job.status == DownloadStatus.FAILED) {
                    anyResumed = true
                    job.copy(
                        status = DownloadStatus.QUEUED,
                        errorMessage = null,
                        stageText = "Resuming…"
                    )
                } else job
            }
        }
        if (anyResumed) {
            startServiceAction(context, DownloadService.ACTION_PROCESS_QUEUE)
        }
    }

    fun updateJob(jobId: String, transform: (DownloadJob) -> DownloadJob) {
        _jobs.update { list ->
            list.map { if (it.id == jobId) transform(it) else it }
        }
    }

    fun removeJob(jobId: String) {
        _jobs.update { list -> list.filterNot { it.id == jobId } }
    }

    fun getJob(jobId: String): DownloadJob? = _jobs.value.firstOrNull { it.id == jobId }

    fun getJobCacheDir(context: Context, jobId: String): File {
        return File(File(context.cacheDir, "downloads"), jobId)
    }

    fun clearTempCache(context: Context) {
        val activeIds = _jobs.value
            .filter {
                it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.FETCHING ||
                    it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.PROCESSING ||
                    it.status == DownloadStatus.PAUSED
            }
            .map { it.id }
            .toSet()

        val root = File(context.cacheDir, "downloads")
        if (!root.exists()) return
        root.listFiles()?.forEach { child ->
            if (child.name !in activeIds) {
                child.deleteRecursively()
            }
        }
    }

    private fun startServiceAction(context: Context, action: String, jobId: String? = null) {
        val intent = Intent(context.applicationContext, DownloadService::class.java).apply {
            this.action = action
            if (jobId != null) putExtra(DownloadService.EXTRA_JOB_ID, jobId)
        }
        runCatching {
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }.onFailure {
            runCatching { context.applicationContext.startService(intent) }
        }
    }
}
