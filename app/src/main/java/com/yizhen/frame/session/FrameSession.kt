package com.yizhen.frame.session

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.yizhen.frame.media.PreviewDecoder
import com.yizhen.frame.model.CaptureItem
import com.yizhen.frame.model.FrameSpec
import com.yizhen.frame.model.VideoInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 一次视频取帧会话的 UI 状态与预览/胶片解码。退出视频即释放，不落库。 */
class FrameSession(
    context: Context,
    val info: VideoInfo,
    private val scope: CoroutineScope,
) {
    var frameIndex by mutableStateOf(0)
        private set
    var preview by mutableStateOf<ImageBitmap?>(null)
        private set
    /** 预览画面上实际显示的是哪一帧（长按 ±1 时用来等这一帧渲染完再走下一帧，避免 UI 跑在画面前面）。 */
    var previewFrameIndex by mutableStateOf(-1)
        private set
    var previewLoading by mutableStateOf(true)
        private set
    /** 用户正在拖拽进度条或胶片轴：降低预览解码尺寸以求跟手，松手后再补一张高清预览。 */
    var scrubbing by mutableStateOf(false)
        private set
    /** 胶片缩略图缓存：帧索引 -> 缩略图。放大胶片轴时按可见窗口补齐对应帧的缩略图。 */
    var filmstripCache by mutableStateOf<Map<Int, ImageBitmap>>(emptyMap())
        private set
    val captures = mutableStateListOf<CaptureItem>()
    var savingSpec by mutableStateOf<FrameSpec?>(null)

    private val previewDecoder = PreviewDecoder(context, info.uri)
    private val scrubDecoder = PreviewDecoder(context, info.uri)
    private val filmstripDecoder = PreviewDecoder(context, info.uri)
    private val finalRequests = Channel<Int>(Channel.CONFLATED)
    private val scrubRequests = Channel<Int>(Channel.CONFLATED)
    private var released = false
    private val jobs = mutableListOf<Job>()

    /** 拖拽 / 长按连发时供预览线程无锁读取：中途解出的帧也立刻上屏，而不是等松手后才刷新。 */
    @Volatile
    private var scrubFollow = false

    /** 正在播放视频：暂停帧预览解码，避免和播放器抢解码器与覆盖画面。 */
    @Volatile
    private var playbackActive = false

    private val coarseList: List<Int> = buildCoarseIndices()
    private val coarseSet: Set<Int> = coarseList.toSet()
    private val stripCache = LinkedHashMap<Int, ImageBitmap>(64, 0.75f, true)
    private val stripSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var stripWanted: List<Int> = coarseList

    val frameCount: Int get() = info.frameCount
    val currentPtsUs: Long get() = info.framePtsUs[frameIndex]

    init {
        stripSignal.trySend(Unit)
        jobs += scope.launch(Dispatchers.IO) { filmstripLoop() }
        // 拖拽 / 长按专用解码器：小尺寸、独立于最终高清预览，松手后的高清帧不用排在拖拽解码后面等
        jobs += scope.launch(Dispatchers.IO) {
            for (idx in scrubRequests) {
                if (released) break
                val pts = info.framePtsUs.getOrNull(idx) ?: continue
                val box = scrubBox()
                val bmp = scrubDecoder.frameAt(pts, box.first, box.second)
                if (released) break
                withContext(Dispatchers.Main.immediate) {
                    if (playbackActive || !scrubFollow) return@withContext
                    // 松手后只允许高清预览写屏：松手瞬间还在途的低清过程帧不能覆盖刚出来的清晰画面
                    if (bmp != null) {
                        preview = bmp.asImageBitmap()
                        previewFrameIndex = idx
                    } else if (idx == frameIndex) {
                        previewFrameIndex = idx
                    }
                    if (idx == frameIndex) previewLoading = false
                }
            }
        }
        // 停手后的高清预览
        jobs += scope.launch(Dispatchers.IO) {
            for (idx in finalRequests) {
                if (released) break
                val pts = info.framePtsUs.getOrNull(idx) ?: continue
                val box = previewBox()
                val bmp = previewDecoder.frameAt(pts, box.first, box.second)
                if (released) break
                withContext(Dispatchers.Main.immediate) {
                    if (playbackActive) return@withContext
                    if (idx == frameIndex) {
                        if (bmp != null && !scrubFollow) {
                            preview = bmp.asImageBitmap()
                            previewFrameIndex = idx
                        } else if (bmp == null) {
                            previewFrameIndex = idx
                        }
                        previewLoading = false
                    }
                }
            }
        }
        finalRequests.trySend(0)
    }

    private fun previewBox(): Pair<Int, Int> {
        val dw = info.displayWidth
        val dh = info.displayHeight
        val scale = minOf(1f, 1080f / maxOf(dw, dh).toFloat())
        return maxOf(1, (dw * scale).toInt()) to maxOf(1, (dh * scale).toInt())
    }

    private fun scrubBox(): Pair<Int, Int> {
        val dw = info.displayWidth
        val dh = info.displayHeight
        // 拖动时预览用 480 长边小图，解码/缩放/上屏都更快，松手后再补 1080 高清图
        val scale = minOf(1f, 480f / maxOf(dw, dh).toFloat())
        return maxOf(1, (dw * scale).toInt()) to maxOf(1, (dh * scale).toInt())
    }

    /** 开始/结束拖拽或长按连发：低清过程帧走独立解码器，松手后立刻并行解高清帧。 */
    fun updateScrubbing(active: Boolean) {
        scrubFollow = active
        if (scrubbing == active) return
        scrubbing = active
        if (active) {
            scrubRequests.trySend(frameIndex)
        } else {
            finalRequests.trySend(frameIndex)
        }
    }

    /** 请求胶片轴可见窗口需要的缩略图（按顺序补齐，已有缓存直接跳过）。 */
    fun requestFilmstrip(indices: List<Int>) {
        if (released) return
        stripWanted = indices
        stripSignal.trySend(Unit)
    }

    private fun buildCoarseIndices(): List<Int> {
        val n = 12
        val count = info.frameCount
        return List(n) { i -> if (count <= 1) 0 else ((count - 1).toLong() * i / (n - 1)).toInt() }
    }

    private suspend fun filmstripLoop() {
        val h = 96
        val w = Math.round(info.displayWidth.toFloat() * h / info.displayHeight).coerceIn(64, 320)
        while (!released) {
            // release() 会关闭 stripSignal 唤醒等待中的协程，用 receiveCatching 正常退出，避免关闭异常导致崩溃
            if (stripSignal.receiveCatching().isClosed) break
            val want = stripWanted
            for (idx in want) {
                // 有新的可见窗口请求就放弃旧队列，优先补齐当前画面
                if (released || stripWanted !== want) break
                if (stripCache.containsKey(idx)) continue
                val pts = info.framePtsUs.getOrNull(idx) ?: continue
                val bmp = filmstripDecoder.frameAt(pts, w, h) ?: continue
                if (released) return
                stripCache[idx] = bmp.asImageBitmap()
                trimStripCache()
                val snap = HashMap(stripCache)
                withContext(Dispatchers.Main.immediate) {
                    if (!released) filmstripCache = snap
                }
            }
        }
    }

    /** 高倍率放大后用户可能来回拖动很多窗口：只保留最近用到的若干张，全景 12 张常驻。 */
    private fun trimStripCache() {
        if (stripCache.size <= MAX_STRIP_CACHE) return
        val it = stripCache.entries.iterator()
        while (it.hasNext() && stripCache.size > MAX_STRIP_CACHE) {
            val e = it.next()
            if (e.key !in coarseSet) it.remove()
        }
    }

    fun seekToFrame(index: Int) {
        val c = index.coerceIn(0, info.frameCount - 1)
        if (c == frameIndex) return
        frameIndex = c
        if (scrubFollow) scrubRequests.trySend(c) else finalRequests.trySend(c)
    }

    fun step(delta: Int) = seekToFrame(frameIndex + delta)

    /** 播放器推进时只同步胶片轴/时间码，不触发逐帧预览解码。 */
    fun syncPlaybackFrame(index: Int) {
        val c = index.coerceIn(0, info.frameCount - 1)
        if (c != frameIndex) frameIndex = c
    }

    /** 开始播放：暂停预览解码，避免覆盖播放画面。 */
    fun beginPlayback() {
        playbackActive = true
        scrubFollow = false
        scrubbing = false
    }

    /** 暂停/播放结束：把当前播放位置同步回胶片轴，并补一张与预览框比例一致的高清帧。 */
    fun finishPlayback(index: Int) {
        val c = index.coerceIn(0, info.frameCount - 1)
        playbackActive = false
        scrubFollow = false
        scrubbing = false
        frameIndex = c
        // 标记当前预览还没就绪：暂停时界面会先冻结视频画面，等这一帧真正解出来再切回图片预览
        previewFrameIndex = -1
        finalRequests.trySend(c)
    }

    /** 长按步进时等当前帧的预览真正解出来再继续，最长等一会儿避免坏帧把连发卡死。 */
    suspend fun awaitPreviewForCurrent(timeoutMs: Long = 1200L) {
        val target = frameIndex
        withTimeoutOrNull(timeoutMs) {
            while (previewFrameIndex != target) delay(8L)
        }
    }

    fun release() {
        if (released) return
        released = true
        finalRequests.close()
        scrubRequests.close()
        stripSignal.close()
        jobs.forEach { it.cancel() }
        val s = scope
        s.launch(Dispatchers.IO) {
            previewDecoder.release()
            scrubDecoder.release()
            filmstripDecoder.release()
        }
    }

    private companion object {
        const val MAX_STRIP_CACHE = 240
    }
}