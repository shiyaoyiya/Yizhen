package com.yizhen.frame.media

import android.graphics.ImageFormat
import android.media.Image
import java.io.IOException
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** 预暖被新的保存/切帧打断时抛出，用于中途退出解码/转换循环。 */
internal class PreloadAbortedException : Exception("preload aborted")

/**
 * YUV_420_888 → NV21（BT.601 全范围，可直接交给 YuvImage 压 JPEG）。
 * 与旧实现逐像素公式保持一致，但做了三点提速：
 * 1) 色度换算参数按 (U,V) 建查找表，内层循环只做加减；
 * 2) 按行分块多线程并行（多核手机 4K/8K 换算大幅缩短）；
 * 3) 1080 档直接在 NV21 域做盒式降采样并处理旋转，不再整帧转 RGBA、也不再二次 JPEG 编解码。
 */
internal object Nv21Converter {

    private class ColorLut(color: YuvColorInfo) {
        val fullRange = color.fullRange
        val standard = color.standard
        val yUnit: Float = if (fullRange) 1f / 255f else 1f / 219f
        val cUnit: Float = if (fullRange) 1f / 255f else 1f / 224f
        val yOff: Float = if (fullRange) 0f else 16f
        val yOutUnit: Float = if (fullRange) 1f else 255f / 219f
        val yLut = FloatArray(256) { (it - yOff) * yOutUnit }
        val rBase = FloatArray(65536)
        val gBase = FloatArray(65536)
        val bBase = FloatArray(65536)
        val adjTab = FloatArray(65536)

        init {
            val rCr: Float
            val gCb: Float
            val gCr: Float
            val bCb: Float
            when (standard) {
                1 -> { rCr = 1.5748f; gCb = 0.187324f; gCr = 0.468124f; bCb = 1.8556f }
                2 -> { rCr = 1.4746f; gCb = 0.164553f; gCr = 0.571353f; bCb = 1.8814f }
                else -> { rCr = 1.402f; gCb = 0.344136f; gCr = 0.714136f; bCb = 1.772f }
            }
            val kCb = if (standard == 0) 0f else 0.587f * (-gCb) + 0.114f * bCb
            val kCr = if (standard == 0) 0f else 0.299f * rCr + 0.587f * (-gCr)
            for (u in 0..255) {
                val cb = (u - 128) * cUnit
                for (v in 0..255) {
                    val cr = (v - 128) * cUnit
                    val idx = (u shl 8) or v
                    rBase[idx] = rCr * cr
                    gBase[idx] = -gCb * cb - gCr * cr
                    bBase[idx] = bCb * cb
                    adjTab[idx] = 255f * (kCb * cb + kCr * cr)
                }
            }
        }
    }

    private val lutCache = ConcurrentHashMap<String, ColorLut>()

    private fun lutFor(color: YuvColorInfo): ColorLut {
        val key = "${color.fullRange}-${color.standard}"
        return lutCache.getOrPut(key) { ColorLut(color) }
    }

    private fun threads(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

    private inline fun clamp8(v: Float): Byte {
        if (v <= 0f) return 0.toByte()
        if (v >= 255f) return 255.toByte()
        val i = (v + 0.5f).toInt()
        return (if (i > 255) 255 else i).toByte()
    }

    private fun parallelRows(rows: Int, threadCount: Int, abort: () -> Boolean, body: (Int, Int) -> Unit) {
        if (rows <= 0) return
        if (abort()) throw PreloadAbortedException()
        if (threadCount <= 1 || rows < 32) {
            body(0, rows)
            return
        }
        val chunks = minOf(rows, threadCount * 2)
        try {
            IntStream.range(0, chunks).parallel().forEach { c ->
                if (abort()) throw PreloadAbortedException()
                val y0 = c * rows / chunks
                val y1 = (c + 1) * rows / chunks
                if (y1 > y0) body(y0, y1)
            }
        } catch (e: PreloadAbortedException) {
            throw e
        } catch (e: CompletionException) {
            val cause = e.cause
            if (cause is PreloadAbortedException) throw cause
            throw e
        }
    }

    /** 解码器输出的 YUV_420_888 帧 → 原生方向（未旋转）的 BT.601 全范围 NV21。 */
    fun imageToNativeNv21(image: Image, color: YuvColorInfo, abort: () -> Boolean): ByteArray {
        if (image.format != ImageFormat.YUV_420_888) throw IOException("不是 YUV_420_888 输出: ${image.format}")
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0 || w % 2 != 0 || h % 2 != 0) throw IOException("YUV 输出尺寸不支持: ${w}×$h")
        val cw = w / 2
        val ch = h / 2
        val ySize = w * h
        val out = ByteArray(ySize + ySize / 2)

        // Y 平面整块拷入
        val yPlane = image.planes[0]
        val yBuf = yPlane.buffer
        if (yPlane.pixelStride == 1) {
            if (yPlane.rowStride == w && yBuf.limit() >= ySize) {
                yBuf.position(0)
                yBuf.get(out, 0, ySize)
            } else {
                for (row in 0 until h) {
                    val start = row * yPlane.rowStride
                    if (start >= yBuf.limit()) break
                    val n = minOf(w, yBuf.limit() - start)
                    yBuf.position(start)
                    yBuf.get(out, row * w, n)
                }
            }
        } else {
            val ps = yPlane.pixelStride
            for (row in 0 until h) {
                var pos = row * yPlane.rowStride
                val base = row * w
                for (x in 0 until w) {
                    out[base + x] = yBuf.get(pos)
                    pos += ps
                }
            }
        }

        // 色度平面压紧到紧凑数组，避免内层循环里反复走 ByteBuffer 下标
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val uBytes = ByteArray(cw * ch)
        val vBytes = ByteArray(cw * ch)
        copyChromaPlane(uPlane, uBytes, cw, ch)
        copyChromaPlane(vPlane, vBytes, cw, ch)

        val threads = threads()

        // 源本身就是 BT.601 全范围：无需色彩换算，直接 VU 交错写入
        if (color.fullRange && color.standard == 0) {
            parallelRows(ch, threads, abort) { y0, y1 ->
                for (cy in y0 until y1) {
                    val rowBase = cy * cw
                    val uvRow = ySize + cy * cw * 2
                    for (cx in 0 until cw) {
                        val di = uvRow + cx * 2
                        out[di] = vBytes[rowBase + cx]
                        out[di + 1] = uBytes[rowBase + cx]
                    }
                }
            }
            return out
        }

        val lut = lutFor(color)
        val rBase = lut.rBase
        val gBase = lut.gBase
        val bBase = lut.bBase
        val adjTab = lut.adjTab
        val yLut = lut.yLut
        val yUnit = lut.yUnit
        val yOff = lut.yOff

        parallelRows(ch, threads, abort) { cy0, cy1 ->
            for (cy in cy0 until cy1) {
                val rowBase = cy * cw
                val yRow0 = (cy * 2) * w
                val yRow1 = yRow0 + w
                val uvRow = ySize + cy * cw * 2
                for (cx in 0 until cw) {
                    val u = uBytes[rowBase + cx].toInt() and 0xFF
                    val v = vBytes[rowBase + cx].toInt() and 0xFF
                    val idx = (u shl 8) or v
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

                    var rv = yl + rBase[idx]
                    if (rv < 0f) rv = 0f else if (rv > 1f) rv = 1f
                    rv *= 255f
                    var gv = yl + gBase[idx]
                    if (gv < 0f) gv = 0f else if (gv > 1f) gv = 1f
                    gv *= 255f
                    var bv = yl + bBase[idx]
                    if (bv < 0f) bv = 0f else if (bv > 1f) bv = 1f
                    bv *= 255f

                    val cbOut = 128f - 0.168736f * rv - 0.331264f * gv + 0.5f * bv
                    val crOut = 128f + 0.5f * rv - 0.418688f * gv - 0.081312f * bv
                    val di = uvRow + cx * 2
                    out[di] = clamp8(crOut)
                    out[di + 1] = clamp8(cbOut)

                    val adj = adjTab[idx]
                    out[i00] = clamp8(yLut[y00] + adj)
                    out[i01] = clamp8(yLut[y01] + adj)
                    out[i10] = clamp8(yLut[y10] + adj)
                    out[i11] = clamp8(yLut[y11] + adj)
                }
            }
        }
        return out
    }

    private fun copyChromaPlane(plane: Image.Plane, dst: ByteArray, cw: Int, ch: Int) {
        val buf = plane.buffer
        val ps = plane.pixelStride
        val rs = plane.rowStride
        val limit = buf.limit()
        if (ps == 1) {
            if (rs == cw && limit >= cw * ch) {
                buf.position(0)
                buf.get(dst, 0, cw * ch)
            } else {
                for (row in 0 until ch) {
                    val start = row * rs
                    if (start >= limit) break
                    val n = minOf(cw, limit - start)
                    buf.position(start)
                    buf.get(dst, row * cw, n)
                }
            }
            return
        }
        if (ps == 2) {
            // 硬件解码器给出的半平面色度 buffer 通常比整平面少 1 字节（U/V 交错视图偏移不同），
            // 读最后一行时剩余字节可能刚好差最后一个交错字节，按 remaining 截断即可（需要的偶数位都还在）。
            val rowBytes = ByteArray(cw * 2)
            for (row in 0 until ch) {
                val start = row * rs
                if (start >= limit) break
                val n = minOf(cw * 2, limit - start)
                buf.position(start)
                buf.get(rowBytes, 0, n)
                val base = row * cw
                var si = 0
                var x = 0
                while (x < cw && si < n) {
                    dst[base + x] = rowBytes[si]
                    si += 2
                    x++
                }
            }
            return
        }
        for (row in 0 until ch) {
            val base = row * cw
            for (x in 0 until cw) {
                val pos = row * rs + x * ps
                if (pos >= limit) break
                dst[base + x] = buf.get(pos)
            }
        }
    }

    /** 原生 NV21 旋转（0/90/180/270），返回新数据与新宽高；0 度直接原样返回。 */
    fun rotateNv21(src: ByteArray, w: Int, h: Int, rotation: Int, abort: () -> Boolean): Triple<ByteArray, Int, Int> {
        val rot = ((rotation % 360) + 360) % 360
        if (rot == 0) return Triple(src, w, h)
        val ySize = w * h
        val cw = w / 2
        val ch = h / 2
        val threads = threads()
        val out = ByteArray(src.size)
        if (rot == 180) {
            parallelRows(h, threads, abort) { y0, y1 ->
                for (y in y0 until y1) {
                    val srcRow = y * w
                    val dstRow = (h - 1 - y) * w
                    for (x in 0 until w) out[dstRow + (w - 1 - x)] = src[srcRow + x]
                }
            }
            parallelRows(ch, threads, abort) { cy0, cy1 ->
                for (cy in cy0 until cy1) {
                    val srcRow = ySize + cy * cw * 2
                    val dstRow = ySize + (ch - 1 - cy) * cw * 2
                    for (cx in 0 until cw) {
                        val s = srcRow + cx * 2
                        val d = dstRow + (cw - 1 - cx) * 2
                        out[d] = src[s]
                        out[d + 1] = src[s + 1]
                    }
                }
            }
            return Triple(out, w, h)
        }
        val newW = h
        val newH = w
        val newCw = ch
        if (rot == 90) {
            parallelRows(h, threads, abort) { y0, y1 ->
                for (y in y0 until y1) {
                    val newX = h - 1 - y
                    val srcRow = y * w
                    for (x in 0 until w) out[newX + x * newW] = src[srcRow + x]
                }
            }
            parallelRows(ch, threads, abort) { cy0, cy1 ->
                for (cy in cy0 until cy1) {
                    val srcRow = ySize + cy * cw * 2
                    val ncx = ch - 1 - cy
                    for (cx in 0 until cw) {
                        val s = srcRow + cx * 2
                        val d = ySize + (ncx + cx * newCw) * 2
                        out[d] = src[s]
                        out[d + 1] = src[s + 1]
                    }
                }
            }
            return Triple(out, newW, newH)
        }
        // rot == 270
        parallelRows(h, threads, abort) { y0, y1 ->
            for (y in y0 until y1) {
                val srcRow = y * w
                for (x in 0 until w) out[y + (w - 1 - x) * newW] = src[srcRow + x]
            }
        }
        parallelRows(ch, threads, abort) { cy0, cy1 ->
            for (cy in cy0 until cy1) {
                val srcRow = ySize + cy * cw * 2
                for (cx in 0 until cw) {
                    val ncy = cw - 1 - cx
                    val s = srcRow + cx * 2
                    val d = ySize + (cy + ncy * newCw) * 2
                    out[d] = src[s]
                    out[d + 1] = src[s + 1]
                }
            }
        }
        return Triple(out, newW, newH)
    }

    /**
     * 把原生方向 NV21 降采样 + 旋转成显示方向的 outW×outH NV21。
     * rot=0 且整数倍缩放（4K→1080 2×、8K→1080 4×）走逐块均值快速路径；其他倍率走面积平均通用路径。
     */
    fun subsampleNv21(
        src: ByteArray, srcW: Int, srcH: Int, rotation: Int,
        outW: Int, outH: Int, abort: () -> Boolean,
    ): Triple<ByteArray, Int, Int> {
        val rot = ((rotation % 360) + 360) % 360
        val srcYSize = srcW * srcH
        val srcCw = srcW / 2
        val srcCh = srcH / 2
        val outYSize = outW * outH
        val outCw = outW / 2
        val outCh = outH / 2
        val out = ByteArray(outYSize + outCw * outCh * 2)
        val threads = threads()

        val dw = if (rot == 90 || rot == 270) srcH else srcW
        val dh = if (rot == 90 || rot == 270) srcW else srcH
        val scaleX = dw.toDouble() / outW
        val scaleY = dh.toDouble() / outH
        val fx = scaleX.roundToInt()
        val fy = scaleY.roundToInt()
        val exactAxis = fx >= 1 && fy >= 1 && abs(scaleX - fx) < 1e-6 && abs(scaleY - fy) < 1e-6 &&
            outW * fx == srcW && outH * fy == srcH

        if (rot == 0 && exactAxis) {
            val f = fx
            val fArea = f * fy
            parallelRows(outH, threads, abort) { y0, y1 ->
                for (oy in y0 until y1) {
                    val sy0 = oy * fy
                    val dRow = oy * outW
                    for (ox in 0 until outW) {
                        val sx0 = ox * f
                        var sum = 0
                        var yy = 0
                        while (yy < fy) {
                            var idx = (sy0 + yy) * srcW + sx0
                            val end = idx + f
                            while (idx < end) {
                                sum += src[idx].toInt() and 0xFF
                                idx++
                            }
                            yy++
                        }
                        out[dRow + ox] = (sum / fArea).toByte()
                    }
                }
            }
            val cArea = f * fy
            parallelRows(outCh, threads, abort) { cy0, cy1 ->
                for (cy in cy0 until cy1) {
                    val sy0 = cy * fy
                    val dRow = outYSize + cy * outCw * 2
                    for (cx in 0 until outCw) {
                        val sx0 = cx * f
                        var sumV = 0
                        var sumU = 0
                        var yy = 0
                        while (yy < fy) {
                            var idx = srcYSize + ((sy0 + yy) * srcCw + sx0) * 2
                            var xx = 0
                            while (xx < f) {
                                sumV += src[idx].toInt() and 0xFF
                                sumU += src[idx + 1].toInt() and 0xFF
                                idx += 2
                                xx++
                            }
                            yy++
                        }
                        val di = dRow + cx * 2
                        out[di] = (sumV / cArea).toByte()
                        out[di + 1] = (sumU / cArea).toByte()
                    }
                }
            }
            return Triple(out, outW, outH)
        }

        // 通用路径：输出像素对应显示坐标系里的矩形，旋转映射回源矩形后做面积平均
        parallelRows(outH, threads, abort) { y0, y1 ->
            for (oy in y0 until y1) {
                val dy0 = oy * scaleY
                val dy1 = dy0 + scaleY
                val dRow = oy * outW
                for (ox in 0 until outW) {
                    val dx0 = ox * scaleX
                    val dx1 = dx0 + scaleX
                    var rx0: Double
                    var rx1: Double
                    var ry0: Double
                    var ry1: Double
                    when (rot) {
                        90 -> { rx0 = dy0; rx1 = dy1; ry0 = srcH - dx1; ry1 = srcH - dx0 }
                        180 -> { rx0 = srcW - dx1; rx1 = srcW - dx0; ry0 = srcH - dy1; ry1 = srcH - dy0 }
                        270 -> { rx0 = srcW - dy1; rx1 = srcW - dy0; ry0 = dx0; ry1 = dx1 }
                        else -> { rx0 = dx0; rx1 = dx1; ry0 = dy0; ry1 = dy1 }
                    }
                    val x0 = floor(rx0).toInt().coerceIn(0, srcW - 1)
                    val x1 = ceil(rx1).toInt().coerceIn(x0 + 1, srcW)
                    val sy0 = floor(ry0).toInt().coerceIn(0, srcH - 1)
                    val sy1 = ceil(ry1).toInt().coerceIn(sy0 + 1, srcH)
                    var sum = 0
                    var cnt = 0
                    for (y in sy0 until sy1) {
                        var idx = y * srcW + x0
                        val end = y * srcW + x1
                        while (idx < end) {
                            sum += src[idx].toInt() and 0xFF
                            idx++
                        }
                        cnt += x1 - x0
                    }
                    out[dRow + ox] = (sum / cnt).toByte()
                }
            }
        }
        parallelRows(outCh, threads, abort) { cy0, cy1 ->
            for (cy in cy0 until cy1) {
                val dy0 = (cy * 2) * scaleY
                val dy1 = dy0 + 2.0 * scaleY
                val dRow = outYSize + cy * outCw * 2
                for (cx in 0 until outCw) {
                    val dx0 = (cx * 2) * scaleX
                    val dx1 = dx0 + 2.0 * scaleX
                    var rx0: Double
                    var rx1: Double
                    var ry0: Double
                    var ry1: Double
                    when (rot) {
                        90 -> { rx0 = dy0; rx1 = dy1; ry0 = srcH - dx1; ry1 = srcH - dx0 }
                        180 -> { rx0 = srcW - dx1; rx1 = srcW - dx0; ry0 = srcH - dy1; ry1 = srcH - dy0 }
                        270 -> { rx0 = srcW - dy1; rx1 = srcW - dy0; ry0 = dx0; ry1 = dx1 }
                        else -> { rx0 = dx0; rx1 = dx1; ry0 = dy0; ry1 = dy1 }
                    }
                    val x0 = floor(rx0 * 0.5).toInt().coerceIn(0, srcCw - 1)
                    val x1 = ceil(rx1 * 0.5).toInt().coerceIn(x0 + 1, srcCw)
                    val sy0 = floor(ry0 * 0.5).toInt().coerceIn(0, srcCh - 1)
                    val sy1 = ceil(ry1 * 0.5).toInt().coerceIn(sy0 + 1, srcCh)
                    var sumV = 0
                    var sumU = 0
                    var cnt = 0
                    for (y in sy0 until sy1) {
                        var idx = srcYSize + (y * srcCw + x0) * 2
                        val end = idx + (x1 - x0) * 2
                        while (idx < end) {
                            sumV += src[idx].toInt() and 0xFF
                            sumU += src[idx + 1].toInt() and 0xFF
                            idx += 2
                        }
                        cnt += (x1 - x0)
                    }
                    val di = dRow + cx * 2
                    out[di] = (sumV / cnt).toByte()
                    out[di + 1] = (sumU / cnt).toByte()
                }
            }
        }
        return Triple(out, outW, outH)
    }
}