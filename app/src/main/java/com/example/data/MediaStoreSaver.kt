package com.example.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException

data class SavedMediaResult(
    val uri: Uri,
    val sizeBytes: Long,
    val mimeType: String,
    val ext: String
)

object MediaStoreSaver {
    private const val FOLDER_NAME = "SnapFetch"

    suspend fun saveToPublicStorage(
        context: Context,
        sourceFile: File,
        displayTitle: String,
        mediaType: MediaType,
        preferredExt: String
    ): SavedMediaResult = withContext(Dispatchers.IO) {
        val actualExt = sourceFile.extension.lowercase().ifBlank { preferredExt.lowercase() }
        val mimeType = resolveMimeType(mediaType, actualExt)
        val safeBase = FormatUtils.sanitizeFilename(displayTitle)
        val fileName = "$safeBase.$actualExt"

        val resolver = context.contentResolver
        val collection: Uri = if (mediaType == MediaType.VIDEO) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

        val relativePath = if (mediaType == MediaType.VIDEO) {
            "${Environment.DIRECTORY_MOVIES}/$FOLDER_NAME"
        } else {
            "${Environment.DIRECTORY_MUSIC}/$FOLDER_NAME"
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.TITLE, safeBase)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val targetUri = resolver.insert(collection, values)
            ?: throw IOException("Unable to create MediaStore entry for $fileName")

        try {
            resolver.openOutputStream(targetUri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            } ?: throw IOException("Unable to open output stream for $targetUri")

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(targetUri, doneValues, null, null)

            SavedMediaResult(
                uri = targetUri,
                sizeBytes = sourceFile.length(),
                mimeType = mimeType,
                ext = actualExt
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(targetUri, null, null) }
            throw t
        }
    }

    suspend fun deleteFromDevice(context: Context, uriString: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val uri = Uri.parse(uriString)
            context.contentResolver.delete(uri, null, null) > 0
        }.getOrDefault(false)
    }

    fun resolveMimeType(mediaType: MediaType, ext: String): String {
        return when (mediaType) {
            MediaType.VIDEO -> when (ext.lowercase()) {
                "webm" -> "video/webm"
                "mkv" -> "video/x-matroska"
                "mov" -> "video/quicktime"
                else -> "video/mp4"
            }
            MediaType.AUDIO -> when (ext.lowercase()) {
                "mp3" -> "audio/mpeg"
                "m4a", "mp4" -> "audio/mp4"
                "opus" -> "audio/opus"
                "ogg" -> "audio/ogg"
                "webm" -> "audio/webm"
                "flac" -> "audio/flac"
                else -> "audio/mpeg"
            }
        }
    }
}
