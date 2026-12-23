package com.yizhen.frame

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.yizhen.frame.media.FrameExporter
import com.yizhen.frame.media.FrameSaver
import com.yizhen.frame.media.VideoProbe
import com.yizhen.frame.model.CaptureItem
import com.yizhen.frame.model.FrameSpec
import com.yizhen.frame.model.OutputSizes
import com.yizhen.frame.model.SnackEvent
import com.yizhen.frame.model.VideoInfo
import com.yizhen.frame.session.FrameSession
import com.yizhen.frame.util.FileNames
import com.yizhen.frame.util.PerfLog
import com.yizhen.frame.util.TimeCodes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class YizhenViewModel(private val app: Application) : AndroidViewModel(app) {

    var session by mutableStateOf<FrameSession?>(null)
        private set
    var opening by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf<String?>(null)
    var snack by mutableStateOf<SnackEvent?>(null)
    var viewingCapture by mutableStateOf<CaptureItem?>(null)

    private var openJob: Job? = null

    fun openVideo(uri: Uri) {
        if (opening) return
        opening = true
        errorMessage = null
        openJob?.cancel()
        openJob = viewModelScope.launch {
            val t0 = System.nanoTime()
            val result = withContext(Dispatchers.IO) {
                runCatching { VideoProbe.probe(app, uri) }
            }
            PerfLog.i("probe total=${PerfLog.msSince(t0)}ms ok=${result.isSuccess}")
            opening = false
            result.onSuccess { info -> startSession(info) }
                .onFailure { t ->
                    errorMessage = "无法识别该视频：${t.message ?: t.javaClass.simpleName}"
                }
        }
    }

    private fun startSession(info: VideoInfo) {
        val old = session
        session = null
        old?.release()
        session = FrameSession(app, info, viewModelScope)
    }

    fun closeSession() {
        val s = session ?: return
        session = null
        s.release()
    }

    fun stepSeconds(deltaSec: Int) = session?.stepSeconds(deltaSec)

    fun setFrame(index: Int) = session?.seekToFrame(index)

    fun setScrubbing(active: Boolean) = session?.updateScrubbing(active)

    fun save(spec: FrameSpec) {
        val s = session ?: return
        if (s.savingSpec != null) return
        s.savingSpec = spec
        // 保存最高优先级：暂停预览/胶片轴解码和预热解码
        s.changeExportBusy(true)
        viewModelScope.launch {
            val tSave = System.nanoTime()
            var exportMs = 0L
            var indexWaitMs = 0L
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    // 索引就绪前按时间戳定位的帧号可能被重映射：等待精确索引就绪后再取当前帧
                    val tIdx = System.nanoTime()
                    s.awaitIndexReady()
                    indexWaitMs = PerfLog.msSince(tIdx)
                    val index = withContext(Dispatchers.Main.immediate) { s.frameIndex }
                    val info = s.info
                    val pts = info.framePtsUs.getOrNull(index) ?: 0L
                    val stamp = TimeCodes.fileStamp(info, index)
                    val timecode = TimeCodes.display(info, index)
                    val tExport = System.nanoTime()
                    val jpeg = s.exportJpeg(pts, spec, 95)
                    exportMs = PerfLog.msSince(tExport)
                    val tSaveFile = System.nanoTime()
                    val baseName = FileNames.build(info.displayName, stamp, spec)
                    val saved = FrameSaver.saveJpeg(app, jpeg.bytes, baseName)
                    val saveFileMs = PerfLog.msSince(tSaveFile)
                    val tThumb = System.nanoTime()
                    // 缩略图直接从导出 JPEG 字节在内存里采样解码，不再回读相册文件
                    val thumb = FrameSaver.decodeSampledBytes(jpeg.bytes, 240)
                    PerfLog.i("save spec=${spec.label} indexWait=${indexWaitMs}ms export=${exportMs}ms saveFile=${saveFileMs}ms thumb=${PerfLog.msSince(tThumb)}ms bytes=${jpeg.bytes.size} engine=${jpeg.engine}")
                    CaptureItem(
                        id = System.nanoTime(),
                        uri = saved.uri,
                        thumb = thumb?.asImageBitmap(),
                        title = saved.fileName,
                        specLine = "${spec.label} · ${jpeg.width}×${jpeg.height}",
                        timecode = timecode,
                        filePath = saved.displayPath,
                        engine = jpeg.engine,
                    )
                }
            }
            s.savingSpec = null
            s.changeExportBusy(false)
            PerfLog.i("save total=${PerfLog.msSince(tSave)}ms export=${exportMs}ms spec=${spec.label}")
            result.onSuccess { item ->
                if (session === s) {
                    s.captures.add(0, item)
                    snack = SnackEvent("已保存到相册 ${FrameSaver.ALBUM_DIR}", item)
                }
            }.onFailure { t ->
                errorMessage = "保存失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    fun deleteCapture(item: CaptureItem) {
        val s = session ?: return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { FrameSaver.delete(app, item.uri) }
            if (ok) {
                s.captures.remove(item)
                if (viewingCapture?.id == item.id) viewingCapture = null
            } else {
                errorMessage = "删除失败：系统相册拒绝删除该文件"
            }
        }
    }

    fun shareCapture(context: Context, item: CaptureItem) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, item.uri)
                clipData = android.content.ClipData.newUri(context.contentResolver, item.title, item.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "分享帧画面"))
        } catch (t: Throwable) {
            errorMessage = "无法调起分享：${t.message ?: t.javaClass.simpleName}"
        }
    }

    fun dismissSnack(id: Long) {
        if (snack?.id == id) snack = null
    }

    fun outputSizeLabel(info: VideoInfo, spec: FrameSpec): String {
        val size = OutputSizes.displaySize(info, spec)
        return "${size.width}×${size.height}"
    }

    override fun onCleared() {
        super.onCleared()
        session?.release()
    }

    companion object {
        fun factory(app: Application): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = YizhenViewModel(app) as T
        }
    }
}