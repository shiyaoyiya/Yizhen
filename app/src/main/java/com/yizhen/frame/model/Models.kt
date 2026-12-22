package com.yizhen.frame.model

import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap

/** 保存规格：1080 档（短边 1080 等比）与原生档（片源原始像素）。 */
enum class FrameSpec(val label: String, val fileTag: String) {
    HD1080("1080", "1080"),
    NATIVE("原生", "原生"),
}

data class OutputSize(val width: Int, val height: Int)

data class VideoInfo(
    val uri: Uri,
    val displayName: String,
    val containerLabel: String,
    val trackMime: String,
    val codecLabel: String,
    val encodedWidth: Int,
    val encodedHeight: Int,
    val rotationDegrees: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val fps: Double,
    val nominalFps: Float,
    val frameCount: Int,
    val durationUs: Long,
    val bitrateBps: Long,
    val hdrLabel: String,
    val isHdr: Boolean,
    val colorTransfer: Int,
    val framePtsUs: LongArray,
    val fileSizeBytes: Long,
    val trackIndex: Int,
)

object OutputSizes {
    /**
     * 1080 档：短边 1080 等比缩放；源短边不足 1080 不放大，按原尺寸。
     * 原生档：显示方向下的原始像素尺寸。
     */
    fun displaySize(info: VideoInfo, spec: FrameSpec): OutputSize {
        val dw = info.displayWidth
        val dh = info.displayHeight
        if (spec == FrameSpec.NATIVE) return OutputSize(dw, dh)
        val shortEdge = minOf(dw, dh)
        if (shortEdge <= 1080) return OutputSize(dw, dh)
        return if (dw <= dh) {
            OutputSize(1080, Math.round(dh * 1080.0 / dw).toInt())
        } else {
            OutputSize(Math.round(dw * 1080.0 / dh).toInt(), 1080)
        }
    }

    fun below1080(info: VideoInfo): Boolean = minOf(info.displayWidth, info.displayHeight) < 1080
}

data class CaptureItem(
    val id: Long,
    val uri: Uri,
    val thumb: ImageBitmap?,
    val title: String,
    val specLine: String,
    val timecode: String,
    val filePath: String,
    val engine: String,
)

data class SnackEvent(
    val message: String,
    val capture: CaptureItem? = null,
    val id: Long = System.nanoTime(),
)