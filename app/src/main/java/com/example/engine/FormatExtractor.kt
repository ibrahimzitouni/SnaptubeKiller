package com.example.engine

import android.content.Context
import com.example.data.AudioMode
import com.example.data.FormatOption
import com.example.data.MediaType
import com.example.data.UrlExtractor
import com.example.data.VideoMetadata
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

object FormatExtractor {

    suspend fun fetchMetadata(context: Context, rawUrl: String): Result<VideoMetadata> =
        withContext(Dispatchers.IO) {
            val cleanUrl = UrlExtractor.extractFirstUrl(rawUrl)
                ?: return@withContext Result.failure(IllegalArgumentException("Please enter a valid video URL"))

            val initState = YtDlpInitializer.ensureInitialized(context)
            if (initState is EngineInitState.Failed) {
                return@withContext Result.failure(IllegalStateException(initState.message))
            }

            runCatching {
                val info = YoutubeDL.getInstance().getInfo(cleanUrl)
                buildMetadata(cleanUrl, info)
            }
        }

    internal fun buildMetadata(url: String, info: VideoInfo): VideoMetadata {
        val durationSec = info.duration.toLong().coerceAtLeast(0L)
        val formats = info.formats.orEmpty()

        val title = info.title?.takeIf { it.isNotBlank() } ?: "Video"
        val channel = info.uploader?.takeIf { it.isNotBlank() }
            ?: "Unknown channel"
        val thumbnail = info.thumbnail?.takeIf { it.isNotBlank() }
            ?: UrlExtractor.fallbackThumbnail(url)

        val audioFormats = formats.filter { isAudioOnly(it) }
        val bestM4aAudio = audioFormats
            .filter { it.ext.equals("m4a", ignoreCase = true) || (it.acodec ?: "").contains("mp4a", ignoreCase = true) }
            .maxByOrNull { effectiveAudioScore(it) }
        val bestAnyAudio = audioFormats.maxByOrNull { effectiveAudioScore(it) }
        val chosenAudio = bestM4aAudio ?: bestAnyAudio

        val (audioBytes, audioEstimated) = estimateStreamSize(
            format = chosenAudio,
            durationSec = durationSec,
            fallbackKbps = chosenAudio?.abr?.takeIf { it > 0 }?.toDouble() ?: 128.0
        )
        val m4aBitrate = (
            chosenAudio?.abr?.takeIf { it > 0 }?.toDouble()
                ?: chosenAudio?.tbr?.takeIf { it > 0 }?.toDouble()
                ?: 128.0
            ).roundToInt().coerceIn(64, 320)

        val fastM4aOption = FormatOption(
            id = "audio_m4a_fast",
            mediaType = MediaType.AUDIO,
            label = "Fast (M4A)",
            subtitle = "Original audio • $m4aBitrate kbps",
            badge = "INSTANT",
            ext = chosenAudio?.ext?.lowercase()?.takeIf { it == "m4a" || it == "opus" || it == "webm" } ?: "m4a",
            sizeBytes = audioBytes,
            isEstimatedSize = audioEstimated,
            audioFormatId = chosenAudio?.formatId,
            audioMode = AudioMode.M4A_FAST,
            targetBitrateKbps = m4aBitrate,
            isQuickOption = true
        )

        val mp3_128 = mp3Option(AudioMode.MP3_128, 128, durationSec, isQuick = false)
        val mp3_192 = mp3Option(AudioMode.MP3_192, 192, durationSec, isQuick = false)
        val mp3_320 = mp3Option(AudioMode.MP3_320, 320, durationSec, isQuick = true)

        val allMusic = listOf(
            fastM4aOption.copy(
                label = "Fast — M4A (Original Audio)",
                subtitle = "Direct stream • $m4aBitrate kbps • no re-encode"
            ),
            mp3_128,
            mp3_192,
            mp3_320
        )

        val quickMusic = listOf(fastM4aOption, mp3_320)

        // Build deduplicated video resolution list sorted lowest -> highest
        val videoCandidates = formats.filter { isVideoStream(it) && it.height > 0 }
        val groupedByHeight = videoCandidates.groupBy { normalizeHeightBucket(it.height) }

        val bestAudioId = chosenAudio?.formatId
        val allVideo = groupedByHeight.entries
            .sortedBy { it.key }
            .mapNotNull { (bucketHeight, bucketFormats) ->
                val best = bucketFormats.maxByOrNull { videoStreamPreferenceScore(it) }
                    ?: return@mapNotNull null

                val needsAudioMerge = isVideoOnly(best)
                val (videoBytes, videoEstimated) = estimateStreamSize(
                    format = best,
                    durationSec = durationSec,
                    fallbackKbps = fallbackVideoBitrateKbps(bucketHeight, best.fps)
                )

                val totalBytes = if (needsAudioMerge) videoBytes + audioBytes else videoBytes
                val isEstimated = videoEstimated || (needsAudioMerge && audioEstimated)
                val is60Fps = best.fps >= 50
                val isHdr = isHdrStream(best)

                val qualityHint = qualityTag(bucketHeight)
                val metaParts = buildList {
                    if (qualityHint != null) add(qualityHint)
                    if (is60Fps) add("${best.fps}fps")
                    if (isHdr) add("HDR")
                    add("MP4")
                }

                val codecShort = shortVideoCodec(best.vcodec)
                val subtitle = buildString {
                    append(metaParts.joinToString(" • "))
                    if (codecShort != null) append(" • $codecShort")
                }

                val displayLabel = when (bucketHeight) {
                    1440 -> "1440p (2K)"
                    2160 -> "2160p (4K)"
                    4320 -> "4320p (8K)"
                    else -> "${bucketHeight}p"
                }

                FormatOption(
                    id = "video_${bucketHeight}_${best.formatId ?: "best"}",
                    mediaType = MediaType.VIDEO,
                    label = displayLabel,
                    subtitle = subtitle,
                    badge = qualityHint,
                    ext = "mp4",
                    sizeBytes = totalBytes,
                    isEstimatedSize = isEstimated,
                    videoFormatId = best.formatId,
                    audioFormatId = if (needsAudioMerge) bestAudioId else null,
                    height = bucketHeight,
                    is60Fps = is60Fps,
                    isHdr = isHdr
                )
            }

        val resolvedAllVideo = if (allVideo.isNotEmpty()) {
            allVideo
        } else {
            defaultFallbackVideos(durationSec, bestAudioId, audioBytes)
        }

        val fastVideo = pickClosestVideo(resolvedAllVideo, targetHeight = 480)
            ?: resolvedAllVideo.first()
        val highVideo = resolvedAllVideo
            .filter { (it.height ?: 0) <= 1080 }
            .maxByOrNull { it.height ?: 0 }
            ?.takeIf { it.id != fastVideo.id }
            ?: resolvedAllVideo.lastOrNull { it.id != fastVideo.id }

        val quickVideo = buildList {
            add(
                fastVideo.copy(
                    label = "Fast (${fastVideo.height ?: 480}p)",
                    isQuickOption = true
                )
            )
            if (highVideo != null) {
                val h = highVideo.height ?: 1080
                val tag = if (h >= 1080) "High quality (${h}p)" else "Best quality (${h}p)"
                add(highVideo.copy(label = tag, isQuickOption = true))
            }
        }

        return VideoMetadata(
            url = url,
            title = title,
            channel = channel,
            thumbnailUrl = thumbnail,
            durationSeconds = durationSec,
            quickMusicOptions = quickMusic,
            quickVideoOptions = quickVideo,
            allMusicOptions = allMusic,
            allVideoOptions = resolvedAllVideo,
            bestAudioFormatId = bestAudioId
        )
    }

    private fun mp3Option(
        mode: AudioMode,
        bitrateKbps: Int,
        durationSec: Long,
        isQuick: Boolean
    ): FormatOption {
        val estimatedBytes = if (durationSec > 0L) {
            ((bitrateKbps * 1000.0) * durationSec / 8.0).toLong()
        } else {
            0L
        }
        return FormatOption(
            id = "audio_mp3_$bitrateKbps",
            mediaType = MediaType.AUDIO,
            label = if (isQuick) "Classic MP3 (${bitrateKbps}K)" else "MP3 ${bitrateKbps}K",
            subtitle = "Converted via FFmpeg • universal compatibility",
            badge = if (bitrateKbps == 320) "HQ" else null,
            ext = "mp3",
            sizeBytes = estimatedBytes,
            isEstimatedSize = true,
            audioMode = mode,
            targetBitrateKbps = bitrateKbps,
            isQuickOption = isQuick
        )
    }

    private fun isAudioOnly(format: VideoFormat): Boolean {
        val vcodec = format.vcodec.orEmpty()
        val acodec = format.acodec.orEmpty()
        val noVideo = vcodec.isBlank() || vcodec.equals("none", ignoreCase = true)
        val hasAudio = acodec.isNotBlank() && !acodec.equals("none", ignoreCase = true)
        return noVideo && hasAudio && format.height <= 0
    }

    private fun isVideoStream(format: VideoFormat): Boolean {
        val vcodec = format.vcodec.orEmpty()
        return vcodec.isNotBlank() && !vcodec.equals("none", ignoreCase = true)
    }

    private fun isVideoOnly(format: VideoFormat): Boolean {
        val acodec = format.acodec.orEmpty()
        return acodec.isBlank() || acodec.equals("none", ignoreCase = true)
    }

    private fun effectiveAudioScore(format: VideoFormat): Double {
        val bitrate = format.abr.takeIf { it > 0 }?.toDouble()
            ?: format.tbr.takeIf { it > 0 }?.toDouble()
            ?: 0.0
        val extBonus = when (format.ext?.lowercase()) {
            "m4a" -> 40.0
            "opus", "webm" -> 15.0
            else -> 0.0
        }
        return bitrate + extBonus
    }

    private fun videoStreamPreferenceScore(format: VideoFormat): Double {
        var score = 0.0
        val ext = format.ext?.lowercase().orEmpty()
        val vcodec = format.vcodec?.lowercase().orEmpty()
        if (ext == "mp4") score += 100.0
        if (vcodec.startsWith("avc1") || vcodec.contains("h264")) score += 80.0
        else if (vcodec.startsWith("vp9") || vcodec.startsWith("vp09")) score += 50.0
        else if (vcodec.startsWith("av01")) score += 35.0
        if (!isVideoOnly(format)) score += 20.0
        if (format.fps >= 50) score += 18.0
        if (isHdrStream(format)) score += 10.0
        if (format.fileSize > 0L || format.fileSizeApproximate > 0L) score += 8.0
        score += (format.tbr.toDouble() / 1000.0).coerceAtMost(15.0)
        return score
    }

    private fun normalizeHeightBucket(rawHeight: Int): Int {
        val standard = listOf(144, 240, 360, 480, 720, 1080, 1440, 2160, 4320)
        return standard.minByOrNull { kotlin.math.abs(it - rawHeight) }
            ?.takeIf { kotlin.math.abs(it - rawHeight) <= rawHeight * 0.15 }
            ?: rawHeight
    }

    private fun isHdrStream(format: VideoFormat): Boolean {
        val combined = "${format.formatNote.orEmpty()} ${format.format.orEmpty()}".lowercase()
        return combined.contains("hdr") || combined.contains("dolby")
    }

    private fun shortVideoCodec(vcodec: String?): String? {
        val c = vcodec?.lowercase().orEmpty()
        return when {
            c.startsWith("avc1") || c.contains("h264") -> "H.264"
            c.startsWith("vp9") || c.startsWith("vp09") -> "VP9"
            c.startsWith("av01") -> "AV1"
            c.startsWith("hev1") || c.startsWith("hvc1") -> "HEVC"
            else -> null
        }
    }

    private fun qualityTag(height: Int): String? = when {
        height >= 4320 -> "8K"
        height >= 2160 -> "4K"
        height >= 1440 -> "2K"
        height >= 1080 -> "Full HD"
        height >= 720 -> "HD"
        else -> null
    }

    private fun estimateStreamSize(
        format: VideoFormat?,
        durationSec: Long,
        fallbackKbps: Double
    ): Pair<Long, Boolean> {
        if (format != null) {
            if (format.fileSize > 0L) return format.fileSize to false
            if (format.fileSizeApproximate > 0L) return format.fileSizeApproximate to true
            val tbr = format.tbr.takeIf { it > 0 }?.toDouble()
                ?: format.abr.takeIf { it > 0 }?.toDouble()
            if (tbr != null && durationSec > 0L) {
                return (((tbr * 1000.0) * durationSec) / 8.0).toLong() to true
            }
        }
        if (durationSec > 0L && fallbackKbps > 0.0) {
            return (((fallbackKbps * 1000.0) * durationSec) / 8.0).toLong() to true
        }
        return 0L to true
    }

    private fun fallbackVideoBitrateKbps(height: Int, fps: Int): Double {
        val fpsMultiplier = if (fps >= 50) 1.4 else 1.0
        val base = when {
            height >= 4320 -> 35000.0
            height >= 2160 -> 14000.0
            height >= 1440 -> 6500.0
            height >= 1080 -> 3200.0
            height >= 720 -> 1600.0
            height >= 480 -> 800.0
            height >= 360 -> 450.0
            height >= 240 -> 260.0
            else -> 140.0
        }
        return base * fpsMultiplier
    }

    private fun defaultFallbackVideos(
        durationSec: Long,
        bestAudioId: String?,
        audioBytes: Long
    ): List<FormatOption> {
        return listOf(360, 480, 720, 1080).map { h ->
            val videoBytes = if (durationSec > 0L) {
                ((fallbackVideoBitrateKbps(h, 30) * 1000.0) * durationSec / 8.0).toLong()
            } else {
                0L
            }
            val tag = qualityTag(h)
            FormatOption(
                id = "video_fallback_$h",
                mediaType = MediaType.VIDEO,
                label = "${h}p",
                subtitle = listOfNotNull(tag, "MP4").joinToString(" • "),
                badge = tag,
                ext = "mp4",
                sizeBytes = videoBytes + audioBytes,
                isEstimatedSize = true,
                audioFormatId = bestAudioId,
                height = h
            )
        }
    }

    private fun pickClosestVideo(options: List<FormatOption>, targetHeight: Int): FormatOption? {
        if (options.isEmpty()) return null
        return options.minByOrNull { kotlin.math.abs((it.height ?: 0) - targetHeight) }
    }
}
