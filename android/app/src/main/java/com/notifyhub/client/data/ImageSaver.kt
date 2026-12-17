package com.notifyhub.client.data

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream

/** Saves a cached message image into the public Pictures/NotifyHub collection. */
object ImageSaver {
    /**
     * API 29+ uses scoped MediaStore relative paths. API 26-28 writes to the public Pictures
     * directory and asks MediaScanner to index it; the caller must hold WRITE_EXTERNAL_STORAGE
     * there. Runs best from a background dispatcher.
     */
    fun savePng(context: Context, sourcePath: String): Boolean {
        val bitmap = BitmapFactory.decodeFile(sourcePath) ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "notifyhub_${System.currentTimeMillis()}.png")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/NotifyHub",
                    )
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                val out = resolver.openOutputStream(uri) ?: return false
                out.use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            } else {
                @Suppress("DEPRECATION")
                val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                val dir = File(pictures, "NotifyHub")
                if (!dir.exists() && !dir.mkdirs()) return false
                val file = File(dir, "notifyhub_${System.currentTimeMillis()}.png")
                FileOutputStream(file).use { out ->
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                }
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(file.absolutePath),
                    arrayOf("image/png"),
                    null,
                )
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            bitmap.recycle()
        }
    }
}
