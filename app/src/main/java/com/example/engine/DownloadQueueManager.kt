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
            stageText = "Queued…"
        )
        _jobs.update { current -> listOf(job) + current }
        startServiceAction(context, DownloadService.ACTION_PROCESS_QUEUE)
        return job
    }

    fun pause(context: Context, jobId: String) {
        updateJob(jobId) { job ->
            if (job.status == DownloadStatus.QUEUED ||
                job.status == DownloadStatus.FETCHING ||
                job.status == DownloadStatus.DOWNLOADING ||
                job.status == DownloadStatus.PROCESSING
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
                    stageText = "Queued…"
                )
            } else job
        }
        startServiceAction(context, DownloadService.ACTION_RESUME, jobId)
    }

    fun cancel(context: Context, jobId: String) {
        updateJob(jobId) { job ->
            job.copy(
                status = DownloadStatus.CANCELLED,
                speedText = "",
                etaSeconds = null,
                stageText = "Cancelled"
            )
        }
        startServiceAction(context, DownloadService.ACTION_CANCEL, jobId)
        _jobs.update { current -> current.filterNot { it.id == jobId } }
    }

    fun pauseAll(context: Context) {
        _jobs.update { current ->
            current.map { job ->
                if (job.status == DownloadStatus.QUEUED ||
                    job.status == DownloadStatus.FETCHING ||
                    job.status == DownloadStatus.DOWNLOADING ||
                    job.status == DownloadStatus.PROCESSING
                ) {
                    job.copy(
                        status = DownloadStatus.PAUSED,
                        speedText = "",
                        etaSeconds = null,
                        stageText = "Paused"
                    )
                } else job
            }
        }
        startServiceAction(context, DownloadService.ACTION_PAUSE_ALL)
    }

    fun resumeAll(context: Context) {
        _jobs.update { current ->
            current.map { job ->
                if (job.status == DownloadStatus.PAUSED || job.status == DownloadStatus.FAILED) {
                    job.copy(
                        status = DownloadStatus.QUEUED,
                        errorMessage = null,
                        stageText = "Queued…"
                    )
                } else job
            }
        }
        startServiceAction(context, DownloadService.ACTION_PROCESS_QUEUE)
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
            // Fallback if background start isn't allowed in rare edge cases
            runCatching { context.applicationContext.startService(intent) }
        }
    }
}
