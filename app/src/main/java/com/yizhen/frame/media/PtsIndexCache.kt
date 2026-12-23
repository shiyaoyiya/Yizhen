package com.yizhen.frame.media

import android.content.Context
import com.yizhen.frame.model.VideoInfo
import com.yizhen.frame.util.PerfLog
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/** 精确 PTS 索引磁盘缓存：按 URI + 文件大小 + 时长 + 分辨率 + 轨道指纹命名，视频不变时再次打开直接秒进。 */
object PtsIndexCache {
    private const val MAGIC = 0x595A5054 // "YZPT"
    private const val VERSION = 1
    private const val MAX_FRAMES = 20_000_000

    private fun cacheFile(context: Context, info: VideoInfo): File? {
        val key = buildString {
            append(info.uri.toString()).append('|')
            append(info.fileSizeBytes).append('|')
            append(info.durationUs).append('|')
            append(info.encodedWidth).append('x').append(info.encodedHeight).append('|')
            append(info.trackMime).append('|')
            append(info.trackIndex)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        val dir = File(context.cacheDir, "pts_index")
        return File(dir, "$hex.bin")
    }

    fun load(context: Context, info: VideoInfo): LongArray? {
        return try {
            val file = cacheFile(context, info) ?: return null
            if (!file.exists()) return null
            val bytes = file.readBytes()
            if (bytes.size < 12) return null
            val buf = ByteBuffer.wrap(bytes)
            if (buf.int != MAGIC || buf.int != VERSION) return null
            val count = buf.int
            if (count <= 0 || count > MAX_FRAMES) return null
            if (bytes.size.toLong() != 12L + count.toLong() * 8L) return null
            val pts = LongArray(count)
            var prev = Long.MIN_VALUE
            for (i in 0 until count) {
                val v = buf.long
                if (v < 0) return null
                if (i > 0 && v <= prev) return null
                pts[i] = v
                prev = v
            }
            PerfLog.i("index cache hit count=$count")
            pts
        } catch (_: Throwable) {
            null
        }
    }

    fun save(context: Context, info: VideoInfo, pts: LongArray) {
        try {
            if (pts.isEmpty() || pts.size > MAX_FRAMES) return
            val file = cacheFile(context, info) ?: return
            file.parentFile?.mkdirs()
            val bytes = ByteBuffer.allocate(12 + pts.size * 8)
            bytes.putInt(MAGIC)
            bytes.putInt(VERSION)
            bytes.putInt(pts.size)
            for (v in pts) bytes.putLong(v)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(bytes.array())
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (_: Throwable) {
        }
    }
}