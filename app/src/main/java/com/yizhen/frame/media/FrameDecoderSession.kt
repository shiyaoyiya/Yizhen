package com.yizhen.frame.media

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import com.yizhen.frame.model.FrameSpec
import com.yizhen.frame.model.OutputSizes
import com.yizhen.frame.model.VideoInfo
import com.yizhen.frame.util.PerfLog
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 工作台常驻解码会话：
 * - 复用同一个 MediaExtractor + MediaCodec（YUV 缓冲输出），不再每次保存都冷启动解码器；
 * - 解出的当前帧换算好 BT.601 NV21 后缓存，原生档直接压 JPEG，1080 档在 NV21 域降采样+旋转后压 JPEG；
 * - 同一帧同一规格再次保存直接复用已编码 JPEG；
 * - 前台停留 300ms 后由 FrameSession 调用 preload 预暖当前帧，保存时几乎即时；
 * - 任何一步失败自动回退到旧的 FrameExporter 冷启动通路，保证不静默降级画质/尺寸。
 */
class FrameDecoderSession(private val context: Context, private val info: VideoInfo) {

    private val mutex = Mutex()
    private var engine: BufferYuvEngine? = null
    private var engineFailed = false

    @Volatile
    private var closed = false

    private var cachedPtsUs: Long = Long.MIN_VALUE
    private var cachedNv21: ByteArray? = null
    private var cachedW = 0
    private var cachedH = 0
    private val cachedJpegs = HashMap<FrameSpec, FrameExporter.JpegResult>()

    val isClosing: Boolean get() = closed

    fun requestClose() {
        closed = true
    }

    /** 预暖：解当前帧并换算缓存原生 NV21（不编码 JPEG），abort 返回 true 时尽快退出。 */
    suspend fun preload(ptsUs: Long, abort: () -> Boolean) {
        if (closed || engineFailed) return
        if (mutex.isLocked) return
        try {
            mutex.withLock {
                if (closed || engineFailed) return@withLock
                if (cachedPtsUs == ptsUs && cachedNv21 != null) return@withLock
                val t0 = System.nanoTime()
                val nv = ensureNativeNv21Locked(ptsUs, abort)
                PerfLog.i("prewarm pts=$ptsUs total=${PerfLog.msSince(t0)}ms bytes=${nv.size}")
            }
        } catch (_: PreloadAbortedException) {
            PerfLog.i("prewarm aborted")
        } catch (t: Throwable) {
            android.util.Log.w("YizhenExport", "prewarm failed: ${t.message}", t)
            try {
                mutex.withLock {
                    try {
                        engine?.release()
                    } catch (_: Throwable) {
                    }
                    engine = null
                }
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun exportJpeg(ptsUs: Long, spec: FrameSpec, quality: Int): FrameExporter.JpegResult {
        if (closed) throw IOException("解码会话已关闭")
        return mutex.withLock {
            if (closed) throw IOException("解码会话已关闭")
            if (engineFailed) {
                return@withLock FrameExporter.exportJpeg(context, info, ptsUs, spec, quality)
            }
            val tAll = System.nanoTime()
            try {
                val cached = if (cachedPtsUs == ptsUs && cachedNv21 != null) cachedJpegs[spec] else null
                if (cached != null) {
                    PerfLog.i("export warm cacheHit spec=${spec.label} 0ms")
                    return@withLock cached
                }
                val tNv = System.nanoTime()
                val nv = ensureNativeNv21Locked(ptsUs) { false }
                val nvMs = PerfLog.msSince(tNv)

                val tEnc = System.nanoTime()
                val rot = ((info.rotationDegrees % 360) + 360) % 360
                val target = OutputSizes.displaySize(info, spec)
                val isFullSize = target.width == info.displayWidth && target.height == info.displayHeight
                val encoded: EncodedInput = if (isFullSize) {
                    val r = Nv21Converter.rotateNv21(nv, cachedW, cachedH, rot) { false }
                    EncodedInput(r.first, r.second, r.third, scaled = false)
                } else {
                    val r = Nv21Converter.subsampleNv21(nv, cachedW, cachedH, rot, target.width, target.height) { false }
                    EncodedInput(r.first, r.second, r.third, scaled = true)
                }
                val result = compressNv21(encoded.data, encoded.w, encoded.h, quality, encoded.scaled)
                cachedJpegs[spec] = result
                PerfLog.i(
                    "export warm spec=${spec.label} total=${PerfLog.msSince(tAll)}ms nv=${nvMs}ms " +
                        "encode=${PerfLog.msSince(tEnc)}ms out=${encoded.w}x${encoded.h} bytes=${result.bytes.size}"
                )
                result
            } catch (t: Throwable) {
                android.util.Log.w("YizhenExport", "warm export failed: ${t.message}", t)
                PerfLog.i("export warm failed: ${t.javaClass.simpleName}: ${t.message}")
                engineFailed = true
                try {
                    engine?.release()
                } catch (_: Throwable) {
                }
                engine = null
                FrameExporter.exportJpeg(context, info, ptsUs, spec, quality)
            }
        }
    }

    private data class EncodedInput(val data: ByteArray, val w: Int, val h: Int, val scaled: Boolean)

    private fun ensureNativeNv21Locked(ptsUs: Long, abort: () -> Boolean): ByteArray {
        val existing = cachedNv21
        if (existing != null && cachedPtsUs == ptsUs) return existing
        val eng = engine ?: BufferYuvEngine(context, info).also { engine = it }
        if (cachedPtsUs != ptsUs) {
            cachedNv21 = null
            cachedJpegs.clear()
        }
        val t0 = System.nanoTime()
        val frame = eng.acquireImage(ptsUs, abort)
        val decodeMs = PerfLog.msSince(t0)
        try {
            val tConv = System.nanoTime()
            val color = YuvColorInfo.from(frame.outputFormat, eng.inputFormat, frame.image.width, frame.image.height)
            val nv = Nv21Converter.imageToNativeNv21(frame.image, color, abort)
            val convMs = PerfLog.msSince(tConv)
            cachedNv21 = nv
            cachedW = frame.image.width
            cachedH = frame.image.height
            cachedPtsUs = ptsUs
            PerfLog.i(
                "nv ready pts=$ptsUs ${cachedW}x$cachedH decode=${decodeMs}ms convert=${convMs}ms " +
                    "std=${color.standard} full=${color.fullRange} rot=${info.rotationDegrees}"
            )
            return nv
        } finally {
            frame.release()
        }
    }

    private fun compressNv21(data: ByteArray, w: Int, h: Int, quality: Int, scaled: Boolean): FrameExporter.JpegResult {
        val yuv = YuvImage(data, ImageFormat.NV21, w, h, null)
        val cap = (w.toLong() * h / 3).coerceIn(256L * 1024, 48L * 1024 * 1024).toInt()
        val baos = ByteArrayOutputStream(cap)
        if (!yuv.compressToJpeg(Rect(0, 0, w, h), quality, baos)) throw IOException("JPEG 编码失败")
        val engineName = buildString {
            append("硬件解码·常驻")
            if (scaled) append("·YUV降采样") else if (((info.rotationDegrees % 360) + 360) % 360 != 0) append("·旋转")
            if (info.isHdr) append("·HDR")
        }
        return FrameExporter.JpegResult(baos.toByteArray(), w, h, engineName)
    }

    suspend fun release() {
        closed = true
        try {
            mutex.withLock {
                cachedNv21 = null
                cachedJpegs.clear()
                try {
                    engine?.release()
                } catch (_: Throwable) {
                }
                engine = null
            }
        } catch (_: Throwable) {
        }
    }

    /** 常驻的 YUV 缓冲模式解码器，支持顺序继续解码和向后/远距离跳转时 flush+seek。 */
    private class BufferYuvEngine(private val context: Context, private val info: VideoInfo) {
        private var extractor: MediaExtractor? = null
        private var codec: MediaCodec? = null
        private val bufferInfo = MediaCodec.BufferInfo()
        private var configured = false
        private var inputEos = false
        private var positioned = false
        private var lastOutputPtsUs: Long? = null

        var inputFormat: MediaFormat? = null
            private set

        class DecodedFrame(
            val image: Image,
            val outputFormat: MediaFormat?,
            private val onReleased: () -> Unit,
        ) {
            fun release() {
                try {
                    image.close()
                } catch (_: Throwable) {
                }
                try {
                    onReleased()
                } catch (_: Throwable) {
                }
            }
        }

        private fun ensureConfigured() {
            if (configured) return
            val t0 = System.nanoTime()
            val ex = MediaExtractor()
            ex.setVideoSource(context, info.uri)
            ex.selectTrack(info.trackIndex)
            val format = ex.getTrackFormat(info.trackIndex)
            val cd = MediaCodec.createDecoderByType(info.trackMime)
            try {
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            } catch (_: Throwable) {
            }
            cd.configure(format, null, null, 0)
            cd.start()
            extractor = ex
            codec = cd
            inputFormat = format
            configured = true
            PerfLog.i("warm decoder configured in ${PerfLog.msSince(t0)}ms")
        }

        fun acquireImage(targetPtsUs: Long, abort: () -> Boolean): DecodedFrame {
            ensureConfigured()
            val ex = extractor!!
            val cd = codec!!
            val lastOut = lastOutputPtsUs
            val needSeek = !positioned || lastOut == null || inputEos ||
                targetPtsUs <= lastOut || (targetPtsUs - lastOut) > CONTINUE_WINDOW_US
            if (needSeek) {
                if (abort()) throw PreloadAbortedException()
                ex.seekTo(targetPtsUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                try {
                    cd.flush()
                } catch (t: Throwable) {
                    throw IOException("解码器 flush 失败: ${t.message}", t)
                }
                inputEos = false
                positioned = true
                lastOutputPtsUs = null
            }
            val deadline = SystemClock.uptimeMillis() + 60_000
            try {
                while (SystemClock.uptimeMillis() < deadline) {
                    if (abort()) throw PreloadAbortedException()
                    if (!inputEos) {
                        val inIdx = cd.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val buf = cd.getInputBuffer(inIdx) ?: throw IOException("解码器输入缓冲为空")
                            buf.clear()
                            val size = ex.readSampleData(buf, 0)
                            if (size < 0) {
                                cd.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                val pts = ex.sampleTime
                                val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                                } else 0
                                cd.queueInputBuffer(inIdx, 0, size, pts, flags)
                                ex.advance()
                            }
                        }
                    }
                    val outIdx = cd.dequeueOutputBuffer(bufferInfo, 10_000)
                    if (outIdx >= 0) {
                        val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val pts = bufferInfo.presentationTimeUs
                        lastOutputPtsUs = pts
                        if (pts >= targetPtsUs - 500L) {
                            val img = cd.getOutputImage(outIdx)
                            if (img == null) {
                                cd.releaseOutputBuffer(outIdx, false)
                                throw IOException("解码器未提供可读的 YUV 输出图像")
                            }
                            val outFmt = try {
                                cd.outputFormat
                            } catch (_: Throwable) {
                                null
                            }
                            return DecodedFrame(img, outFmt) {
                                cd.releaseOutputBuffer(outIdx, false)
                            }
                        } else {
                            cd.releaseOutputBuffer(outIdx, false)
                        }
                        if (eos) throw IOException("解码到流末尾仍未产出目标帧")
                    }
                }
                throw IOException("解码超时（60 秒）")
            } catch (e: PreloadAbortedException) {
                positioned = false
                lastOutputPtsUs = null
                throw e
            }
        }

        fun release() {
            val cd = codec
            codec = null
            try {
                cd?.stop()
            } catch (_: Throwable) {
            }
            try {
                cd?.release()
            } catch (_: Throwable) {
            }
            val ex = extractor
            extractor = null
            try {
                ex?.release()
            } catch (_: Throwable) {
            }
            configured = false
        }

        private companion object {
            /** 目标帧与上次输出帧相差超过 1.5 秒时直接 seek 就近关键帧，避免顺序解太多中间帧。 */
            const val CONTINUE_WINDOW_US = 1_500_000L
        }
    }
}