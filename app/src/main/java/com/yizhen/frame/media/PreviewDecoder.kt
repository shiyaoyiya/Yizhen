package com.yizhen.frame.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 预览/胶片缩略图解码器：基于 MediaMetadataRetriever 的小尺寸取帧，
 * 与最终保存的 MediaCodec 通路相互独立，同一实例内串行调用。
 * exact=false 时用 OPTION_CLOSEST_SYNC 取最近关键帧（仅用于第 0 帧这类确定是同步帧的场景，避免多余解码）。
 */
class PreviewDecoder(context: Context, private val uri: Uri) {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private var retriever: MediaMetadataRetriever? = null
    private var released = false

    private fun ensureRetriever(): MediaMetadataRetriever {
        retriever?.let { return it }
        val r = MediaMetadataRetriever()
        r.setVideoSource(appContext, uri)
        retriever = r
        return r
    }

    suspend fun frameAt(ptsUs: Long, boxW: Int, boxH: Int, exact: Boolean = true): Bitmap? = mutex.withLock {
        if (released) return@withLock null
        withContext(Dispatchers.IO) {
            try {
                val r = ensureRetriever()
                val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                if (Build.VERSION.SDK_INT >= 27) {
                    r.getScaledFrameAtTime(ptsUs, option, boxW.coerceAtLeast(1), boxH.coerceAtLeast(1))
                } else {
                    val full = r.getFrameAtTime(ptsUs, option) ?: return@withContext null
                    val scale = minOf(boxW.toFloat() / full.width, boxH.toFloat() / full.height).coerceAtMost(1f)
                    if (scale < 1f) {
                        val scaled = Bitmap.createScaledBitmap(full, (full.width * scale).toInt().coerceAtLeast(1), (full.height * scale).toInt().coerceAtLeast(1), true)
                        if (scaled !== full) full.recycle()
                        scaled
                    } else full
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    suspend fun release() {
        mutex.withLock {
            if (!released) {
                released = true
                withContext(Dispatchers.IO) {
                    try {
                        retriever?.release()
                    } catch (_: Throwable) {
                    }
                    retriever = null
                }
            }
        }
    }
}