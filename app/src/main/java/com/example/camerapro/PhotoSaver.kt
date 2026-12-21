package com.example.camerapro

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Сохранение готовых JPEG в галерею: Pictures/CameraPro. */
object PhotoSaver {

    private const val ALBUM = "CameraPro"

    /** Возвращает Uri сохранённого файла или null, если сохранить не удалось. */
    fun saveJpeg(context: Context, jpeg: ByteArray): Uri? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val name = "IMG_$stamp.jpg"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveWithMediaStore(context, jpeg, name)
            } else {
                saveToPicturesDir(context, jpeg, name)
            }
        } catch (e: Exception) {
            null
        }
    }

    // Android 10 и выше: через MediaStore, разрешение на память не нужно
    private fun saveWithMediaStore(context: Context, jpeg: ByteArray, name: String): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + ALBUM)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            val stream = resolver.openOutputStream(uri) ?: throw IllegalStateException("Нет потока записи")
            stream.use { it.write(jpeg) }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    // Android 9 и ниже: обычный файл в Pictures/CameraPro (нужно разрешение на запись в память)
    @Suppress("DEPRECATION")
    private fun saveToPicturesDir(context: Context, jpeg: ByteArray, name: String): Uri? {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), ALBUM)
        if (!dir.exists() && !dir.mkdirs()) return null
        val file = File(dir, name)
        file.outputStream().use { it.write(jpeg) }
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
        return Uri.fromFile(file)
    }
}
