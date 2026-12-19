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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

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
                job.status == DownloadStatus.DOWNLOADING ||
                job.status == DownloadStatus.PROCESSING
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
                        aria2cConnections = settings.maxConnectionsPerDownload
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
        aria2cConnections: Int
    ) {
        val jobId = initialJob.id
        val jobDir = DownloadQueueManager.getJobCacheDir(this, jobId)
        if (!jobDir.exists()) jobDir.mkdirs()

        try {
            DownloadQueueManager.updateJob(jobId) {
                it.copy(
                    status = DownloadStatus.FETCHING,
                    stageText = "Fetching stream…",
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

            // Attempt 1: aria2c (if enabled & ready)
            if (canUseAria2c) {
                val res = runCatching {
                    runYtDlpDownload(initialJob, jobDir, useAria2c = true, aria2cConnections = aria2cConnections)
                }
                if (res.isSuccess) {
                    succeeded = true
                } else {
                    lastError = res.exceptionOrNull()
                    if (pausedByUser.contains(jobId) || cancelledByUser.contains(jobId)) {
                        return
                    }
                    Log.w(TAG, "aria2c download failed; falling back to concurrent fragments", lastError)
                    DownloadQueueManager.updateJob(jobId) {
                        it.copy(
                            status = DownloadStatus.DOWNLOADING,
                            stageText = "Retrying fast engine…",
                            speedText = ""
                        )
                    }
                }
            }

            // Attempt 2: built-in yt-dlp concurrent fragments fallback
            if (!succeeded) {
                val res = runCatching {
                    runYtDlpDownload(initialJob, jobDir, useAria2c = false, aria2cConnections = aria2cConnections)
                }
                if (res.isSuccess) {
                    succeeded = true
                } else {
                    lastError = res.exceptionOrNull()
                }
            }

            if (pausedByUser.contains(jobId) || cancelledByUser.contains(jobId)) {
                return
            }

            if (!succeeded) {
                throw (lastError ?: IllegalStateException("Download failed"))
            }

            // Locate completed media file inside jobDir
            val outputFile = findCompletedOutputFile(jobDir)
                ?: throw IllegalStateException("Output file not found after download")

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
                mediaType = initialJob.format.mediaType,
                preferredExt = initialJob.format.ext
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
                formatLabel = buildHistoryFormatBadge(initialJob),
                ext = saved.ext,
                mimeType = saved.mimeType,
                mediaType = initialJob.format.mediaType
            )

            (application as SnapFetchApp).historyStore.addItem(historyItem)
            runCatching { jobDir.deleteRecursively() }
            DownloadQueueManager.removeJob(jobId)
            updateNotification()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (pausedByUser.contains(jobId) || cancelledByUser.contains(jobId)) {
                return
            }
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

        val clampedConn = aria2cConnections.coerceIn(1, 16)
        val request = YoutubeDLRequest(job.url).apply {
            addOption("--no-mtime")
            addOption("--newline")
            addOption("-c") // --continue for seamless resume using .part files
            addOption("--retries", "5")
            addOption("--fragment-retries", "5")
            addOption("-o", outputTemplate)

            if (!UrlExtractor.isPlaylistUrl(job.url)) {
                addOption("--no-playlist")
            }

            if (useAria2c) {
                addOption("--downloader", "aria2c")
                addOption("--downloader-args", "aria2c:-x $clampedConn -s $clampedConn -k 1M --file-allocation=none")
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

        YoutubeDL.getInstance().execute(request, job.id) { progress, etaInSeconds, line ->
            if (pausedByUser.contains(job.id) || cancelledByUser.contains(job.id)) {
                return@execute
            }
            val parsed = ProgressParser.parseLine(line, isAudioMp3)
            val resolvedPercent = when {
                parsed?.percent != null -> parsed.percent.coerceIn(0f, 100f)
                progress >= 0f -> progress.coerceIn(0f, 100f)
                else -> null
            }

            DownloadQueueManager.updateJob(job.id) { current ->
                val isProcessingStage = parsed?.stageText?.startsWith("Merging") == true ||
                    parsed?.stageText?.startsWith("Converting") == true
                current.copy(
                    status = if (isProcessingStage) DownloadStatus.PROCESSING else DownloadStatus.DOWNLOADING,
                    progressPercent = resolvedPercent ?: current.progressPercent,
                    downloadedBytes = parsed?.downloadedBytes ?: current.downloadedBytes,
                    totalBytes = parsed?.totalBytes?.takeIf { it > 0L } ?: current.totalBytes,
                    speedText = parsed?.speedText ?: current.speedText,
                    etaSeconds = parsed?.etaSeconds ?: etaInSeconds.takeIf { it > 0L } ?: current.etaSeconds,
                    stageText = parsed?.stageText ?: current.stageText
                )
            }
            updateNotificationThrottled()
        }
    }

    private fun findCompletedOutputFile(jobDir: File): File? {
        val ignoredExtensions = setOf("part", "ytdl", "aria2", "temp", "tmp")
        return jobDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() > 0L &&
                    file.extension.lowercase() !in ignoredExtensions &&
                    !file.name.endsWith(".part")
            }
            ?.maxByOrNull { it.lastModified() }
    }

    private fun buildHistoryFormatBadge(job: DownloadJob): String {
        return when (job.format.mediaType) {
            MediaType.VIDEO -> {
                val h = job.format.height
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
            MediaType.AUDIO -> when (job.format.audioMode) {
                AudioMode.M4A_FAST -> "M4A"
                AudioMode.MP3_128 -> "MP3 128K"
                AudioMode.MP3_192 -> "MP3 192K"
                AudioMode.MP3_320 -> "MP3 320K"
                null -> "AUDIO"
            }
        }
    }

    private fun destroyProcessSafely(jobId: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(jobId) }
    }

    private var lastNotificationTimeMs = 0L
    private fun updateNotificationThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastNotificationTimeMs >= 450L) {
            lastNotificationTimeMs = now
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
            acquire(30 * 60 * 1000L) // 30-min safety cap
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
