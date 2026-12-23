package com.yizhen.frame

import android.app.Activity
import android.net.Uri
import com.yizhen.frame.media.VideoProbe
import com.yizhen.frame.model.FrameSpec
import com.yizhen.frame.session.FrameSession
import com.yizhen.frame.util.PerfLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 仅由 adb 显式 `com.yizhen.frame.BENCH` Intent 触发的自动测速入口：
 * 依次测 快速探测 → 进入会话/首帧预览 → 后台索引建立/命中 → 停留预热后的 1080/原生导出 →
 * 跳帧冷导出 → ±1 秒跳转预览，耗时写入 logcat 的 YizhenPerf。
 * 普通使用不会走到这里，不影响界面与性能。
 */
object PerfBench {
    const val ACTION = "com.yizhen.frame.BENCH"

    fun run(activity: Activity, uri: Uri) {
        val app = activity.application
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope.launch {
            try {
                val t0 = System.nanoTime()
                val info = withContext(Dispatchers.IO) { VideoProbe.probe(app, uri) }
                PerfLog.i("bench probe=${PerfLog.msSince(t0)}ms frames~=${info.frameCount} ${info.displayWidth}x${info.displayHeight} ${info.codecLabel}")

                val tSession = System.nanoTime()
                val session = FrameSession(app, info, scope)
                var waited = 0L
                while (session.preview == null && waited < 20_000) {
                    delay(10)
                    waited += 10
                }
                PerfLog.i("bench firstPreview=${PerfLog.msSince(tSession)}ms nonNull=${session.preview != null}")

                val tIdx = System.nanoTime()
                session.awaitIndexReady()
                PerfLog.i("bench indexReady=${PerfLog.msSince(tIdx)}ms frames=${session.frameCount}")

                // 停留 300ms 后自动预热当前帧；这里多给一点时间让预热完成，模拟用户选完帧思考片刻再点保存
                delay(900)

                val lastIdx = (session.frameCount - 1).coerceAtLeast(0)
                val indices = listOf(0, minOf(30, lastIdx), minOf(120, lastIdx)).distinct()
                for (idx in indices) {
                    session.seekToFrame(idx)
                    if (idx == indices.first()) {
                        delay(900) // 第 0 帧：等预热完成
                    } else {
                        delay(700) // 跳帧后等预热完成
                    }
                    val pts = session.info.framePtsUs.getOrNull(idx) ?: 0L
                    for (spec in listOf(FrameSpec.HD1080, FrameSpec.NATIVE)) {
                        val t = System.nanoTime()
                        val r = withContext(Dispatchers.IO) {
                            runCatching { session.exportJpeg(pts, spec, 95) }
                        }
                        val ok = r.isSuccess
                        val extra = r.getOrNull()?.let { "${it.width}x${it.height} ${it.bytes.size}B ${it.engine}" }
                            ?: r.exceptionOrNull()?.message.orEmpty()
                        PerfLog.i("bench warm export idx=$idx spec=${spec.label} ms=${PerfLog.msSince(t)} ok=$ok $extra")
                    }
                    // 同一帧同规格再存一次：应命中内存里的 JPEG 缓存
                    val tCache = System.nanoTime()
                    val rc = withContext(Dispatchers.IO) {
                        runCatching { session.exportJpeg(pts, FrameSpec.NATIVE, 95) }
                    }
                    PerfLog.i("bench cached export idx=$idx spec=原生 ms=${PerfLog.msSince(tCache)} ok=${rc.isSuccess}")
                }

                // 冷导出：跳到未预热的远处，立即导出（不等 300ms 预热），模拟用户拖动后马上点保存
                val coldIdx = minOf(lastIdx / 2, 90)
                session.seekToFrame(coldIdx)
                val ptsCold = session.info.framePtsUs.getOrNull(coldIdx) ?: 0L
                for (spec in listOf(FrameSpec.HD1080, FrameSpec.NATIVE)) {
                    val t = System.nanoTime()
                    val r = withContext(Dispatchers.IO) {
                        runCatching { session.exportJpeg(ptsCold, spec, 95) }
                    }
                    val ok = r.isSuccess
                    val extra = r.getOrNull()?.let { "${it.width}x${it.height} ${it.bytes.size}B ${it.engine}" }
                        ?: r.exceptionOrNull()?.message.orEmpty()
                    PerfLog.i("bench cold export idx=$coldIdx spec=${spec.label} ms=${PerfLog.msSince(t)} ok=$ok $extra")
                }

                // ±1 秒跳转后预览跟上耗时（高清预览）
                session.seekToFrame(0)
                delay(600)
                session.awaitPreviewForCurrent(3000)
                val tStep = System.nanoTime()
                session.stepSeconds(1)
                session.awaitPreviewForCurrent(5000)
                PerfLog.i("bench step +1s preview idx=${session.frameIndex} ms=${PerfLog.msSince(tStep)}")
                val tStepBack = System.nanoTime()
                session.stepSeconds(-1)
                session.awaitPreviewForCurrent(5000)
                PerfLog.i("bench step -1s preview idx=${session.frameIndex} ms=${PerfLog.msSince(tStepBack)}")

                session.release()
            } catch (t: Throwable) {
                PerfLog.i("bench error ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                try {
                    scope.cancel()
                } catch (_: Throwable) {
                }
                activity.finish()
            }
        }
    }
}