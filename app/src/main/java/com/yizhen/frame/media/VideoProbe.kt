package com.yizhen.frame.media

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.yizhen.frame.model.FrameTimeline
import com.yizhen.frame.model.VideoInfo
import com.yizhen.frame.util.FormatLabels
import com.yizhen.frame.util.PerfLog
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** 读取视频元信息并建立帧时间轴。进入页面只做快速元数据探测，精确 PTS 索引在后台扫描（不读样本负载）。 */
object VideoProbe {

    /**
     * 快速探测：只读容器/轨道元数据，不遍历样本、不读任何帧数据，选完视频即可立刻进入工作台。
     * 帧时间轴先用「时长 + 帧率」生成估算网格，由后台 buildPtsIndex 换成精确 PTS 数组。
     */
    fun probe(context: Context, uri: Uri): VideoInfo {
        val extractor = MediaExtractor()
        try {
            try {
                extractor.setVideoSource(context, uri)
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

            var durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val nominalFps = readFloat(format, MediaFormat.KEY_FRAME_RATE)
            val fps = if (nominalFps in 1f..1000f) nominalFps.toDouble() else 30.0

            if (durationUs <= 0) {
                durationUs = readDurationFromRetriever(context, uri)
            }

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

            // 估算时间轴：按 时长 / 帧率 均分；索引就绪后整体替换为精确 PTS
            val estCount = if (durationUs > 0) {
                ((durationUs * fps) / 1_000_000.0).roundToInt().coerceIn(1, 20_000_000)
            } else 1
            val estPts = LongArray(estCount) { i ->
                if (estCount <= 1) 0L else (i.toLong() * durationUs) / estCount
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

            PerfLog.i("probe quick ok: ${width}x$height ${mime} dur=${durationUs / 1000}ms estFrames=$estCount")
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
                durationUs = durationUs,
                bitrateBps = bitrate,
                hdrLabel = hdrLabel,
                isHdr = isHdr,
                colorTransfer = colorTransfer,
                timeline = FrameTimeline(estPts),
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

    private fun readDurationFromRetriever(context: Context, uri: Uri): Long {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setVideoSource(context, uri)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            ms * 1000L
        } catch (_: Throwable) {
            0L
        } finally {
            try {
                mmr.release()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 后台建立精确 PTS 索引：只调用 advance()/sampleTime 遍历样本表，不调用 readSampleData 读取帧负载。
     * MP4/MOV 的样本表在 moov 中，遍历只是内存下标跳转，几万帧通常只需几十毫秒。
     */
    fun buildPtsIndex(context: Context, info: VideoInfo): LongArray {
        val t0 = System.nanoTime()
        val extractor = MediaExtractor()
        try {
            extractor.setVideoSource(context, info.uri)
            extractor.selectTrack(info.trackIndex)
            val pts = ArrayList<Long>(4096)
            var guard = 0
            while (guard++ < 20_000_000) {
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
            val exact = timestamps.copyOf(k)
            PerfLog.i("index scan=${PerfLog.msSince(t0)}ms samples=${pts.size} frames=${exact.size}")
            return exact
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
        if (uri.scheme == "file") {
            val path = uri.path
            if (!path.isNullOrEmpty()) {
                val f = File(path)
                name = f.name
                if (f.exists()) size = f.length()
            }
            return name to size
        }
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