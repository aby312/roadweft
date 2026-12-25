package com.tony.roadsurvey

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Copies a finished survey session folder into public Download/RoadSurvey/<session>/
 * via MediaStore.Downloads (zero extra storage permissions on Android 10-15).
 */
object SessionExporter {

    data class ExportResult(
        val filesCopied: Int,
        val totalBytes: Long,
        val relativeDest: String
    )

    fun exportToDownloads(context: Context, sessionDir: File): ExportResult {
        val resolver = context.contentResolver
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/RoadSurvey/${sessionDir.name}"
        var count = 0
        var bytes = 0L

        val files = sessionDir.listFiles()?.sortedBy { it.name } ?: emptyList()
        for (file in files) {
            if (!file.isFile || file.length() == 0L) continue
            val mime = when {
                file.name.endsWith(".mp4") -> "video/mp4"
                file.name.endsWith(".csv") -> "text/csv"
                file.name.endsWith(".json") -> "application/json"
                else -> "application/octet-stream"
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: continue
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { input ->
                        bytes += input.copyTo(out, bufferSize = 256 * 1024)
                    }
                }
                val done = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                count++
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            }
        }
        return ExportResult(count, bytes, relPath)
    }
}
