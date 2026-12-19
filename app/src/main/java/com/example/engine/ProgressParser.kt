package com.example.engine

import java.util.Locale

data class ParsedProgress(
    val percent: Float? = null,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val speedText: String? = null,
    val etaSeconds: Long? = null,
    val stageText: String? = null
)

object ProgressParser {
    private val ytDlpProgressRegex = Regex(
        "\\[download]\\s+([0-9]+(?:\\.[0-9]+)?)%\\s+of\\s+~?\\s*([0-9.]+)\\s*([KMG]?i?B)(?:\\s+at\\s+([0-9.]+\\s*[KMG]?i?B/s))?(?:\\s+ETA\\s+([0-9:]+))?",
        RegexOption.IGNORE_CASE
    )
    private val ytDlpFallbackPercentRegex = Regex("\\[download]\\s+([0-9]+(?:\\.[0-9]+)?)%")

    private val aria2cRegex = Regex(
        "\\[#[^\\s]+\\s+([0-9.]+)\\s*([KMG]?i?B)/([0-9.]+)\\s*([KMG]?i?B)\\(([0-9]+)%\\)(?:.*?DL:([0-9.]+\\s*[KMG]?i?B))?(?:.*?ETA:([0-9hms]+))?",
        RegexOption.IGNORE_CASE
    )

    fun parseLine(line: String, isAudioMp3: Boolean): ParsedProgress? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null

        // Stage cues
        when {
            trimmed.startsWith("[ExtractAudio]", ignoreCase = true) ||
                (isAudioMp3 && trimmed.contains("Destination:") && trimmed.endsWith(".mp3", true)) -> {
                return ParsedProgress(
                    percent = 95f,
                    stageText = "Converting to MP3…",
                    speedText = ""
                )
            }
            trimmed.startsWith("[Merger]", ignoreCase = true) ||
                trimmed.startsWith("[VideoRemuxer]", ignoreCase = true) ||
                trimmed.startsWith("[ffmpeg]", ignoreCase = true) -> {
                return ParsedProgress(
                    percent = 95f,
                    stageText = if (isAudioMp3) "Converting to MP3…" else "Merging video & audio…",
                    speedText = ""
                )
            }
            trimmed.contains("Extracting URL:", ignoreCase = true) ||
                trimmed.contains("Downloading webpage", ignoreCase = true) ||
                trimmed.contains("Downloading tv client", ignoreCase = true) -> {
                return ParsedProgress(stageText = "Fetching stream…")
            }
        }

        // aria2c telemetry line
        aria2cRegex.find(trimmed)?.let { match ->
            val dlVal = match.groupValues[1].toDoubleOrNull() ?: 0.0
            val dlUnit = match.groupValues[2]
            val totalVal = match.groupValues[3].toDoubleOrNull() ?: 0.0
            val totalUnit = match.groupValues[4]
            val pct = match.groupValues[5].toFloatOrNull()
            val rawSpeed = match.groupValues[6].takeIf { it.isNotBlank() }
            val rawEta = match.groupValues[7].takeIf { it.isNotBlank() }

            val totalBytes = toBytes(totalVal, totalUnit)
            val downloadedBytes = toBytes(dlVal, dlUnit)
            val speedFormatted = rawSpeed?.let { normalizeSpeed("$it/s") }
            val etaSec = parseAriaEta(rawEta)

            return ParsedProgress(
                percent = pct,
                downloadedBytes = downloadedBytes,
                totalBytes = totalBytes,
                speedText = speedFormatted,
                etaSeconds = etaSec,
                stageText = "Downloading…"
            )
        }

        // Standard yt-dlp progress line
        ytDlpProgressRegex.find(trimmed)?.let { match ->
            val pct = match.groupValues[1].toFloatOrNull()
            val totalVal = match.groupValues[2].toDoubleOrNull() ?: 0.0
            val totalUnit = match.groupValues[3]
            val rawSpeed = match.groupValues[4].takeIf { it.isNotBlank() }
            val rawEta = match.groupValues[5].takeIf { it.isNotBlank() }

            val totalBytes = toBytes(totalVal, totalUnit)
            val dlBytes = if (pct != null && totalBytes > 0L) {
                (totalBytes * (pct / 100f)).toLong()
            } else null

            return ParsedProgress(
                percent = pct,
                downloadedBytes = dlBytes,
                totalBytes = totalBytes,
                speedText = rawSpeed?.let { normalizeSpeed(it) },
                etaSeconds = parseColonEta(rawEta),
                stageText = "Downloading…"
            )
        }

        ytDlpFallbackPercentRegex.find(trimmed)?.let { match ->
            val pct = match.groupValues[1].toFloatOrNull()
            return ParsedProgress(percent = pct, stageText = "Downloading…")
        }

        return null
    }

    private fun toBytes(value: Double, unit: String): Long {
        val factor = when (unit.uppercase(Locale.US)) {
            "B" -> 1.0
            "KB" -> 1_000.0
            "KIB" -> 1_024.0
            "MB" -> 1_000_000.0
            "MIB" -> 1_048_576.0
            "GB" -> 1_000_000_000.0
            "GIB" -> 1_073_741_824.0
            else -> 1_048_576.0
        }
        return (value * factor).toLong()
    }

    private fun normalizeSpeed(raw: String): String {
        return raw
            .replace("KiB/s", "KB/s", ignoreCase = true)
            .replace("MiB/s", "MB/s", ignoreCase = true)
            .replace("GiB/s", "GB/s", ignoreCase = true)
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun parseColonEta(eta: String?): Long? {
        if (eta.isNullOrBlank()) return null
        val parts = eta.split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun parseAriaEta(eta: String?): Long? {
        if (eta.isNullOrBlank()) return null
        var total = 0L
        Regex("([0-9]+)([hms])").findAll(eta.lowercase(Locale.US)).forEach { m ->
            val v = m.groupValues[1].toLongOrNull() ?: 0L
            when (m.groupValues[2]) {
                "h" -> total += v * 3600
                "m" -> total += v * 60
                "s" -> total += v
            }
        }
        return total.takeIf { it > 0L }
    }
}
