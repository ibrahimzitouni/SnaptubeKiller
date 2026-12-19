package com.example.engine

import android.content.Context
import android.util.Log
import com.example.data.AudioMode
import com.example.data.FormatOption
import com.example.data.MediaType
import com.example.data.UrlExtractor
import com.example.data.VideoMetadata
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.VideoStream
import kotlin.math.abs
import kotlin.math.roundToInt

object FormatExtractor {
    private const val TAG = "FormatExtractor"

    suspend fun fetchMetadata(context: Context, rawUrl: String): Result<VideoMetadata> =
        withContext(Dispatchers.IO) {
            val cleanUrl = UrlExtractor.extractFirstUrl(rawUrl)
                ?: return@withContext Result.failure(IllegalArgumentException("Please enter a valid video URL"))

            // FAST PATH: Native in-process NewPipeExtractor (~1-2s, zero Python boot)
            if (UrlExtractor.isYouTubeUrl(cleanUrl)) {
                val nativeResult = runCatching {
                    fetchWithNewPipe(cleanUrl)
                }
                if (nativeResult.isSuccess) {
                    return@withContext nativeResult
                } else {
                    Log.w(TAG, "NewPipe native extraction failed; falling back to yt-dlp", nativeResult.exceptionOrNull())
                }
            }

            // FALLBACK PATH: yt-dlp with fast extractor flags + --no-playlist
            val initState = YtDlpInitializer.ensureInitialized(context)
            if (initState is EngineInitState.Failed) {
                return@withContext Result.failure(IllegalStateException(initState.message))
            }

            runCatching {
                val request = YoutubeDLRequest(cleanUrl).apply {
                    addOption("--no-playlist")
                    addOption("--extractor-args", "youtube:player_skip=webpage,configs")
                }
                val info = YoutubeDL.getInstance().getInfo(request)
                buildMetadataFromYtDlp(cleanUrl, info)
            }
        }

    private fun fetchWithNewPipe(url: String): VideoMetadata {
        val extractor = ServiceList.YouTube.getStreamExtractor(url)
        extractor.fetchPage()

        val title = extractor.name?.takeIf { it.isNotBlank() } ?: "Video"
        val channel = extractor.uploaderName?.takeIf { it.isNotBlank() } ?: "Unknown channel"
        val durationSec = extractor.length.coerceAtLeast(0L)
        val thumbnail = extractor.thumbnails
            ?.maxByOrNull { it.width }
            ?.url
            ?.takeIf { it.isNotBlank() }
            ?: UrlExtractor.fallbackThumbnail(url)

        val audioStreams = extractor.audioStreams
            .orEmpty()
            .filter { isDirectHttpUrl(it.content) }

        val bestM4aAudio = audioStreams
            .filter { it.format == MediaFormat.M4A }
            .maxByOrNull { it.averageBitrate }
        val bestAnyAudio = audioStreams.maxByOrNull { it.averageBitrate }
        val chosenAudio = bestM4aAudio ?: bestAnyAudio

        val (audioBytes, audioEstimated) = estimateNewPipeAudioSize(chosenAudio, durationSec)
        val m4aBitrate = (chosenAudio?.averageBitrate?.takeIf { it > 0 } ?: 128).coerceIn(64, 320)
        val chosenAudioUrl = chosenAudio?.content?.takeIf { isDirectHttpUrl(it) }
        val audioExt = when (chosenAudio?.format) {
            MediaFormat.M4A -> "m4a"
            MediaFormat.WEBMA, MediaFormat.WEBMA_OPUS -> "webm"
            MediaFormat.OPUS -> "opus"
            MediaFormat.MP3 -> "mp3"
            else -> "m4a"
        }

        val fastM4a = FormatOption(
            id = "audio_m4a_fast",
            mediaType = MediaType.AUDIO,
            label = "Fast (M4A)",
            subtitle = "Original audio • $m4aBitrate kbps",
            badge = "INSTANT",
            ext = audioExt,
            sizeBytes = audioBytes,
            isEstimatedSize = audioEstimated,
            audioFormatId = chosenAudio?.itag?.toString(),
            audioMode = AudioMode.M4A_FAST,
            targetBitrateKbps = m4aBitrate,
            isQuickOption = true,
            audioStreamUrl = chosenAudioUrl,
            audioSizeBytes = audioBytes,
            hasExactAudioSize = !audioEstimated && audioBytes > 0L,
            isNativeExtracted = true
        )

        val hasExactAudio = !audioEstimated && audioBytes > 0L
        val allMusic = listOf(
            fastM4a,
            mp3Option(AudioMode.MP3_128, 128, durationSec, false, chosenAudioUrl, audioBytes, hasExactAudio, true),
            mp3Option(AudioMode.MP3_192, 192, durationSec, false, chosenAudioUrl, audioBytes, hasExactAudio, true),
            mp3Option(AudioMode.MP3_320, 320, durationSec, true, chosenAudioUrl, audioBytes, hasExactAudio, true)
        )
        val quickMusic = listOf(fastM4a, allMusic.last())

        // Combine videoOnly + muxed video streams
        val allCandidates = (extractor.videoOnlyStreams.orEmpty() + extractor.videoStreams.orEmpty())
            .filter { isDirectHttpUrl(it.content) && it.height > 0 }

        val grouped = allCandidates.groupBy { normalizeHeightBucket(it.height) }

        val allVideo = grouped.entries
            .sortedBy { it.key }
            .mapNotNull { (bucketHeight, candidates) ->
                val best = candidates.maxByOrNull { newPipeVideoPreferenceScore(it) }
                    ?: return@mapNotNull null

                val needsAudioMerge = best.isVideoOnly
                val (videoBytes, videoEstimated) = estimateNewPipeVideoSize(best, bucketHeight, durationSec)
                val totalBytes = if (needsAudioMerge) videoBytes + audioBytes else videoBytes
                val isEstimated = videoEstimated || (needsAudioMerge && audioEstimated)
                val is60Fps = best.fps >= 50
                val isHdr = isNewPipeHdr(best)
                val hint = qualityTag(bucketHeight)
                val codecShort = shortVideoCodec(best.codec)

                val subtitle = buildList {
                    if (hint != null) add(hint)
                    if (is60Fps) add("${best.fps}fps")
                    if (isHdr) add("HDR")
                    add("MP4")
                    if (codecShort != null) add(codecShort)
                }.joinToString(" • ")

                val label = when (bucketHeight) {
                    1440 -> "1440p (2K)"
                    2160 -> "2160p (4K)"
                    4320 -> "4320p (8K)"
                    else -> "${bucketHeight}p"
                }

                FormatOption(
                    id = "np_video_${bucketHeight}_${best.itag}",
                    mediaType = MediaType.VIDEO,
                    label = label,
                    subtitle = subtitle,
                    badge = hint,
                    ext = if (best.format == MediaFormat.WEBM) "webm" else "mp4",
                    sizeBytes = totalBytes,
                    isEstimatedSize = isEstimated,
                    videoFormatId = best.itag.toString(),
                    audioFormatId = if (needsAudioMerge) chosenAudio?.itag?.toString() else null,
                    height = bucketHeight,
                    is60Fps = is60Fps,
                    isHdr = isHdr,
                    videoStreamUrl = best.content,
                    audioStreamUrl = if (needsAudioMerge) chosenAudioUrl else null,
                    videoSizeBytes = videoBytes,
                    audioSizeBytes = if (needsAudioMerge) audioBytes else 0L,
                    hasExactVideoSize = !videoEstimated && videoBytes > 0L,
                    hasExactAudioSize = needsAudioMerge && !audioEstimated && audioBytes > 0L,
                    isNativeExtracted = true
                )
            }

        val resolvedVideos = if (allVideo.isNotEmpty()) {
            allVideo
        } else {
            throw IllegalStateException("No downloadable video streams found")
        }

        val quickVideo = buildQuickVideos(resolvedVideos)

        return VideoMetadata(
            url = url,
            title = title,
            channel = channel,
            thumbnailUrl = thumbnail,
            durationSeconds = durationSec,
            quickMusicOptions = quickMusic,
            quickVideoOptions = quickVideo,
            allMusicOptions = allMusic,
            allVideoOptions = resolvedVideos,
            bestAudioFormatId = chosenAudio?.itag?.toString()
        )
    }

    private fun buildMetadataFromYtDlp(url: String, info: VideoInfo): VideoMetadata {
        val durationSec = info.duration.toLong().coerceAtLeast(0L)
        val formats = info.formats.orEmpty()

        val title = info.title?.takeIf { it.isNotBlank() } ?: "Video"
        val channel = info.uploader?.takeIf { it.isNotBlank() } ?: "Unknown channel"
        val thumbnail = info.thumbnail?.takeIf { it.isNotBlank() }
            ?: UrlExtractor.fallbackThumbnail(url)

        val audioFormats = formats.filter { isAudioOnly(it) }
        val bestM4aAudio = audioFormats
            .filter {
                it.ext.equals("m4a", ignoreCase = true) ||
                    (it.acodec ?: "").contains("mp4a", ignoreCase = true)
            }
            .maxByOrNull { effectiveAudioScore(it) }
        val chosenAudio = bestM4aAudio ?: audioFormats.maxByOrNull { effectiveAudioScore(it) }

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
        val directAudioUrl = chosenAudio?.url?.takeIf { isDirectHttpUrl(it) }

        val hasExactAudio = !audioEstimated && audioBytes > 0L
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
            isQuickOption = true,
            audioStreamUrl = directAudioUrl,
            audioSizeBytes = audioBytes,
            hasExactAudioSize = hasExactAudio,
            isNativeExtracted = false
        )

        val allMusic = listOf(
            fastM4aOption,
            mp3Option(AudioMode.MP3_128, 128, durationSec, false, directAudioUrl, audioBytes, hasExactAudio, false),
            mp3Option(AudioMode.MP3_192, 192, durationSec, false, directAudioUrl, audioBytes, hasExactAudio, false),
            mp3Option(AudioMode.MP3_320, 320, durationSec, true, directAudioUrl, audioBytes, hasExactAudio, false)
        )
        val quickMusic = listOf(fastM4aOption, allMusic.last())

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
                val codecShort = shortVideoCodec(best.vcodec)
                val subtitle = buildList {
                    if (qualityHint != null) add(qualityHint)
                    if (is60Fps) add("${best.fps}fps")
                    if (isHdr) add("HDR")
                    add("MP4")
                    if (codecShort != null) add(codecShort)
                }.joinToString(" • ")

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
                    isHdr = isHdr,
                    videoStreamUrl = best.url?.takeIf { isDirectHttpUrl(it) },
                    audioStreamUrl = if (needsAudioMerge) directAudioUrl else null,
                    videoSizeBytes = videoBytes,
                    audioSizeBytes = if (needsAudioMerge) audioBytes else 0L,
                    hasExactVideoSize = !videoEstimated && videoBytes > 0L,
                    hasExactAudioSize = needsAudioMerge && hasExactAudio,
                    isNativeExtracted = false
                )
            }

        val resolvedAllVideo = if (allVideo.isNotEmpty()) {
            allVideo
        } else {
            defaultFallbackVideos(durationSec, bestAudioId, audioBytes)
        }

        return VideoMetadata(
            url = url,
            title = title,
            channel = channel,
            thumbnailUrl = thumbnail,
            durationSeconds = durationSec,
            quickMusicOptions = quickMusic,
            quickVideoOptions = buildQuickVideos(resolvedAllVideo),
            allMusicOptions = allMusic,
            allVideoOptions = resolvedAllVideo,
            bestAudioFormatId = bestAudioId
        )
    }

    private fun buildQuickVideos(allVideo: List<FormatOption>): List<FormatOption> {
        val fastVideo = allVideo.minByOrNull { abs((it.height ?: 0) - 480) } ?: allVideo.first()
        val highVideo = allVideo
            .filter { (it.height ?: 0) <= 1080 }
            .maxByOrNull { it.height ?: 0 }
            ?.takeIf { it.id != fastVideo.id }
            ?: allVideo.lastOrNull { it.id != fastVideo.id }

        return buildList {
            add(fastVideo.copy(label = "Fast (${fastVideo.height ?: 480}p)", isQuickOption = true))
            if (highVideo != null) {
                val h = highVideo.height ?: 1080
                val tag = if (h >= 1080) "High quality (${h}p)" else "Best quality (${h}p)"
                add(highVideo.copy(label = tag, isQuickOption = true))
            }
        }
    }

    private fun mp3Option(
        mode: AudioMode,
        bitrateKbps: Int,
        durationSec: Long,
        isQuick: Boolean,
        audioStreamUrl: String?,
        sourceAudioBytes: Long,
        hasExactAudioSize: Boolean,
        isNativeExtracted: Boolean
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
            isQuickOption = isQuick,
            audioStreamUrl = audioStreamUrl,
            audioSizeBytes = sourceAudioBytes,
            hasExactAudioSize = hasExactAudioSize,
            isNativeExtracted = isNativeExtracted
        )
    }

    private fun newPipeVideoPreferenceScore(stream: VideoStream): Double {
        var score = 0.0
        val codec = stream.codec?.lowercase().orEmpty()
        // Strongly prefer MP4 + H.264 for sub-second native MediaMuxer merging
        if (stream.format == MediaFormat.MPEG_4) score += 120.0
        if (codec.startsWith("avc1") || codec.contains("h264")) score += 90.0
        else if (codec.startsWith("vp9") || codec.startsWith("vp09")) score += 45.0
        else if (codec.startsWith("av01")) score += 30.0
        if (!stream.isVideoOnly) score += 15.0
        if (stream.fps >= 50) score += 18.0
        if (isNewPipeHdr(stream)) score += 10.0
        val cl = stream.itagItem?.contentLength ?: 0L
        if (cl > 0L) score += 8.0
        return score
    }

    private fun isNewPipeHdr(stream: VideoStream): Boolean {
        val res = stream.resolution.orEmpty().lowercase()
        val codec = stream.codec.orEmpty().lowercase()
        return res.contains("hdr") || codec.contains("vp9.2")
    }

    private fun estimateNewPipeAudioSize(stream: AudioStream?, durationSec: Long): Pair<Long, Boolean> {
        val cl = stream?.itagItem?.contentLength ?: 0L
        if (cl > 0L) return cl to false
        val kbps = stream?.averageBitrate?.takeIf { it > 0 }?.toDouble() ?: 128.0
        return if (durationSec > 0L) (((kbps * 1000.0) * durationSec) / 8.0).toLong() to true else 0L to true
    }

    private fun estimateNewPipeVideoSize(
        stream: VideoStream,
        bucketHeight: Int,
        durationSec: Long
    ): Pair<Long, Boolean> {
        val cl = stream.itagItem?.contentLength ?: 0L
        if (cl > 0L) return cl to false
        val kbps = (stream.itagItem?.bitrate?.takeIf { it > 0 }?.toDouble()?.div(1000.0))
            ?: fallbackVideoBitrateKbps(bucketHeight, stream.fps)
        return if (durationSec > 0L) (((kbps * 1000.0) * durationSec) / 8.0).toLong() to true else 0L to true
    }

    private fun isDirectHttpUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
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
        return standard.minByOrNull { abs(it - rawHeight) }
            ?.takeIf { abs(it - rawHeight) <= rawHeight * 0.15 }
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
}
