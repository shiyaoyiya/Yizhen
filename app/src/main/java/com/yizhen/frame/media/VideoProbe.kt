package com.yizhen.frame.media

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.yizhen.frame.model.VideoInfo
import com.yizhen.frame.util.FormatLabels
import java.io.IOException
import java.nio.ByteBuffer

/** 读取视频元信息并遍历样本 PTS 建立帧索引。全部为本地只读操作，不联网。 */
object VideoProbe {

    fun probe(context: Context, uri: Uri): VideoInfo {
        val extractor = MediaExtractor()
        try {
            try {
                extractor.setDataSource(context, uri, null)
            } catch (t: Throwable) {
                throw IOException("不支持的文件格式或无法读取该视频（${t.message ?: t.javaClass.simpleName}）")
            }
            var videoTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrack < 0) {
                    videoTrack = i
                    format = f
                    break
                }
            }
            if (videoTrack < 0 || format == null) throw IOException("文件中没有可识别的视频轨道")

            val mime = format.getString(MediaFormat.KEY_MIME) ?: "video/unknown"
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            if (width <= 0 || height <= 0) throw IOException("视频尺寸信息异常（${width}×${height}）")

            val rawRotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
            val rotation = normalizeRotation(rawRotation)
            val rotated = rotation == 90 || rotation == 270
            val displayW = if (rotated) height else width
            val displayH = if (rotated) width else height

            val formatDurationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val nominalFps = readFloat(format, MediaFormat.KEY_FRAME_RATE)

            val colorTransfer = try {
                if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
            } catch (_: Throwable) {
                0
            }
            val isHdr = colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 || colorTransfer == MediaFormat.COLOR_TRANSFER_HLG
            val hdrLabel = when (colorTransfer) {
                MediaFormat.COLOR_TRANSFER_ST2084 -> "HDR10"
                MediaFormat.COLOR_TRANSFER_HLG -> "HLG"
                else -> "SDR"
            }

            // 遍历视频轨道全部样本，收集 PTS（解码顺序 -> 按呈现时间排序去重）
            extractor.selectTrack(videoTrack)
            val pts = ArrayList<Long>(4096)
            var buffer = ByteBuffer.allocateDirect(1 shl 20)
            var guard = 0
            while (guard++ < 20_000_000) {
                val sampleSize = extractor.sampleSize
                if (sampleSize < 0) break
                if (sampleSize > buffer.capacity()) {
                    buffer = ByteBuffer.allocateDirect(sampleSize.coerceAtMost(64L * 1024 * 1024).toInt())
                }
                buffer.clear()
                val read = extractor.readSampleData(buffer, 0)
                if (read < 0) break
                val t = extractor.sampleTime
                if (t >= 0) pts.add(t)
                if (!extractor.advance()) break
            }
            if (pts.isEmpty()) throw IOException("未能读取到任何视频帧")

            pts.sort()
            val timestamps = LongArray(pts.size)
            var k = 0
            var last = Long.MIN_VALUE
            for (t in pts) {
                if (t != last) {
                    timestamps[k++] = t
                    last = t
                }
            }
            val framePts = timestamps.copyOf(k)
            val frameCount = framePts.size
            val first = framePts.first()
            val lastT = framePts.last()
            var fps = if (frameCount >= 2 && lastT > first) (frameCount - 1) * 1_000_000.0 / (lastT - first) else nominalFps.toDouble()
            if (fps <= 0.0 || fps > 1000.0) fps = if (nominalFps > 0f) nominalFps.toDouble() else 30.0

            val durationUs = if (formatDurationUs > 0) formatDurationUs else {
                if (frameCount >= 2) lastT + ((lastT - first) / (frameCount - 1)).coerceAtLeast(1000L) else 0L
            }

            val (name, size) = queryNameAndSize(context, uri)
            var bitrate = try {
                if (format.containsKey(MediaFormat.KEY_BIT_RATE)) format.getInteger(MediaFormat.KEY_BIT_RATE).toLong() else 0L
            } catch (_: Throwable) {
                0L
            }
            if (bitrate <= 0 && size > 0 && durationUs > 0) {
                bitrate = (size * 8_000_000L) / durationUs
            }

            return VideoInfo(
                uri = uri,
                displayName = name,
                containerLabel = FormatLabels.containerLabel(name, mime),
                trackMime = mime,
                codecLabel = FormatLabels.codecLabel(mime),
                encodedWidth = width,
                encodedHeight = height,
                rotationDegrees = rotation,
                displayWidth = displayW,
                displayHeight = displayH,
                fps = fps,
                nominalFps = nominalFps,
                frameCount = frameCount,
                durationUs = durationUs,
                bitrateBps = bitrate,
                hdrLabel = hdrLabel,
                isHdr = isHdr,
                colorTransfer = colorTransfer,
                framePtsUs = framePts,
                fileSizeBytes = size,
                trackIndex = videoTrack,
            )
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun normalizeRotation(r: Int): Int {
        val m = ((r % 360) + 360) % 360
        return when (m) {
            in 45..134 -> 90
            in 135..224 -> 180
            in 225..314 -> 270
            else -> 0
        }
    }

    private fun readFloat(format: MediaFormat, key: String): Float {
        if (!format.containsKey(key)) return 0f
        return try {
            format.getFloat(key)
        } catch (_: Throwable) {
            try {
                format.getInteger(key).toFloat()
            } catch (_: Throwable) {
                0f
            }
        }
    }

    private fun queryNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "视频"
        var size = -1L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni) ?: name
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Throwable) {
        }
        // Photo Picker 的 URI 只暴露 "<媒体id>.mp4" 这类占位名，回查 MediaStore 取真实文件名
        val base = name.substringBeforeLast('.')
        if (base.toLongOrNull() != null) {
            val mediaId = Regex("(\\d+)(?:\\.[A-Za-z0-9]+)?$").find(uri.toString())?.groupValues?.get(1)?.toLongOrNull()
            if (mediaId != null) {
                try {
                    context.contentResolver.query(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        arrayOf(MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE),
                        "${MediaStore.Video.Media._ID}=?",
                        arrayOf(mediaId.toString()),
                        null,
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            val realName = c.getString(0)
                            if (!realName.isNullOrBlank()) name = realName
                            if (!c.isNull(1) && c.getLong(1) > 0) size = c.getLong(1)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
        return name to size
    }
}