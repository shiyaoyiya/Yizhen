package com.yizhen.frame.session

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.yizhen.frame.media.FrameDecoderSession
import com.yizhen.frame.media.FrameExporter
import com.yizhen.frame.media.PreviewDecoder
import com.yizhen.frame.media.PtsIndexCache
import com.yizhen.frame.media.VideoProbe
import com.yizhen.frame.model.CaptureItem
import com.yizhen.frame.model.FrameSpec
import com.yizhen.frame.model.VideoInfo
import com.yizhen.frame.util.PerfLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** 一次视频取帧会话的 UI 状态与预览/胶片解码。退出视频即释放，不落库。 */
class FrameSession(
    context: Context,
    val info: VideoInfo,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    var frameIndex by mutableStateOf(0)
        private set
    /** 当前帧总数：索引建立前是估算值，索引完成后切换为精确值。 */
    var frameCount by mutableStateOf(info.frameCount)
        private set
    /** 精确 PTS 索引是否已就绪。 */
    var indexReady by mutableStateOf(false)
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
    /** 保存导出进行中：暂停预览/胶片解码，避免抢解码器（保存优先）。 */
    @Volatile
    var exportBusy: Boolean = false

    private data class FrameRequest(val index: Int, val generation: Int)

    private val previewDecoder = PreviewDecoder(context, info.uri)
    private val scrubDecoder = PreviewDecoder(context, info.uri)
    private val filmstripDecoder = PreviewDecoder(context, info.uri)
    private val decoderSession = FrameDecoderSession(appContext, info)
    private val finalRequests = Channel<FrameRequest>(Channel.CONFLATED)
    private val scrubRequests = Channel<FrameRequest>(Channel.CONFLATED)
    private var released = false
    private val jobs = mutableListOf<Job>()
    private val createdNanos = System.nanoTime()
    private var firstPreviewLogged = false
    private var firstStripLogged = false

    @Volatile
    private var generation = 0

    /** 拖拽 / 长按连发时供预览线程无锁读取：中途解出的帧也立刻上屏，而不是等松手后才刷新。 */
    @Volatile
    private var scrubFollow = false

    /** 正在播放视频：暂停帧预览解码，避免和播放器抢解码器与覆盖画面。 */
    @Volatile
    private var playbackActive = false

    private val indexSignal = CompletableDeferred<Unit>()
    private val firstPreviewSignal = CompletableDeferred<Unit>()

    @Volatile
    private var firstPreviewShown = false
    private val stripCache = LinkedHashMap<Int, ImageBitmap>(64, 0.75f, true)
    private val stripSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var stripWanted: List<Int> = coarseIndices()

    @Volatile
    private var prewarmToken = 0
    private var prewarmJob: Job? = null

    val currentPtsUs: Long get() = info.framePtsUs.getOrElse(frameIndex) { 0L }

    init {
        // 1) 后台建精确 PTS 索引（缓存命中直接秒回），不阻塞页面进入
        jobs += scope.launch(Dispatchers.IO) {
            val t0 = System.nanoTime()
            try {
                val cached = PtsIndexCache.load(appContext, info)
                if (cached != null) {
                    withContext(Dispatchers.Main.immediate) { applyExactIndex(cached) }
                    PerfLog.i("index ready cacheHit=${PerfLog.msSince(t0)}ms count=${cached.size}")
                } else {
                    val exact = VideoProbe.buildPtsIndex(appContext, info)
                    PtsIndexCache.save(appContext, info, exact)
                    withContext(Dispatchers.Main.immediate) { applyExactIndex(exact) }
                    PerfLog.i("index ready scan=${PerfLog.msSince(t0)}ms count=${exact.size}")
                }
            } catch (t: Throwable) {
                PerfLog.i("index failed ${PerfLog.msSince(t0)}ms ${t.javaClass.simpleName}: ${t.message}")
                withContext(Dispatchers.Main.immediate) {
                    if (!indexSignal.isCompleted) indexSignal.complete(Unit)
                    indexReady = true
                    schedulePrewarm()
                }
            }
        }

        // 2) 拖拽 / 长按专用解码器：小尺寸、独立于最终高清预览，松手后的高清帧不用排在拖拽解码后面等
        jobs += scope.launch(Dispatchers.IO) {
            for (req in scrubRequests) {
                if (released) break
                waitExportIdle()
                val pts = info.framePtsUs.getOrNull(req.index) ?: continue
                val box = scrubBox()
                val bmp = scrubDecoder.frameAt(pts, box.first, box.second, exact = req.index != 0)
                if (released) break
                withContext(Dispatchers.Main.immediate) {
                    if (req.generation != generation || playbackActive || !scrubFollow) return@withContext
                    if (bmp != null) {
                        preview = bmp.asImageBitmap()
                        previewFrameIndex = req.index
                        markFirstPreview()
                    } else if (req.index == frameIndex) {
                        previewFrameIndex = req.index
                    }
                    if (req.index == frameIndex) previewLoading = false
                }
            }
        }

        // 3) 停手后的高清预览
        jobs += scope.launch(Dispatchers.IO) {
            for (req in finalRequests) {
                if (released) break
                waitExportIdle()
                val pts = info.framePtsUs.getOrNull(req.index) ?: continue
                val box = previewBox()
                // 第 0 帧一定是同步帧，直接取最近关键帧更快且仍是精确的同一帧
                val bmp = previewDecoder.frameAt(pts, box.first, box.second, exact = req.index != 0)
                if (released) break
                withContext(Dispatchers.Main.immediate) {
                    if (req.generation != generation || playbackActive) return@withContext
                    if (req.index == frameIndex) {
                        if (bmp != null && !scrubFollow) {
                            preview = bmp.asImageBitmap()
                            previewFrameIndex = req.index
                            if (!firstPreviewLogged) {
                                firstPreviewLogged = true
                                PerfLog.i("firstPreview=${PerfLog.msSince(createdNanos)}ms index=${req.index}")
                            }
                        } else if (bmp == null) {
                            previewFrameIndex = req.index
                        }
                        previewLoading = false
                        markFirstPreview()
                    }
                }
            }
        }

        // 4) 胶片缩略图：等精确索引与首帧预览都就绪后再开始，避免和首帧抢解码器/带宽
        jobs += scope.launch(Dispatchers.IO) {
            indexSignal.await()
            withTimeoutOrNull(3000L) { firstPreviewSignal.await() }
            filmstripLoop()
        }

        finalRequests.trySend(FrameRequest(0, generation))
    }

    private suspend fun waitExportIdle() {
        while (exportBusy && !released) delay(12)
    }

    private fun coarseIndices(): List<Int> {
        val count = info.frameCount.coerceAtLeast(1)
        val n = minOf(count, 12)
        return List(n) { i -> if (count <= 1) 0 else ((count - 1).toLong() * i / (n - 1)).toInt() }
    }

    private fun applyExactIndex(exact: LongArray) {
        if (released || exact.isEmpty()) {
            if (!indexSignal.isCompleted) indexSignal.complete(Unit)
            indexReady = true
            return
        }
        val oldPts = info.framePtsUs.getOrNull(frameIndex) ?: 0L
        val newIdx = nearestIndex(exact, oldPts)
        generation++
        val gen = generation
        info.timeline.ptsUs = exact
        frameCount = exact.size
        frameIndex = newIdx
        previewFrameIndex = if (preview != null) newIdx else -1
        indexReady = true
        stripCache.clear()
        filmstripCache = emptyMap()
        finalRequests.trySend(FrameRequest(newIdx, gen))
        stripWanted = coarseIndices()
        stripSignal.trySend(Unit)
        if (!indexSignal.isCompleted) indexSignal.complete(Unit)
        schedulePrewarm()
    }

    suspend fun awaitIndexReady() {
        indexSignal.await()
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
        val req = FrameRequest(frameIndex, generation)
        if (active) {
            scrubRequests.trySend(req)
        } else {
            previewLoading = true
            finalRequests.trySend(req)
        }
    }

    /** 请求胶片轴可见窗口需要的缩略图（按顺序补齐，已有缓存直接跳过）。 */
    fun requestFilmstrip(indices: List<Int>) {
        if (released) return
        stripWanted = indices
        stripSignal.trySend(Unit)
    }

    private suspend fun filmstripLoop() {
        val h = 96
        val w = Math.round(info.displayWidth.toFloat() * h / info.displayHeight).coerceIn(64, 320)
        while (!released) {
            // release() 会关闭 stripSignal 唤醒等待中的协程，用 receiveCatching 正常退出，避免关闭异常导致崩溃
            if (stripSignal.receiveCatching().isClosed) break
            val want = stripWanted
            val gen = generation
            for (idx in want) {
                // 有新的可见窗口请求就放弃旧队列，优先补齐当前画面
                if (released || stripWanted !== want || gen != generation) break
                if (stripCache.containsKey(idx)) continue
                // 胶片缩略图最低优先级：预览刷新、拖拽/长按、保存或播放进行时先让路，避免和预览抢解码器
                while (!released && gen == generation &&
                    (exportBusy || playbackActive || scrubFollow || previewLoading || previewFrameIndex != frameIndex)
                ) {
                    delay(30L)
                }
                if (released || stripWanted !== want || gen != generation) break
                val pts = info.framePtsUs.getOrNull(idx) ?: continue
                val bmp = filmstripDecoder.frameAt(pts, w, h) ?: continue
                if (released) return
                stripCache[idx] = bmp.asImageBitmap()
                trimStripCache()
                if (!firstStripLogged) {
                    firstStripLogged = true
                    PerfLog.i("firstStripThumb=${PerfLog.msSince(createdNanos)}ms")
                }
                val snap = HashMap(stripCache)
                withContext(Dispatchers.Main.immediate) {
                    if (!released && gen == generation) filmstripCache = snap
                }
            }
        }
    }

    /** 高倍率放大后用户可能来回拖动很多窗口：只保留最近用到的若干张，全景 12 张常驻。 */
    private fun trimStripCache() {
        if (stripCache.size <= MAX_STRIP_CACHE) return
        val coarse = coarseIndices().toSet()
        val it = stripCache.entries.iterator()
        while (it.hasNext() && stripCache.size > MAX_STRIP_CACHE) {
            val e = it.next()
            if (e.key !in coarse) it.remove()
        }
    }

    fun seekToFrame(index: Int) {
        val c = index.coerceIn(0, frameCount - 1)
        if (c == frameIndex) return
        frameIndex = c
        previewLoading = true
        val req = FrameRequest(c, generation)
        if (scrubFollow) scrubRequests.trySend(req) else finalRequests.trySend(req)
        schedulePrewarm()
    }

    /** ±秒步进：以当前帧 PTS 为基准，跳到 ±deltaSec 秒处最近的一帧（越界夹到首/尾帧）。 */
    fun stepSeconds(deltaSec: Int) {
        val pts = info.framePtsUs
        if (pts.isEmpty()) return
        val cur = pts.getOrElse(frameIndex) { pts[0] }
        val target = cur + deltaSec.toLong() * 1_000_000L
        val idx = nearestIndex(pts, target)
        seekToFrame(idx)
    }

    private fun nearestIndex(pts: LongArray, targetPtsUs: Long): Int {
        if (pts.isEmpty()) return 0
        var lo = 0
        var hi = pts.size - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (pts[mid] < targetPtsUs) lo = mid + 1 else hi = mid
        }
        if (lo > 0 && abs(pts[lo - 1] - targetPtsUs) <= abs(pts[lo] - targetPtsUs)) return lo - 1
        return lo
    }

    /** 播放器推进时只同步胶片轴/时间码，不触发逐帧预览解码。 */
    fun syncPlaybackFrame(index: Int) {
        val c = index.coerceIn(0, frameCount - 1)
        if (c != frameIndex) frameIndex = c
    }

    /** 开始播放：暂停预览解码，避免覆盖播放画面。 */
    fun beginPlayback() {
        playbackActive = true
        scrubFollow = false
        scrubbing = false
        cancelPrewarm()
    }

    /** 暂停/播放结束：把当前播放位置同步回胶片轴，并补一张与预览框比例一致的高清帧。 */
    fun finishPlayback(index: Int) {
        val c = index.coerceIn(0, frameCount - 1)
        playbackActive = false
        scrubFollow = false
        scrubbing = false
        frameIndex = c
        // 标记当前预览还没就绪：暂停时界面会先冻结视频画面，等这一帧真正解出来再切回图片预览
        previewFrameIndex = -1
        previewLoading = true
        finalRequests.trySend(FrameRequest(c, generation))
        schedulePrewarm()
    }

    /** 导出当前帧：走常驻热解码会话，保存优先并暂停其他解码由调用方设置 exportBusy。 */
    suspend fun exportJpeg(ptsUs: Long, spec: FrameSpec, quality: Int): FrameExporter.JpegResult {
        return decoderSession.exportJpeg(ptsUs, spec, quality)
    }

    /** 保存优先：置忙时立刻取消预热并让预览/胶片解码让路；结束后恢复当前帧预览与预热。 */
    fun changeExportBusy(busy: Boolean) {
        exportBusy = busy
        if (busy) {
            cancelPrewarm()
        } else {
            finalRequests.trySend(FrameRequest(frameIndex, generation))
            schedulePrewarm()
        }
    }

    fun cancelPrewarm() {
        prewarmToken++
        prewarmJob?.cancel()
        prewarmJob = null
    }

    private fun markFirstPreview() {
        if (!firstPreviewShown) {
            firstPreviewShown = true
            if (!firstPreviewSignal.isCompleted) firstPreviewSignal.complete(Unit)
        }
    }

    /** 停留 300ms 且非播放/非保存时，后台预热当前帧，让下一次保存几乎即时。 */
    private fun schedulePrewarm() {
        prewarmToken++
        prewarmJob?.cancel()
        if (released) return
        val token = prewarmToken
        val idx = frameIndex
        prewarmJob = scope.launch(Dispatchers.IO) {
            // 首帧预览还没出来时先不抢解码器；当前帧预览未就绪也不算空闲，等预览落屏后再计时 300ms
            if (!firstPreviewShown) withTimeoutOrNull(3000L) { firstPreviewSignal.await() }
            withTimeoutOrNull(1500L) {
                while (!released && previewFrameIndex != idx) delay(15L)
            }
            delay(300)
            if (released || exportBusy || playbackActive || token != prewarmToken || decoderSession.isClosing) return@launch
            val pts = info.framePtsUs.getOrNull(idx) ?: return@launch
            decoderSession.preload(pts) {
                released || exportBusy || playbackActive || token != prewarmToken ||
                    decoderSession.isClosing
            }
        }
    }

    /** 长按步进时等当前帧的预览真正解出来再继续，最长等一会儿避免坏帧把连发卡死。 */
    suspend fun awaitPreviewForCurrent(timeoutMs: Long = 1500L) {
        val target = frameIndex
        withTimeoutOrNull(timeoutMs) {
            while (previewFrameIndex != target) delay(8L)
        }
    }

    fun release() {
        if (released) return
        released = true
        cancelPrewarm()
        decoderSession.requestClose()
        finalRequests.close()
        scrubRequests.close()
        stripSignal.close()
        jobs.forEach { it.cancel() }
        val target = decoderSession
        CoroutineScope(Dispatchers.IO).launch {
            previewDecoder.release()
            scrubDecoder.release()
            filmstripDecoder.release()
            target.release()
        }
    }

    private companion object {
        const val MAX_STRIP_CACHE = 240
    }
}