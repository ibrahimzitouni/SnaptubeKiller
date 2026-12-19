package com.example.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

class StreamExpiredException(val httpCode: Int, message: String) : IOException(message)

private class RangeNotSupportedException(message: String) : IOException(message)

data class ChunkProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val bytesPerSecond: Double,
    val etaSeconds: Long?
)

object FastChunkDownloader {
    private const val CHUNK_SIZE = 2L * 1024L * 1024L // 2 MB anti-throttle chunk size
    private const val BUFFER_SIZE = 32 * 1024 // 32 KB read loop for fast pause/cancel response
    private const val MAX_CHUNK_RETRIES = 4
    private const val PROGRESS_EMIT_INTERVAL_MS = 200L

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class ChunkResumeState(
        val totalBytes: Long,
        val chunkSize: Long,
        val completedChunks: List<Int>
    )

    private data class ChunkRange(val index: Int, val start: Long, val end: Long)

    suspend fun download(
        url: String,
        targetFile: File,
        stateDir: File,
        streamTag: String,
        knownSizeBytes: Long,
        maxConnections: Int,
        onProgress: (ChunkProgress) -> Unit
    ): File = withContext(Dispatchers.IO) {
        if (!stateDir.exists()) stateDir.mkdirs()
        targetFile.parentFile?.mkdirs()

        val stateFile = File(stateDir, "chunks_$streamTag.json")
        val clampedConnections = maxConnections.coerceIn(1, 12)

        // Step 1: Probe exact file size and Range support
        val probeResult = if (knownSizeBytes > 0L) {
            ProbeResult(totalBytes = knownSizeBytes, supportsRange = true)
        } else {
            probeRemoteFile(url)
        }

        val totalBytes = probeResult.totalBytes
        if (!probeResult.supportsRange || totalBytes <= 0L || totalBytes <= CHUNK_SIZE) {
            return@withContext downloadSingleStream(
                url = url,
                targetFile = targetFile,
                stateFile = stateFile,
                expectedTotalBytes = totalBytes,
                onProgress = onProgress
            )
        }

        // Step 2: Load prior resume state if matching totalBytes and chunkSize
        val totalChunks = ((totalBytes + CHUNK_SIZE - 1L) / CHUNK_SIZE).toInt()
        val completedSet = ConcurrentHashMap.newKeySet<Int>()

        if (stateFile.exists() && targetFile.exists()) {
            runCatching {
                val saved = json.decodeFromString<ChunkResumeState>(stateFile.readText())
                if (saved.totalBytes == totalBytes && saved.chunkSize == CHUNK_SIZE) {
                    saved.completedChunks
                        .filter { it in 0 until totalChunks }
                        .forEach { completedSet.add(it) }
                }
            }
        }

        val stateWriteMutex = Mutex()
        val downloadedAtomic = AtomicLong(
            completedSet.sumOf { idx ->
                val start = idx * CHUNK_SIZE
                val end = min(totalBytes - 1L, start + CHUNK_SIZE - 1L)
                (end - start) + 1L
            }
        )

        // Telemetry smoothing state
        val progressLock = Any()
        var lastEmitTimeMs = System.currentTimeMillis()
        var lastEmitBytes = downloadedAtomic.get()
        var smoothedSpeed = 0.0

        fun emitTelemetry(force: Boolean = false) {
            val now = System.currentTimeMillis()
            synchronized(progressLock) {
                val elapsedMs = now - lastEmitTimeMs
                if (!force && elapsedMs < PROGRESS_EMIT_INTERVAL_MS) return
                val currentBytes = downloadedAtomic.get().coerceAtMost(totalBytes)
                val deltaBytes = (currentBytes - lastEmitBytes).coerceAtLeast(0L)
                if (elapsedMs > 0L) {
                    val instantSpeed = (deltaBytes * 1000.0) / elapsedMs.toDouble()
                    smoothedSpeed = if (smoothedSpeed <= 0.0) {
                        instantSpeed
                    } else {
                        (smoothedSpeed * 0.65) + (instantSpeed * 0.35)
                    }
                }
                lastEmitTimeMs = now
                lastEmitBytes = currentBytes
                val remaining = (totalBytes - currentBytes).coerceAtLeast(0L)
                val eta = if (smoothedSpeed > 1024.0) (remaining / smoothedSpeed).toLong() else null
                onProgress(
                    ChunkProgress(
                        downloadedBytes = currentBytes,
                        totalBytes = totalBytes,
                        bytesPerSecond = smoothedSpeed,
                        etaSeconds = eta
                    )
                )
            }
        }

        suspend fun persistState() {
            stateWriteMutex.withLock {
                runCatching {
                    val snapshot = ChunkResumeState(
                        totalBytes = totalBytes,
                        chunkSize = CHUNK_SIZE,
                        completedChunks = completedSet.toList().sorted()
                    )
                    stateFile.writeText(json.encodeToString(snapshot))
                }
            }
        }

        // Emit initial resume position immediately
        emitTelemetry(force = true)

        val pendingChunks = (0 until totalChunks)
            .filterNot { it in completedSet }
            .map { idx ->
                val start = idx * CHUNK_SIZE
                val end = min(totalBytes - 1L, start + CHUNK_SIZE - 1L)
                ChunkRange(index = idx, start = start, end = end)
            }

        if (pendingChunks.isEmpty()) {
            stateFile.delete()
            return@withContext targetFile
        }

        try {
            RandomAccessFile(targetFile, "rw").use { raf ->
                if (raf.length() < totalBytes) {
                    raf.setLength(totalBytes)
                }
                val channel: FileChannel = raf.channel
                val queue = Channel<ChunkRange>(Channel.UNLIMITED)
                pendingChunks.forEach { queue.trySend(it) }
                queue.close()

                val workersCount = min(clampedConnections, pendingChunks.size)
                coroutineScope {
                    repeat(workersCount) {
                        launch(Dispatchers.IO) {
                            val byteArray = ByteArray(BUFFER_SIZE)
                            for (chunk in queue) {
                                currentCoroutineContext().ensureActive()
                                val chunkBytes = downloadChunkWithRetry(
                                    url = url,
                                    chunk = chunk,
                                    fileChannel = channel,
                                    buffer = byteArray,
                                    onBytesWritten = { delta ->
                                        downloadedAtomic.addAndGet(delta)
                                        emitTelemetry(force = false)
                                    },
                                    onRetryRollback = { writtenBeforeFailure ->
                                        if (writtenBeforeFailure > 0L) {
                                            downloadedAtomic.addAndGet(-writtenBeforeFailure)
                                        }
                                    }
                                )
                                completedSet.add(chunk.index)
                                persistState()
                                if (chunkBytes <= 0L) {
                                    throw IOException("Empty chunk received for index ${chunk.index}")
                                }
                            }
                        }
                    }
                }
                channel.force(false)
            }
        } catch (_: RangeNotSupportedException) {
            stateFile.delete()
            return@withContext downloadSingleStream(
                url = url,
                targetFile = targetFile,
                stateFile = stateFile,
                expectedTotalBytes = totalBytes,
                onProgress = onProgress
            )
        }

        emitTelemetry(force = true)
        stateFile.delete()
        targetFile
    }

    private suspend fun downloadChunkWithRetry(
        url: String,
        chunk: ChunkRange,
        fileChannel: FileChannel,
        buffer: ByteArray,
        onBytesWritten: (Long) -> Unit,
        onRetryRollback: (Long) -> Unit
    ): Long {
        val backoffMs = longArrayOf(300L, 800L, 1500L, 2500L)
        var lastError: Throwable? = null

        for (attempt in 0..MAX_CHUNK_RETRIES) {
            currentCoroutineContext().ensureActive()
            var writtenThisAttempt = 0L
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", NativeOkHttpClient.USER_AGENT)
                    .header("Range", "bytes=${chunk.start}-${chunk.end}")
                    .build()

                NativeOkHttpClient.client.newCall(request).execute().use { response ->
                    val code = response.code
                    if (code == 403 || code == 410) {
                        throw StreamExpiredException(code, "Stream URL expired (HTTP $code)")
                    }
                    if (code == 200) {
                        throw RangeNotSupportedException("Server ignored Range request (HTTP 200)")
                    }
                    if (code != 206) {
                        throw IOException("Chunk ${chunk.index} failed with HTTP $code")
                    }
                    val body = response.body ?: throw IOException("Empty response body")
                    val input = body.byteStream()
                    var position = chunk.start
                    val expectedEnd = chunk.end + 1L

                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break

                        val remainingAllowed = (expectedEnd - position).coerceAtLeast(0L)
                        val bytesToWrite = min(read.toLong(), remainingAllowed).toInt()
                        if (bytesToWrite <= 0) break

                        val bb = ByteBuffer.wrap(buffer, 0, bytesToWrite)
                        var localPos = position
                        while (bb.hasRemaining()) {
                            localPos += fileChannel.write(bb, localPos)
                        }
                        position = localPos
                        writtenThisAttempt += bytesToWrite
                        onBytesWritten(bytesToWrite.toLong())
                    }

                    val expectedSize = (chunk.end - chunk.start) + 1L
                    if (writtenThisAttempt < expectedSize) {
                        throw IOException("Short read on chunk ${chunk.index}: $writtenThisAttempt/$expectedSize")
                    }
                    return writtenThisAttempt
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (se: StreamExpiredException) {
                throw se
            } catch (re: RangeNotSupportedException) {
                throw re
            } catch (t: Throwable) {
                onRetryRollback(writtenThisAttempt)
                lastError = t
                if (attempt < MAX_CHUNK_RETRIES) {
                    delay(backoffMs[min(attempt, backoffMs.lastIndex)])
                }
            }
        }
        throw (lastError ?: IOException("Chunk ${chunk.index} failed after retries"))
    }

    private suspend fun downloadSingleStream(
        url: String,
        targetFile: File,
        stateFile: File,
        expectedTotalBytes: Long,
        onProgress: (ChunkProgress) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", NativeOkHttpClient.USER_AGENT)
            .build()

        NativeOkHttpClient.client.newCall(request).execute().use { response ->
            val code = response.code
            if (code == 403 || code == 410) {
                throw StreamExpiredException(code, "Stream URL expired (HTTP $code)")
            }
            if (!response.isSuccessful) {
                throw IOException("Download failed with HTTP $code")
            }
            val body = response.body ?: throw IOException("Empty response body")
            val total = max(body.contentLength(), expectedTotalBytes)
            val buffer = ByteArray(BUFFER_SIZE)
            var downloaded = 0L
            var lastEmitMs = System.currentTimeMillis()
            var lastEmitBytes = 0L
            var smoothedSpeed = 0.0

            targetFile.outputStream().use { out ->
                body.byteStream().use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        val elapsed = now - lastEmitMs
                        if (elapsed >= PROGRESS_EMIT_INTERVAL_MS) {
                            val instantSpeed = ((downloaded - lastEmitBytes) * 1000.0) / elapsed
                            smoothedSpeed = if (smoothedSpeed <= 0.0) instantSpeed else smoothedSpeed * 0.65 + instantSpeed * 0.35
                            val remaining = (total - downloaded).coerceAtLeast(0L)
                            val eta = if (total > 0L && smoothedSpeed > 1024.0) (remaining / smoothedSpeed).toLong() else null
                            onProgress(ChunkProgress(downloaded, total, smoothedSpeed, eta))
                            lastEmitMs = now
                            lastEmitBytes = downloaded
                        }
                    }
                }
            }
            onProgress(ChunkProgress(downloaded, max(total, downloaded), smoothedSpeed, 0L))
        }
        stateFile.delete()
        targetFile
    }

    private data class ProbeResult(val totalBytes: Long, val supportsRange: Boolean)

    private fun probeRemoteFile(url: String): ProbeResult {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", NativeOkHttpClient.USER_AGENT)
            .header("Range", "bytes=0-0")
            .build()

        return runCatching {
            NativeOkHttpClient.client.newCall(request).execute().use { response ->
                val code = response.code
                if (code == 403 || code == 410) {
                    throw StreamExpiredException(code, "Stream URL expired (HTTP $code)")
                }
                if (code == 206) {
                    val rangeHeader = response.header("Content-Range")
                    val total = rangeHeader?.substringAfter("/")?.toLongOrNull() ?: 0L
                    ProbeResult(totalBytes = total, supportsRange = total > 0L)
                } else {
                    val len = response.header("Content-Length")?.toLongOrNull() ?: 0L
                    ProbeResult(totalBytes = len, supportsRange = false)
                }
            }
        }.getOrElse { err ->
            if (err is StreamExpiredException) throw err
            ProbeResult(totalBytes = 0L, supportsRange = false)
        }
    }
}
