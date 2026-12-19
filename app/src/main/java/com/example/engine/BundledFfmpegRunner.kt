package com.example.engine

import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object BundledFfmpegRunner {
    private const val TAG = "BundledFfmpegRunner"
    private val runningProcesses = ConcurrentHashMap<String, Process>()

    fun cancel(jobId: String) {
        runningProcesses.remove(jobId)?.destroyForcibly()
    }

    suspend fun muxCopyToMp4(
        context: Context,
        jobId: String,
        videoFile: File,
        audioFile: File,
        outputFile: File
    ): Result<File> = withContext(Dispatchers.IO) {
        if (outputFile.exists()) outputFile.delete()
        val args = listOf(
            "-y",
            "-i", videoFile.absolutePath,
            "-i", audioFile.absolutePath,
            "-c", "copy",
            "-movflags", "+faststart",
            outputFile.absolutePath
        )
        runFfmpeg(context, jobId, args, outputFile)
    }

    suspend fun convertAudioToMp3(
        context: Context,
        jobId: String,
        inputAudioFile: File,
        outputMp3File: File,
        bitrateKbps: Int
    ): Result<File> = withContext(Dispatchers.IO) {
        if (outputMp3File.exists()) outputMp3File.delete()
        val clampedBitrate = bitrateKbps.coerceIn(64, 320)
        val args = listOf(
            "-y",
            "-i", inputAudioFile.absolutePath,
            "-vn",
            "-c:a", "libmp3lame",
            "-b:a", "${clampedBitrate}k",
            outputMp3File.absolutePath
        )
        runFfmpeg(context, jobId, args, outputMp3File)
    }

    private suspend fun runFfmpeg(
        context: Context,
        jobId: String,
        args: List<String>,
        expectedOutput: File
    ): Result<File> {
        return try {
            val appContext = context.applicationContext
            val initState = YtDlpInitializer.ensureInitialized(appContext)
            if (initState is EngineInitState.Failed) {
                return Result.failure(IllegalStateException(initState.message))
            }
            if (initState is EngineInitState.Ready && !initState.ffmpegReady) {
                FFmpeg.getInstance().init(appContext)
            }

            val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
            val ffmpegBin = File(nativeDir, "libffmpeg.so")
            if (!ffmpegBin.exists()) {
                return Result.failure(IllegalStateException("libffmpeg.so not found in nativeLibraryDir"))
            }

            val packagesDir = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
            val libDirs = listOf(
                File(packagesDir, "ffmpeg/usr/lib"),
                File(packagesDir, "python/usr/lib"),
                File(packagesDir, "aria2c/usr/lib"),
                nativeDir
            )
            val command = buildList {
                add(ffmpegBin.absolutePath)
                addAll(args)
            }

            val pb = ProcessBuilder(command).apply {
                redirectErrorStream(true)
                val env = environment()
                val existingLd = env["LD_LIBRARY_PATH"].orEmpty()
                val ldPaths = buildList {
                    libDirs.forEach { dir ->
                        if (dir.exists()) add(dir.absolutePath)
                    }
                    if (existingLd.isNotBlank()) add(existingLd)
                }.joinToString(":")
                env["LD_LIBRARY_PATH"] = ldPaths
            }

            val process = pb.start()
            runningProcesses[jobId] = process
            val outputLog = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            runningProcesses.remove(jobId)

            if (exitCode == 0 && expectedOutput.exists() && expectedOutput.length() > 0L) {
                Result.success(expectedOutput)
            } else {
                Log.w(TAG, "ffmpeg exited $exitCode: ${outputLog.takeLast(500)}")
                Result.failure(IllegalStateException("FFmpeg failed (exit $exitCode)"))
            }
        } catch (t: Throwable) {
            runningProcesses.remove(jobId)
            Log.w(TAG, "FFmpeg execution error", t)
            Result.failure(t)
        }
    }
}
