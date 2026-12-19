package com.example.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.MainActivity
import com.example.R
import com.example.SnapFetchApp
import com.example.data.AudioMode
import com.example.data.DownloadJob
import com.example.data.DownloadStatus
import com.example.data.FormatOption
import com.example.data.FormatUtils
import com.example.data.HistoryItem
import com.example.data.MediaStoreSaver
import com.example.data.MediaType
import com.example.data.UrlExtractor
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class DownloadService : Service() {

    companion object {
        private const val TAG = "DownloadService"
        const val CHANNEL_ID = "snapfetch_downloads"
        const val NOTIFICATION_ID = 4201

        const val ACTION_PROCESS_QUEUE = "com.example.action.PROCESS_QUEUE"
        const val ACTION_PAUSE = "com.example.action.PAUSE"
        const val ACTION_RESUME = "com.example.action.RESUME"
        const val ACTION_CANCEL = "com.example.action.CANCEL"
        const val ACTION_PAUSE_ALL = "com.example.action.PAUSE_ALL"
        const val EXTRA_JOB_ID = "extra_job_id"
    }

    inner class LocalBinder : Binder() {
        fun getService(): DownloadService = this@DownloadService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeTasks = ConcurrentHashMap<String, Job>()
    private val pausedByUser = ConcurrentHashMap.newKeySet<String>()
    private val cancelledByUser = ConcurrentHashMap.newKeySet<String>()

    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground(buildSummaryNotification())

        when (intent?.action) {
            ACTION_PAUSE -> {
                intent.getStringExtra(EXTRA_JOB_ID)?.let { jobId ->
                    pauseJob(jobId)
                }
            }
            ACTION_RESUME -> {
                intent.getStringExtra(EXTRA_JOB_ID)?.let { jobId ->
                    pausedByUser.remove(jobId)
                    cancelledByUser.remove(jobId)
                }
                dispatchPendingJobs()
            }
            ACTION_CANCEL -> {
                intent.getStringExtra(EXTRA_JOB_ID)?.let { jobId ->
                    cancelJob(jobId)
                }
            }
            ACTION_PAUSE_ALL -> {
                val ids = DownloadQueueManager.jobs.value.map { it.id }
                ids.forEach { pauseJob(it) }
            }
            ACTION_PROCESS_QUEUE, null -> {
                dispatchPendingJobs()
            }
        }

        checkStopIfIdle()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timeout reached for dataSync; pausing active jobs")
        DownloadQueueManager.jobs.value.forEach { job ->
            if (job.status == DownloadStatus.QUEUED ||
                job.status == DownloadStatus.FETCHING ||
                job.status == DownloadStatus.DOWNLOADING
            ) {
                pausedByUser.add(job.id)
                DownloadQueueManager.updateJob(job.id) {
                    it.copy(
                        status = DownloadStatus.PAUSED,
                        speedText = "",
                        etaSeconds = null,
                        stageText = "Paused"
                    )
                }
            }
        }
        activeTasks.values.toList().forEach { it.cancel() }
        activeTasks.keys.toList().forEach { destroyProcessSafely(it) }
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    override fun onDestroy() {
        activeTasks.keys.toList().forEach { destroyProcessSafely(it) }
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun pauseJob(jobId: String) {
        val current = DownloadQueueManager.getJob(jobId)
        // Protect merging / converting / saving from accidental pause
        if (current?.status == DownloadStatus.PROCESSING) return

        pausedByUser.add(jobId)
        activeTasks.remove(jobId)?.cancel()
        destroyProcessSafely(jobId)
        updateNotification()
        checkStopIfIdle()
    }

    private fun cancelJob(jobId: String) {
        cancelledByUser.add(jobId)
        pausedByUser.remove(jobId)
        activeTasks.remove(jobId)?.cancel()
        destroyProcessSafely(jobId)
        runCatching { DownloadQueueManager.getJobCacheDir(this, jobId).deleteRecursively() }
        updateNotification()
        checkStopIfIdle()
    }

    private fun dispatchPendingJobs() {
        serviceScope.launch {
            val app = application as SnapFetchApp
            val settings = app.settingsStore.settingsFlow.first()
            val maxConcurrent = settings.maxConcurrentDownloads.coerceIn(1, 3)

            val queued = DownloadQueueManager.jobs.value
                .filter { it.status == DownloadStatus.QUEUED && !activeTasks.containsKey(it.id) }
                .asReversed()

            val slotsAvailable = (maxConcurrent - activeTasks.size).coerceAtLeast(0)
            if (slotsAvailable == 0 || queued.isEmpty()) {
                checkStopIfIdle()
                return@launch
            }

            acquireWakeLock()
            queued.take(slotsAvailable).forEach { job ->
                pausedByUser.remove(job.id)
                cancelledByUser.remove(job.id)
                val task = serviceScope.launch {
                    executeJob(
                        initialJob = job,
                        useAria2cSetting = settings.useAria2c,
                        maxConnections = settings.maxConnectionsPerDownload
                    )
                }
                activeTasks[job.id] = task
            }
            updateNotification()
        }
    }

    private suspend fun executeJob(
        initialJob: DownloadJob,
        useAria2cSetting: Boolean,
        maxConnections: Int
    ) {
        val jobId = initialJob.id
        val jobDir = DownloadQueueManager.getJobCacheDir(this, jobId)
        if (!jobDir.exists()) jobDir.mkdirs()

        try {
            var activeFormat = initialJob.format
            var outputFile: File? = null
            val hasDirectUrls = !activeFormat.videoStreamUrl.isNullOrBlank() ||
                !activeFormat.audioStreamUrl.isNullOrBlank()

            // =========================================================================
            // FAST PATH: Native OkHttp 4MB chunked downloader + MediaMuxer / libffmpeg
            // Starts moving bytes in < 0.3s with ZERO Python boot & zero re-extraction!
            // =========================================================================
            if (hasDirectUrls) {
                val effectiveConnections = if (useAria2cSetting) maxConnections.coerceIn(1, 12) else 1
                var refreshedOnce = false

                while (outputFile == null) {
                    if (pausedByUser.contains(jobId) || cancelledByUser.contains(jobId)) return
                    try {
                        outputFile = executeNativeFastPath(
                            job = initialJob.copy(format = activeFormat),
                            jobDir = jobDir,
                            maxConnections = effectiveConnections
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (expired: StreamExpiredException) {
                        if (refreshedOnce) {
                            Log.w(TAG, "Stream URL expired again after refresh for $jobId; falling back to yt-dlp", expired)
                            break
                        }
                        refreshedOnce = true
                        Log.i(TAG, "Stream URL expired for $jobId; refreshing via FormatExtractor")
                        DownloadQueueManager.updateJob(jobId) {
                            it.copy(
                                status = DownloadStatus.FETCHING,
                                stageText = "Refreshing link…",
                                speedText = ""
                            )
                        }
                        val refreshedMeta = FormatExtractor.fetchMetadata(this, initialJob.url).getOrNull()
                        currentCoroutineContext().ensureActive()
                        if (pausedByUser.contains(jobId) || cancelledByUser.contains(jobId)) return
                        if (refreshedMeta == null) {
                            Log.w(TAG, "Stream refresh failed for $jobId; falling back to yt-dlp")
                            break
                        }
                        val matched = matchFormat(refreshedMeta.allMusicOptions + refreshedMeta.allVideoOptions, activeFormat)
                        if (matched == null) {
                            Log.w(TAG, "No matching refreshed format for $jobId; falling back to yt-dlp")
                            break
                        }
                        activeFormat = matched
                        DownloadQueueManager.updateJob(jobId) { it.copy(format = matched) }
                    } catch (nativeErr: Throwable) {
                        if (pausedByUser.contains(jobId) || cancelledByUser.contains(jobId)) return
                        Log.w(TAG, "Native fast path failed; falling back to yt-dlp", nativeErr)
                        break
                    }
                }
            }

            if (pausedByUser.contains(jobId) || cancelledByUser.contains(jobId)) return

            // =========================================================================
            // FALLBACK PATH: Fixed yt-dlp (libaria2c.so + --summary-interval=1)
            // =========================================================================
            if (outputFile == null) {
                jobDir.listFiles()?.forEach { file ->
                    runCatching { file.deleteRecursively() }
                }
                outputFile = executeYtDlpFallback(
                    job = initialJob.copy(format = activeFormat),
                    jobDir = jobDir,
                    useAria2cSetting = useAria2cSetting,
                    aria2cConnections = maxConnections
                )
            }

            if (pausedByUser.contains(jobId) || cancelledByUser.contains(jobId)) return

            // Save to public storage via zero-permission MediaStore
            DownloadQueueManager.updateJob(jobId) {
                it.copy(
                    status = DownloadStatus.PROCESSING,
                    progressPercent = 98f,
                    stageText = "Saving…",
                    speedText = "",
                    etaSeconds = null
                )
            }
            updateNotification()

            val saved = MediaStoreSaver.saveToPublicStorage(
                context = this,
                sourceFile = outputFile,
                displayTitle = initialJob.title,
                mediaType = activeFormat.mediaType,
                preferredExt = activeFormat.ext
            )

            val historyItem = HistoryItem(
                id = jobId,
                url = initialJob.url,
                title = initialJob.title,
                channel = initialJob.channel,
                thumbnailUrl = initialJob.thumbnailUrl,
                mediaStoreUri = saved.uri.toString(),
                fileSizeBytes = saved.sizeBytes,
                durationSeconds = initialJob.durationSeconds,
                formatLabel = buildHistoryFormatBadge(activeFormat),
                ext = saved.ext,
                mimeType = saved.mimeType,
                mediaType = activeFormat.mediaType
            )

            (application as SnapFetchApp).historyStore.addItem(historyItem)
            runCatching { jobDir.deleteRecursively() }
            DownloadQueueManager.removeJob(jobId)
            updateNotification()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (pausedByUser.contains(jobId) || cancelledByUser.contains(jobId)) return
            Log.e(TAG, "Download job failed: $jobId", e)
            DownloadQueueManager.updateJob(jobId) {
                it.copy(
                    status = DownloadStatus.FAILED,
                    speedText = "",
                    etaSeconds = null,
                    stageText = "Failed",
                    errorMessage = e.localizedMessage?.take(120) ?: "Download failed"
                )
            }
            updateNotification()
        } finally {
            activeTasks.remove(jobId)
            dispatchPendingJobs()
            checkStopIfIdle()
        }
    }

    private suspend fun executeNativeFastPath(
        job: DownloadJob,
        jobDir: File,
        maxConnections: Int
    ): File {
        val jobId = job.id
        val fmt = job.format
        val safeTitle = FormatUtils.sanitizeFilename(job.title)
        val engineTag = "Turbo ${maxConnections}x"

        return when (fmt.mediaType) {
            MediaType.AUDIO -> {
                val audioUrl = fmt.audioStreamUrl
                    ?: throw IllegalStateException("Missing direct audio URL")
                val rawAudioExt = if (fmt.audioMode == AudioMode.M4A_FAST) fmt.ext else "m4a"
                val rawAudioFile = File(jobDir, "${safeTitle}_audio.$rawAudioExt")

                val needsMp3 = fmt.audioMode != AudioMode.M4A_FAST
                val downloadCapPercent = if (needsMp3) 85f else 96f
                val exactAudioSize = if (fmt.hasExactAudioSize && fmt.audioSizeBytes > 0L) fmt.audioSizeBytes else 0L

                FastChunkDownloader.download(
                    url = audioUrl,
                    targetFile = rawAudioFile,
                    stateDir = jobDir,
                    streamTag = "audio",
                    knownSizeBytes = exactAudioSize,
                    maxConnections = maxConnections,
                    onProgress = { progress ->
                        val ratio = if (progress.totalBytes > 0L) {
                            (progress.downloadedBytes.toFloat() / progress.totalBytes.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        DownloadQueueManager.updateJob(jobId) { current ->
                            current.copy(
                                status = DownloadStatus.DOWNLOADING,
                                progressPercent = ratio * downloadCapPercent,
                                downloadedBytes = progress.downloadedBytes,
                                totalBytes = if (progress.totalBytes > 0L) progress.totalBytes else current.totalBytes,
                                speedText = formatSpeed(progress.bytesPerSecond),
                                etaSeconds = progress.etaSeconds,
                                stageText = engineTag
                            )
                        }
                        updateNotificationThrottled()
                    }
                )

                if (!needsMp3) {
                    rawAudioFile
                } else {
                    DownloadQueueManager.updateJob(jobId) {
                        it.copy(
                            status = DownloadStatus.PROCESSING,
                            progressPercent = 90f,
                            speedText = "",
                            etaSeconds = null,
                            stageText = "Converting to MP3…"
                        )
                    }
                    updateNotification()

                    val mp3Out = File(jobDir, "$safeTitle.mp3")
                    val bitrate = fmt.targetBitrateKbps ?: 320
                    BundledFfmpegRunner.convertAudioToMp3(
                        context = this,
                        jobId = jobId,
                        inputAudioFile = rawAudioFile,
                        outputMp3File = mp3Out,
                        bitrateKbps = bitrate
                    ).getOrThrow()
                }
            }

            MediaType.VIDEO -> {
                val videoUrl = fmt.videoStreamUrl
                    ?: throw IllegalStateException("Missing direct video URL")
                val audioUrl = fmt.audioStreamUrl
                val exactVideoSize = if (fmt.hasExactVideoSize && fmt.videoSizeBytes > 0L) fmt.videoSizeBytes else 0L

                if (audioUrl.isNullOrBlank()) {
                    // Muxed single-stream video
                    val singleOut = File(jobDir, "$safeTitle.${fmt.ext}")
                    FastChunkDownloader.download(
                        url = videoUrl,
                        targetFile = singleOut,
                        stateDir = jobDir,
                        streamTag = "video_muxed",
                        knownSizeBytes = exactVideoSize,
                        maxConnections = maxConnections,
                        onProgress = { progress ->
                            val ratio = if (progress.totalBytes > 0L) {
                                (progress.downloadedBytes.toFloat() / progress.totalBytes.toFloat()).coerceIn(0f, 1f)
                            } else 0f
                            DownloadQueueManager.updateJob(jobId) { current ->
                                current.copy(
                                    status = DownloadStatus.DOWNLOADING,
                                    progressPercent = ratio * 96f,
                                    downloadedBytes = progress.downloadedBytes,
                                    totalBytes = if (progress.totalBytes > 0L) progress.totalBytes else current.totalBytes,
                                    speedText = formatSpeed(progress.bytesPerSecond),
                                    etaSeconds = progress.etaSeconds,
                                    stageText = engineTag
                                )
                            }
                            updateNotificationThrottled()
                        }
                    )
                    singleOut
                } else {
                    // DASH video + audio concurrently (combined progress: 0->94%, merge 94->98%)
                    val videoPart = File(jobDir, "${safeTitle}_video.${fmt.ext}")
                    val audioPart = File(jobDir, "${safeTitle}_audio.m4a")
                    val exactAudioSize = if (fmt.hasExactAudioSize && fmt.audioSizeBytes > 0L) fmt.audioSizeBytes else 0L
                    val videoConnections = (maxConnections - 2).coerceAtLeast(1)
                    val audioConnections = 2.coerceAtMost(maxConnections)

                    val progressLock = Any()
                    var videoDownloaded = 0L
                    var audioDownloaded = 0L
                    var videoTotal = fmt.videoSizeBytes.coerceAtLeast(0L)
                    var audioTotal = fmt.audioSizeBytes.coerceAtLeast(0L)
                    var videoSpeed = 0.0
                    var audioSpeed = 0.0
                    var videoDone = false
                    var audioDone = false
                    var maxPercent = 0f

                    fun publishCombinedProgress() {
                        val combinedDownloaded: Long
                        val combinedTotal: Long
                        val combinedPercent: Float
                        val combinedSpeed: Double
                        val combinedEta: Long?
                        synchronized(progressLock) {
                            combinedDownloaded = videoDownloaded + audioDownloaded
                            val bothTotalsKnown = videoTotal > 0L && audioTotal > 0L
                            combinedTotal = if ((videoDone && audioDone) || bothTotalsKnown) {
                                maxOf(videoTotal + audioTotal, combinedDownloaded)
                            } else {
                                maxOf(videoTotal + audioTotal, fmt.sizeBytes, combinedDownloaded)
                            }
                            val ratio = if (combinedTotal > 0L) {
                                (combinedDownloaded.toFloat() / combinedTotal.toFloat()).coerceIn(0f, 1f)
                            } else 0f
                            maxPercent = maxOf(maxPercent, ratio * 94f).coerceIn(0f, 94f)
                            combinedPercent = maxPercent
                            combinedSpeed = (if (videoDone) 0.0 else videoSpeed) + (if (audioDone) 0.0 else audioSpeed)
                            val remaining = (combinedTotal - combinedDownloaded).coerceAtLeast(0L)
                            combinedEta = if (combinedTotal > 0L && combinedSpeed > 1024.0) {
                                (remaining / combinedSpeed).toLong()
                            } else {
                                null
                            }
                        }
                        DownloadQueueManager.updateJob(jobId) { current ->
                            current.copy(
                                status = DownloadStatus.DOWNLOADING,
                                progressPercent = combinedPercent,
                                downloadedBytes = combinedDownloaded,
                                totalBytes = combinedTotal.takeIf { it > 0L } ?: current.totalBytes,
                                speedText = formatSpeed(combinedSpeed),
                                etaSeconds = combinedEta,
                                stageText = engineTag
                            )
                        }
                        updateNotificationThrottled()
                    }

                    coroutineScope {
                        val videoDeferred = async(Dispatchers.IO) {
                            val file = FastChunkDownloader.download(
                                url = videoUrl,
                                targetFile = videoPart,
                                stateDir = jobDir,
                                streamTag = "video",
                                knownSizeBytes = exactVideoSize,
                                maxConnections = videoConnections,
                                onProgress = { progress ->
                                    synchronized(progressLock) {
                                        videoDownloaded = progress.downloadedBytes
                                        if (progress.totalBytes > 0L) videoTotal = progress.totalBytes
                                        videoSpeed = progress.bytesPerSecond
                                    }
                                    publishCombinedProgress()
                                }
                            )
                            synchronized(progressLock) {
                                videoDone = true
                                videoSpeed = 0.0
                                val actual = file.length().takeIf { it > 0L } ?: videoDownloaded
                                videoDownloaded = actual
                                videoTotal = maxOf(videoTotal, actual)
                            }
                            publishCombinedProgress()
                            file
                        }

                        val audioDeferred = async(Dispatchers.IO) {
                            val file = FastChunkDownloader.download(
                                url = audioUrl,
                                targetFile = audioPart,
                                stateDir = jobDir,
                                streamTag = "audio",
                                knownSizeBytes = exactAudioSize,
                                maxConnections = audioConnections,
                                onProgress = { progress ->
                                    synchronized(progressLock) {
                                        audioDownloaded = progress.downloadedBytes
                                        if (progress.totalBytes > 0L) audioTotal = progress.totalBytes
                                        audioSpeed = progress.bytesPerSecond
                                    }
                                    publishCombinedProgress()
                                }
                            )
                            synchronized(progressLock) {
                                audioDone = true
                                audioSpeed = 0.0
                                val actual = file.length().takeIf { it > 0L } ?: audioDownloaded
                                audioDownloaded = actual
                                audioTotal = maxOf(audioTotal, actual)
                            }
                            publishCombinedProgress()
                            file
                        }

                        videoDeferred.await()
                        audioDeferred.await()
                    }

                    DownloadQueueManager.updateJob(jobId) {
                        it.copy(
                            status = DownloadStatus.PROCESSING,
                            progressPercent = 95f,
                            speedText = "",
                            etaSeconds = null,
                            stageText = "Merging video & audio…"
                        )
                    }
                    updateNotification()

                    val mergedOut = File(jobDir, "$safeTitle.mp4")

                    // Primary: sub-second native Android MediaMuxer
                    val nativeMux = FastMp4Muxer.mux(videoPart, audioPart, mergedOut)
                    if (nativeMux.isSuccess) {
                        return nativeMux.getOrThrow()
                    }

                    // Fallback: bundled libffmpeg.so stream copy (for VP9/AV1/WebM/Opus)
                    Log.w(TAG, "Native MediaMuxer failed; trying bundled FFmpeg -c copy", nativeMux.exceptionOrNull())
                    BundledFfmpegRunner.muxCopyToMp4(
                        context = this,
                        jobId = jobId,
                        videoFile = videoPart,
                        audioFile = audioPart,
                        outputFile = mergedOut
                    ).getOrThrow()
                }
            }
        }
    }

    private suspend fun executeYtDlpFallback(
        job: DownloadJob,
        jobDir: File,
        useAria2cSetting: Boolean,
        aria2cConnections: Int
    ): File {
        val jobId = job.id
        DownloadQueueManager.updateJob(jobId) {
            it.copy(
                status = DownloadStatus.FETCHING,
                stageText = "Fallback • Fetching…",
                errorMessage = null
            )
        }
        updateNotification()

        val initState = YtDlpInitializer.ensureInitialized(this)
        if (initState is EngineInitState.Failed) {
            throw IllegalStateException(initState.message)
        }

        val canUseAria2c = useAria2cSetting && YtDlpInitializer.isAria2cAvailable
        var succeeded = false
        var lastError: Throwable? = null

        if (canUseAria2c) {
            val res = runCatching {
                runYtDlpDownload(job, jobDir, useAria2c = true, aria2cConnections = aria2cConnections)
            }
            if (res.isSuccess) {
                succeeded = true
            } else {
                lastError = res.exceptionOrNull()
                if (pausedByUser.contains(jobId) || cancelledByUser.contains(jobId)) {
                    throw CancellationException("Paused or cancelled")
                }
                Log.w(TAG, "libaria2c.so failed; cleaning .aria2 partials before fallback", lastError)
                cleanAria2Partials(jobDir)
                DownloadQueueManager.updateJob(jobId) {
                    it.copy(
                        status = DownloadStatus.DOWNLOADING,
                        stageText = "Fallback • Retrying…",
                        speedText = ""
                    )
                }
            }
        }

        if (!succeeded) {
            val res = runCatching {
                runYtDlpDownload(job, jobDir, useAria2c = false, aria2cConnections = aria2cConnections)
            }
            if (res.isSuccess) {
                succeeded = true
            } else {
                lastError = res.exceptionOrNull()
            }
        }

        if (!succeeded) {
            throw (lastError ?: IllegalStateException("Download failed"))
        }

        return findCompletedOutputFile(jobDir)
            ?: throw IllegalStateException("Output file not found after download")
    }

    private fun runYtDlpDownload(
        job: DownloadJob,
        jobDir: File,
        useAria2c: Boolean,
        aria2cConnections: Int
    ) {
        val safeTitle = FormatUtils.sanitizeFilename(job.title)
        val outputTemplate = File(jobDir, "$safeTitle.%(ext)s").absolutePath
        val isAudioMp3 = job.format.mediaType == MediaType.AUDIO &&
            job.format.audioMode != AudioMode.M4A_FAST
        val isDashVideo = job.format.mediaType == MediaType.VIDEO

        val clampedConn = aria2cConnections.coerceIn(1, 12)
        val request = YoutubeDLRequest(job.url).apply {
            addOption("--no-mtime")
            addOption("--newline")
            addOption("-c")
            addOption("--retries", "5")
            addOption("--fragment-retries", "5")
            addOption("-o", outputTemplate)

            if (!UrlExtractor.isPlaylistUrl(job.url)) {
                addOption("--no-playlist")
            }

            if (useAria2c) {
                // CRITICAL FIX: Android packaged binary name is libaria2c.so, not aria2c
                addOption("--downloader", "libaria2c.so")
                addOption(
                    "--downloader-args",
                    "aria2c:-x $clampedConn -s $clampedConn -k 1M --file-allocation=none --summary-interval=1"
                )
            } else {
                addOption("--concurrent-fragments", "4")
            }

            when (job.format.mediaType) {
                MediaType.VIDEO -> {
                    val vId = job.format.videoFormatId
                    val aId = job.format.audioFormatId
                    val formatSelector = when {
                        !vId.isNullOrBlank() && !aId.isNullOrBlank() -> "$vId+$aId/$vId/best"
                        !vId.isNullOrBlank() -> "$vId+bestaudio/best[height<=${job.format.height ?: 1080}]/best"
                        else -> "bestvideo[height<=${job.format.height ?: 1080}]+bestaudio/best[height<=${job.format.height ?: 1080}]/best"
                    }
                    addOption("-f", formatSelector)
                    addOption("--merge-output-format", "mp4")
                }

                MediaType.AUDIO -> {
                    if (job.format.audioMode == AudioMode.M4A_FAST) {
                        val aId = job.format.audioFormatId
                        if (!aId.isNullOrBlank()) {
                            addOption("-f", "$aId/bestaudio[ext=m4a]/bestaudio")
                        } else {
                            addOption("-f", "bestaudio[ext=m4a]/bestaudio")
                        }
                    } else {
                        val kbps = job.format.targetBitrateKbps ?: 320
                        addOption("-f", "bestaudio/best")
                        addOption("-x")
                        addOption("--audio-format", "mp3")
                        addOption("--audio-quality", "${kbps}K")
                    }
                }
            }
        }

        // Track stream index so DASH video maps 0->82% and audio maps 82->94% without jumping back to 0%
        var streamIndex = 0
        YoutubeDL.getInstance().execute(request, job.id) { progress, etaInSeconds, line ->
            if (pausedByUser.contains(job.id) || cancelledByUser.contains(job.id)) {
                return@execute
            }
            if (line.contains("[download] Destination:", ignoreCase = true)) {
                streamIndex++
            }
            val parsed = ProgressParser.parseLine(line, isAudioMp3)
            val rawPercent = when {
                parsed?.percent != null -> parsed.percent.coerceIn(0f, 100f)
                progress >= 0f -> progress.coerceIn(0f, 100f)
                else -> null
            }

            val isProcessingStage = parsed?.stageText?.startsWith("Merging") == true ||
                parsed?.stageText?.startsWith("Converting") == true

            val mappedPercent = when {
                isProcessingStage -> rawPercent ?: 95f
                rawPercent == null -> null
                isDashVideo && streamIndex <= 1 -> (rawPercent / 100f) * 82f
                isDashVideo && streamIndex >= 2 -> 82f + ((rawPercent / 100f) * 12f)
                else -> (rawPercent / 100f) * 95f
            }

            DownloadQueueManager.updateJob(job.id) { current ->
                val stage = if (isProcessingStage) {
                    parsed?.stageText ?: current.stageText
                } else {
                    "Fallback"
                }
                current.copy(
                    status = if (isProcessingStage) DownloadStatus.PROCESSING else DownloadStatus.DOWNLOADING,
                    progressPercent = mappedPercent ?: current.progressPercent,
                    downloadedBytes = parsed?.downloadedBytes ?: current.downloadedBytes,
                    totalBytes = parsed?.totalBytes?.takeIf { it > 0L } ?: current.totalBytes,
                    speedText = parsed?.speedText ?: current.speedText,
                    etaSeconds = parsed?.etaSeconds ?: etaInSeconds.takeIf { it > 0L } ?: current.etaSeconds,
                    stageText = stage
                )
            }
            updateNotificationThrottled()
        }
    }

    private fun cleanAria2Partials(jobDir: File) {
        val files = jobDir.listFiles() ?: return
        files.filter { it.extension.equals("aria2", ignoreCase = true) }.forEach { controlFile ->
            val companion = File(jobDir, controlFile.name.removeSuffix(".aria2"))
            runCatching { companion.delete() }
            runCatching { controlFile.delete() }
        }
    }

    private fun matchFormat(candidates: List<FormatOption>, target: FormatOption): FormatOption? {
        return when (target.mediaType) {
            MediaType.AUDIO -> candidates.firstOrNull {
                it.mediaType == MediaType.AUDIO && it.audioMode == target.audioMode
            }
            MediaType.VIDEO -> {
                val videos = candidates.filter { it.mediaType == MediaType.VIDEO }
                videos.firstOrNull { it.height == target.height }
                    ?: videos.minByOrNull { abs((it.height ?: 0) - (target.height ?: 0)) }
            }
        }
    }

    private fun findCompletedOutputFile(jobDir: File): File? {
        val ignoredExtensions = setOf("part", "ytdl", "aria2", "temp", "tmp", "json")
        return jobDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() > 0L &&
                    file.extension.lowercase() !in ignoredExtensions &&
                    !file.name.endsWith(".part")
            }
            ?.maxByOrNull { it.lastModified() }
    }

    private fun buildHistoryFormatBadge(format: FormatOption): String {
        return when (format.mediaType) {
            MediaType.VIDEO -> {
                val h = format.height
                when {
                    h == null -> "MP4"
                    h >= 4320 -> "4320p 8K"
                    h >= 2160 -> "2160p 4K"
                    h >= 1440 -> "1440p 2K"
                    h >= 1080 -> "1080p FHD"
                    h >= 720 -> "720p HD"
                    else -> "${h}p"
                }
            }
            MediaType.AUDIO -> when (format.audioMode) {
                AudioMode.M4A_FAST -> "M4A"
                AudioMode.MP3_128 -> "MP3 128K"
                AudioMode.MP3_192 -> "MP3 192K"
                AudioMode.MP3_320 -> "MP3 320K"
                null -> "AUDIO"
            }
        }
    }

    private fun formatSpeed(bytesPerSec: Double): String {
        if (bytesPerSec <= 0.0) return ""
        val kb = 1024.0
        val mb = kb * 1024.0
        return when {
            bytesPerSec >= mb -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / mb)
            bytesPerSec >= kb -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / kb)
            else -> "${bytesPerSec.toInt()} B/s"
        }
    }

    private fun destroyProcessSafely(jobId: String) {
        BundledFfmpegRunner.cancel(jobId)
        runCatching { YoutubeDL.getInstance().destroyProcessById(jobId) }
    }

    private val lastNotificationTimeMs = AtomicLong(0L)
    private fun updateNotificationThrottled() {
        val now = System.currentTimeMillis()
        val prev = lastNotificationTimeMs.get()
        if (now - prev >= 450L && lastNotificationTimeMs.compareAndSet(prev, now)) {
            updateNotification()
        }
    }

    private fun updateNotification() {
        runCatching {
            notificationManager.notify(NOTIFICATION_ID, buildSummaryNotification())
        }
    }

    private fun ensureForeground(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        }
    }

    private fun buildSummaryNotification(): Notification {
        val activeList = DownloadQueueManager.jobs.value.filter {
            it.status == DownloadStatus.QUEUED ||
                it.status == DownloadStatus.FETCHING ||
                it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.PROCESSING
        }
        val primary = activeList.firstOrNull()

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(pendingIntent)
            .setOngoing(activeList.isNotEmpty())
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (primary != null) {
            val pct = primary.progressPercent.toInt().coerceIn(0, 100)
            val title = if (activeList.size > 1) {
                "${primary.title} (+${activeList.size - 1} more)"
            } else {
                primary.title
            }
            val subText = buildString {
                append(primary.stageText)
                if (primary.speedText.isNotBlank()) append(" • ${primary.speedText}")
                if (pct > 0) append(" • $pct%")
            }
            builder.setContentTitle(title)
                .setContentText(subText)
                .setProgress(100, pct, primary.status == DownloadStatus.FETCHING || pct == 0)
        } else {
            builder.setContentTitle("SnapFetch")
                .setContentText("Preparing downloads…")
                .setProgress(0, 0, true)
        }

        return builder.build()
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SnapFetch:DownloadWakeLock").apply {
            acquire(30 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun checkStopIfIdle() {
        val hasPendingOrActive = activeTasks.isNotEmpty() ||
            DownloadQueueManager.jobs.value.any {
                it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.FETCHING ||
                    it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.PROCESSING
            }

        if (!hasPendingOrActive) {
            releaseWakeLock()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }
}
