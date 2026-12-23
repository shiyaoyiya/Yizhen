package com.yizhen.frame.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.yizhen.frame.R
import com.yizhen.frame.media.VideoPlaybackController
import com.yizhen.frame.model.FrameSpec
import com.yizhen.frame.model.OutputSize
import com.yizhen.frame.model.OutputSizes
import com.yizhen.frame.session.FrameSession
import com.yizhen.frame.util.TimeCodes
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Composable
fun WorkspaceScreen(
    session: FrameSession,
    onBack: () -> Unit,
    onStep: (Int) -> Unit,
    onSeek: (Int) -> Unit,
    onScrub: (Boolean) -> Unit,
    onSave: (FrameSpec) -> Unit,
) {
    val info = session.info
    val frameCount = session.frameCount
    val frameIndex = session.frameIndex
    val indexReady = session.indexReady
    val savingSpec = session.savingSpec
    val context = LocalContext.current

    // 胶片轴缩放：取帧游标固定在正中，胶片条随缩放变宽/变窄
    val maxIndex = (frameCount - 1).coerceAtLeast(1)
    val maxZoom = remember(frameCount) { maxOf(1f, maxIndex / MIN_VISIBLE_SPAN) }
    // 按视频帧率给一个顺手的初始放大倍率：30fps→5×，60fps→2.5×（150 / fps），并限制在可放大范围内
    val autoZoom = remember(frameCount, info.fps, maxZoom) {
        val fps = info.fps.takeIf { it in 1.0..1000.0 } ?: 30.0
        (150.0 / fps).toFloat().coerceIn(1f, maxZoom)
    }
    var stripZoom by remember(frameCount, autoZoom) { mutableFloatStateOf(autoZoom) }

    // 播放预览：Image 始终垫在底层，TextureView 等首帧真正渲染后再显示，避免起播闪黑；
    // 暂停时冻结视频画面，等同一帧的高清预览解出来再无缝切回 Image，避免先拉伸再恢复
    var playbackVisible by remember(session) { mutableStateOf(false) }
    var playing by remember(session) { mutableStateOf(false) }
    var pauseHidePending by remember(session) { mutableStateOf(false) }
    val playback = remember(session) { VideoPlaybackController(context, session.info) }
    DisposableEffect(session) {
        onDispose { playback.release() }
    }

    fun playbackIndexNow(): Int {
        if (playback.completed) return frameCount - 1
        if (playback.errored) return session.frameIndex
        return playback.frameIndexForPosition(playback.currentPositionMs())
    }

    fun pausePlayback() {
        if (!playbackVisible || !playing) return
        val failed = playback.errored
        val idx = playbackIndexNow()
        playback.pause()
        playing = false
        if (failed) {
            pauseHidePending = false
            playbackVisible = false
        } else {
            pauseHidePending = true
        }
        session.finishPlayback(idx)
    }

    /** 拖动胶片轴、长按 ±1 等交互：立即退出播放画面并同步当前播放位置。 */
    fun stopPlaybackForInteraction() {
        if (!playbackVisible) return
        val wasPlaying = playing
        val idx = if (wasPlaying) playbackIndexNow() else session.frameIndex
        playback.pause()
        playing = false
        pauseHidePending = false
        playbackVisible = false
        if (wasPlaying) session.finishPlayback(idx)
    }

    fun startPlayback() {
        if (savingSpec != null) return
        val wasPausedLayer = playbackVisible
        val atEnd = session.frameIndex >= frameCount - 1
        val startIdx = if (atEnd) 0 else session.frameIndex
        if (startIdx != session.frameIndex) session.syncPlaybackFrame(startIdx)
        pauseHidePending = false
        session.beginPlayback()
        playing = true
        // 暂停时播放器还在原地，直接继续播，不重新 seek，避免闪一下黑屏
        if (wasPausedLayer && !atEnd && !playback.completed && !playback.errored && playback.resume()) {
            return
        }
        playbackVisible = true
        playback.startFrom(info.framePtsUs.getOrElse(startIdx) { 0L })
    }

    // 播放期间按当前播放位置同步胶片轴与时间码；播完或出错就自动进入暂停态
    LaunchedEffect(playbackVisible, playing) {
        if (!playbackVisible || !playing) return@LaunchedEffect
        while (playbackVisible && playing) {
            delay(40)
            if (!playbackVisible || !playing) break
            if (playback.completed || playback.errored) {
                pausePlayback()
                break
            }
            if (playback.playing) {
                session.syncPlaybackFrame(playback.frameIndexForPosition(playback.currentPositionMs()))
            }
        }
    }

    // 暂停后等这一帧真正解出来，再撤掉上层 TextureView；此时底层 Image 已经是同一帧的高清图
    LaunchedEffect(playbackVisible, playing, pauseHidePending, session.previewFrameIndex, session.frameIndex) {
        if (playbackVisible && !playing && pauseHidePending &&
            session.previewFrameIndex == session.frameIndex
        ) {
            pauseHidePending = false
            playbackVisible = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // 顶栏：返回 + 文件名 + 视频规格（规格条可横向滑动）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = {
                if (playbackVisible) stopPlaybackForInteraction()
                onBack()
            }) {
                Icon(
                    painter = painterResource(R.drawable.ic_back),
                    contentDescription = "返回",
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = info.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.height(2.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    InfoChip(info.containerLabel)
                    InfoChip(info.codecLabel)
                    InfoChip("${info.displayWidth}×${info.displayHeight}")
                    InfoChip(com.yizhen.frame.util.FormatLabels.fps(info.fps))
                    InfoChip(com.yizhen.frame.util.FormatLabels.duration(info.durationUs))
                    InfoChip(com.yizhen.frame.util.FormatLabels.bitrate(info.bitrateBps))
                    InfoChip(info.hdrLabel, highlight = info.isHdr)
                    if (info.rotationDegrees != 0) InfoChip("旋转 ${info.rotationDegrees}°")
                }
            }
        }

        // 预览区
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 12.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            val preview = session.preview
            if (preview != null) {
                Image(
                    bitmap = preview,
                    contentDescription = "当前帧",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                )
            }
            if (playbackVisible) {
                PlaybackLayer(
                    control = playback,
                    videoWidth = info.displayWidth,
                    videoHeight = info.displayHeight,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (!playbackVisible && session.previewLoading && preview == null) {
                CircularProgressIndicator(
                    color = YizhenYellow,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(38.dp),
                )
            }
        }

        // 底部取帧面板
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            tonalElevation = 3.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
            ) {
                // 播放按钮 + 胶片缩略图轴：游标固定在正中，左右拖动胶片条选帧；双指捏合/双击缩放
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PlayPauseButton(
                        playing = playing,
                        enabled = savingSpec == null,
                        onClick = { if (playing) pausePlayback() else startPlayback() },
                    )
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.weight(1f)) {
                        FilmstripRow(
                            stripCache = session.filmstripCache,
                            frameIndex = frameIndex,
                            frameCount = frameCount,
                            zoom = stripZoom,
                            fitZoom = autoZoom,
                            maxZoom = maxZoom,
                            onZoomChange = { stripZoom = it },
                            onRequestStrip = { session.requestFilmstrip(it) },
                            onScrubStart = {
                                if (playbackVisible) stopPlaybackForInteraction()
                                onScrub(true)
                            },
                            onScrubTo = { onSeek(it) },
                            onScrubEnd = { onScrub(false) },
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                // 时间码 + ±1 秒步进
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = TimeCodes.display(info, frameIndex),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (indexReady) "第 ${frameIndex + 1} 帧 / 共 $frameCount 帧" else "正在统计帧数…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HoldRepeatButton(
                        text = "1 秒",
                        iconRes = R.drawable.ic_remove,
                        enabled = frameIndex > 0 && savingSpec == null,
                        onTrigger = { onStep(-1) },
                        onHoldStart = {
                            if (playbackVisible) stopPlaybackForInteraction()
                            onScrub(true)
                        },
                        onHoldEnd = { onScrub(false) },
                        waitForPreview = { session.awaitPreviewForCurrent() },
                    )
                    Spacer(Modifier.width(8.dp))
                    HoldRepeatButton(
                        text = "1 秒",
                        iconRes = R.drawable.ic_add,
                        enabled = frameIndex < frameCount - 1 && savingSpec == null,
                        onTrigger = { onStep(1) },
                        onHoldStart = {
                            if (playbackVisible) stopPlaybackForInteraction()
                            onScrub(true)
                        },
                        onHoldEnd = { onScrub(false) },
                        waitForPreview = { session.awaitPreviewForCurrent() },
                    )
                }

                Spacer(Modifier.height(10.dp))

                // 两枚规格保存按钮
                val size1080 = OutputSizes.displaySize(info, FrameSpec.HD1080)
                val sizeNative = OutputSizes.displaySize(info, FrameSpec.NATIVE)
                val below = OutputSizes.below1080(info)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SaveButton(
                        title = "保存 1080",
                        size = size1080,
                        subtitle = if (below) "源低于1080 · 原尺寸 ${size1080.width}×${size1080.height}" else "${size1080.width}×${size1080.height}",
                        saving = savingSpec == FrameSpec.HD1080,
                        enabled = savingSpec == null,
                        primary = false,
                        onClick = {
                            if (playbackVisible && playing) pausePlayback()
                            onSave(FrameSpec.HD1080)
                        },
                        modifier = Modifier.weight(1f),
                    )
                    SaveButton(
                        title = "保存 原生",
                        size = sizeNative,
                        subtitle = "${sizeNative.width}×${sizeNative.height}",
                        saving = savingSpec == FrameSpec.NATIVE,
                        enabled = savingSpec == null,
                        primary = true,
                        onClick = {
                            if (playbackVisible && playing) pausePlayback()
                            onSave(FrameSpec.NATIVE)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoChip(text: String, highlight: Boolean = false) {
    val bg = if (highlight) YizhenYellow else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (highlight) YizhenInk else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(shape = RoundedCornerShape(6.dp), color = bg) {
        Text(
            text = text,
            color = fg,
            fontSize = 10.sp,
            fontWeight = if (highlight) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            maxLines = 1,
        )
    }
}

/** 最大放大时视口内保留的帧间隔数：放大到 5 格左右时拖一格约 1/5 屏宽，适合精确选帧。 */
private const val MIN_VISIBLE_SPAN = 5f

/** 胶片轴最多同时绘制的格子数（极端长视频在 1× 时用多个帧合成一格，放大后逐步拆成单帧）。 */
private const val STRIP_MAX_CELLS = 120

/** 一次最多向解码器请求的缩略图数量。 */
private const val STRIP_MAX_REQUESTS = 64

/**
 * 胶片轴当前每个绘制格子代表多少帧。
 * 1× 时长视频把多帧合成一格以保证格子数量可控；放大时用 base / sqrt(zoom) 逐步拆成更细的格子，
 * 直到 1 格 = 1 帧，这样放大过程中格距和可见帧数都持续朝正确方向变化。
 */
private fun stripBlockFrames(frameCount: Int, zoom: Float): Int {
    val base = ceil(frameCount / STRIP_MAX_CELLS.toFloat()).toInt().coerceAtLeast(1)
    if (base <= 1) return 1
    return maxOf(1, (base / sqrt(zoom.coerceAtLeast(1f))).roundToInt())
}

/** 当前可见范围内需要请求的缩略图帧索引，按离选中帧由近到远排序，优先补齐中间。 */
private fun stripRequestIndices(
    frameCount: Int,
    center: Int,
    span: Float,
    maxIndex: Int,
    zoom: Float,
): List<Int> {
    if (frameCount <= 1 || span <= 0f) return listOf(center.coerceIn(0, maxIndex))
    val k = stripBlockFrames(frameCount, zoom)
    val totalBlocks = ceil(frameCount / k.toFloat()).toInt().coerceAtLeast(1)
    val lo = (center - span / 2f).coerceIn(0f, maxIndex.toFloat())
    val hi = (center + span / 2f).coerceIn(0f, maxIndex.toFloat())
    val first = floor((lo + 0.5f) / k).toInt().coerceIn(0, totalBlocks - 1)
    val last = floor((hi + 0.5f) / k).toInt().coerceIn(0, totalBlocks - 1)
    fun repOf(block: Int): Int {
        val s = block * k
        val e = minOf(s + k - 1, maxIndex)
        return (s + (e - s) / 2).coerceIn(0, maxIndex)
    }
    val count = last - first + 1
    val stride = maxOf(1, ceil(count / STRIP_MAX_REQUESTS.toFloat()).toInt())
    val res = mutableListOf<Int>()
    var b = first
    while (b <= last) {
        res.add(repOf(b))
        b += stride
    }
    val centerBlock = (center / k).coerceIn(first, last)
    res.add(repOf(centerBlock))
    res.add(center.coerceIn(0, maxIndex))
    return res.distinct().sortedBy { abs(it - center) }
}

/** 目标帧还没解码出来时，先用缓存里离它最近的一张顶着，避免出现黑块。 */
private fun nearestStripThumb(cache: Map<Int, ImageBitmap>, target: Int): ImageBitmap? {
    var bestKey: Int? = null
    for (k in cache.keys) {
        if (bestKey == null || abs(k - target) < abs(bestKey - target)) bestKey = k
    }
    return bestKey?.let { cache[it] }
}

/**
 * 缩放式胶片轴：黄色取帧游标固定在正中，胶片条在游标下方左右移动。
 * - 左右拖动胶片条：胶片内容跟手移动，游标压住的那一帧即当前帧；
 * - 双指捏合 / 双击：缩放胶片条本身，放大后每帧距离变宽、屏幕里显示的帧数变少；
 * - 默认 1×：整条视频铺在胶片条上，起始第 0 帧就在正中的游标下（左侧留空）。
 */
@Composable
private fun FilmstripRow(
    stripCache: Map<Int, ImageBitmap>,
    frameIndex: Int,
    frameCount: Int,
    zoom: Float,
    fitZoom: Float,
    maxZoom: Float,
    onZoomChange: (Float) -> Unit,
    onRequestStrip: (List<Int>) -> Unit,
    onScrubStart: () -> Unit,
    onScrubTo: (Int) -> Unit,
    onScrubEnd: () -> Unit,
) {
    val currentStart by rememberUpdatedState(onScrubStart)
    val currentTo by rememberUpdatedState(onScrubTo)
    val currentEnd by rememberUpdatedState(onScrubEnd)
    val currentRequest by rememberUpdatedState(onRequestStrip)
    val currentZoom by rememberUpdatedState(onZoomChange)
    val latestZoom by rememberUpdatedState(zoom)
    val latestFrameIndex by rememberUpdatedState(frameIndex)
    val maxIndex = (frameCount - 1).coerceAtLeast(1)
    val span = maxIndex / zoom.coerceAtLeast(1f)

    // 胶片条的连续中心位置（单位：帧）：拖动时手指可以把它带到两帧之间，松手再吸附到整数帧
    val visualCenter = remember(frameCount) { mutableFloatStateOf(frameIndex.toFloat()) }
    val dragging = remember { mutableStateOf(false) }

    // 外部换帧（±1 秒、跳帧）时，胶片条跟着把选中帧送回正中游标下
    LaunchedEffect(frameIndex, frameCount) {
        if (!dragging.value) visualCenter.floatValue = frameIndex.toFloat()
    }

    // 当前可见范围变化后补齐需要的缩略图
    LaunchedEffect(frameIndex, zoom, frameCount) {
        delay(70)
        currentRequest(stripRequestIndices(frameCount, frameIndex, maxIndex / zoom.coerceAtLeast(1f), maxIndex, zoom))
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black)
            .then(
                if (frameCount > 1) {
                    Modifier.pointerInput(frameCount, maxZoom) {
                        val slop = 8.dp.toPx()
                        var lastTapUp = 0L
                        var lastTapX = 0f
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val w = size.width.coerceAtLeast(1).toFloat()
                            var z = latestZoom
                            var dragActive = false
                            var dragStartX = down.position.x
                            var startCenter = latestFrameIndex.toFloat()
                            var pinched = false
                            var doubleHandled = false
                            var moved = 0f
                            var lastX = down.position.x
                            var lastSnapped = latestFrameIndex.coerceIn(0, maxIndex)

                            // 双击：在自动默认倍率与最大放大之间切换；选中帧一直在正中，所以缩放前后不跑位
                            val half = fitZoom.coerceIn(1f, maxZoom)
                            val isDoubleTap = maxZoom > half + 0.02f &&
                                down.uptimeMillis - lastTapUp in 0..300 &&
                                abs(down.position.x - lastTapX) <= 80f
                            if (isDoubleTap) {
                                val nz = if (z > half + 0.02f) half else maxZoom
                                z = nz
                                currentZoom(nz)
                                lastTapUp = 0L
                                doubleHandled = true
                            }

                            try {
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val pressed = ev.changes.filter { it.pressed }
                                    if (pressed.isEmpty()) {
                                        val up = ev.changes.maxOfOrNull { it.uptimeMillis } ?: down.uptimeMillis
                                        if (!pinched && !doubleHandled && moved < 24f && up - down.uptimeMillis < 260L) {
                                            lastTapUp = up
                                            lastTapX = lastX
                                        }
                                        break
                                    }
                                    if (pressed.size >= 2) {
                                        // 双指捏合：游标固定在正中，所以围绕当前选中帧直接缩放胶片条
                                        val zd = ev.calculateZoom()
                                        if (zd != 1f) {
                                            val nz = (z * zd).coerceIn(1f, maxZoom)
                                            if (nz != z) {
                                                z = nz
                                                currentZoom(nz)
                                            }
                                        }
                                        pinched = true
                                        ev.changes.forEach { it.consume() }
                                    } else if (!pinched && !doubleHandled) {
                                        val ch = pressed[0]
                                        val x = ch.position.x
                                        moved = maxOf(moved, abs(x - down.position.x))
                                        lastX = x
                                        if (!dragActive && abs(x - down.position.x) > slop) {
                                            dragActive = true
                                            dragStartX = x
                                            startCenter = lastSnapped.toFloat()
                                            dragging.value = true
                                            currentStart()
                                        }
                                        if (dragActive) {
                                            // 放大后每帧占的像素更多，同样的手指位移只走更少的帧
                                            val pxPerFrame = (w * z / maxIndex.toFloat()).coerceAtLeast(0.0001f)
                                            val pos = (startCenter - (x - dragStartX) / pxPerFrame)
                                                .coerceIn(0f, maxIndex.toFloat())
                                            visualCenter.floatValue = pos
                                            val snapped = pos.roundToInt().coerceIn(0, maxIndex)
                                            if (snapped != lastSnapped) {
                                                lastSnapped = snapped
                                                currentTo(snapped)
                                            }
                                        }
                                        ch.consume()
                                    } else {
                                        // 捏合过程及松开一指后的剩余手势不选帧，避免松手瞬间跳帧
                                        pressed.forEach { it.consume() }
                                    }
                                }
                            } finally {
                                if (dragActive) {
                                    currentEnd()
                                    visualCenter.floatValue = lastSnapped.toFloat()
                                    dragging.value = false
                                }
                            }
                        }
                    }
                } else Modifier
            ),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val heightPx = h.roundToInt().coerceAtLeast(1)
            val center = visualCenter.floatValue
            val blockFrames = stripBlockFrames(frameCount, zoom)
            val totalBlocks = ceil(frameCount / blockFrames.toFloat()).toInt().coerceAtLeast(1)
            val lo = center - span / 2f
            val hi = center + span / 2f
            val pxPerFrame = w / span.coerceAtLeast(0.001f)
            val centerX = w / 2f

            val firstBlock = floor((lo + 0.5f) / blockFrames).toInt().coerceIn(0, totalBlocks - 1)
            val lastBlock = floor((hi + 0.5f) / blockFrames).toInt().coerceIn(0, totalBlocks - 1)
            for (b in firstBlock..lastBlock) {
                val startFrame = b * blockFrames
                if (startFrame > maxIndex) break
                val endFrame = minOf(startFrame + blockFrames - 1, maxIndex)
                val leftWorld = startFrame - 0.5f
                val rightWorld = endFrame + 0.5f
                if (rightWorld < lo || leftWorld > hi) continue

                val xL = centerX + (leftWorld - center) * pxPerFrame
                val xR = centerX + (rightWorld - center) * pxPerFrame
                val dL = xL.roundToInt()
                val dR = xR.roundToInt().coerceAtLeast(dL + 1)
                val gap = if (dR - dL > 4) 1 else 0
                val dstW = (dR - dL - gap).coerceAtLeast(1)
                val rep = (startFrame + (endFrame - startFrame) / 2).coerceIn(0, maxIndex)
                val bmp = stripCache[rep] ?: nearestStripThumb(stripCache, rep)
                if (bmp != null) {
                    val bw = bmp.width.toFloat()
                    val bh = bmp.height.toFloat()
                    val scale = maxOf(dstW / bw, heightPx / bh)
                    val srcW = (dstW / scale).roundToInt().coerceIn(1, bmp.width)
                    val srcH = (heightPx / scale).roundToInt().coerceIn(1, bmp.height)
                    val srcX = ((bmp.width - srcW) / 2).coerceAtLeast(0)
                    val srcY = ((bmp.height - srcH) / 2).coerceAtLeast(0)
                    drawImage(
                        image = bmp,
                        srcOffset = IntOffset(srcX, srcY),
                        srcSize = IntSize(srcW, srcH),
                        dstOffset = IntOffset(dL, 0),
                        dstSize = IntSize(dstW, heightPx),
                        filterQuality = FilterQuality.Low,
                    )
                } else {
                    drawRect(
                        color = Color(0xFF232320),
                        topLeft = Offset(dL.toFloat(), 0f),
                        size = Size(dstW.toFloat(), h),
                    )
                }
            }

            // 固定在正中的取帧游标：深色描边让它在黄色/浅色缩略图上也能看清
            val cursorW = 3.dp.toPx()
            val cursorBackW = 5.dp.toPx()
            drawRoundRect(
                color = Color.Black.copy(alpha = 0.55f),
                topLeft = Offset(centerX - cursorBackW / 2f, 0f),
                size = Size(cursorBackW, h),
                cornerRadius = CornerRadius(cursorBackW / 2f, cursorBackW / 2f),
            )
            drawRoundRect(
                color = YizhenYellow,
                topLeft = Offset(centerX - cursorW / 2f, 0f),
                size = Size(cursorW, h),
                cornerRadius = CornerRadius(cursorW / 2f, cursorW / 2f),
            )
        }

        // 放大后右上角提示当前倍率
        if (zoom > 1.02f) {
            val zoomLabel = if (zoom >= 9.95f) "${zoom.roundToInt()}×" else "%.1f×".format(zoom)
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 3.dp, end = 3.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            ) {
                Text(
                    text = zoomLabel,
                    color = YizhenYellow,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun PlayPauseButton(
    playing: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (enabled) YizhenYellow else YizhenYellow.copy(alpha = 0.45f)
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(bg)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
            contentDescription = if (playing) "暂停" else "播放",
            tint = YizhenInk,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun PlaybackLayer(
    control: VideoPlaybackController,
    videoWidth: Int,
    videoHeight: Int,
    modifier: Modifier = Modifier,
) {
    val viewState = remember { mutableStateOf<FitTextureView?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            viewState.value?.let { control.detach(it) }
            viewState.value = null
        }
    }
    AndroidView(
        factory = { ctx ->
            FitTextureView(ctx).also { v ->
                // 首帧真正渲染前保持透明，让底下已经显示好的当前帧继续顶着，起播不会闪黑
                v.alpha = 0f
                v.setVideoSize(videoWidth, videoHeight)
                viewState.value = v
                control.attach(v) {
                    v.alpha = 1f
                }
            }
        },
        modifier = modifier,
    )
}

@Composable
private fun HoldRepeatButton(
    text: String,
    iconRes: Int,
    enabled: Boolean,
    onTrigger: () -> Unit,
    onHoldStart: () -> Unit = {},
    onHoldEnd: () -> Unit = {},
    waitForPreview: (suspend () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val currentTrigger by rememberUpdatedState(onTrigger)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentHoldStart by rememberUpdatedState(onHoldStart)
    val currentHoldEnd by rememberUpdatedState(onHoldEnd)
    val currentWait by rememberUpdatedState(waitForPreview)
    var holding by remember { mutableStateOf(false) }

    // 按下瞬间立即触发一次；持续按住 380ms 后连发。每走一帧等预览真正解出来再走下一帧，
    // 这样长按期间画面会逐帧跟着刷新，而不是时间码跑完、松手后才显示最终帧。
    LaunchedEffect(holding) {
        if (holding) {
            delay(380)
            var interval = 95L
            while (holding && currentEnabled) {
                currentTrigger()
                currentWait?.invoke()
                if (!holding) break
                delay(interval)
                interval = (interval - 12).coerceAtLeast(50)
            }
        }
    }

    val fg = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
    Box(
        modifier = modifier
            .height(46.dp)
            .clip(RoundedCornerShape(23.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(
                if (enabled) {
                    Modifier.pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            if (currentEnabled) {
                                currentHoldStart()
                                currentTrigger()
                                holding = true
                                try {
                                    waitForUpOrCancellation()
                                } finally {
                                    holding = false
                                    currentHoldEnd()
                                }
                            }
                        }
                    }
                } else Modifier
            )
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(18.dp),
            )
            Text(text = text, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = fg)
        }
    }
}

@Composable
private fun SaveButton(
    title: String,
    size: OutputSize,
    subtitle: String,
    saving: Boolean,
    enabled: Boolean,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (primary) YizhenYellow else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (primary) YizhenInk else MaterialTheme.colorScheme.onSurface
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(modifier = Modifier.height(26.dp), contentAlignment = Alignment.Center) {
            if (saving) {
                CircularProgressIndicator(
                    color = fg,
                    strokeWidth = 2.5.dp,
                    modifier = Modifier.size(22.dp),
                )
            } else {
                Text(
                    text = title,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = fg.copy(alpha = if (enabled) 1f else 0.5f),
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = subtitle,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            color = fg.copy(alpha = if (enabled) 0.78f else 0.4f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

