package com.yizhen.frame.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.yizhen.frame.model.FrameSpec
import com.yizhen.frame.model.OutputSizes
import com.yizhen.frame.model.VideoInfo
import com.yizhen.frame.util.PerfLog
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** 解码器输出的 YUV 颜色参数。用于把视频的有限/全范围、BT.601/709/2020 正确换算成 JPEG 的 BT.601 全范围。 */
internal data class YuvColorInfo(
    val fullRange: Boolean,
    /** 0 = BT.601, 1 = BT.709, 2 = BT.2020 */
    val standard: Int,
    val rawRange: Int,
    val rawStandard: Int,
) {
    companion object {
        fun from(output: MediaFormat?, input: MediaFormat?, width: Int, height: Int): YuvColorInfo {
            fun intOf(key: String): Int {
                try {
                    if (output != null && output.containsKey(key)) {
                        val v = output.getInteger(key)
                        if (v != 0) return v
                    }
                } catch (_: Throwable) {
                }
                try {
                    if (input != null && input.containsKey(key)) return input.getInteger(key)
                } catch (_: Throwable) {
                }
                return 0
            }
            val range = intOf(MediaFormat.KEY_COLOR_RANGE)
            // 1 = 全范围；2 = 视频有限范围。未标注时按绝大多数相机/下载视频的有限范围处理。
            val full = range == MediaFormat.COLOR_RANGE_FULL
            val rawStd = intOf(MediaFormat.KEY_COLOR_STANDARD)
            val std = when (rawStd) {
                MediaFormat.COLOR_STANDARD_BT709 -> 1
                MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> 0
                MediaFormat.COLOR_STANDARD_BT2020 -> 2
                // 片源未写 colr/颜色元数据时，系统取帧按 BT.601 解释；这里保持一致，
                // 避免把本就是 BT.601 的片源按 BT.709 换算导致颜色发闷（如纯绿变暗绿）。
                else -> 0
            }
            return YuvColorInfo(full, std, range, rawStd)
        }
    }
}

class FrameExtractionException(message: String) : Exception(message)

/**
 * 帧导出：输出按显示方向旋转好的 JPEG 字节。
 *
 * 主通路：MediaExtractor + MediaCodec 硬件解码到 ImageReader Surface，
 * 从目标帧之前的同步帧起解码并丢弃到目标 PTS 的那一帧（帧精确）。
 * - 普通尺寸走 RGBA_8888 Surface（Bitmap 直接压缩 JPEG）
 * - 超大尺寸（像素数 > 16M，如 5K/8K）优先走 YUV_420_888 Surface（NV21 -> YuvImage 直接压缩 JPEG，
 *   绕开全尺寸 ARGB 位图，8K 峰值内存约 100MB 而非 264MB+）
 * - HDR（PQ/HLG）时在 API 31+ 向解码器请求 SDR 输出完成色调映射
 * 兜底通路：MediaMetadataRetriever.getFrameAtTime(OPTION_CLOSEST)。
 */
object FrameExporter {

    data class JpegResult(val bytes: ByteArray, val width: Int, val height: Int, val engine: String)

    fun exportJpeg(context: Context, info: VideoInfo, ptsUs: Long, spec: FrameSpec, quality: Int = 95): JpegResult {
        val out = OutputSizes.displaySize(info, spec)
        val errors = StringBuilder()
        // 1) 自研 MediaCodec 通路（帧精确、可控内存、HDR 请求解码器映射）
        // 解码器输出 Surface 只能按片源原始像素出图（不会替我们缩放），
        // 所以先按原始编码尺寸解码，再在需要 1080 档缩放时做高质量等比缩放。
        try {
            return decodeWithCodec(context, info, ptsUs, out.width, out.height, quality)
        } catch (t: Throwable) {
            errors.append("解码器通路失败: ").append(describe(t))
        }
        // 2) 系统 MediaMetadataRetriever 兜底
        try {
            return decodeWithRetriever(context, info, ptsUs, out.width, out.height, quality)
        } catch (t: Throwable) {
            errors.append("；系统取帧失败: ").append(describe(t))
        }
        throw FrameExtractionException("无法解码该帧（$errors）")
    }

    private fun describe(t: Throwable): String {
        val msg = t.message
        return if (msg.isNullOrBlank()) t.javaClass.simpleName else msg
    }

    private fun decodeWithCodec(
        context: Context, info: VideoInfo, targetPtsUs: Long,
        targetW: Int, targetH: Int, quality: Int,
    ): JpegResult {
        val decW = if (info.encodedWidth > 0) info.encodedWidth else info.displayWidth
        val decH = if (info.encodedHeight > 0) info.encodedHeight else info.displayHeight
        var lastError: Throwable? = null
        // 通路 A：Surface + RGBA_8888（走 HardwareBuffer → 软件位图，不碰 Image.planes）。
        // 部分机型对解码器输出的 ImageReader 缓冲（尤其 4K/8K）无法做 CPU 映射，
        // 或硬件位图转软件位图失败（返回 null），此时进入通路 B。
        try {
            val native = decodeOnce(context, info, targetPtsUs, decW, decH, quality, PixelFormat.RGBA_8888)
            val tScale = System.nanoTime()
            val result = fitToTarget(native, targetW, targetH, quality)
            PerfLog.i("export path=surfaceRGBA target=${targetW}x$targetH fit=${PerfLog.msSince(tScale)}ms")
            return result
        } catch (t: Throwable) {
            android.util.Log.w("YizhenExport", "surface RGBA failed: ${describe(t)}", t)
            PerfLog.i("export path=surfaceRGBA failed: ${describe(t)}")
            lastError = t
        }
        // 通路 B：MediaCodec 字节缓冲直出（不经 Surface/ImageReader），getOutputImage 拿 CPU 可读的 YUV 平面。
        try {
            val native = decodeBufferOnce(context, info, targetPtsUs, info.rotationDegrees, quality)
            val tScale = System.nanoTime()
            val result = fitToTarget(native, targetW, targetH, quality)
            PerfLog.i("export path=bufferYUV target=${targetW}x$targetH fit=${PerfLog.msSince(tScale)}ms")
            return result
        } catch (t: Throwable) {
            android.util.Log.w("YizhenExport", "buffer YUV failed: ${describe(t)}", t)
            lastError = t
        }
        throw lastError ?: IOException("没有可用的解码输出格式")
    }

    /** 字节缓冲模式解码：codec.configure(format, null, null, 0)，从输出 Image 的 YUV 平面转 NV21 再压 JPEG。 */
    private fun decodeBufferOnce(
        context: Context, info: VideoInfo, targetPtsUs: Long, rotation: Int, quality: Int,
    ): JpegResult {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var image: Image? = null
        var outIdxHeld = -1
        val tBufferStart = System.nanoTime()
        var tDecoded = 0L
        var tConverted = 0L
        try {
            extractor = MediaExtractor()
            extractor.setVideoSource(context, info.uri)
            extractor.selectTrack(info.trackIndex)
            val format = extractor.getTrackFormat(info.trackIndex)
            codec = MediaCodec.createDecoderByType(info.trackMime)
            try {
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            } catch (_: Throwable) {
            }
            codec.configure(format, null, null, 0)
            codec.start()
            extractor.seekTo(targetPtsUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val bufferInfo = MediaCodec.BufferInfo()
            val deadline = SystemClock.uptimeMillis() + 30_000
            var inputEos = false
            while (outIdxHeld < 0 && SystemClock.uptimeMillis() < deadline) {
                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)
                        if (buf != null) {
                            buf.clear()
                            val size = extractor.readSampleData(buf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                val pts = extractor.sampleTime
                                val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                codec.queueInputBuffer(inIdx, 0, size, pts, flags)
                                extractor.advance()
                            }
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                if (outIdx >= 0) {
                    val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val pts = bufferInfo.presentationTimeUs
                    if (!eos && pts >= targetPtsUs - 500L && outIdxHeld < 0) {
                        outIdxHeld = outIdx
                    } else {
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                    if (eos && outIdxHeld < 0) throw IOException("解码到流末尾仍未产出目标帧")
                }
            }
            if (outIdxHeld < 0) throw IOException("解码超时（30 秒）")
            val tImage = System.nanoTime()
            tDecoded = (tImage - tBufferStart) / 1_000_000L
            image = codec.getOutputImage(outIdxHeld)
            if (image == null) throw IOException("解码器未提供可读的 YUV 输出图像")
            val outFormat = try { codec.outputFormat } catch (_: Throwable) { null }
            val decW = if (info.encodedWidth > 0) info.encodedWidth else info.displayWidth
            val decH = if (info.encodedHeight > 0) info.encodedHeight else info.displayHeight
            val color = YuvColorInfo.from(outFormat, format, decW, decH)
            val result = yuvImageToJpeg(image, rotation, quality, color)
            tConverted = (System.nanoTime() - tImage) / 1_000_000L
            PerfLog.i("bufferStage decode+init=${tDecoded}ms convertJpeg=${tConverted}ms rot=$rotation std=${color.standard} full=${color.fullRange}")
            return result.copy(engine = if (info.isHdr) "硬件解码·缓冲·HDR直通" else "硬件解码·缓冲")
        } finally {
            try { image?.close() } catch (_: Throwable) {}
            if (outIdxHeld >= 0) {
                try { codec?.releaseOutputBuffer(outIdxHeld, false) } catch (_: Throwable) {}
            }
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    /** 把原始尺寸的 JPEG 等比缩放到目标尺寸（仅当两档尺寸不同才真正缩放）。 */
    private fun fitToTarget(src: JpegResult, targetW: Int, targetH: Int, quality: Int): JpegResult {
        if (src.width == targetW && src.height == targetH) return src
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(src.bytes, 0, src.bytes.size, opts)
        var sample = 1
        while (opts.outWidth / (sample * 2) >= targetW && opts.outHeight / (sample * 2) >= targetH) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val sampled = BitmapFactory.decodeByteArray(src.bytes, 0, src.bytes.size, decodeOpts)
            ?: throw IOException("缩放前解码失败")
        val scaled = if (sampled.width == targetW && sampled.height == targetH) {
            sampled
        } else {
            Bitmap.createScaledBitmap(sampled, targetW, targetH, true)
        }
        if (scaled !== sampled) sampled.recycle()
        try {
            return compressBitmap(scaled, quality)
        } finally {
            scaled.recycle()
        }
    }

    private fun decodeOnce(
        context: Context, info: VideoInfo, targetPtsUs: Long,
        encW: Int, encH: Int, quality: Int, readerFormat: Int,
    ): JpegResult {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var reader: ImageReader? = null
        var image: Image? = null
        try {
            extractor = MediaExtractor()
            extractor.setVideoSource(context, info.uri)
            extractor.selectTrack(info.trackIndex)
            val format = extractor.getTrackFormat(info.trackIndex)
            reader = if (Build.VERSION.SDK_INT >= 29) {
                // 明确申请 CPU 可读 + GPU 可采样用途，否则部分机型（尤其 8K 大缓冲）解码器输出缓冲不可被 CPU 映射，
                // Image.planes 取平面时会在 native 层直接 abort
                ImageReader.newInstance(
                    encW, encH, readerFormat, 2,
                    HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
                )
            } else {
                ImageReader.newInstance(encW, encH, readerFormat, 2)
            }
            codec = MediaCodec.createDecoderByType(info.trackMime)
            var hdrRequested = false
            if (info.isHdr && Build.VERSION.SDK_INT >= 31) {
                try {
                    format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    hdrRequested = true
                } catch (_: Throwable) {
                }
            }
            codec.configure(format, reader.surface, null, 0)
            codec.start()
            var toneMapped = false
            if (hdrRequested) {
                toneMapped = try {
                    codec.inputFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, 0) == MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                } catch (_: Throwable) {
                    false
                }
            }
            val tDecodeStart = System.nanoTime()
            image = decodeTargetFrame(extractor, codec, reader, targetPtsUs)
            val tDecodedMs = PerfLog.msSince(tDecodeStart)
            val tConvert = System.nanoTime()

            val rotation = info.rotationDegrees
            val outFormat = try { codec?.outputFormat } catch (_: Throwable) { null }
            val color = YuvColorInfo.from(outFormat, format, encW, encH)
            val result = when (image.format) {
                ImageFormat.YUV_420_888 -> yuvImageToJpeg(image, rotation, quality, color)
                PixelFormat.RGBA_8888, PixelFormat.RGBX_8888, PixelFormat.RGB_888 -> rgbaImageToJpeg(image, rotation, quality)
                else -> throw IOException("解码器输出了未知像素格式: ${image.format}")
            }
            PerfLog.i("surfaceStage decode=$tDecodedMs" + "ms convertJpeg=${PerfLog.msSince(tConvert)}ms fmt=${image.format}")
            val engine = buildString {
                append(if (readerFormat == ImageFormat.YUV_420_888) "硬件解码·YUV" else "硬件解码·RGBA")
                if (info.isHdr) append(if (toneMapped) "·色调映射" else "·HDR直通")
            }
            return result.copy(engine = engine)
        } finally {
            try { image?.close() } catch (_: Throwable) {}
            try { reader?.close() } catch (_: Throwable) {}
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    private fun decodeTargetFrame(
        extractor: MediaExtractor, codec: MediaCodec, reader: ImageReader, targetPtsUs: Long,
    ): Image {
        extractor.seekTo(targetPtsUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val bufferInfo = MediaCodec.BufferInfo()
        val deadline = SystemClock.uptimeMillis() + 30_000
        var rendered = false
        var inputEos = false
        while (!rendered && SystemClock.uptimeMillis() < deadline) {
            if (!inputEos) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx) ?: throw IOException("解码器输入缓冲为空")
                    buf.clear()
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEos = true
                    } else {
                        val pts = extractor.sampleTime
                        val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        codec.queueInputBuffer(inIdx, 0, size, pts, flags)
                        extractor.advance()
                    }
                }
            }
            val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
            if (outIdx >= 0) {
                val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val pts = bufferInfo.presentationTimeUs
                if (!eos && pts >= targetPtsUs - 500L && !rendered) {
                    codec.releaseOutputBuffer(outIdx, true)
                    rendered = true
                } else {
                    codec.releaseOutputBuffer(outIdx, false)
                }
                if (eos && !rendered) throw IOException("解码到流末尾仍未产出目标帧")
            }
        }
        if (!rendered) throw IOException("解码超时（30 秒）")
        val until = SystemClock.uptimeMillis() + 3000
        while (SystemClock.uptimeMillis() < until) {
            val img = reader.acquireNextImage()
            if (img != null) return img
            Thread.sleep(4)
        }
        throw IOException("未从解码器输出 Surface 取到图像")
    }

    // ---------------- RGBA / RGBX 通路 ----------------

    private fun rgbaImageToJpeg(image: Image, rotation: Int, quality: Int): JpegResult {
        val w = image.width
        val h = image.height
        val bitmap: Bitmap = if (Build.VERSION.SDK_INT >= 29) {
            // API 29+ 走 HardwareBuffer -> 硬件位图 -> 软件位图拷贝：
            // 不经 CPU 直接映射 ImageReader 的 RGBA 缓冲（16KB 页设备/模拟器上该映射可能截断）
            val hb = try {
                image.hardwareBuffer
            } catch (t: Throwable) {
                null
            }
            if (hb != null) {
                try {
                    val hw = Bitmap.wrapHardwareBuffer(hb, null) ?: throw IOException("无法包装解码器硬件缓冲")
                    val sw = hw.copy(Bitmap.Config.ARGB_8888, false) ?: throw IOException("无法复制硬件位图")
                    hw.recycle()
                    sw
                } finally {
                    try { hb.close() } catch (_: Throwable) {}
                }
            } else {
                rgbaPlaneToBitmap(image)
            }
        } else {
            rgbaPlaneToBitmap(image)
        }
        val finalBitmap = rotateBitmap(bitmap, rotation)
        try {
            return compressBitmap(finalBitmap, quality)
        } finally {
            finalBitmap.recycle()
        }
    }

    private fun rgbaPlaneToBitmap(image: Image): Bitmap {
        val w = image.width
        val h = image.height
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride != 4) throw IOException("RGBA 输出像素步长异常: $pixelStride")
        return if (rowStride == w * 4) {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            b.copyPixelsFromBuffer(buffer)
            b
        } else {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val rowBytes = ByteArray(rowStride)
            val pixels = IntArray(w)
            for (y in 0 until h) {
                buffer.position(y * rowStride)
                buffer.get(rowBytes, 0, rowStride)
                for (x in 0 until w) {
                    val o = x * 4
                    pixels[x] = ((rowBytes[o + 3].toInt() and 0xFF) shl 24) or
                        ((rowBytes[o].toInt() and 0xFF) shl 16) or
                        ((rowBytes[o + 1].toInt() and 0xFF) shl 8) or
                        (rowBytes[o + 2].toInt() and 0xFF)
                }
                b.setPixels(pixels, 0, w, 0, y, w, 1)
            }
            b
        }
    }

    private fun rotateBitmap(src: Bitmap, rotation: Int): Bitmap {
        val rot = ((rotation % 360) + 360) % 360
        if (rot == 0) return src
        val m = Matrix().apply { postRotate(rot.toFloat()) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, false)
        if (out !== src) src.recycle()
        return out
    }

    private fun compressBitmap(bmp: Bitmap, quality: Int): JpegResult {
        val out = ByteArrayOutputStream(estimateJpegCapacity(bmp.width, bmp.height))
        if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) throw IOException("JPEG 编码失败")
        return JpegResult(out.toByteArray(), bmp.width, bmp.height, "")
    }

    // ---------------- YUV_420_888 通路 ----------------

    private fun yuvImageToJpeg(image: Image, rotation: Int, quality: Int, color: YuvColorInfo): JpegResult {
        val w = image.width
        val h = image.height
        if (w % 2 != 0 || h % 2 != 0) throw IOException("YUV 输出尺寸不支持奇数宽高: ${w}×$h")
        val nv21 = imageToNv21(image, color)
        val (data, outW, outH) = rotateNv21(nv21, w, h, rotation)
        val yuv = YuvImage(data, ImageFormat.NV21, outW, outH, null)
        val baos = ByteArrayOutputStream(estimateJpegCapacity(outW, outH))
        if (!yuv.compressToJpeg(Rect(0, 0, outW, outH), quality, baos)) throw IOException("JPEG 编码失败")
        return JpegResult(baos.toByteArray(), outW, outH, "")
    }

    private fun clamp01(v: Float): Float = if (v < 0f) 0f else if (v > 1f) 1f else v

    private fun clamp255(v: Float): Int {
        val i = v.roundToInt()
        return if (i < 0) 0 else if (i > 255) 255 else i
    }

    private fun imageToNv21(image: Image, color: YuvColorInfo): ByteArray {
        val w = image.width
        val h = image.height
        val ySize = w * h
        val out = ByteArray(ySize + ySize / 2)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        if (yPlane.rowStride == w) {
            yBuf.position(0)
            yBuf.get(out, 0, ySize)
        } else {
            for (row in 0 until h) {
                yBuf.position(row * yPlane.rowStride)
                yBuf.get(out, row * w, w)
            }
        }
        val vBuf = vPlane.buffer
        val uBuf = uPlane.buffer
        val vStride = vPlane.pixelStride
        val uStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val uRowStride = uPlane.rowStride
        val cw = w / 2
        val ch = h / 2
        // 已经是 BT.601 全范围：JPEG（JFIF）本身就是 BT.601 全范围 YCbCr，可直接封装。
        if (color.fullRange && color.standard == 0) {
            // 半平面常见布局：V 紧跟 U（VU 交错），可整行直接拷贝成 NV21
            if (vStride == 2 && uStride == 2 && vRowStride == uRowStride && vBuf.position() == uBuf.position() + 1) {
                for (row in 0 until ch) {
                    vBuf.position(row * vRowStride)
                    vBuf.get(out, ySize + row * w, w)
                }
                return out
            }
            var offset = ySize
            for (row in 0 until ch) {
                var vPos = row * vRowStride
                var uPos = row * uRowStride
                for (col in 0 until cw) {
                    out[offset++] = vBuf.get(vPos)
                    out[offset++] = uBuf.get(uPos)
                    vPos += vStride
                    uPos += uStride
                }
            }
            return out
        }
        // 颜色换算：视频多为有限范围（Y 16..235 / C 16..240）+ BT.709，而 JPEG 要求全范围 BT.601。
        // 直接把原始 YUV 塞进 YuvImage 会把 16..235 原样当成全范围，黑位抬白位压，整张图就会发灰。
        val yUnit = if (color.fullRange) 1f / 255f else 1f / 219f
        val cUnit = if (color.fullRange) 1f / 255f else 1f / 224f
        val yOff = if (color.fullRange) 0f else 16f
        val yOutUnit = if (color.fullRange) 1f else 255f / 219f
        // 各标准的 YCbCr -> RGB 系数
        val rCr: Float
        val gCb: Float
        val gCr: Float
        val bCb: Float
        when (color.standard) {
            1 -> { // BT.709
                rCr = 1.5748f; gCb = 0.187324f; gCr = 0.468124f; bCb = 1.8556f
            }
            2 -> { // BT.2020
                rCr = 1.4746f; gCb = 0.164553f; gCr = 0.571353f; bCb = 1.8814f
            }
            else -> { // BT.601
                rCr = 1.402f; gCb = 0.344136f; gCr = 0.714136f; bCb = 1.772f
            }
        }
        // BT.709/2020 的色度分量携带了一部分亮度，换到 BT.601 时逐像素亮度也要同步修正。
        val kCb = if (color.standard == 0) 0f else 0.587f * (-gCb) + 0.114f * bCb
        val kCr = if (color.standard == 0) 0f else 0.299f * rCr + 0.587f * (-gCr)
        for (cy in 0 until ch) {
            val srcVRow = cy * vRowStride
            val srcURow = cy * uRowStride
            val yRow0 = (cy * 2) * w
            val yRow1 = yRow0 + w
            for (cx in 0 until cw) {
                val u = uBuf.get(srcURow + cx * uStride).toInt() and 0xFF
                val v = vBuf.get(srcVRow + cx * vStride).toInt() and 0xFF
                val x0 = cx * 2
                val i00 = yRow0 + x0
                val i01 = i00 + 1
                val i10 = yRow1 + x0
                val i11 = i10 + 1
                val y00 = out[i00].toInt() and 0xFF
                val y01 = out[i01].toInt() and 0xFF
                val y10 = out[i10].toInt() and 0xFF
                val y11 = out[i11].toInt() and 0xFF
                val avgY = (y00 + y01 + y10 + y11 + 2) shr 2
                val yl = (avgY - yOff) * yUnit
                val cb = (u - 128) * cUnit
                val cr = (v - 128) * cUnit
                val r = clamp01(yl + rCr * cr) * 255f
                val g = clamp01(yl - gCb * cb - gCr * cr) * 255f
                val b = clamp01(yl + bCb * cb) * 255f
                // 再转成 JPEG 期望的 BT.601 全范围色度（Cb/Cr）
                val cbOut = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
                val crOut = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
                val uv = ySize + (cy * cw + cx) * 2
                out[uv] = clamp255(crOut).toByte()
                out[uv + 1] = clamp255(cbOut).toByte()
                val adj = 255f * (kCb * cb + kCr * cr)
                out[i00] = clamp255((y00 - yOff) * yOutUnit + adj).toByte()
                out[i01] = clamp255((y01 - yOff) * yOutUnit + adj).toByte()
                out[i10] = clamp255((y10 - yOff) * yOutUnit + adj).toByte()
                out[i11] = clamp255((y11 - yOff) * yOutUnit + adj).toByte()
            }
        }
        return out
    }

    /** 旋转 NV21（Y 平面 + VU 交错色度平面），返回新数据与新宽高。 */
    private fun rotateNv21(src: ByteArray, w: Int, h: Int, rotation: Int): Triple<ByteArray, Int, Int> {
        val rot = ((rotation % 360) + 360) % 360
        if (rot == 0) return Triple(src, w, h)
        val ySize = w * h
        val uvSize = ySize / 2
        val out = ByteArray(src.size)
        if (rot == 180) {
            for (i in 0 until ySize) out[i] = src[ySize - 1 - i]
            var i = 0
            while (i < uvSize) {
                out[ySize + i] = src[ySize + uvSize - 2 - i]
                out[ySize + i + 1] = src[ySize + uvSize - 1 - i]
                i += 2
            }
            return Triple(out, w, h)
        }
        val newW = h
        val newH = w
        val cw = w / 2
        val ch = h / 2
        val newCw = newW / 2
        if (rot == 90) {
            // old(x,y) -> new(h-1-y, x)
            for (y in 0 until h) {
                val newX = h - 1 - y
                for (x in 0 until w) {
                    out[newX + x * newW] = src[x + y * w]
                }
            }
            for (cy in 0 until ch) {
                for (cx in 0 until cw) {
                    val ncx = ch - 1 - cy
                    val ncy = cx
                    val s = ySize + (cx + cy * cw) * 2
                    val d = ySize + (ncx + ncy * newCw) * 2
                    out[d] = src[s]
                    out[d + 1] = src[s + 1]
                }
            }
            return Triple(out, newW, newH)
        }
        // rot == 270：old(x,y) -> new(y, w-1-x)
        for (y in 0 until h) {
            for (x in 0 until w) {
                out[y + (w - 1 - x) * newW] = src[x + y * w]
            }
        }
        for (cy in 0 until ch) {
            for (cx in 0 until cw) {
                val ncx = cy
                val ncy = cw - 1 - cx
                val s = ySize + (cx + cy * cw) * 2
                val d = ySize + (ncx + ncy * newCw) * 2
                out[d] = src[s]
                out[d + 1] = src[s + 1]
            }
        }
        return Triple(out, newW, newH)
    }

    // ---------------- MediaMetadataRetriever 兜底 ----------------

    private fun decodeWithRetriever(
        context: Context, info: VideoInfo, ptsUs: Long, outW: Int, outH: Int, quality: Int,
    ): JpegResult {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setVideoSource(context, info.uri)
            var bmp = mmr.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST) ?: throw IOException("系统取帧返回空")
            val rot = info.rotationDegrees
            // 部分设备返回的位图未按旋转元数据转正：按方向差异手动旋转
            val displayLandscape = info.displayWidth >= info.displayHeight
            if (rot % 180 != 0 && (bmp.width >= bmp.height) != displayLandscape) {
                val m = Matrix().apply { postRotate(rot.toFloat()) }
                val rotatedBmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, false)
                if (rotatedBmp !== bmp) bmp.recycle()
                bmp = rotatedBmp
            }
            if (bmp.width != outW || bmp.height != outH) {
                val scaled = Bitmap.createScaledBitmap(bmp, outW, outH, true)
                if (scaled !== bmp) bmp.recycle()
                bmp = scaled
            }
            return try {
                compressBitmap(bmp, quality).copy(engine = "系统取帧")
            } finally {
                bmp.recycle()
            }
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
        }
    }

    private fun estimateJpegCapacity(w: Int, h: Int): Int =
        (w.toLong() * h / 3).coerceIn(256L * 1024, 48L * 1024 * 1024).toInt()
}