package com.yizhen.frame.util

import com.yizhen.frame.model.FrameSpec
import com.yizhen.frame.model.VideoInfo
import kotlin.math.abs
import kotlin.math.roundToInt

object FormatLabels {
    fun codecLabel(mime: String): String = when (mime.lowercase()) {
        "video/avc" -> "H.264/AVC"
        "video/hevc" -> "H.265/HEVC"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/av01" -> "AV1"
        "video/mp4v-es" -> "MPEG-4"
        "video/3gpp" -> "H.263"
        "video/mpeg2" -> "MPEG-2"
        "video/x-ms-wmv" -> "WMV"
        "video/x-msvideo" -> "MJPEG/AVI"
        else -> mime.removePrefix("video/").uppercase().ifBlank { "未知编码" }
    }

    fun containerLabel(displayName: String, mime: String): String {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val byExt = when (ext) {
            "mp4", "m4v" -> "MP4"
            "mov" -> "MOV"
            "mkv" -> "MKV"
            "webm" -> "WebM"
            "ts", "m2ts", "mts" -> "TS"
            "3gp", "3g2" -> "3GP"
            "flv" -> "FLV"
            "avi" -> "AVI"
            "wmv" -> "WMV"
            "mpg", "mpeg" -> "MPEG"
            else -> null
        }
        if (byExt != null) return byExt
        return when (mime.lowercase()) {
            "video/mp4" -> "MP4"
            "video/quicktime" -> "MOV"
            "video/x-matroska" -> "MKV"
            "video/webm" -> "WebM"
            "video/mp2t" -> "TS"
            "video/3gpp" -> "3GP"
            "video/x-flv" -> "FLV"
            "video/avi", "video/msvideo", "video/x-msvideo" -> "AVI"
            else -> mime.substringAfter('/').uppercase().ifBlank { "未知容器" }
        }
    }

    fun fps(fps: Double): String {
        if (fps <= 0.0) return "— fps"
        val rounded = fps.roundToInt()
        return if (abs(fps - rounded) < 0.03) "$rounded fps" else String.format("%.2f fps", fps)
    }

    fun duration(durationUs: Long): String {
        val totalSec = (durationUs / 1_000_000.0).roundToInt().coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    fun bitrate(bps: Long): String {
        if (bps <= 0) return "—"
        return if (bps >= 1_000_000) String.format("%.1f Mbps", bps / 1_000_000.0) else String.format("%d kbps", bps / 1000)
    }
}

/** 时:分:秒:帧 —— 帧号相对当前秒内的帧序号（对 VFR 同样有确定含义）。 */
object TimeCodes {
    private fun lowerBound(pts: LongArray, target: Long): Int {
        var lo = 0
        var hi = pts.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (pts[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    data class Parts(val h: Long, val m: Long, val s: Long, val f: Int)

    fun parts(info: VideoInfo, frameIndex: Int): Parts {
        val i = frameIndex.coerceIn(0, info.frameCount - 1)
        val pts = info.framePtsUs[i]
        val sec = pts / 1_000_000
        val start = lowerBound(info.framePtsUs, sec * 1_000_000)
        val ff = (i - start).coerceAtLeast(0)
        return Parts(sec / 3600, (sec % 3600) / 60, sec % 60, ff)
    }

    fun display(info: VideoInfo, frameIndex: Int): String {
        val p = parts(info, frameIndex)
        return String.format("%02d:%02d:%02d:%02d", p.h, p.m, p.s, p.f)
    }

    fun fileStamp(info: VideoInfo, frameIndex: Int): String {
        val p = parts(info, frameIndex)
        return String.format("%02d-%02d-%02d-%02d", p.h, p.m, p.s, p.f)
    }
}

object FileNames {
    fun sanitizeVideoName(displayName: String): String {
        val base = displayName.substringBeforeLast('.', displayName)
        val cleaned = base.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_', '.').take(28)
        return cleaned.ifBlank { "视频" }
    }

    /** 不含扩展名：一帧_<视频名>_<时码>_<原生|1080>，重名时由保存层追加 _2/_3 */
    fun build(displayName: String, timeStamp: String, spec: FrameSpec): String =
        "一帧_${sanitizeVideoName(displayName)}_${timeStamp}_${spec.fileTag}"
}