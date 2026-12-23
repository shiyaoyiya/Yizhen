package com.yizhen.frame.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** 把 JPEG 保存到系统相册 Pictures/一帧，重名自动追加 _2/_3，不覆盖。 */
object FrameSaver {
    const val ALBUM_DIR = "Pictures/一帧"

    data class Saved(val uri: Uri, val displayPath: String, val fileName: String)

    fun saveJpeg(context: Context, bytes: ByteArray, baseName: String): Saved {
        return if (Build.VERSION.SDK_INT >= 29) saveScoped(context, bytes, baseName) else saveLegacy(context, bytes, baseName)
    }

    private fun saveScoped(context: Context, bytes: ByteArray, baseName: String): Saved {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relDir = "$ALBUM_DIR/"
        var name = "$baseName.jpg"
        var n = 2
        while (nameExists(resolver, collection, relDir, name)) {
            name = "${baseName}_$n.jpg"
            n++
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, relDir)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("无法在相册中创建文件")
        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IOException("无法写入相册文件")
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
            throw t
        }
        return Saved(uri, "$ALBUM_DIR/$name", name)
    }

    private fun nameExists(
        resolver: android.content.ContentResolver, collection: Uri, relDir: String, name: String,
    ): Boolean {
        return try {
            resolver.query(
                collection,
                arrayOf(MediaStore.Images.Media._ID),
                "${MediaStore.Images.Media.DISPLAY_NAME}=? AND ${MediaStore.Images.Media.RELATIVE_PATH}=?",
                arrayOf(name, relDir),
                null,
            )?.use { it.moveToFirst() } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(context: Context, bytes: ByteArray, baseName: String): Saved {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "一帧")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建相册目录")
        var file = File(dir, "$baseName.jpg")
        var n = 2
        while (file.exists()) {
            file = File(dir, "${baseName}_$n.jpg")
            n++
        }
        FileOutputStream(file).use { it.write(bytes) }
        try {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
        } catch (_: Throwable) {
        }
        return Saved(Uri.fromFile(file), "$ALBUM_DIR/${file.name}", file.name)
    }

    fun delete(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.delete(uri, null, null) > 0
        } catch (_: Throwable) {
            false
        }
    }

    /** 直接从刚导出的 JPEG 字节采样解码缩略图，不再从相册回读一遍文件。 */
    fun decodeSampledBytes(bytes: ByteArray, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            if (longest <= 0) return null
            var sample = 1
            while (longest / (sample * 2) >= maxDim) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }

    /** 按需采样解码相册中的 JPEG，用于托盘缩略图 / 大图查看，避免整张 8K 位图进内存。 */
    fun decodeSampled(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            if (longest <= 0) return null
            var sample = 1
            while (longest / (sample * 2) >= maxDim) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (_: Throwable) {
            null
        }
    }
}