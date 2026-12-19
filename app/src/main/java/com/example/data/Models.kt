package com.example.data

import kotlinx.serialization.Serializable
import java.util.Locale
import java.util.UUID

@Serializable
enum class MediaType {
    AUDIO,
    VIDEO
}

@Serializable
enum class AudioMode {
    M4A_FAST,
    MP3_128,
    MP3_192,
    MP3_320
}

@Serializable
data class FormatOption(
    val id: String,
    val mediaType: MediaType,
    val label: String,
    val subtitle: String,
    val badge: String? = null,
    val ext: String,
    val sizeBytes: Long,
    val isEstimatedSize: Boolean,
    val videoFormatId: String? = null,
    val audioFormatId: String? = null,
    val audioMode: AudioMode? = null,
    val targetBitrateKbps: Int? = null,
    val height: Int? = null,
    val is60Fps: Boolean = false,
    val isHdr: Boolean = false,
    val isQuickOption: Boolean = false,
    val videoStreamUrl: String? = null,
    val audioStreamUrl: String? = null,
    val videoSizeBytes: Long = 0L,
    val audioSizeBytes: Long = 0L,
    val hasExactVideoSize: Boolean = false,
    val hasExactAudioSize: Boolean = false,
    val isNativeExtracted: Boolean = false
)

@Serializable
data class VideoMetadata(
    val url: String,
    val title: String,
    val channel: String,
    val thumbnailUrl: String?,
    val durationSeconds: Long,
    val quickMusicOptions: List<FormatOption>,
    val quickVideoOptions: List<FormatOption>,
    val allMusicOptions: List<FormatOption>,
    val allVideoOptions: List<FormatOption>,
    val bestAudioFormatId: String? = null
)

@Serializable
enum class DownloadStatus {
    QUEUED,
    FETCHING,
    DOWNLOADING,
    PROCESSING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED
}

@Serializable
data class DownloadJob(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val title: String,
    val channel: String = "",
    val thumbnailUrl: String? = null,
    val durationSeconds: Long = 0L,
    val format: FormatOption,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val progressPercent: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = format.sizeBytes,
    val speedText: String = "",
    val etaSeconds: Long? = null,
    val stageText: String = "Queued…",
    val errorMessage: String? = null,
    val createdAtMillis: Long = System.currentTimeMillis()
)

@Serializable
data class HistoryItem(
    val id: String,
    val url: String,
    val title: String,
    val channel: String,
    val thumbnailUrl: String?,
    val mediaStoreUri: String,
    val fileSizeBytes: Long,
    val durationSeconds: Long,
    val formatLabel: String,
    val ext: String,
    val mimeType: String,
    val mediaType: MediaType,
    val completedAtMillis: Long = System.currentTimeMillis()
)

data class AppSettings(
    val useAria2c: Boolean = true,
    val maxConnectionsPerDownload: Int = 8,
    val maxConcurrentDownloads: Int = 2,
    val installedYtDlpVersion: String = "Unknown"
)

object FormatUtils {
    fun formatBytes(bytes: Long, estimated: Boolean = false): String {
        if (bytes <= 0L) return "—"
        val prefix = if (estimated) "~" else ""
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%s%.2f GB", prefix, bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%s%.1f MB", prefix, bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%s%.0f KB", prefix, bytes / kb)
            else -> "$prefix$bytes B"
        }
    }

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0L) return "0:00"
        val hrs = seconds / 3600
        val mins = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hrs > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%d:%02d", mins, secs)
        }
    }

    fun formatEta(etaSeconds: Long?): String {
        if (etaSeconds == null || etaSeconds <= 0L) return ""
        val hrs = etaSeconds / 3600
        val mins = (etaSeconds % 3600) / 60
        val secs = etaSeconds % 60
        return when {
            hrs > 0 -> String.format(Locale.US, "%dh %dm", hrs, mins)
            mins > 0 -> String.format(Locale.US, "%dm %02ds", mins, secs)
            else -> String.format(Locale.US, "%ds", secs)
        }
    }

    fun sanitizeFilename(name: String, maxLength: Int = 90): String {
        val cleaned = name
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.')
        if (cleaned.isEmpty()) return "SnapFetch_${System.currentTimeMillis()}"
        return if (cleaned.length > maxLength) cleaned.substring(0, maxLength).trim() else cleaned
    }
}

object UrlExtractor {
    private val urlRegex = Regex("https?://[\\w\\-._~:/?#\\[\\]@!$&'()*+,;=%]+", RegexOption.IGNORE_CASE)

    fun extractFirstUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val match = urlRegex.find(raw.trim())?.value ?: return null
        val cleaned = match.trimEnd('.', ',', ')', ']', '"', '\'')
        return if (cleaned.startsWith("http://", ignoreCase = true) ||
            cleaned.startsWith("https://", ignoreCase = true)
        ) {
            cleaned
        } else {
            null
        }
    }

    fun isPlaylistUrl(url: String): Boolean {
        return url.contains("youtube.com/playlist", ignoreCase = true)
    }

    fun isYouTubeUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("://youtube.com/") ||
            lower.contains("://www.youtube.com/") ||
            lower.contains("://m.youtube.com/") ||
            lower.contains("://music.youtube.com/") ||
            lower.contains("://youtu.be/")
    }

    fun extractYouTubeVideoId(url: String): String? {
        val patterns = listOf(
            Regex("youtu\\.be/([A-Za-z0-9_-]{11})"),
            Regex("[?&]v=([A-Za-z0-9_-]{11})"),
            Regex("youtube\\.com/shorts/([A-Za-z0-9_-]{11})"),
            Regex("youtube\\.com/embed/([A-Za-z0-9_-]{11})"),
            Regex("youtube\\.com/live/([A-Za-z0-9_-]{11})")
        )
        return patterns.firstNotNullOfOrNull { it.find(url)?.groupValues?.getOrNull(1) }
    }

    fun fallbackThumbnail(url: String): String? {
        val id = extractYouTubeVideoId(url) ?: return null
        return "https://i.ytimg.com/vi/$id/hqdefault.jpg"
    }
}
